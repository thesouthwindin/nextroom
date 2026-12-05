package app.nextroom.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Frames on a transfer connection, the Mac's TKind (TransferWire.swift): [kind:1][length:4 big-endian][payload]. */
object TKind {
    const val HELLO = 0x10       // one-use token
    const val MANIFEST = 0x11    // JSON [ManifestEntry]
    const val MANIFEST_END = 0x12
    const val DATA = 0x13        // [index:4][offset:8][bytes]
    const val DIGEST = 0x14      // [index:4][offset:8][length:8][sha256:32]
    const val XATTR = 0x15
    const val DONE = 0x16
    const val CANCEL = 0x17
    const val COMPLETE = 0x18    // receiver -> sender
    const val FAILURE = 0x19     // receiver -> sender, UTF-8 reason
    const val RESUME_AT = 0x1A   // receiver -> sender: [cursor:4][offset:8]
    const val ACK = 0x1B         // receiver -> sender: [verified bytes this attempt:8]
    const val JOIN = 0x1C        // first frame on each extra lane: the token
    const val SEQ = 0x1D         // [seq:8][kind:1][payload], on any lane
    const val PACKED = 0x1E      // [index:4][offset:8][rawLength:4][Apple LZ4]
    const val IO_SIZE = 1 shl 20
    const val CHUNK = 8L shl 20         // SHA-256 per 8 MiB
    const val WINDOW = 32L shl 20       // unacknowledged data a sender may have out
    const val MANIFEST_BATCH = 200
    private const val MAX_FRAME = (16 shl 20) + 1024

    fun frame(kind: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(5 + payload.size).put(kind.toByte()).putInt(payload.size).put(payload).array()

    /** A numbered frame for any lane: [SEQ][length][seq:8][kind:1][payload], built with one copy. */
    fun sequenced(seq: Long, kind: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(14 + payload.size).put(SEQ.toByte()).putInt(9 + payload.size).putLong(seq).put(kind.toByte()).put(payload).array()

    /** Next (kind, payload). Throws at the end of the stream or on a bad header. */
    fun read(input: DataInputStream): Pair<Int, ByteArray> {
        val kind = input.readUnsignedByte()
        val length = input.readInt()
        if (kind !in HELLO..PACKED || length !in 0..MAX_FRAME) throw IOException("bad transfer frame")
        return kind to ByteArray(length).also { input.readFully(it) }
    }
}

/**
 * Apple's COMPRESSION_LZ4 framing, which the Mac uses for `packed` frames: "bv41" [raw:4 LE][size:4 LE][LZ4 block],
 * "bv4-" [raw:4 LE][bytes], ending with "bv4$". Returns null unless it decodes to exactly rawLength bytes.
 */
object AppleLz4 {
    fun decode(src: ByteArray, from: Int, rawLength: Int): ByteArray? {
        if (rawLength !in 1..TKind.IO_SIZE) return null
        val out = ByteArray(rawLength)
        var o = 0
        var i = from
        fun le32(at: Int) = (src[at].toInt() and 255) or (src[at + 1].toInt() and 255 shl 8) or
            (src[at + 2].toInt() and 255 shl 16) or (src[at + 3].toInt() and 255 shl 24)
        try {
            while (true) {
                if (src[i] != 'b'.code.toByte() || src[i + 1] != 'v'.code.toByte() || src[i + 2] != '4'.code.toByte()) return null
                val tag = src[i + 3].toInt().toChar()
                i += 4
                if (tag == '$') return if (o == rawLength) out else null
                val n = le32(i)
                if (n < 0 || n > rawLength - o) return null
                when (tag) {
                    '-' -> { System.arraycopy(src, i + 4, out, o, n); i += 4 + n; o += n }
                    '1' -> {
                        val size = le32(i + 4)
                        i += 8
                        if (size < 0 || size > src.size - i) return null
                        val end = i + size
                        val blockEnd = o + n
                        while (i < end) {
                            val token = src[i++].toInt() and 255
                            var literals = token ushr 4
                            if (literals == 15) do { val b = src[i++].toInt() and 255; literals += b } while (b == 255)
                            if (literals > blockEnd - o || literals > end - i) return null
                            System.arraycopy(src, i, out, o, literals)
                            i += literals; o += literals
                            if (i == end) break // the last sequence has literals only
                            val distance = (src[i].toInt() and 255) or (src[i + 1].toInt() and 255 shl 8)
                            i += 2
                            var length = (token and 15) + 4
                            if (length == 19) do { val b = src[i++].toInt() and 255; length += b } while (b == 255)
                            // Matches may reach into earlier blocks: one output buffer serves both cases.
                            if (distance == 0 || distance > o || length > blockEnd - o) return null
                            if (distance >= length) System.arraycopy(out, o - distance, out, o, length)
                            else for (k in 0 until length) out[o + k] = out[o - distance + k] // overlapping run
                            o += length
                        }
                        if (o != blockEnd || i != end) return null
                    }
                    else -> return null
                }
            }
        } catch (e: IndexOutOfBoundsException) {
            return null
        }
    }
}

/** Integrity problems: the sender is told, nothing is saved. Message wording follows the Mac. */
class ReceiveError(message: String) : Exception(message)

/** Where received files go: MediaStore on the phone, memory in tests. */
interface Saver {
    /**
     * The file for `path`, invisible to other apps until publish: the one an earlier attempt made, cut to `from` bytes and
     * positioned there, or a new one. `path` is relative and starts with the top item's name.
     */
    fun open(path: String, from: Long): OutputStream
    fun publish()
    /** The saved file for a path sent, once published (previews). */
    fun saved(path: String): android.net.Uri? = null
    /** Deletes every file made so far; the saver can be used again. */
    fun discard()
    /** What the job's journal keeps so a resume reopens the same files. */
    fun state(): JSONObject = JSONObject()
}

/** One manifest entry as the Mac sends it (TransferWire.swift ManifestEntry); equality spots items that changed while paused. */
data class ManifestEntry(val p: String, val k: String, val s: Long, val m: Double, val t: String? = null, val x: Int? = null) {
    fun json(): JSONObject = JSONObject().put("p", p).put("k", k).put("s", s).put("m", m).also { o ->
        t?.let { o.put("t", it) }; x?.let { o.put("x", it) }
    }

    companion object {
        fun from(o: JSONObject) = ManifestEntry(o.getString("p"), o.getString("k"), o.getLong("s"), o.optDouble("m", 0.0),
            if (o.has("t")) o.getString("t") else null, if (o.has("x")) o.getInt("x") else null)
        fun list(a: JSONArray) = (0 until a.length()).map { from(a.getJSONObject(it)) }
        fun json(entries: List<ManifestEntry>) = JSONArray().apply { entries.forEach { put(it.json()) } }
    }
}

/**
 * What a receive keeps between attempts, like the Mac's JobJournal: the last manifest, the first entry not yet verified
 * (`cursor`) and the verified bytes in it (`offset`). Written by ReceiveStream under the caller's lock.
 */
class ReceiveJournal(var manifest: List<ManifestEntry> = emptyList(), var cursor: Int = 0, var offset: Long = 0)

/**
 * One incoming transfer after the connection is up, like the Mac's TransferReceiver.process: numbered frames from any lane
 * are put back in order, the manifest is checked, data is written and checked per digest, done publishes.
 * Not thread-safe: the caller holds one lock. `journal` carries verified work from an earlier attempt and is kept up to date.
 */
class ReceiveStream(private val token: String, private val itemCount: Int, private val peerName: String,
                    private val saver: Saver, private val journal: ReceiveJournal = ReceiveJournal(),
                    private val reply: (Int, ByteArray) -> Unit) {
    private val pending = HashMap<Long, Pair<Int, ByteArray>>()
    private var next = 0L
    private var authenticated = false
    private val entries = ArrayList<ManifestEntry>()
    /** The manifest is in and RESUME_AT answered: data should now flow. */
    var ready = false; private set
    private var prefix = ""
    private lateinit var written: LongArray
    private var current = -1
    private var out: OutputStream? = null
    private val hash = MessageDigest.getInstance("SHA-256")
    private var unverified = 0L
    private var resumedFrom = 0L
    var total = 0L; private set
    @Volatile var received = 0L; private set
    var complete = false; private set

    /** First frame on lane 0. Lanes may have delivered numbered frames already; they are handled now. */
    fun hello(payload: ByteArray): Boolean {
        if (authenticated || String(payload) != token) return false
        authenticated = true
        drain()
        return true
    }

    fun joins(payload: ByteArray) = String(payload) == token

    /** A `seq` payload from any lane. */
    fun arrive(payload: ByteArray) {
        if (payload.size < 9) throw ReceiveError("Damaged data from the other Mac.")
        val seq = ByteBuffer.wrap(payload).long
        if (seq < next || pending.containsKey(seq)) throw ReceiveError("Damaged data from the other Mac.")
        pending[seq] = (payload[8].toInt() and 255) to payload.copyOfRange(9, payload.size)
        drain()
    }

    private fun drain() {
        if (!authenticated) return
        while (!complete) {
            val (kind, payload) = pending.remove(next) ?: return
            next++
            process(kind, payload)
        }
    }

    private fun process(kind: Int, p: ByteArray) {
        val b = ByteBuffer.wrap(p)
        when {
            kind == TKind.MANIFEST && !ready -> {
                val batch = JSONArray(String(p))
                entries += ManifestEntry.list(batch)
            }
            kind == TKind.MANIFEST_END && !ready -> prepare()
            kind == TKind.XATTR && ready -> entry(b.int) // checked, then dropped: shared storage has no xattrs
            kind == TKind.DATA && ready -> if (p.size < 12) damaged() else write(b.int, b.long, p, 12, p.size - 12)
            kind == TKind.PACKED && ready -> {
                if (p.size < 16) damaged()
                val raw = AppleLz4.decode(p, 16, ByteBuffer.wrap(p, 12, 4).int) ?: damaged()
                write(b.int, b.long, raw, 0, raw.size)
            }
            kind == TKind.DIGEST && ready -> verify(p)
            kind == TKind.DONE && ready -> commit()
            else -> throw ReceiveError("Unexpected data from the other Mac.")
        }
    }

    private fun damaged(): Nothing = throw ReceiveError("Damaged file data.")

    private fun entry(index: Int) = entries.getOrNull(index) ?: damaged()

    /** The Mac's prepareTree: checks, then keeps verified work if the tree is the same, up to the first entry that changed. */
    private fun prepare() {
        val seen = HashSet<String>()
        var tops = 0
        for (e in entries) {
            val parts = e.p.split("/")
            if (e.p.startsWith("/") || '\u0000' in e.p || parts.any { it.isEmpty() || it == "." || it == ".." }) {
                throw ReceiveError("The other Mac sent an unsafe path.")
            }
            if (e.k !in setOf("f", "d", "l") || e.s < 0) throw ReceiveError("The other Mac sent a damaged folder list.")
            // Shared storage is case-insensitive too.
            if (!seen.add(e.p.lowercase())) throw ReceiveError("Two items have the same name apart from capitalisation.")
            if (parts.size == 1) tops++
            else if (e.p.substringBeforeLast('/').lowercase() !in seen) throw ReceiveError("The other Mac sent an incomplete folder list.")
        }
        if (tops !in 1..itemCount) throw ReceiveError("The other Mac sent different items than it offered.")
        prefix = if (tops == 1) "" else "From ${peerName.replace('/', '-')}/"
        val old = journal.manifest
        var cursor = 0
        var offset = 0L
        if (old.map { it.p } == entries.map { it.p } && old.map { it.k } == entries.map { it.k }) {
            val changed = entries.indices.firstOrNull { old[it] != entries[it] } ?: entries.size
            cursor = minOf(journal.cursor, changed, entries.size)
            offset = if (cursor == journal.cursor && cursor < entries.size) journal.offset else 0
        } else if (old.isNotEmpty()) {
            saver.discard() // a different tree: nothing to keep
        }
        if (cursor < entries.size && (entries[cursor].k != "f" || offset > entries[cursor].s)) offset = 0
        written = LongArray(entries.size) { if (it < cursor) entries[it].s else if (it == cursor) offset else 0 }
        total = entries.sumOf { if (it.k == "f") it.s else 0L }
        received = written.sum()
        resumedFrom = received
        journal.manifest = entries.toList()
        journal.cursor = cursor
        journal.offset = offset
        ready = true
        reply(TKind.RESUME_AT, ByteBuffer.allocate(12).putInt(cursor).putLong(offset).array())
    }

    private fun write(index: Int, offset: Long, bytes: ByteArray, from: Int, length: Int) {
        val e = entry(index)
        if (e.k != "f") damaged()
        if (offset != written[index] || offset + length > e.s) throw ReceiveError("File data arrived out of order.")
        if (index != current) {
            closeCurrent()
            out = saver.open(prefix + e.p, offset) // an earlier attempt's unverified tail is cut off
            current = index
        }
        hash.update(bytes, from, length)
        out!!.write(bytes, from, length)
        written[index] += length
        received += length
        unverified += length
    }

    private fun verify(p: ByteArray) {
        if (p.size < 52 || ByteBuffer.wrap(p).int != current) throw ReceiveError("Damaged checksum.")
        if (!hash.digest().contentEquals(p.copyOfRange(20, 52))) throw ReceiveError("A file didn’t match its checksum. Nothing was saved.")
        unverified = 0
        // Verified: an attempt after this one starts here (the Mac's checkpoint).
        val whole = written[current] >= entries[current].s
        journal.cursor = if (whole) current + 1 else current
        journal.offset = if (whole) 0 else written[current]
        reply(TKind.ACK, ByteBuffer.allocate(8).putLong(received - resumedFrom).array()) // the Mac counts this attempt only
    }

    private fun closeCurrent() {
        if (unverified != 0L) throw ReceiveError("Some files arrived incomplete. Nothing was saved.")
        out?.close()
        out = null
    }

    /** Folders come from the files' paths, so empty folders and links are not saved (shared storage has no links). */
    private fun commit() {
        closeCurrent()
        if (entries.indices.any { entries[it].k == "f" && written[it] != entries[it].s }) {
            throw ReceiveError("Some files arrived incomplete. Nothing was saved.")
        }
        for (e in entries) if (e.k == "f" && e.s == 0L) saver.open(prefix + e.p, 0).close()
        saver.publish()
        complete = true
        reply(TKind.COMPLETE, ByteArray(0))
    }

    /** Pause: keeps what was written; the journal says how much of it is verified. */
    fun close() {
        runCatching { out?.close() }
        out = null
        current = -1
    }

    /** Ends without saving anything (cancel, damage). */
    fun discard() {
        close()
        saver.discard()
    }
}

/** A problem on the sending side, worded for the card. */
class SendError(message: String) : IOException(message)

/** One manifest entry to send: "f" or "d", path relative and starting with its top name, `m` seconds since 1970. */
class SendEntry(val p: String, val k: String, val s: Long, val m: Double, val open: (() -> InputStream)? = null)

/**
 * What a sender puts on the wire after hello, like the Mac's TransferSender.run: manifest batches and manifest end, then from
 * the receiver's resume point 1 MiB data frames with a digest every 8 MiB and at each file's end, then done.
 * `send` numbers and writes one frame (false once stopped); `reserve` blocks until that many more data bytes fit in the ACK window.
 */
class SendStream(private val entries: List<SendEntry>, private val send: (Int, ByteArray) -> Boolean) {
    val total = entries.sumOf { it.s }
    @Volatile var sent = 0L; private set

    fun manifest(): Boolean {
        for (start in entries.indices step TKind.MANIFEST_BATCH) {
            val batch = JSONArray()
            for (e in entries.subList(start, minOf(start + TKind.MANIFEST_BATCH, entries.size))) {
                batch.put(JSONObject().put("p", e.p).put("k", e.k).put("s", e.s).put("m", e.m))
            }
            if (!send(TKind.MANIFEST, batch.toString().toByteArray())) return false
        }
        return send(TKind.MANIFEST_END, ByteArray(4)) // nothing skipped
    }

    fun body(cursor: Int, offset: Long, reserve: (Int) -> Boolean): Boolean {
        if (cursor !in 0..entries.size || offset < 0 || offset > (entries.getOrNull(cursor)?.s ?: 0)) {
            throw SendError("The other Mac sent a bad resume point.")
        }
        sent = entries.take(cursor).sumOf { it.s } + offset
        for (index in cursor until entries.size) {
            val e = entries[index]
            if (e.k == "f" && !file(index, e, if (index == cursor) offset else 0, reserve)) return false
        }
        return send(TKind.DONE, ByteArray(0))
    }

    private fun file(index: Int, e: SendEntry, start: Long, reserve: (Int) -> Boolean): Boolean {
        val changed = "A file changed while it was being sent."
        val input = try { e.open!!() } catch (x: Exception) { throw SendError("A file couldn’t be read.") }
        input.use {
            var skip = start
            while (skip > 0) {
                val n = input.skip(skip)
                if (n > 0) skip -= n else if (input.read() < 0) throw SendError(changed) else skip--
            }
            var offset = start
            var chunkStart = start
            val hash = MessageDigest.getInstance("SHA-256")
            fun digest(): Boolean {
                val p = ByteBuffer.allocate(52).putInt(index).putLong(chunkStart).putLong(offset - chunkStart).put(hash.digest()).array()
                chunkStart = offset
                return send(TKind.DIGEST, p)
            }
            val buf = ByteArray(TKind.IO_SIZE)
            while (offset < e.s) {
                val want = minOf(TKind.IO_SIZE.toLong(), e.s - offset).toInt()
                var n = 0
                while (n < want) { val r = input.read(buf, n, want - n); if (r < 0) throw SendError(changed); n += r }
                if (!reserve(n)) return false
                hash.update(buf, 0, n)
                if (!send(TKind.DATA, ByteBuffer.allocate(12 + n).putInt(index).putLong(offset).put(buf, 0, n).array())) return false
                offset += n
                sent += n
                if (offset - chunkStart >= TKind.CHUNK && !digest()) return false
            }
            if (input.read() >= 0) throw SendError(changed)
            return offset == chunkStart || digest()
        }
    }
}
