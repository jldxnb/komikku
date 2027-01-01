package mihon.core.archive

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** [RandomAccessSource] over an in-memory archive, which is what Android's file descriptor is not. */
private class ByteArraySource(
    private val bytes: ByteArray,
    private val maxChunk: Int = Int.MAX_VALUE,
) : RandomAccessSource {
    override val size: Long = bytes.size.toLong()

    override fun read(offset: Long, into: ByteBuffer): Int {
        if (offset < 0 || offset >= size) return -1
        val count = minOf(into.remaining().toLong(), size - offset, maxChunk.toLong()).toInt()
        into.put(bytes, offset.toInt(), count)
        return count
    }
}

class ZipDirectoryTest {

    @Test
    fun `Reads a stored entry`() {
        val payload = ByteArray(4096) { it.toByte() }

        val directory = parse("page-001.jpg" to payload, stored = true)

        directory.open("page-001.jpg")!!.readBytes() shouldBe payload
    }

    @Test
    fun `Reads a deflated entry`() {
        val payload = "deflate me ".repeat(200).toByteArray()

        val directory = parse("page-002.jpg" to payload)

        directory.open("page-002.jpg")!!.readBytes() shouldBe payload
    }

    @Test
    fun `Reads entries that were written out of page order`() {
        // This is what a real CBZ looks like: the archive order does not follow the page names, so
        // looking an entry up must not depend on how far a previous lookup walked.
        val directory = parse(
            "page-010.jpg" to "ten".toByteArray(),
            "page-002.jpg" to "two".toByteArray(),
            "page-001.jpg" to "one".toByteArray(),
            stored = true,
        )

        directory.open("page-001.jpg")!!.readBytes().decodeToString() shouldBe "one"
        directory.open("page-010.jpg")!!.readBytes().decodeToString() shouldBe "ten"
        directory.open("page-002.jpg")!!.readBytes().decodeToString() shouldBe "two"
    }

    @Test
    fun `Returns null for an entry it does not know`() {
        val directory = parse("page-001.jpg" to byteArrayOf(1, 2, 3))

        directory.open("missing.jpg").shouldBeNull()
    }

    @Test
    fun `Returns null when the bytes are not a zip`() {
        ZipDirectory.parse(ByteArraySource(ByteArray(4096) { 0x41 })).shouldBeNull()
    }

    @Test
    fun `Reads large stored entry across chunk boundaries and partial reads`() {
        val payload = ByteArray(200 * 1024) { (it * 31).toByte() }
        val zip = buildZip(listOf("large.jpg" to payload), stored = true)
        val directory = ZipDirectory.parse(ByteArraySource(zip, maxChunk = 13 * 1024))
            ?: error("the test archive could not be parsed")

        directory.open("large.jpg")!!.use { it.readBytes() } shouldBe payload
    }

    @Test
    fun `Ignores EOCD signature bytes inside zip comment`() {
        val payload = "hello".toByteArray()
        val zip = buildZip(listOf("page-001.jpg" to payload), stored = true)
        // Overwrite the trailing comment length (last 2 bytes = 0) and append a fake EOCD signature
        // whose comment length does not match the remaining file size.
        val fakeComment = ByteArray(26)
        ByteBuffer.wrap(fakeComment).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0, 0x06054b50)
            putShort(20, 99)
        }
        val withComment = zip.copyOf(zip.size + fakeComment.size)
        withComment[zip.size - 2] = (fakeComment.size and 0xFF).toByte()
        withComment[zip.size - 1] = ((fakeComment.size ushr 8) and 0xFF).toByte()
        fakeComment.copyInto(withComment, zip.size)

        val directory = ZipDirectory.parse(ByteArraySource(withComment))
            ?: error("the test archive could not be parsed")

        directory.open("page-001.jpg")!!.use { it.readBytes() } shouldBe payload
    }

    @Test
    fun `Skips non-UTF-8 legacy entry names without corrupting lookup`() {
        val payload = "legacy".toByteArray()
        val zip = buildZip(listOf("page-001.jpg" to payload, "page-002.jpg" to payload), stored = true)
        // Clear UTF-8 flag (bit 11) and put an invalid UTF-8 byte in the second entry name in the
        // central directory so decodeEntryName skips it instead of inserting replacement characters.
        val centralSig = byteArrayOf(0x50, 0x4b, 0x01, 0x02)
        val first = findBytes(zip, centralSig, 0)
        val second = findBytes(zip, centralSig, first + 4)
        zip[second + 9] = (zip[second + 9].toInt() and 0xF7).toByte()
        zip[second + 46] = 0x81.toByte()

        val directory = ZipDirectory.parse(ByteArraySource(zip))
            ?: error("the test archive could not be parsed")

        directory.open("page-001.jpg")!!.use { it.readBytes() } shouldBe payload
        directory.open("\uFFFDage-002.jpg").shouldBeNull()
    }

    private fun findBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        for (i in from..haystack.size - needle.size) {
            if (needle.indices.all { haystack[i + it] == needle[it] }) return i
        }
        error("pattern not found")
    }

    private fun parse(vararg entries: Pair<String, ByteArray>, stored: Boolean = false): ZipDirectory {
        val zip = buildZip(entries.toList(), stored)
        return ZipDirectory.parse(ByteArraySource(zip)) ?: error("the test archive could not be parsed")
    }

    private fun buildZip(entries: List<Pair<String, ByteArray>>, stored: Boolean): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, payload) ->
                val entry = ZipEntry(name)
                if (stored) {
                    entry.method = ZipEntry.STORED
                    entry.size = payload.size.toLong()
                    entry.compressedSize = payload.size.toLong()
                    entry.crc = CRC32().apply { update(payload) }.value
                }
                zip.putNextEntry(entry)
                zip.write(payload)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }
}
