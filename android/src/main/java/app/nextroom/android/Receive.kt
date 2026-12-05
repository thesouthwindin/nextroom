package app.nextroom.android

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** An offer shown in the chat. Main thread only. */
class IncomingTransfer(val offer: Frame.Offer, val peerId: String) {
    /** null until Accept or Decline. */
    var status by mutableStateOf<String?>(null)
    var active by mutableStateOf(false)
    var done by mutableLongStateOf(0L)
}

/**
 * One accepted offer, like the Mac's TransferReceiver: a one-use TLS listener with the chat link's mutual TLS,
 * lane 0 opens with hello and the token, up to 7 more lanes with join. Every lane thread hands its frames to one
 * ReceiveStream under `lock`. No resume yet: a lost connection ends the transfer and deletes what arrived.
 */
class Receiver(private val node: Node, private val t: IncomingTransfer, peerName: String,
               private val expectedKey: String, context: Context) {
    val token = UUID.randomUUID().toString().uppercase() + UUID.randomUUID().toString().uppercase()
    private val lock = Any()
    private val stream = ReceiveStream(token, t.offer.itemCount, peerName, MediaSaver(context.contentResolver), ::reply)
    private val sockets = ArrayList<java.io.Closeable>()
    private var main: SSLSocket? = null
    private var finished = false
    private var lastReport = 0L
    private val started = SystemClock.elapsedRealtime()
    private val handler = Handler(Looper.getMainLooper())
    private val wifi = context.getSystemService(WifiManager::class.java)
        .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "nextroom-transfer").apply { setReferenceCounted(false) }

    /** Calls `ready` on the main thread with the listening port. */
    fun start(ready: (Int) -> Unit) {
        wifi.acquire()
        thread(name = "nextroom-recv") {
            val server = try {
                (node.tls.serverSocketFactory.createServerSocket(0) as SSLServerSocket).apply {
                    needClientAuth = true
                    enabledProtocols = TLS13
                }
            } catch (e: Exception) {
                Log.i(TAG, "recv listen failed: $e")
                return@thread synchronized(lock) { end("Couldn’t start receiving.") }
            }
            synchronized(lock) {
                if (finished) return@thread server.close()
                sockets += server
            }
            node.post { ready(server.localPort) }
            try {
                while (true) {
                    val c = server.accept() as SSLSocket
                    synchronized(lock) { if (finished) c.close() else sockets.add(c) }
                    thread(name = "nextroom-lane") { lane(c) }
                }
            } catch (e: IOException) {} // closed by end()
        }
        handler.postDelayed({ thread { synchronized(lock) { if (main == null) end("The other Mac didn’t connect.") } } }, 60_000)
    }

    private fun lane(c: SSLSocket) {
        var joined = false
        try {
            c.startHandshake()
            if (c.session.peerCertificates.firstOrNull()?.let(Identity::keyHash) != expectedKey) return c.close()
            val input = DataInputStream(BufferedInputStream(c.inputStream, 1 shl 16))
            while (true) {
                val (kind, payload) = TKind.read(input)
                synchronized(lock) {
                    if (finished) return
                    when {
                        joined && kind == TKind.SEQ -> try {
                            stream.arrive(payload)
                        } catch (e: ReceiveError) {
                            return fail(e.message!!)
                        } catch (e: Exception) {
                            Log.i(TAG, "recv save failed: $e")
                            return fail("Couldn’t save on the phone.")
                        }
                        joined && kind == TKind.CANCEL -> return end("Cancelled")
                        // The token proves this connection belongs to this transfer.
                        !joined && kind == TKind.HELLO && main == null && stream.joins(payload) -> {
                            main = c; joined = true
                            Log.i(TAG, "recv hello after ${SystemClock.elapsedRealtime() - started} ms")
                            stream.hello(payload)
                        }
                        !joined && kind == TKind.JOIN && stream.joins(payload) -> joined = true
                        else -> return c.close()
                    }
                    if (stream.complete) return end(null)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastReport > 250) {
                        lastReport = now
                        val done = stream.received
                        node.post { t.done = done }
                    }
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "recv lane ended: $e")
            if (joined) synchronized(lock) { end("Connection lost.") } else runCatching { c.close() }
        }
    }

    /** Under `lock`, from ReceiveStream. */
    private fun reply(kind: Int, payload: ByteArray) {
        main?.outputStream?.apply { write(TKind.frame(kind, payload)); flush() }
    }

    /** Integrity or storage problem: tell the sender why, then end. Under `lock`. */
    private fun fail(reason: String) {
        runCatching { reply(TKind.FAILURE, reason.toByteArray()) }
        end(reason)
    }

    /** From the UI or the Mac's offerCancel. */
    fun cancel() {
        thread { synchronized(lock) { if (!finished) runCatching { reply(TKind.CANCEL, ByteArray(0)) }; end("Cancelled") } }
    }

    /** Under `lock`. `reason` null = saved. */
    private fun end(reason: String?) {
        if (finished) return
        finished = true
        if (!stream.complete) runCatching { stream.discard() }
        wifi.release()
        val ms = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "recv end: ${reason ?: "saved"} bytes=${stream.received} ms=$ms")
        // Like the Mac, close lanes a moment later so the last frame reaches the sender before any lane drops.
        val all = sockets.toList()
        handler.postDelayed({ thread { all.forEach { runCatching { it.close() } } } }, 1000)
        val done = stream.received
        node.post {
            t.done = done
            t.active = false
            t.status = reason ?: "Saved to Downloads/Nextroom"
            node.receiverEnded(t.offer.id)
        }
    }
}

/**
 * Files go to Downloads/Nextroom through MediaStore, pending (hidden from other apps) until every chunk is verified.
 * Folders come from RELATIVE_PATH, so empty folders are not kept.
 */
class MediaSaver(private val resolver: ContentResolver) : Saver {
    private val made = ArrayList<Uri>()
    private var top: Pair<String, String>? = null // folder name sent -> name used

    override fun open(path: String): OutputStream {
        val name = path.substringAfterLast('/')
        var folder = if ('/' in path) path.substringBeforeLast('/') + "/" else ""
        if (folder.isNotEmpty()) {
            val first = folder.substringBefore('/')
            val used = top?.takeIf { it.first == first }?.second ?: freeFolder(first).also { top = first to it }
            folder = used + folder.removePrefix(first)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name) // a clashing single file gets " (1)" from MediaStore
            put(MediaStore.MediaColumns.MIME_TYPE, MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Nextroom/$folder")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("MediaStore refused $name")
        made += uri
        return resolver.openOutputStream(uri, "w") ?: throw IOException("can't write $name")
    }

    /** "Shoot", then "Shoot 2"… like the Mac's freeURL. */
    // shortcut: only sees this app's own files (scoped storage); another app's folder of the same name is shared, upgrade with SAF.
    private fun freeFolder(name: String): String {
        var candidate = name
        var n = 2
        while (resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("${Environment.DIRECTORY_DOWNLOADS}/Nextroom/$candidate/%"),
                null)?.use { it.count > 0 } == true) candidate = "$name ${n++}"
        return candidate
    }

    override fun publish() {
        val visible = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        for (uri in made) resolver.update(uri, visible, null, null)
    }

    override fun discard() {
        for (uri in made) runCatching { resolver.delete(uri, null, null) }
    }
}
