package app.nextroom.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer

/** Decodes the stream the Mac wrote to fixtures/ (WireTests.testWriteAndroidTransferFixture). */
class TransferTest {
    private class MemorySaver : Saver {
        val files = LinkedHashMap<String, ByteArrayOutputStream>()
        var published = false
        var discarded = false
        override fun open(path: String) = ByteArrayOutputStream().also { files[path] = it }
        override fun publish() { published = true }
        override fun discard() { discarded = true }
    }

    private val frames: List<Pair<Int, ByteArray>> = run {
        val input = DataInputStream(ByteArrayInputStream(File("fixtures/transfer-stream.bin").readBytes()))
        buildList { try { while (true) add(TKind.read(input)) } catch (e: EOFException) {} }
    }

    private fun receive(seqs: List<ByteArray>, helloFirst: Boolean = true): Pair<MemorySaver, List<Int>> {
        val saver = MemorySaver()
        val replies = ArrayList<Int>()
        val stream = ReceiveStream("tok-transfer", 1, "Mira", saver) { kind, _ -> replies += kind }
        if (helloFirst) assertTrue(stream.hello(frames[0].second))
        seqs.forEach(stream::arrive)
        if (!helloFirst) assertTrue(stream.hello(frames[0].second)) // lanes outran lane 0
        assertTrue(stream.complete)
        assertEquals(stream.total, stream.received)
        return saver to replies
    }

    @Test fun macStreamDecodes() {
        assertEquals(TKind.HELLO, frames[0].first)
        val seqs = frames.drop(1).map { (kind, payload) -> assertEquals(TKind.SEQ, kind); payload }
        val kinds = seqs.map { it[8].toInt() }
        assertEquals(2, kinds.count { it == TKind.PACKED })
        assertTrue(TKind.DATA in kinds && TKind.XATTR in kinds)

        val (saver, replies) = receive(seqs)
        assertEquals(listOf(TKind.RESUME_AT, TKind.ACK, TKind.ACK, TKind.COMPLETE), replies)
        assertTrue(saver.published)
        // Digests already proved the bytes; empty files are created, folders and links are not.
        assertEquals(listOf("Shoot/notes.txt", "Shoot/raw.bin", "Shoot/sub/empty.txt"), saver.files.keys.toList())
        val notes = saver.files["Shoot/notes.txt"]!!.toByteArray()
        assertEquals((1 shl 20) + 300_000, notes.size)
        assertTrue(String(notes, 0, 22) == "Nextroom project file ")
        assertEquals(70_000, saver.files["Shoot/raw.bin"]!!.size())
        assertEquals(0, saver.files["Shoot/sub/empty.txt"]!!.size())
    }

    @Test fun lanesArriveOutOfOrder() {
        val seqs = frames.drop(1).map { it.second }
        val (saver, _) = receive(seqs.reversed(), helloFirst = false)
        assertEquals(1024 * 1024 + 300_000, saver.files["Shoot/notes.txt"]!!.size())
    }

    @Test fun damageIsCaughtAndNothingPublished() {
        val seqs = frames.drop(1).map { it.second.copyOf() }
        val raw = seqs.first { it[8].toInt() == TKind.DATA }
        raw[raw.size - 1] = (raw[raw.size - 1] + 1).toByte()
        val saver = MemorySaver()
        val stream = ReceiveStream("tok-transfer", 1, "Mira", saver) { _, _ -> }
        assertTrue(stream.hello(frames[0].second))
        val error = runCatching { seqs.forEach(stream::arrive) }.exceptionOrNull()
        assertEquals("A file didn’t match its checksum. Nothing was saved.", error?.message)
        assertFalse(saver.published)
        assertFalse(stream.hello(frames[0].second)) // one hello only
        assertFalse(ReceiveStream("other", 1, "Mira", saver) { _, _ -> }.hello(frames[0].second))
    }

    @Test fun lz4Blocks() {
        fun le(n: Int) = ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(n).array()
        val stored = "bv4-".toByteArray() + le(3) + "abc".toByteArray() + "bv4$".toByteArray()
        assertArrayEquals("abc".toByteArray(), AppleLz4.decode(stored, 0, 3))
        // "ab" then a 6-byte match at distance 2 (overlapping), then the 5 literals LZ4 always ends with.
        val block = byteArrayOf(0x22, 'a'.code.toByte(), 'b'.code.toByte(), 2, 0, 0x50) + "xyzzy".toByteArray()
        val lz4 = "bv41".toByteArray() + le(13) + le(block.size) + block + "bv4$".toByteArray()
        assertEquals("abababab" + "xyzzy", String(AppleLz4.decode(lz4, 0, 13)!!))
        assertNull(AppleLz4.decode(lz4, 0, 12))              // wrong declared size
        assertNull(AppleLz4.decode(lz4.copyOf(lz4.size - 4), 0, 13)) // no end marker
        assertNull(AppleLz4.decode(stored.copyOf(9), 0, 3))  // truncated
        block[3] = 9                                          // distance past the start
        assertNull(AppleLz4.decode("bv41".toByteArray() + le(13) + le(block.size) + block + "bv4$".toByteArray(), 0, 13))
    }
}
