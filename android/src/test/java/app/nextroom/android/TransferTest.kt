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
import java.security.MessageDigest
import kotlin.random.Random

/** Decodes the stream the Mac wrote to fixtures/ (WireTests.testWriteAndroidTransferFixture). */
class TransferTest {
    /** Keeps files across attempts, like MediaStore's pending items: open cuts an existing file to `from`. */
    private class MemorySaver : Saver {
        val files = LinkedHashMap<String, ByteArrayOutputStream>()
        var published = false
        var discarded = false
        override fun open(path: String, from: Long): ByteArrayOutputStream {
            val kept = files[path]?.toByteArray()?.copyOf(from.toInt()) ?: ByteArray(from.toInt())
            return ByteArrayOutputStream().also { it.write(kept); files[path] = it }
        }
        override fun publish() { published = true }
        override fun discard() { discarded = true; files.clear() }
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

    /** A folder with a file over one digest chunk, an empty file, a subfolder and enough files for two manifest batches. */
    private val album: List<Pair<SendEntry, ByteArray?>> = run {
        val big = Random(7).nextBytes((9 shl 20) + 5)
        fun f(p: String, b: ByteArray) = SendEntry(p, "f", b.size.toLong(), 1.7e9) { b.inputStream() } to b
        listOf(SendEntry("Album", "d", 0, 1.7e9) to null, f("Album/big.bin", big), SendEntry("Album/sub", "d", 0, 1.7e9) to null,
            f("Album/sub/empty.txt", ByteArray(0))) + (0 until 250).map { f("Album/many-$it.txt", "file $it".toByteArray()) }
    }

    private fun sendAll(entries: List<SendEntry>, cursor: Int = 0, offset: Long = 0): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val stream = SendStream(entries) { kind, payload ->
            out += ByteBuffer.allocate(9 + payload.size).putLong(out.size.toLong()).put(kind.toByte()).put(payload).array(); true
        }
        assertTrue(stream.manifest())
        assertTrue(stream.body(cursor, offset) { true })
        assertEquals(stream.total, stream.sent)
        return out
    }

    @Test fun senderStreamIsReceived() {
        val seqs = sendAll(album.map { it.first })
        assertEquals(2, seqs.count { it[8].toInt() == TKind.MANIFEST })
        assertEquals(TKind.DONE, seqs.last()[8].toInt())
        // Wire shape: a numbered frame is the SEQ header plus [seq][kind][payload].
        val framed = TKind.sequenced(5, TKind.DONE, ByteArray(0))
        assertEquals(TKind.SEQ to ByteBuffer.allocate(9).putLong(5).put(TKind.DONE.toByte()).array().toList(),
            TKind.read(DataInputStream(framed.inputStream())).let { it.first to it.second.toList() })

        val saver = MemorySaver()
        val replies = ArrayList<Int>()
        val stream = ReceiveStream("tok", 1, "Phone", saver) { kind, _ -> replies += kind }
        seqs.reversed().forEach(stream::arrive) // lanes outran lane 0
        assertTrue(stream.hello("tok".toByteArray()))
        assertTrue(stream.complete)
        assertEquals(listOf(TKind.RESUME_AT, TKind.ACK, TKind.ACK) + List(250) { TKind.ACK } + TKind.COMPLETE, replies)
        for ((e, bytes) in album) if (bytes != null) assertArrayEquals(bytes, saver.files[e.p]!!.toByteArray())
    }

    @Test fun senderHonoursResumePoint() {
        val entries = album.map { it.first }
        val seqs = sendAll(entries, cursor = 1, offset = TKind.CHUNK).filter { it[8].toInt() in listOf(TKind.DATA, TKind.DIGEST) }
        val first = ByteBuffer.wrap(seqs.first(), 9, 12)
        assertEquals(1 to TKind.CHUNK, first.int to first.long)
        val digestFrame = seqs.first { it[8].toInt() == TKind.DIGEST }
        val digest = ByteBuffer.wrap(digestFrame, 9, 52)
        assertEquals(Triple(1, TKind.CHUNK, (1L shl 20) + 5), Triple(digest.int, digest.long, digest.long))
        val tail = album[1].second!!.copyOfRange(8 shl 20, (9 shl 20) + 5)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(tail), digestFrame.copyOfRange(29, 61))
    }

    @Test fun senderStopsOnChangedFile() {
        val shrunk = SendEntry("a.txt", "f", 10, 0.0) { "short".byteInputStream() }
        val error = runCatching { SendStream(listOf(shrunk)) { _, _ -> true }.body(0, 0) { true } }.exceptionOrNull()
        assertEquals("A file changed while it was being sent.", error?.message)
        assertEquals("The other Mac sent a bad resume point.",
            runCatching { SendStream(listOf(shrunk)) { _, _ -> true }.body(2, 0) { true } }.exceptionOrNull()?.message)
    }

    /**
     * One attempt, sender wired straight to receiver: the sender stops after `limit` numbered frames (the connection drops).
     * Returns the RESUME_AT point the receiver answered and the ACK values it sent.
     */
    private fun attempt(entries: List<SendEntry>, saver: MemorySaver, journal: ReceiveJournal, limit: Int = Int.MAX_VALUE):
            Pair<Pair<Int, Long>, List<Long>> {
        var point = -1 to 0L
        val acks = ArrayList<Long>()
        val receiver = ReceiveStream("tok", 1, "Phone", saver, journal) { kind, p ->
            val b = ByteBuffer.wrap(p)
            if (kind == TKind.RESUME_AT) point = b.int to b.long
            if (kind == TKind.ACK) acks += b.long
        }
        assertTrue(receiver.hello("tok".toByteArray()))
        var n = 0L
        val sender = SendStream(entries) { kind, payload ->
            if (n >= limit) false
            else { receiver.arrive(ByteBuffer.allocate(9 + payload.size).putLong(n++).put(kind.toByte()).put(payload).array()); true }
        }
        if (sender.manifest() && sender.body(point.first, point.second) { true }) assertTrue(receiver.complete)
        else receiver.close() // paused: files stay, the journal says what is verified
        return point to acks
    }

    private fun assertAlbumSaved(saver: MemorySaver, files: List<Pair<SendEntry, ByteArray?>> = album) {
        assertTrue(saver.published)
        for ((e, bytes) in files) if (bytes != null) assertArrayEquals(e.p, bytes, saver.files[e.p]!!.toByteArray())
    }

    @Test fun resumesFromLastVerifiedChunk() {
        val entries = album.map { it.first }
        val saver = MemorySaver()
        val journal = ReceiveJournal()
        // Manifest (2 batches + end), then big.bin: 8 data frames and a digest, then 1 more data frame, then the drop.
        val (first, _) = attempt(entries, saver, journal, limit = 3 + 8 + 1 + 1)
        assertEquals(0 to 0L, first)
        assertEquals(1 to TKind.CHUNK, journal.cursor to journal.offset)
        assertEquals((9 shl 20).toLong(), saver.files["Album/big.bin"]!!.size().toLong()) // unverified tail still on disk
        val (second, acks) = attempt(entries, saver, journal)
        assertEquals(1 to TKind.CHUNK, second) // the unverified 1 MiB is sent again
        assertEquals((1L shl 20) + 5, acks.first()) // ACKs count this attempt only, as the Mac's sender expects
        assertAlbumSaved(saver)
        assertFalse(saver.discarded)
    }

    @Test fun resumeSkipsWholeFilesAndSurvivesAJournalRoundTrip() {
        val entries = album.map { it.first }
        val saver = MemorySaver()
        var journal = ReceiveJournal()
        attempt(entries, saver, journal, limit = 3 + 9 + 2 + 100) // big.bin done, then many small files
        assertTrue(journal.cursor > 4)
        // The process died: the journal comes back from its JSON.
        val manifest = ManifestEntry.list(org.json.JSONArray(ManifestEntry.json(journal.manifest).toString()))
        assertEquals(journal.manifest, manifest)
        journal = ReceiveJournal(manifest, journal.cursor, journal.offset)
        val (point, _) = attempt(entries, saver, journal)
        assertEquals(journal.cursor, entries.size) // all verified at the end
        assertTrue(point.first > 4 && point.second == 0L)
        assertAlbumSaved(saver)
    }

    @Test fun changedFileRestartsThere() {
        val saver = MemorySaver()
        val journal = ReceiveJournal()
        attempt(album.map { it.first }, saver, journal, limit = 3 + 9 + 2 + 200)
        val before = journal.cursor
        // many-10 (entry 14) changed while paused: new bytes, new size and date.
        val changed = album.toMutableList()
        val bytes = "changed while paused".toByteArray()
        changed[14] = SendEntry(album[14].first.p, "f", bytes.size.toLong(), 1.8e9) { bytes.inputStream() } to bytes
        assertTrue(before > 14)
        val (point, _) = attempt(changed.map { it.first }, saver, journal)
        assertEquals(14 to 0L, point)
        assertAlbumSaved(saver, changed)
    }

    @Test fun differentTreeStartsOver() {
        val saver = MemorySaver()
        val journal = ReceiveJournal()
        attempt(album.map { it.first }, saver, journal, limit = 3 + 9 + 2 + 50)
        val other = album.filter { it.first.p != "Album/many-3.txt" }
        val (point, _) = attempt(other.map { it.first }, saver, journal)
        assertEquals(0 to 0L, point)
        assertTrue(saver.discarded)
        assertAlbumSaved(saver, other)
    }
}
