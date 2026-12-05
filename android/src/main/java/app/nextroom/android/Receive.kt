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
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * An offer shown in the chat, either way. `entries` is what an outgoing offer sends first; a resumed send rebuilds them from
 * `tree` (a SAF folder) or `shared` (share-sheet URIs). Main thread only, apart from `journal` and `saver` (the Receiver's lock).
 */
class FileTransfer(val offer: Frame.Offer, val peerId: String, val peerName: String, val outgoing: Boolean = false,
                   val entries: List<SendEntry> = emptyList(), val tree: Uri? = null, val shared: List<Uri> = emptyList()) {
    /** null until Accept or Decline; an outgoing offer starts at WAITING. */
    var status by mutableStateOf<String?>(null)
    var active by mutableStateOf(false)
    /** Stopped with its journal kept: Resume, or the Mac coming back, continues it. */
    var paused by mutableStateOf(false)
    var done by mutableLongStateOf(0L)
    /** Receive: verified work kept between attempts. */
    val journal = ReceiveJournal()
    var saver: Saver? = null
    /** Progress and the end (true), for the job's notification. */
    var watcher: ((done: Long, ended: Boolean) -> Unit)? = null
    /** A single file, sent from another app or received and saved: tap opens it, long-press shares or deletes it. */
    var file by mutableStateOf(if (outgoing && shared.size == 1 && entries.size == 1) shared[0] else null)
    /** That file when it's an image: shown in its card and opened full screen. */
    val image: Uri? get() = file?.takeIf { isImageName(offer.names.singleOrNull() ?: "") }
    val time = System.currentTimeMillis()

    companion object { const val WAITING = "Waiting to be accepted" }
}

/**
 * One accepted offer, like the Mac's TransferReceiver: a one-use TLS listener with the chat link's mutual TLS,
 * lane 0 opens with hello and the token, up to 7 more lanes with join. Every lane thread hands its frames to one
 * ReceiveStream under `lock`. A lost or silent connection pauses: the files made so far and the journal are kept, and the
 * next attempt (ResumeRequest) continues from the last verified chunk.
 */
class Receiver(private val node: Node, private val t: FileTransfer, private val expectedKey: String, context: Context) : Running {
    val token = UUID.randomUUID().toString().uppercase() + UUID.randomUUID().toString().uppercase()
    private val lock = Any()
    private val saver = t.saver ?: (node.saveTree?.let { TreeSaver(context.contentResolver, it, node.saveName) }
        ?: MediaSaver(context.contentResolver)).also { t.saver = it }
    private val stream = ReceiveStream(token, t.offer.itemCount, t.peerName, saver, t.journal, ::reply)
    private val sockets = ArrayList<java.io.Closeable>()
    private var main: SSLSocket? = null
    private var finished = false
    private var lastReport = 0L
    private val started = SystemClock.elapsedRealtime()
    private var lastFrame = started
    private var lastSave = 0L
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
                return@thread synchronized(lock) { end("Couldn’t start receiving.", paused = true) }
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
        watch()
    }

    /**
     * Pauses when the sender never connects (60 s, like the Mac) or goes silent once the manifest is in (not while a Mac
     * builds a huge folder's list): a Mac stopped or asleep, Wi-Fi gone without a reset.
     */
    private fun watch() {
        handler.postDelayed({
            thread {
                synchronized(lock) {
                    val idle = SystemClock.elapsedRealtime() - lastFrame
                    when {
                        finished -> {}
                        main == null && idle > 60_000 -> end("The other Mac didn’t connect.", paused = true)
                        stream.ready && idle > STALL -> end("Connection lost.", paused = true)
                        else -> watch()
                    }
                }
            }
        }, 5000)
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
                    lastFrame = now
                    // Like the Mac's checkpoints: the journal on disk is at most a second behind.
                    if (lastSave != 0L && now - lastSave > 1000) { lastSave = now; node.jobs.save(t, stream.received) }
                    if (now - lastReport > 250) {
                        lastReport = now
                        val done = stream.received
                        node.post { t.done = done; t.watcher?.invoke(done, false) }
                    }
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "recv lane ended: $e")
            if (joined) synchronized(lock) { end("Connection lost.", paused = true) } else runCatching { c.close() }
        }
    }

    /** Under `lock`, from ReceiveStream. */
    private fun reply(kind: Int, payload: ByteArray) {
        if (kind == TKind.RESUME_AT) { lastSave = SystemClock.elapsedRealtime(); node.jobs.save(t, stream.received, manifest = true) }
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

    /** Main thread; done when it returns, so a new attempt can take over the saver and journal. */
    override fun pause(reason: String) = synchronized(lock) { end(reason, paused = true) }

    /** Under `lock`. `reason` null = saved. Paused keeps the files and the journal; anything else deletes them. */
    private fun end(reason: String?, paused: Boolean = false) {
        if (finished) return
        finished = true
        if (paused) stream.close() else if (!stream.complete) runCatching { stream.discard() }
        wifi.release()
        val ms = SystemClock.elapsedRealtime() - started
        Log.i(TAG, "recv end: ${if (paused) "paused, " else ""}${reason ?: "saved"} bytes=${stream.received} ms=$ms")
        // Like the Mac, close lanes a moment later so the last frame reaches the sender before any lane drops.
        val all = sockets.toList()
        handler.postDelayed({ thread { all.forEach { runCatching { it.close() } } } }, 1000)
        val done = stream.received
        // One received file: its card opens it (FileTransfer.file); a folder has no single file.
        val file = if (reason == null && !paused && t.offer.itemCount == 1) t.offer.names.singleOrNull()?.let { saver.saved(it) } else null
        node.post {
            t.done = done
            if (file != null) t.file = file
            node.transferEnded(t, this, reason ?: "Saved to ${(saver as? TreeSaver)?.label ?: "Downloads/Nextroom"}", paused)
        }
    }

    companion object {
        const val STALL = 30_000L // ms without a frame from a connected sender
    }
}

/**
 * Files go to Downloads/Nextroom through MediaStore, pending (hidden from other apps) until every chunk is verified.
 * Folders come from RELATIVE_PATH, so empty folders are not kept. `state()` is kept in the job's journal: pending items
 * survive the process, so a resumed receive reopens them.
 */
class MediaSaver(private val resolver: ContentResolver, state: JSONObject? = null) : Saver {
    private val made = LinkedHashMap<String, Uri>() // path sent -> pending item
    private var top: Pair<String, String>? = null // folder name sent -> name used

    init {
        state?.optJSONObject("files")?.let { f -> f.keys().forEach { made[it] = Uri.parse(f.getString(it)) } }
        state?.optJSONArray("top")?.let { top = it.getString(0) to it.getString(1) }
    }

    override fun state(): JSONObject = JSONObject().put("files", JSONObject(made.mapValues { it.value.toString() }))
        .also { o -> top?.let { o.put("top", JSONArray(listOf(it.first, it.second))) } }

    // shortcut: an item MediaStore deleted while paused (after a week, or by the user) fails the resume; check at prepare if that shows up.
    override fun open(path: String, from: Long): OutputStream {
        val uri = made[path] ?: create(path).also { made[path] = it }
        val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("can't write $path")
        return ParcelFileDescriptor.AutoCloseOutputStream(pfd).also { it.channel.truncate(from).position(from) }
    }

    private fun create(path: String): Uri {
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
        return resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("MediaStore refused $name")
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
        for (uri in made.values) resolver.update(uri, visible, null, null)
    }

    override fun saved(path: String) = made[path]

    override fun discard() {
        for (uri in made.values) runCatching { resolver.delete(uri, null, null) }
        made.clear()
        top = null
    }
}

/**
 * Files go to a folder picked in Settings, through SAF. SAF has no pending state, so each file is written as ".<name>.part"
 * and renamed on publish; the provider adds " (1)" on a clash, also to a received folder's top, which is always made fresh.
 */
class TreeSaver(private val resolver: ContentResolver, private val tree: Uri, val label: String, state: JSONObject? = null) : Saver {
    private val made = LinkedHashMap<String, Uri>() // path sent -> part file
    private val dirs = HashMap<String, Uri>() // folder path sent -> folder made

    init {
        state?.optJSONObject("files")?.let { f -> f.keys().forEach { made[it] = Uri.parse(f.getString(it)) } }
        state?.optJSONObject("dirs")?.let { f -> f.keys().forEach { dirs[it] = Uri.parse(f.getString(it)) } }
    }

    override fun state(): JSONObject = JSONObject().put("tree", tree.toString()).put("label", label)
        .put("files", JSONObject(made.mapValues { it.value.toString() })).put("dirs", JSONObject(dirs.mapValues { it.value.toString() }))

    private fun create(parent: Uri, mime: String, name: String): Uri =
        DocumentsContract.createDocument(resolver, parent, mime, name) ?: throw IOException("The save folder refused $name")

    private fun dir(path: String): Uri = if (path.isEmpty()) DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        else dirs[path] ?: create(dir(path.substringBeforeLast('/', "")), Document.MIME_TYPE_DIR, path.substringAfterLast('/')).also { dirs[path] = it }

    // shortcut: a part file deleted while paused fails the resume, like MediaSaver's.
    override fun open(path: String, from: Long): OutputStream {
        val uri = made[path] ?: create(dir(path.substringBeforeLast('/', "")), "application/octet-stream", ".${path.substringAfterLast('/')}.part")
            .also { made[path] = it }
        val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("can't write $path")
        return ParcelFileDescriptor.AutoCloseOutputStream(pfd).also { it.channel.truncate(from).position(from) }
    }

    override fun publish() {
        // A rename can give the document a new URI: keep it for previews.
        for ((path, uri) in made.toList()) DocumentsContract.renameDocument(resolver, uri, path.substringAfterLast('/'))?.let { made[path] = it }
    }

    override fun saved(path: String) = made[path]

    override fun discard() {
        for (uri in made.values) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
        for ((path, uri) in dirs) if ('/' !in path) runCatching { DocumentsContract.deleteDocument(resolver, uri) } // with what's inside
        made.clear()
        dirs.clear()
    }
}

/**
 * Journals of accepted jobs in the app's files, like the Mac's JournalStore: <id>.json, plus <id>.manifest.json for a receive.
 * Saved at each attempt's start, every second while receiving and when paused; deleted when the job ends for good.
 */
class Jobs(context: Context) {
    private val dir = File(context.filesDir, "jobs").apply { mkdirs() }
    private val io = Executors.newSingleThreadExecutor() // writes in call order, off the caller's thread

    /** Snapshots now. A share-sheet send isn't kept: its URI grant ends with the process anyway. */
    fun save(t: FileTransfer, done: Long = t.done, manifest: Boolean = false) {
        if (t.outgoing && t.tree == null) return
        val o = JSONObject().put("id", t.offer.id.toString()).put("peer", t.peerId).put("peerName", t.peerName)
            .put("outgoing", t.outgoing).put("names", JSONArray(t.offer.names)).put("itemCount", t.offer.itemCount)
            .put("totalBytes", t.offer.totalBytes).put("done", done).put("cursor", t.journal.cursor).put("offset", t.journal.offset)
        t.tree?.let { o.put("tree", it.toString()) }
        t.saver?.let { o.put("saver", it.state()) }
        val entries = if (manifest) ManifestEntry.json(t.journal.manifest).toString() else null
        val id = t.offer.id
        io.execute {
            entries?.let { write("$id.manifest.json", it) }
            write("$id.json", o.toString())
        }
    }

    fun delete(id: UUID) {
        io.execute { File(dir, "$id.json").delete(); File(dir, "$id.manifest.json").delete() }
    }

    private fun write(name: String, text: String) {
        val tmp = File(dir, "$name.tmp")
        runCatching { tmp.writeText(text); tmp.renameTo(File(dir, name)) }.onFailure { Log.i(TAG, "journal not saved: $it") }
    }

    /** Jobs an earlier run left paused (or running when it died), as paused cards. */
    fun restore(resolver: ContentResolver): List<FileTransfer> =
        (dir.listFiles { f -> f.name.endsWith(".json") && !f.name.endsWith(".manifest.json") } ?: emptyArray()).mapNotNull { f ->
            runCatching {
                val o = JSONObject(f.readText())
                val names = o.getJSONArray("names")
                val offer = Frame.Offer(UUID.fromString(o.getString("id")), List(names.length()) { names.getString(it) },
                    o.getInt("itemCount"), o.getLong("totalBytes"))
                FileTransfer(offer, o.getString("peer"), o.getString("peerName"), o.getBoolean("outgoing"),
                    tree = if (o.has("tree")) Uri.parse(o.getString("tree")) else null).apply {
                    done = o.getLong("done")
                    paused = true
                    status = "Paused · Resumes when $peerName ${if (outgoing) "reconnects" else "is online"}."
                    journal.cursor = o.getInt("cursor")
                    journal.offset = o.getLong("offset")
                    File(dir, "${offer.id}.manifest.json").takeIf { it.exists() }?.let { journal.manifest = ManifestEntry.list(JSONArray(it.readText())) }
                    saver = o.optJSONObject("saver")?.let {
                        if (it.has("tree")) TreeSaver(resolver, Uri.parse(it.getString("tree")), it.getString("label"), it) else MediaSaver(resolver, it)
                    }
                }
            }.onFailure { Log.i(TAG, "journal ${f.name} unreadable: $it") }.getOrNull()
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

    /** The system or the user (Task Manager) stopped it: pause, so it resumes later. */
    override fun onStopJob(params: JobParameters): Boolean {
        // A new attempt schedules a job with the same id, which stops this one: not a reason to pause that attempt.
        if (android.os.Build.VERSION.SDK_INT >= 31 && params.stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP) return false
        val node = (application as NextroomApp).node
        // Android stops the job itself when Wi-Fi goes (the network constraint), before the sockets report it.
        val lost = android.os.Build.VERSION.SDK_INT >= 31 && params.stopReason == JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY
        params.extras.getString("id")?.let(UUID::fromString)?.let(node::running)?.let { node.pause(it, if (lost) "Connection lost." else "Stopped.") }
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

/** By extension, like the Mac's UTType check: what BitmapFactory can show. */
fun isImageName(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp")
