package app.nextroom.android

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** A receive or send in progress, for its job and the card's Cancel. */
interface Running {
    fun cancel()
}

/**
 * One accepted outgoing offer, like the Mac's TransferSender: dial the receiver's port with the chat link's mutual TLS,
 * lane 0 sends hello and reads the receiver's replies, up to 7 more lanes join with the token, and numbered frames go to
 * the lane with the least queued. No resume journal: a lost connection or a local problem ends the send.
 */
class Sender(private val node: Node, private val t: FileTransfer, private val host: InetAddress, private val port: Int,
             private val token: String, private val expectedKey: String, context: Context) : Running {
    private class Lane(val socket: SSLSocket) {
        val writer: ExecutorService = Executors.newSingleThreadExecutor()
        var queued = 0L
    }

    private val lock = Any()
    private val lanes = ArrayList<Lane>()
    private var seq = 0L
    @Volatile private var stopped = false
    private val stream = SendStream(t.entries, ::send)
    private val flow = ReentrantLock() // ACK window
    private val acks = flow.newCondition()
    private var reserved = 0L
    private var acked = 0L
    private val resume = ArrayBlockingQueue<Pair<Int, Long>>(2)
    private var lastReport = 0L
    private val started = SystemClock.elapsedRealtime()
    private val handler = Handler(Looper.getMainLooper())
    private val wifi = context.getSystemService(WifiManager::class.java)
        .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "nextroom-send").apply { setReferenceCounted(false) }

    fun start() {
        wifi.acquire()
        thread(name = "nextroom-send") {
            val first = try { dial() } catch (e: SendError) { return@thread end(e.message) } catch (e: Exception) {
                Log.i(TAG, "send connect failed: $e")
                return@thread end("Couldn’t connect to the other Mac.")
            }
            try {
                first.outputStream.apply { write(TKind.frame(TKind.HELLO, token.toByteArray())); flush() }
            } catch (e: IOException) { first.close(); return@thread end("Connection lost.") }
            synchronized(lock) { if (stopped) return@thread first.close() else lanes += Lane(first) }
            thread(name = "nextroom-send-replies") { listen(first) }
            repeat(LANES - 1) { thread(name = "nextroom-send-lane") { join() } }
            try {
                if (!stream.manifest()) return@thread
                val (cursor, offset) = resume.poll(60, TimeUnit.SECONDS) ?: return@thread end("The other Mac didn’t answer.")
                if (cursor < 0 || !stream.body(cursor, offset, ::reserve)) return@thread
                Log.i(TAG, "send done sent=${stream.sent} lanes=${synchronized(lock) { lanes.size }}")
                report(force = true) // now the Mac verifies; COMPLETE ends it
            } catch (e: SendError) {
                fail(e.message!!)
            } catch (e: Exception) {
                Log.i(TAG, "send read failed: $e")
                fail("A file couldn’t be read.")
            }
        }
    }

    /** The receiver must present the key pinned for it. */
    private fun dial(): SSLSocket {
        val address = InetSocketAddress(host, port) // outside apply: Socket has its own `port`
        val plain = Socket().apply { tcpNoDelay = true; connect(address, 5000) }
        val s = node.tls.socketFactory.createSocket(plain, host.hostAddress, port, true) as SSLSocket
        s.enabledProtocols = TLS13
        s.startHandshake()
        if (s.session.peerCertificates.firstOrNull()?.let(Identity::keyHash) != expectedKey) {
            s.close()
            throw SendError("The other Mac’s identity didn’t match.")
        }
        return s
    }

    /** An extra lane that never connects is skipped; one that fails after joining ends the send (frames may be lost). */
    private fun join() {
        val s = try { dial() } catch (e: Exception) { Log.i(TAG, "send lane skipped: $e"); return }
        try {
            s.outputStream.apply { write(TKind.frame(TKind.JOIN, token.toByteArray())); flush() }
        } catch (e: IOException) { return s.close() }
        synchronized(lock) { if (stopped) s.close() else lanes += Lane(s) }
    }

    /** Numbered, on the lane with the least queued (Mac: send). */
    private fun send(kind: Int, payload: ByteArray): Boolean {
        val lane: Lane
        val bytes: ByteArray
        synchronized(lock) {
            if (stopped) return false
            lane = lanes.minBy { it.queued }
            bytes = TKind.sequenced(seq++, kind, payload)
            lane.queued += bytes.size
        }
        write(lane, bytes) { synchronized(lock) { lane.queued -= bytes.size } }
        return true
    }

    private fun write(lane: Lane, bytes: ByteArray, after: () -> Unit = {}) {
        runCatching {
            lane.writer.execute {
                try {
                    lane.socket.outputStream.apply { write(bytes); flush() }
                    after()
                } catch (e: IOException) { end("Connection lost.") }
            }
        } // rejected once the lane is shut down
    }

    /** Blocks until `bytes` more data fits in the 32 MiB unacknowledged window. */
    private fun reserve(bytes: Int): Boolean {
        flow.withLock {
            while (!stopped && reserved + bytes - acked > TKind.WINDOW) acks.await()
            reserved += bytes
        }
        report()
        return !stopped
    }

    private fun report(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastReport < 250) return
        lastReport = now
        val done = stream.sent
        node.post { t.done = done; t.watcher?.invoke(done, false) }
    }

    /** Lane 0: everything the receiver says. */
    private fun listen(s: SSLSocket) {
        try {
            val input = DataInputStream(BufferedInputStream(s.inputStream))
            while (true) {
                val (kind, p) = TKind.read(input)
                when (kind) {
                    TKind.RESUME_AT -> if (p.size < 12) return end("The other Mac sent a bad resume point.")
                        else ByteBuffer.wrap(p).let { resume.offer(it.int to it.long) }
                    TKind.ACK -> if (p.size >= 8) flow.withLock {
                        acked = maxOf(acked, ByteBuffer.wrap(p).long)
                        acks.signalAll()
                    }
                    TKind.COMPLETE -> return end(null)
                    TKind.CANCEL -> return end("Cancelled")
                    TKind.FAILURE -> return end(String(p).ifBlank { "The other Mac couldn’t save the files." })
                }
            }
        } catch (e: Exception) {
            end("Connection lost.")
        }
    }

    override fun cancel() { thread { fail("Cancelled") } }

    /** Tell the receiver to throw its part away (the phone can't resume), then end. */
    private fun fail(reason: String) {
        synchronized(lock) { lanes.firstOrNull() }?.let { write(it, TKind.frame(TKind.CANCEL)) }
        end(reason)
    }

    /** `reason` null = the Mac verified and saved everything. */
    private fun end(reason: String?) {
        val all = synchronized(lock) {
            if (stopped) return
            stopped = true
            lanes.toList()
        }
        flow.withLock { acks.signalAll() }
        resume.offer(-1 to 0L)
        wifi.release()
        Log.i(TAG, "send end: ${reason ?: "complete"} bytes=${stream.sent} ms=${SystemClock.elapsedRealtime() - started}")
        // Let a final cancel reach the Mac before the lanes close.
        handler.postDelayed({ thread { all.forEach { it.writer.shutdownNow(); runCatching { it.socket.close() } } } }, 1000)
        val done = stream.sent
        node.post {
            t.done = done
            t.active = false
            t.status = reason ?: "Sent"
            node.transferEnded(t.offer.id)
            t.watcher?.invoke(done, true)
        }
    }

    companion object {
        const val LANES = 8 // the Mac's router-path count
    }
}

/** Builds what to send from the share sheet's URIs or a SAF folder. Call off the main thread. */
object Sources {
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

    /** Safe as one path component; the Mac rejects "", "." and "..". */
    private fun clean(name: String?) = name?.replace('/', ':')?.takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Untitled"

    private fun now() = System.currentTimeMillis() / 1000.0

    /** Shared files; same-name items get " 2", " 3"… so the receiver doesn't refuse them. */
    fun shared(resolver: ContentResolver, uris: List<Uri>): List<SendEntry> {
        val taken = HashSet<String>()
        return uris.map { uri ->
            var name = "Untitled"
            var size: Long? = null
            var modified = now()
            resolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { name = clean(c.getString(it)) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                    c.getColumnIndex(Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 && !c.isNull(it) }?.let { modified = c.getLong(it) / 1000.0 }
                    c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED).takeIf { it >= 0 && !c.isNull(it) }?.let { modified = c.getLong(it).toDouble() } // seconds
                }
            }
            val base = name.substringBeforeLast('.')
            val ext = name.removePrefix(base)
            var n = 2
            while (!taken.add(name.lowercase())) name = "$base ${n++}$ext"
            // shortcut: a provider without SIZE is read once to count; fine for shares, slow for huge streams.
            val bytes = size ?: resolver.openInputStream(uri)!!.use { s -> var k = 0L; val b = ByteArray(1 shl 16); while (true) { val r = s.read(b); if (r < 0) break; k += r }; k }
            SendEntry(name, "f", bytes, modified) { resolver.openInputStream(uri) ?: throw IOException("no stream") }
        }
    }

    /** A picked folder, parents before children like the Mac's Manifest.build. Empty folders are included. */
    fun tree(resolver: ContentResolver, tree: Uri): List<SendEntry> {
        val out = ArrayList<SendEntry>()
        fun add(id: String, name: String, mime: String, size: Long, modified: Double, parent: String?) {
            val p = if (parent == null) name else "$parent/$name"
            if (mime == Document.MIME_TYPE_DIR) {
                out += SendEntry(p, "d", 0, modified)
                val kids = ArrayList<Array<Any>>()
                resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null)?.use { c ->
                    while (c.moveToNext()) kids += arrayOf(c.getString(0), clean(c.getString(1)), c.getString(2) ?: "",
                        if (c.isNull(3)) 0L else c.getLong(3), if (c.isNull(4)) now() else c.getLong(4) / 1000.0)
                }
                for (k in kids) add(k[0] as String, k[1] as String, k[2] as String, k[3] as Long, k[4] as Double, p)
            } else {
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                out += SendEntry(p, "f", size, modified) { resolver.openInputStream(uri) ?: throw IOException("no stream") }
            }
        }
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, rootId), columns, null, null, null)?.use { c ->
            if (c.moveToFirst()) add(rootId, clean(c.getString(1)), Document.MIME_TYPE_DIR, 0, if (c.isNull(4)) now() else c.getLong(4) / 1000.0, null)
        }
        return out
    }
}
