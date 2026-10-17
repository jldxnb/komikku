#!/usr/bin/env python3
"""
Upload (or update) GitHub Actions repository secrets.

GitHub requires secret values to be encrypted with a libsodium sealed box using the
repository's public key, so this needs pynacl:

    <managed venv>/Scripts/python.exe -m pip install pynacl

The token is read from GITHUB_TOKEN. The proxy is taken from https_proxy / http_proxy.

Usage:
    GITHUB_TOKEN=... python set-gh-secret.py <owner/repo> NAME=value [NAME=value ...]
    GITHUB_TOKEN=... python set-gh-secret.py <owner/repo> NAME=@path/to/file

Re-running with the same name overwrites the secret, which is what makes rotation easy.
"""

from __future__ import annotations

import base64
import json
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path

from nacl.public import PublicKey, SealedBox


def api(method: str, url: str, token: str, payload: dict | None = None) -> tuple[int, dict]:
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", f"Bearer {token}")
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("X-GitHub-Api-Version", "2022-11-28")
    if data is not None:
        req.add_header("Content-Type", "application/json")

    proxy = os.environ.get("https_proxy") or os.environ.get("HTTPS_PROXY")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({"https": proxy}))
    try:
        with opener.open(req, timeout=45) as resp:
            body = resp.read()
            return resp.status, (json.loads(body) if body else {})
    except urllib.error.HTTPError as e:
        return e.code, {"error": e.read().decode(errors="replace")[:400]}


def main() -> None:
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)

    token = os.environ.get("GITHUB_TOKEN", "").strip()
    if not token:
        raise SystemExit("GITHUB_TOKEN is not set")

    repo = sys.argv[1]
    base = f"https://api.github.com/repos/{repo}/actions/secrets"

    status, key_info = api("GET", f"{base}/public-key", token)
    if status != 200:
        raise SystemExit(f"cannot read the repository public key ({status}): {key_info}")
    key_id, public_key = key_info["key_id"], key_info["key"]

    box = SealedBox(PublicKey(base64.b64decode(public_key)))

    for arg in sys.argv[2:]:
        if "=" not in arg:
            raise SystemExit(f"not a NAME=value pair: {arg}")
        name, _, raw = arg.partition("=")

        if raw.startswith("@"):
            path = Path(raw[1:])
            value = path.read_bytes() if path.suffix == ".p12" else path.read_text().strip()
            kind = "binary"
            if path.suffix != ".p12":
                kind = "text"
        else:
            value = raw
            kind = "text"

        blob = value if isinstance(value, bytes) else value.encode()
        encrypted = base64.b64encode(box.encrypt(blob)).decode()

        status, body = api("PUT", f"{base}/{name}", token, {"encrypted_value": encrypted, "key_id": key_id})
        ok = status in (201, 204)
        print(f"  {'OK ' if ok else 'FAIL'}  {name:<24} ({len(blob)} bytes, {kind})"
              + ("" if ok else f"  -> {status} {body}"))
        if not ok:
            sys.exit(1)


if __name__ == "__main__":
    main()
