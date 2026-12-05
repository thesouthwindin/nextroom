package app.nextroom.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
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

/** An offer shown in the chat, either way. `entries` is what an outgoing offer sends. Main thread only. */
class FileTransfer(val offer: Frame.Offer, val peerId: String, val outgoing: Boolean = false, val entries: List<SendEntry> = emptyList()) {
    /** null until Accept or Decline; an outgoing offer starts at WAITING. */
    var status by mutableStateOf<String?>(null)
    var active by mutableStateOf(false)
    var done by mutableLongStateOf(0L)
    /** Progress and the end (true), for the job's notification. */
    var watcher: ((done: Long, ended: Boolean) -> Unit)? = null

    companion object { const val WAITING = "Waiting to be accepted" }
}

/**
 * One accepted offer, like the Mac's TransferReceiver: a one-use TLS listener with the chat link's mutual TLS,
 * lane 0 opens with hello and the token, up to 7 more lanes with join. Every lane thread hands its frames to one
 * ReceiveStream under `lock`. No resume yet: a lost connection ends the transfer and deletes what arrived.
 */
class Receiver(private val node: Node, private val t: FileTransfer, peerName: String,
               private val expectedKey: String, context: Context) : Running {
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
                        node.post { t.done = done; t.watcher?.invoke(done, false) }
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
    override fun cancel() {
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
            node.transferEnded(t.offer.id)
            t.watcher?.invoke(done, true)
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

/**
 * Android 14+ user-initiated data transfer job (like Blip): keeps the process and its network alive while a receive or send
 * runs, with the notification the system requires. The Receiver or Sender does the work; the job only lasts as long as it does.
 */
class TransferJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getString("id")?.let(UUID::fromString) ?: return false
        val t = (application as NextroomApp).node.running(id) ?: return false // already over
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("transfers", "Transfers", NotificationManager.IMPORTANCE_LOW))
        val title = t.offer.names.first() + if (t.offer.names.size > 1) " and ${t.offer.names.size - 1} more" else ""
        fun notice(done: Long) = Notification.Builder(this, "transfers")
            .setSmallIcon(if (t.outgoing) android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download)
            .setContentTitle("${if (t.outgoing) "Sending" else "Receiving"} $title")
            .setProgress(1000, if (t.offer.totalBytes > 0) (done * 1000 / t.offer.totalBytes).toInt() else 0, t.offer.totalBytes == 0L)
            .setOngoing(true)
            .build()
        val noticeId = id.hashCode()
        setNotification(params, noticeId, notice(0), JOB_END_NOTIFICATION_POLICY_REMOVE)
        var shown = 0L
        t.watcher = { done, ended ->
            val now = SystemClock.elapsedRealtime()
            if (ended) jobFinished(params, false)
            else if (now - shown >= 1000) { shown = now; runCatching { manager.notify(noticeId, notice(done)) } } // the system caps update rates
        }
        return true
    }

    /** The system or the user (Task Manager) stopped it: the transfer can't continue without resume. */
    override fun onStopJob(params: JobParameters): Boolean {
        val node = (application as NextroomApp).node
        params.extras.getString("id")?.let(UUID::fromString)?.let(node::running)?.let(node::cancel)
        return false
    }

    companion object {
        /** Call while the app is on screen (the Accept tap, or the Mac's accept while the chat is online). */
        fun schedule(context: Context, t: FileTransfer) {
            // shortcut: before Android 14 there is no job; a receive lasts only while the process does. Upgrade: dataSync foreground service.
            if (android.os.Build.VERSION.SDK_INT < 34) return
            val job = JobInfo.Builder(t.offer.id.hashCode(), ComponentName(context, TransferJob::class.java))
                .setUserInitiated(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY) // required for user-initiated jobs
                .setEstimatedNetworkBytes(t.offer.totalBytes, 0)
                .setExtras(PersistableBundle().apply { putString("id", t.offer.id.toString()) })
                .build()
            val result = runCatching { context.getSystemService(JobScheduler::class.java).schedule(job) }
            Log.i(TAG, "transfer job scheduled: $result")
        }
    }
}
