#!/usr/bin/env python3
"""
Analyse a CBZ/ZIP the way Komikku's archive reader sees it.

Reads only the ZIP structure (end-of-central-directory + central directory) and never
extracts or modifies the archive. Entries are reported in *archive order*, which is
recovered by sorting the central directory on each entry's local-header offset -- that is
the order libarchive's readNextHeader() walks, and therefore the order ArchivePageLoader
iterates. Central-directory order is not used because it is not guaranteed to match.

Also simulates two versions of ArchiveReader.getInputStream() and counts how many entry
headers each has to read to open a chapter:

  legacy  : every call walks from the first entry (upstream, before the KMK patches)
  session : the shared forward-only read session with consumedEntries (after f87c82037d)

The point of the session variant is to show *when* the optimisation actually pays off:
it degenerates back to quadratic if the archive contains a non-image entry (an xml, a
readme, a MacOS resource fork) that the page filter has to sniff, because sniffing uses
the same session as the page reads and drags the consumed cursor over the whole archive.

Usage:
    python analyze-cbz.py <file.cbz> [more.cbz ...]
"""

from __future__ import annotations

import re
import struct
import sys
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path

# Mirrors ImageType in core/common/.../ImageUtil.kt. The .jpeg alias is what
# e9a7a396c3 added; extensions are compared case-insensitively.
IMAGE_EXTENSIONS = {"avif", "gif", "heif", "jpg", "jxl", "png", "webp"}
JPEG_ALIASES = {"jpeg"}

EOCD_SIG = 0x06054B50
EOCD64_LOCATOR_SIG = 0x07064B50
EOCD64_SIG = 0x06064B50
CD_SIG = 0x02014B50


@dataclass
class Entry:
    name: str
    compressed_size: int
    uncompressed_size: int
    method: int
    local_offset: int
    is_dir: bool

    @property
    def extension(self) -> str:
        base = self.name.rsplit("/", 1)[-1]
        if "." not in base:
            return ""
        return base.rsplit(".", 1)[-1].lower()

    @property
    def detected_by_name(self) -> bool:
        """What ImageUtil.isImage(name) returns without sniffing."""
        if self.is_dir:
            return False
        ext = self.extension
        return ext in IMAGE_EXTENSIONS or ext in JPEG_ALIASES


def _natural_key(name: str):
    """Approximate compareToCaseInsensitiveNaturalOrder()."""
    parts = re.split(r"(\d+)", name.casefold())
    return [(1, int(p)) if p.isdigit() else (0, p) for p in parts]


def read_central_directory(path: Path) -> list[Entry]:
    size = path.stat().st_size
    with path.open("rb") as fh:
        tail_len = min(size, 66 * 1024)
        fh.seek(size - tail_len)
        tail = fh.read(tail_len)

        pos = tail.rfind(struct.pack("<I", EOCD_SIG))
        if pos < 0:
            raise SystemExit(f"{path.name}: not a ZIP (no end-of-central-directory record)")

        _, _, _, _, total_entries, cd_size, cd_offset, _ = struct.unpack_from(
            "<IHHHHIIH", tail, pos
        )

        cd_offset = _resolve_zip64(path, tail, pos, cd_offset, total_entries)

        fh.seek(cd_offset)
        cd = fh.read(cd_size)

    entries: list[Entry] = []
    p = 0
    while p + 46 <= len(cd) and struct.unpack_from("<I", cd, p)[0] == CD_SIG:
        (
            _sig, _ver_made, _ver_need, _flags, method, _t, _d, _crc,
            comp_size, uncomp_size, name_len, extra_len, comment_len,
            _disk, _int_attr, ext_attr, local_offset,
        ) = struct.unpack_from("<IHHHHHHIIIHHHHHII", cd, p)

        name = cd[p + 46 : p + 46 + name_len].decode("utf-8", "replace")
        is_dir = name.endswith("/") or bool(ext_attr & 0x10)

        entries.append(
            Entry(
                name=name,
                compressed_size=comp_size,
                uncompressed_size=uncomp_size,
                method=method,
                local_offset=local_offset,
                is_dir=is_dir,
            )
        )
        p += 46 + name_len + extra_len + comment_len

    if len(entries) != total_entries:
        print(f"  note: central directory lists {total_entries} entries, parsed {len(entries)}")

    return entries


def _resolve_zip64(path: Path, tail, pos, cd_offset, total_entries) -> int:
    """Follow the ZIP64 locator when the classic EOCD holds sentinel values."""
    if cd_offset != 0xFFFFFFFF and total_entries != 0xFFFF:
        return cd_offset

    loc = tail.rfind(struct.pack("<I", EOCD64_LOCATOR_SIG), 0, pos)
    if loc < 0:
        return cd_offset
    eocd64_offset = struct.unpack_from("<Q", tail, loc + 8)[0]
    with path.open("rb") as fh:
        fh.seek(eocd64_offset)
        head = fh.read(56)
    if struct.unpack_from("<I", head, 0)[0] != EOCD64_SIG:
        return cd_offset
    return struct.unpack_from("<Q", head, 48)[0]


def simulate(entries: list[Entry]) -> dict:
    """Count readNextHeader() calls for both implementations.

    Models `ArchivePageLoader.getPages()` followed by a sequential first read of every
    page, which is what opening a chapter does:

        entries.filter { isImage(it.name) { reader.getInputStream(it.name)!! } }
               .sortedWith(natural order)
               .mapIndexed { i, e -> ReaderPage(i) { reader.getInputStream(e.name) } }

    The filter walks in archive order (sniffing any entry whose extension is not
    recognised), and the reader then requests the pages in name order.
    """
    files = [e for e in entries if not e.is_dir]
    archive_order = sorted(files, key=lambda e: e.local_offset)
    sniffed = [e for e in archive_order if not e.detected_by_name]
    pages_in_name_order = sorted((e for e in archive_order if e.detected_by_name), key=lambda e: _natural_key(e.name))

    index_of = {e.name: i for i, e in enumerate(archive_order)}

    # --- legacy: positionSessionOn() equivalent, always restarting from entry 0 --------
    # Every variant pays for the one enumeration pass that ArchivePageLoader does over useEntries().
    legacy = len(files)
    legacy += sum(index_of[e.name] + 1 for e in sniffed)          # filter pass
    legacy += sum(index_of[e.name] + 1 for e in pages_in_name_order)  # first page read

    # --- session: shared forward-only cursor ------------------------------------------
    class Session:
        def __init__(self) -> None:
            self.cursor = 0            # entries already walked past
            self.consumed: set[str] = set()
            self.units = 0             # readNextHeader() calls
            self.restarts = 0

        def position_on(self, name: str) -> None:
            if self.cursor == 0 and not self.consumed or name in self.consumed:
                self.cursor = 0
                self.consumed.clear()
                self.restarts += 1
            while self.cursor < len(files):
                walked = files[self.cursor]
                self.cursor += 1
                self.units += 1
                self.consumed.add(walked.name)
                if walked.name == name:
                    return

    s = Session()
    for e in sniffed:                     # filter pass, archive order
        s.position_on(e.name)
    for e in pages_in_name_order:         # first sequential read, name order
        s.position_on(e.name)

    # A second read of a page the session has already passed forces another restart.
    reread_units = 0
    if pages_in_name_order:
        s.position_on(pages_in_name_order[0].name)   # reader re-requests page 1
        reread_units = s.units

    return {
        "files": len(files),
        "sniffed": sniffed,
        "pages": pages_in_name_order,
        "legacy": legacy,
        "session": len(files) + s.units,
        "restarts": s.restarts,
        "session_after_one_reread": len(files) + reread_units,
        # --- direct: KMK ZIP index fast path --------------------------------------------
        # The central directory gives every entry's offset, so a page costs one local header read
        # plus one data read at a random offset - no header walks, whatever order pages come in.
        "direct": len(files),
        "direct_entry_reads": len(pages_in_name_order),
    }


def report(path: Path) -> None:
    size = path.stat().st_size
    print("=" * 78)
    print(f"{path.name}   {size / 1024 / 1024:.1f} MB")
    print("=" * 78)

    entries = read_central_directory(path)
    files = [e for e in entries if not e.is_dir]
    archive_order = sorted(files, key=lambda e: e.local_offset)
    archive_index = {e.name: i for i, e in enumerate(archive_order)}

    print(f"entries: {len(entries)} ({len(files)} files, {len(entries) - len(files)} directories)")
    print()

    ext = Counter(e.extension or "(none)" for e in files)
    print("extension histogram:")
    for name, count in ext.most_common():
        mark = "  <- image" if name in IMAGE_EXTENSIONS | JPEG_ALIASES else "  <- NOT an image"
        print(f"    .{name:<10} {count:>5}{mark}")
    print()

    r = simulate(entries)
    total_pages = len(r["pages"])
    sniffed = r["sniffed"]

    print(f"page candidates (recognised by name): {total_pages}")
    print(f"entries needing a sniff      : {len(sniffed)}")
    for e in sniffed[:12]:
        print(f"    index {archive_index[e.name]:>5}  {e.name}")
    if len(sniffed) > 12:
        print(f"    ... and {len(sniffed) - 12} more")
    print()

    order_matches = all(
        a.name == b.name for a, b in zip(archive_order, sorted(files, key=lambda e: _natural_key(e.name)))
    )
    print(f"archive order == page name order: {'YES' if order_matches else 'NO'}")
    if sniffed:
        last = max(archive_index[e.name] for e in sniffed)
        print(f"last non-image entry at archive index {last} of {len(archive_order)} "
              f"({last / len(archive_order) * 100:.0f}% through the archive)")
    print()

    print(f"readNextHeader() calls to open the chapter and read it once through:")
    print(f"    legacy  (upstream, no session) : {r['legacy']:>12,}")
    print(f"    session (forward-only session)  : {r['session']:>12,}   "
          f"(restarts: {r['restarts']})")
    print(f"    direct  (KMK ZIP index)         : {r['direct']:>12,}   "
          f"(plus {r['direct_entry_reads']} random entry reads = 1 local header + 1 data each)")
    if r["legacy"]:
        print(f"    ratio session/legacy: {r['session'] / r['legacy']:.3f}x")
        print(f"    ratio direct/legacy : {r['direct'] / r['legacy']:.4f}x")
        verdict = (
            "the session is doing nothing for this file"
            if r["session"] / r["legacy"] > 0.9
            else "the session only takes the edge off"
            if r["session"] / r["legacy"] > 0.3
            else "the session helps"
        )
        print(f"    => {verdict}")
    print()
    print(f"    session + one extra page re-read: {r['session_after_one_reread']:>12,}")
    print()

    # Byte traffic. Skipping an entry means advancing the read pointer; for a STORED entry
    # libarchive can do that without touching the data, so the real cost is whatever the
    # client has to fault in to reach that offset.
    methods = {e.method for e in files}
    stored_only = methods == {0}
    print(f"compression: {'all STORED' if stored_only else sorted(methods)}")
    if stored_only:
        avg = sum(e.compressed_size for e in files) / len(files)
        print(f"    a forward walk touches no compressed data, so each of the counted steps")
        print(f"    is a pointer advance over ~{avg / 1024:.0f} KB, not a decode")
    print()

    print("! The wall-clock conversion below is an ASSUMPTION, not a measurement.")
    print("! 0.2-1.0 ms per entry was carried over from the first review round; nothing in")
    print("! this script measures it. Treat the seconds as illustrative only -- the only")
    print("! reliable numbers here are the two step counts above.")
    per_entry_ms_lo, per_entry_ms_hi = 0.2, 1.0
    for label, units in (("legacy", r["legacy"]), ("session", r["session"])):
        lo = units * per_entry_ms_lo / 1000
        hi = units * per_entry_ms_hi / 1000
        print(f"    {label:<8} at 0.2-1.0 ms per step (assumed): {lo:>7.1f}s - {hi:>7.1f}s")
    print()


def main() -> None:
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    for arg in sys.argv[1:]:
        report(Path(arg))


if __name__ == "__main__":
    main()
