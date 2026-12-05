package app.nextroom.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.math.min
import kotlin.math.pow

internal const val TAG = "Nextroom"
private const val SERVICE = "_nextroom._tcp"
internal val TLS13 = arrayOf("TLSv1.3")

/** platform: "mac", "android" or "ios" from the hello (protocol 4+), null from older builds. */
class Peer(val id: String, val name: String, val color: Int, val session: String, val version: Int, val platform: String? = null) {
    val mobile get() = platform == "android" || platform == "ios"
}

/** conv is "flat" or the other person's install ID. */
class ChatMessage(val id: UUID, val conv: String, val senderName: String, val senderColor: Int, val body: String,
                  val outgoing: Boolean, val recipients: Map<String, String> = emptyMap(),
                  val transfer: FileTransfer? = null, val sender: String = "") {
    val time = System.currentTimeMillis()
    val acked = mutableStateListOf<String>()
    /** Recipients that sent a read receipt (protocol 4+). */
    val read = mutableStateListOf<String>()
    val delivered get() = acked.size >= recipients.size
    val allRead get() = recipients.isNotEmpty() && read.size >= recipients.size
    /** True once the five-second delivery window has passed. */
    var settled by mutableStateOf(false)

    /** Same wording as the Mac. */
    val status: String?
        get() {
            if (!outgoing) return null
            val total = recipients.size
            val done = acked.size
            return when {
                allRead -> "Read"
                done >= total -> if (conv == "flat" && total > 1) "Delivered to $total" else "Delivered"
                !settled -> "Sending…"
                done == 0 -> "Unconfirmed"
                else -> "Delivered to $done of $total"
            }
        }
}

class PinConflict(val id: String, val name: String, val keyHash: String)

/**
 * Discovery, links and chat state, modelled on the Mac's AppModel+Network/+Chat.
 * All state lives on the main thread; each link reads on its own thread and writes on its own executor.
 */
class Node(context: Context) {
    internal val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val prefs = app.getSharedPreferences("nextroom", Context.MODE_PRIVATE)
    private val pins = app.getSharedPreferences("pins", Context.MODE_PRIVATE) // install ID -> key hash
    val installId: String = prefs.getString("installID", null)
        ?: UUID.randomUUID().toString().lowercase().also { prefs.edit().putString("installID", it).apply() }

    var name by mutableStateOf(prefs.getString("name", "")!!); private set
    var color by mutableIntStateOf(prefs.getInt("color", 0)); private set
    var online by mutableStateOf(false); private set
    var problem by mutableStateOf<String?>(null)
    /** Online peers (hello done), and everyone seen this run for chat titles. */
    val peers = mutableStateMapOf<String, Peer>()
    val known = mutableStateMapOf<String, Peer>()
    val messages = mutableStateListOf<ChatMessage>()
    val unread = mutableStateMapOf<String, Int>()
    var pinConflict by mutableStateOf<PinConflict?>(null)
    /** Our profile photo (Photo.make) and peers' photos, RAM only like the Mac. */
    var photo by mutableStateOf(prefs.getString("photo", null)?.let { Photo.checked(Base64.getDecoder().decode(it)) }); private set
    val avatars = mutableStateMapOf<String, ByteArray>()
    /** Names and text in notices (Settings); the lines each conversation's notice shows (Notices.kt). */
    private var previewsOn by mutableStateOf(prefs.getBoolean("previews", true))
    var previews: Boolean
        get() = previewsOn
        set(on) { previewsOn = on; prefs.edit().putBoolean("previews", on).apply() }
    /** Online with the app closed too (PresenceService). Settings › Stay connected. */
    private var stayOnlineOn by mutableStateOf(prefs.getBoolean("stayOnline", true))
    var stayOnline: Boolean
        get() = stayOnlineOn
        set(on) { stayOnlineOn = on; prefs.edit().putBoolean("stayOnline", on).apply() }
    internal val noticeLines = HashMap<String, MutableList<NoticeLine>>()
    /** Where received files go: a SAF folder the user picked (TreeSaver), or null for Downloads/Nextroom (MediaSaver). */
    var saveTree by mutableStateOf(prefs.getString("saveTree", null)?.let(android.net.Uri::parse)); private set
    var saveName by mutableStateOf(prefs.getString("saveName", null) ?: "Downloads/Nextroom"); private set
    /** The call this phone is in, who is in which room (install ID -> conv), and its WebRTC side (Voice.kt). */
    var voice by mutableStateOf<VoiceState?>(null)
    val voiceIn = mutableStateMapOf<String, String>()
    internal var voiceEngine: VoiceEngine? = null
    /** The conversation on screen; it gets no unread count. */
    var showing: String? = null
    /** (conv, install ID) -> when their last typing frame came; lapses after 5 s or with their message. */
    val typing = mutableStateMapOf<Pair<String, String>, Long>()
    /** What this phone calls the shared chat ("Everyone" by default), like the Mac's Settings › Space name. Local only. */
    private var spaceNameOn by mutableStateOf(prefs.getString("spaceName", "")!!)
    var spaceName: String
        get() = spaceNameOn
        set(v) { spaceNameOn = v.take(32); prefs.edit().putString("spaceName", spaceNameOn).apply() }
    val spaceTitle get() = spaceName.trim().ifEmpty { "Everyone" }
    /** Incoming messages not yet on screen: their read receipts go out when the conversation opens. */
    private val unreadIds = HashMap<String, MutableList<Pair<String, UUID>>>()
    private val lastTypingSent = HashMap<String, Long>()

    private var session = ""
    internal val links = HashMap<String, Link>()
    private val pending = HashSet<Link>()
    /** NSD service name -> (install ID, address). */
    private val listed = HashMap<String, Pair<String, InetSocketAddress>>()
    private val backoff = HashMap<String, Pair<Int, Long>>()
    private val seen = HashSet<UUID>()
    internal val tls by lazy { Identity.sslContext(installId) } // keystore work: touch off the main thread only
    private val running = HashMap<UUID, Running>()
    /** Offers made while that person's link was down (the folder picker's turn on screen drops links). */
    private val unsent = HashSet<UUID>()
    private var lastRetry = 0L
    private var server: SSLServerSocket? = null
    private var multicast: WifiManager.MulticastLock? = null
    private val nsd = app.getSystemService(NsdManager::class.java)
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val infoCallbacks = HashMap<String, NsdManager.ServiceInfoCallback>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private val heartbeat = object : Runnable {
        override fun run() { tick(); main.postDelayed(this, 5000) }
    }
    internal val jobs = Jobs(app)

    init {
        // Paused jobs from an earlier run come back as cards in that person's chat (Mac: restoreJobs).
        for (t in jobs.restore(app.contentResolver)) {
            if (t.peerId !in known) known[t.peerId] = Peer(t.peerId, t.peerName, 0, "", 0)
            messages += ChatMessage(t.offer.id, t.peerId, if (t.outgoing) name else t.peerName, 0, "", t.outgoing, transfer = t)
        }
    }

    fun post(block: () -> Unit) { main.post(block) }

    fun setProfile(newName: String, newColor: Int) {
        name = newName.trim(); color = newColor
        prefs.edit().putString("name", name).putInt("color", color).apply()
        for (link in links.values) link.send(Frame.Profile(name, color))
    }

    fun changePhoto(jpeg: ByteArray?) {
        if (jpeg.contentEquals(photo)) return
        photo = jpeg
        prefs.edit().putString("photo", jpeg?.let { Base64.getEncoder().encodeToString(it) }).apply()
        for (link in links.values) if ((link.peer?.version ?: 1) >= 3) link.send(Frame.Avatar(jpeg))
    }

    /** `tree` already holds a persistable read/write grant; the old folder's grant is let go. */
    fun setSaveFolder(tree: android.net.Uri?, label: String?) {
        saveTree?.takeIf { it != tree }?.let { old ->
            runCatching { app.contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        }
        saveTree = tree
        saveName = if (tree == null) "Downloads/Nextroom" else label ?: "the chosen folder"
        prefs.edit().putString("saveTree", tree?.toString()).putString("saveName", saveName.takeIf { tree != null }).apply()
    }

    /** The conversation is open and the app is in front (a call keeps the node up in the background). */
    internal fun onScreen(conv: String) = showing == conv && (app as NextroomApp).visible > 0

    // MARK: Session

    fun start() {
        if (online || !validName(name)) return
        online = true
        problem = null
        session = UUID.randomUUID().toString().uppercase()
        multicast = app.getSystemService(WifiManager::class.java).createMulticastLock("nextroom")
            .apply { setReferenceCounted(false); acquire() }
        thread(name = "nextroom-listen") {
            try {
                val socket = tls.serverSocketFactory.createServerSocket(0) as SSLServerSocket
                socket.needClientAuth = true // mutual TLS: every peer presents its key
                socket.enabledProtocols = TLS13
                main.post { if (online && server == null) { server = socket; advertise(socket.localPort) } else socket.close() }
                while (true) {
                    val conn = socket.accept() as SSLSocket
                    main.post { if (online) adopt({ conn }, null) else conn.close() }
                }
            } catch (e: Exception) {
                Log.i(TAG, "listener ended: $e")
            }
        }
        browse()
        main.postDelayed(heartbeat, 5000)
    }

    fun stop() {
        if (!online) return
        leaveVoice(stopNode = false)
        // Chat links close below, so the Mac could never answer: withdraw offers it hasn't accepted.
        messages.mapNotNull { it.transfer }.filter { it.outgoing && it.status == FileTransfer.WAITING }.forEach(::cancel)
        online = false
        main.removeCallbacks(heartbeat)
        registration?.let { runCatching { nsd.unregisterService(it) } }
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        if (Build.VERSION.SDK_INT >= 34) infoCallbacks.values.forEach { runCatching { nsd.unregisterServiceInfoCallback(it) } }
        registration = null; discovery = null; infoCallbacks.clear(); resolveQueue.clear()
        server?.let { s -> thread { runCatching { s.close() } } }
        server = null
        (links.values + pending).toList().forEach { it.close() }
        listed.clear(); backoff.clear(); typing.clear(); unreadIds.clear()
        multicast?.release()
    }

    // MARK: Discovery

    private fun advertise(port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = installId
            serviceType = SERVICE
            this.port = port
            setAttribute("id", installId)
            setAttribute("v", Wire.PROTOCOL.toString())
        }
        registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) { Log.i(TAG, "advertised ${info.serviceName} port $port") }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) { main.post { problem = "Can't announce this phone ($code)" } }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
        }
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration) } catch (e: SecurityException) { noLocalNetwork(e) }
    }

    private fun browse() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { main.post { if (discovery === this) resolve(info) } }
            override fun onServiceLost(info: NsdServiceInfo) { main.post { forget(info.serviceName) } }
            override fun onStartDiscoveryFailed(type: String, code: Int) { main.post { problem = "Can't look for people ($code)" } }
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
        }
        discovery = listener
        try { nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, listener) } catch (e: SecurityException) { noLocalNetwork(e) }
    }

    /** Android 17 throws instead of failing when local network access isn't granted; granting it restarts the node. */
    private fun noLocalNetwork(e: SecurityException) {
        Log.i(TAG, "nsd refused: $e")
        problem = "Allow Nextroom to find devices on your local network in Settings"
    }

    private fun resolve(info: NsdServiceInfo) {
        if (info.serviceName == installId) return
        if (Build.VERSION.SDK_INT >= 34) {
            if (info.serviceName in infoCallbacks) return
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceUpdated(s: NsdServiceInfo) { found(s, s.hostAddresses) }
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackRegistrationFailed(code: Int) { infoCallbacks.remove(info.serviceName) }
                override fun onServiceInfoCallbackUnregistered() {}
            }
            infoCallbacks[info.serviceName] = callback
            nsd.registerServiceInfoCallback(info, app.mainExecutor, callback)
        } else {
            resolveQueue.addLast(info) // before Android 14 NSD resolves one service at a time
            resolveNext()
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val info = resolveQueue.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(s: NsdServiceInfo, code: Int) { main.post { resolving = false; resolveNext() } }
            override fun onServiceResolved(s: NsdServiceInfo) {
                main.post { resolving = false; found(s, listOfNotNull(s.host)); resolveNext() }
            }
        })
    }

    private fun found(info: NsdServiceInfo, addresses: List<InetAddress>) {
        if (!online) return
        val id = info.attributes["id"]?.decodeToString() ?: return
        // IPv4 first: link-local IPv6 needs a scope NSD doesn't always give.
        val host = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull() ?: return
        if (id == installId) return
        listed[info.serviceName] = id to InetSocketAddress(host, info.port)
        dialListed()
    }

    private fun forget(serviceName: String) {
        listed.remove(serviceName)
        val callback = infoCallbacks.remove(serviceName)
        if (callback != null && Build.VERSION.SDK_INT >= 34) runCatching { nsd.unregisterServiceInfoCallback(callback) }
    }

    /** The lower install ID dials. Retry with backoff while discovery still lists the peer. */
    private fun dialListed() {
        val dialing = pending.mapNotNull { it.expectedId }.toSet()
        val now = SystemClock.elapsedRealtime()
        for ((id, address) in listed.values) {
            if (installId >= id || id in links || id in dialing || (backoff[id]?.second ?: 0) > now) continue
            adopt({
                val plain = Socket().apply { tcpNoDelay = true; connect(address, 5000) }
                tls.socketFactory.createSocket(plain, address.hostString, address.port, true) as SSLSocket
            }, id)
        }
    }

    private fun adopt(open: () -> SSLSocket, expectedId: String?) {
        val link = Link(open, expectedId, this)
        pending += link
        link.start(Frame.Hello(installId, name, color, session, Wire.PROTOCOL, Wire.PLATFORM))
    }

    fun closed(link: Link) {
        pending -= link
        val id = link.peer?.id ?: link.expectedId ?: return
        if (links[id] === link) { links.remove(id); peers.remove(id); voicePeerGone(id) }
        if (installId < id && online) {
            val now = SystemClock.elapsedRealtime()
            val attempts = nextAttempt(backoff[id]?.first ?: 0, lasted = link.peer != null && now - link.opened > 30_000)
            backoff[id] = attempts to now + retryDelay(attempts)
        }
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        // Three missed five-second heartbeats clears the dot.
        for (link in links.values.toList()) if (now - link.lastSeen > 15_000) link.close() else { link.pinged = now; link.send(Frame.Ping) }
        for (link in pending.toList()) if (link.peer == null && now - link.opened > 10_000) link.close()
        dialListed()
        // A Mac that missed the drop (Wi-Fi gone, no reset reached it) ignores resumes until its old attempt dies: keep asking.
        if (now - lastRetry >= 30_000) {
            lastRetry = now
            for (m in messages) m.transfer?.takeIf { it.paused && it.peerId in links }?.let(::resume)
        }
    }

    // MARK: Frames

    fun received(frame: Frame, link: Link) {
        if (frame !is Frame.Ping) Log.d(TAG, "rx ${frame::class.simpleName} from ${link.peer?.name ?: link.expectedId}")
        if (frame is Frame.Hello) return hello(link, frame)
        val peer = link.peer
        if (peer == null || links[peer.id] !== link) return link.close() // hello first
        when (frame) {
            is Frame.Profile -> if (validName(frame.name)) {
                val updated = Peer(peer.id, frame.name.trim(), frame.color, peer.session, peer.version, peer.platform)
                link.peer = updated; peers[peer.id] = updated; known[peer.id] = updated
            }
            is Frame.Msg -> incoming(frame, peer, link)
            is Frame.Ack -> acked(frame.id, peer.id)
            is Frame.Offer -> offered(frame, peer)
            is Frame.OfferReply -> replied(frame, peer, link)
            is Frame.OfferCancel -> offerCancelled(frame.id, peer.id)
            is Frame.ResumeAsk -> resumeAsked(frame.id, peer, link)
            is Frame.ResumeRequest -> resumeRequested(frame, peer, link)
            is Frame.VoiceJoin -> voiceJoined(frame.room, peer)
            is Frame.VoiceLeave -> voiceLeft(frame.room, peer)
            is Frame.VoiceSignal -> voiceSignal(frame, peer)
            // With the screen off our heartbeat stalls (the CPU sleeps) but the Mac's pings still wake us: answer so it keeps the link.
            is Frame.Ping -> SystemClock.elapsedRealtime().let { now -> if (now - link.pinged > 4000) { link.pinged = now; link.send(Frame.Ping) } }
            is Frame.Avatar -> frame.jpeg?.let(Photo::checked)?.let { avatars[peer.id] = it } ?: avatars.remove(peer.id)
            is Frame.Typing -> typed(frame.dest, peer)
            is Frame.Read -> readBy(peer.id, frame.ids)
            else -> {} // speed test frames: the phone doesn't offer it
        }
    }

    private fun hello(link: Link, f: Frame.Hello) {
        if (link.peer != null || f.id == installId || !validName(f.name) ||
            (link.expectedId != null && link.expectedId != f.id)) return link.close()
        links[f.id]?.let { existing ->
            // Same session on a second endpoint is redundant; a new session replaces a stale link.
            if (existing.peer?.session == f.session) return link.close()
            links.remove(f.id)
            existing.close()
        }
        // Trust the first key seen for an install ID; block the link if it later changes.
        val key = link.keyHash ?: return link.close()
        val pinned = pins.getString(f.id, null)
        if (pinned != null && pinned != key) {
            pinConflict = PinConflict(f.id, f.name.trim(), key)
            return link.close()
        }
        if (pinned == null) pins.edit().putString(f.id, key).apply()
        val peer = Peer(f.id, f.name.trim(), f.color, f.session, f.version, f.platform?.take(16))
        link.peer = peer
        pending -= link
        links[f.id] = link
        peers[f.id] = peer
        known[f.id] = peer
        Log.i(TAG, "online: ${peer.name} v${peer.version}")
        for (m in messages) if (m.conv == f.id && unsent.remove(m.id)) m.transfer?.let { link.send(it.offer) }
        // Mac: resumePaused. The receiver reopens; the Mac does the same for what it receives from us.
        for (m in messages) m.transfer?.takeIf { it.peerId == f.id && !it.outgoing && it.paused }?.let(::resume)
        voiceLinkUp(link)
        if (f.version >= 3) photo?.let { link.send(Frame.Avatar(it)) }
    }

    /** The user confirmed the replacement key; the next hello from that install is accepted. */
    fun trustNewKey(conflict: PinConflict) {
        pins.edit().putString(conflict.id, conflict.keyHash).apply()
        pinConflict = null
        backoff.remove(conflict.id)
        dialListed()
    }

    // MARK: Chat

    fun canSend(conv: String) = if (conv == "flat") links.isNotEmpty() else conv in links

    fun send(text: String, conv: String) {
        val body = text.trim()
        if (!online || body.isEmpty() || body.toByteArray().size > Wire.MAX_TEXT) return
        // Snapshot the recipients connected right now.
        val targets = if (conv == "flat") links.values.toList() else listOfNotNull(links[conv])
        if (targets.isEmpty()) return
        val message = ChatMessage(UUID.randomUUID(), conv, name, color, body, true,
            targets.mapNotNull { it.peer }.associate { it.id to it.session }, sender = installId)
        messages += message
        seen += message.id
        transmit(message, targets)
        lastTypingSent.remove(conv)
        markRead(conv) // replying reads the conversation
        Sounds.play(app, R.raw.message_sent)
    }

    /** The conversation was opened: unread count, notice and read receipts. */
    fun markRead(conv: String) {
        unread.remove(conv)
        clearNotice(conv)
        val pending = unreadIds.remove(conv) ?: return
        sendRead(pending.groupBy({ it.first }, { it.second }))
    }

    /** Only to peers that understand it: Mac 1.0–1.4.3 close the link on a frame they don't know. */
    private fun sendRead(byPeer: Map<String, List<UUID>>) {
        for ((id, ids) in byPeer) {
            val link = links[id]?.takeIf { (it.peer?.version ?: 0) >= 4 } ?: continue
            ids.chunked(Wire.MAX_READ_IDS).forEach { link.send(Frame.Read(it)) }
        }
    }

    private fun readBy(peerId: String, ids: List<UUID>) {
        val wanted = ids.toHashSet()
        for (m in messages) if (m.outgoing && m.id in wanted && peerId in m.recipients) {
            if (peerId !in m.read) m.read += peerId
            if (peerId !in m.acked) m.acked += peerId // read implies delivered, even if the ACK was lost
        }
    }

    /** The draft changed: tell the others at most every 3 s while it has text. */
    fun userTyped(conv: String, draft: String) {
        val now = SystemClock.elapsedRealtime()
        if (!online || draft.isBlank() || now - (lastTypingSent[conv] ?: 0) < 3000) return
        lastTypingSent[conv] = now
        val targets = if (conv == "flat") links.values.toList() else listOfNotNull(links[conv])
        for (link in targets) {
            val p = link.peer?.takeIf { it.version >= 4 } ?: continue
            link.send(Frame.Typing(if (conv == "flat") "flat" else p.id))
        }
    }

    private fun typed(dest: String, peer: Peer) {
        val conv = when (dest) { "flat" -> "flat"; installId -> peer.id; else -> return }
        val key = conv to peer.id
        val now = SystemClock.elapsedRealtime()
        if (key !in typing && onScreen(conv)) Sounds.play(app, R.raw.typing)
        typing[key] = now
        main.postDelayed({ if (typing[key] == now) typing.remove(key) }, 5000)
    }

    /** "Mira is typing…" for a chat, or null. Reads Compose state. */
    fun typingText(conv: String): String? {
        val names = typing.keys.filter { it.first == conv }.mapNotNull { known[it.second]?.name }.sorted()
        return when (names.size) {
            0 -> null
            1 -> "${names[0]} is typing…"
            2 -> "${names[0]} and ${names[1]} are typing…"
            else -> "${names.size} people are typing…"
        }
    }

    /** Unconfirmed recipients still on the session the message was sent to (Mac: retryTargets). Reads Compose state. */
    fun retryTargets(m: ChatMessage): List<Link> =
        m.recipients.filter { (id, s) -> id !in m.acked && peers[id]?.session == s }.keys.mapNotNull { links[it] }

    /** Same UUID, so a receiver that already has it just ACKs again. Silent, like the Mac. */
    fun retry(m: ChatMessage) {
        val targets = retryTargets(m)
        if (targets.isEmpty()) return
        m.settled = false
        transmit(m, targets)
    }

    private fun transmit(message: ChatMessage, targets: List<Link>) {
        for (link in targets) {
            val p = link.peer ?: continue
            link.send(Frame.Msg(message.id, if (message.conv == "flat") "flat" else p.id, p.session, message.body))
        }
        val sent = session
        main.postDelayed({ if (session == sent) message.settled = true }, 5000)
    }

    private fun incoming(f: Frame.Msg, peer: Peer, link: Link) {
        // Reject retries to an expired session and destinations that aren't ours.
        if (f.session != session || f.body.isEmpty() || f.body.toByteArray().size > Wire.MAX_TEXT) return run { Log.i(TAG, "msg dropped: old session or bad body") }
        val conv = when (f.dest) { "flat" -> "flat"; installId -> peer.id; else -> return run { Log.i(TAG, "msg dropped: not for us") } }
        link.send(Frame.Ack(f.id))
        if (!seen.add(f.id)) return // duplicate: ACK again, show once
        messages += ChatMessage(f.id, conv, peer.name, peer.color, f.body, false, sender = peer.id)
        typing.remove(conv to peer.id)
        if (onScreen(conv)) { Sounds.play(app, R.raw.chat_received); sendRead(mapOf(peer.id to listOf(f.id))) }
        else {
            unreadIds.getOrPut(conv) { mutableListOf() } += peer.id to f.id
            unread[conv] = (unread[conv] ?: 0) + 1; notifyMessage(conv, peer.name, f.body, senderId = peer.id)
        }
    }

    // MARK: Files

    private fun offered(f: Frame.Offer, peer: Peer) {
        // The Mac's receivedOffer checks.
        if (f.names.isEmpty() || f.itemCount < f.names.size || f.totalBytes < 0 || messages.any { it.id == f.id }) return
        val t = FileTransfer(f.copy(names = f.names.map { it.replace('/', ':') }), peer.id, peer.name)
        messages += ChatMessage(f.id, peer.id, peer.name, peer.color, "", false, transfer = t, sender = peer.id)
        if (onScreen(peer.id)) Sounds.play(app, R.raw.chat_received)
        else {
            unread[peer.id] = (unread[peer.id] ?: 0) + 1
            val names = t.offer.names
            notifyMessage(peer.id, peer.name, "Sent " + names.take(2).joinToString(", ") + if (names.size > 2) " and ${names.size - 2} more" else "",
                "Incoming files in Nextroom", senderId = peer.id)
        }
    }

    fun accept(t: FileTransfer) {
        if (t.peerId !in links || pins.getString(t.peerId, null) == null) return run { t.status = "Not connected" }
        receive(t, resuming = false)
    }

    /** Mac: startReceiver. A fresh one-use listener, announced with OfferReply the first time and ResumeRequest after a pause. */
    private fun receive(t: FileTransfer, resuming: Boolean) {
        val key = pins.getString(t.peerId, null) ?: return
        val r = Receiver(this, t, key, app)
        running[t.offer.id] = r
        t.status = "Receiving"
        t.active = true
        t.paused = false
        r.start { port ->
            links[t.peerId]?.send(if (resuming) Frame.ResumeRequest(t.offer.id, port, r.token) else Frame.OfferReply(t.offer.id, true, port, r.token))
                ?: if (resuming) r.pause("Not connected.") else r.cancel()
        }
        TransferJob.schedule(app, t)
    }

    /** Mac: resumeJob. The receiver reopens; a sender asks its receiver to. */
    fun resume(t: FileTransfer) {
        if (!t.paused || t.offer.id in running) return
        val link = links[t.peerId] ?: return run { t.status = "Paused · ${t.peerName} isn’t online." }
        if (t.outgoing) link.send(Frame.ResumeAsk(t.offer.id)) else receive(t, resuming = true)
    }

    /** The Mac's sender wants to continue. A receive still running here is stale (the Mac already gave up on it): replace it. */
    private fun resumeAsked(id: UUID, peer: Peer, link: Link) {
        val t = messages.firstOrNull { it.id == id && it.conv == peer.id && !it.outgoing }?.transfer
        if (t == null || !(t.paused || id in running)) return link.send(Frame.OfferCancel(id)) // we no longer have it: let the Mac clean up
        running.remove(id)?.pause("Reconnecting.")
        receive(t, resuming = true)
    }

    /** The Mac's receiver reopened (Mac: receivedResumeRequest): dial its new port with the new token. */
    private fun resumeRequested(f: Frame.ResumeRequest, peer: Peer, link: Link) {
        val t = messages.firstOrNull { it.id == f.id && it.conv == peer.id && it.outgoing }?.transfer
        if (t == null || !(t.paused || f.id in running)) return link.send(Frame.OfferCancel(f.id))
        running.remove(f.id)?.pause("Reconnecting.")
        if (!startSender(t, link, f.port, f.token, rebuild = true)) t.status = "Paused · Couldn’t connect."
    }

    /** For the job when Android stops it. */
    fun pause(t: FileTransfer, reason: String) { running[t.offer.id]?.pause(reason) }

    /** A receive or send still running, for its job. */
    fun running(id: UUID): FileTransfer? = if (id in running) messages.firstOrNull { it.id == id }?.transfer else null

    fun decline(t: FileTransfer) {
        links[t.peerId]?.send(Frame.OfferReply(t.offer.id, false, null, null))
        t.status = "Declined"
    }

    /** Cancel, or Discard on a paused card: the Mac drops its part too (if it's offline, it learns when it asks to resume). */
    fun cancel(t: FileTransfer) {
        running[t.offer.id]?.cancel() ?: run {
            when {
                t.paused -> {
                    links[t.peerId]?.send(Frame.OfferCancel(t.offer.id))
                    discardPaused(t)
                }
                t.outgoing && t.status == FileTransfer.WAITING -> {
                    if (!unsent.remove(t.offer.id)) links[t.peerId]?.send(Frame.OfferCancel(t.offer.id))
                    finish(t, "Cancelled")
                }
            }
        }
    }

    private fun discardPaused(t: FileTransfer) {
        t.saver?.let { s -> thread { s.discard() } }
        finish(t, "Cancelled")
    }

    /** The job is over for good: drop its journal and, once no other job uses it, the folder grant. */
    private fun finish(t: FileTransfer, status: String) {
        t.active = false
        t.paused = false
        t.status = status
        jobs.delete(t.offer.id)
        val tree = t.tree ?: return
        if (messages.none { m -> m.transfer.let { it != null && it !== t && it.tree == tree && (it.paused || it.active) } }) {
            runCatching { app.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    /** Offers files to one person (never the flat chat), like the Mac's offer(_:summary:to:). False if they're unknown. */
    fun sendFiles(peerId: String, entries: List<SendEntry>, tree: android.net.Uri? = null, shared: List<android.net.Uri> = emptyList()): Boolean {
        val peer = known[peerId] ?: return false
        val tops = entries.filter { '/' !in it.p }.map { it.p }
        if (tops.isEmpty()) return true
        val f = Frame.Offer(UUID.randomUUID(), tops.take(Wire.MAX_OFFER_NAMES).map { it.take(255) }, tops.size, entries.sumOf { it.s })
        val t = FileTransfer(f, peerId, peer.name, outgoing = true, entries = entries, tree = tree, shared = shared)
            .apply { status = FileTransfer.WAITING; active = true }
        messages += ChatMessage(f.id, peerId, name, color, "", true, transfer = t, sender = installId)
        links[peerId]?.send(f) ?: unsent.add(f.id)
        return true
    }

    /** The Mac's answer to our offer (Mac: receivedReply). Online means on screen, so the job can be scheduled. */
    private fun replied(f: Frame.OfferReply, peer: Peer, link: Link) {
        val t = messages.firstOrNull { it.id == f.id && it.conv == peer.id && it.outgoing }?.transfer ?: return
        if (t.status != FileTransfer.WAITING) return
        if (!f.accepted || f.port == null || f.token == null || !startSender(t, link, f.port, f.token, rebuild = false)) {
            finish(t, if (f.accepted) "Couldn’t connect" else "Declined")
        }
    }

    /** Mac: startSender. Dials the receiver's port on the chat link's address; false without a pinned key or address. */
    private fun startSender(t: FileTransfer, link: Link, port: Int, token: String, rebuild: Boolean): Boolean {
        val key = pins.getString(t.peerId, null) ?: return false
        val host = link.address ?: return false
        Log.i(TAG, "sending to ${host.hostAddress} port $port${if (rebuild) " (resume)" else ""}")
        t.status = "Sending"
        t.active = true
        t.paused = false
        val s = Sender(this, t, host, port, token, key, app, rebuild)
        running[t.offer.id] = s
        s.start()
        TransferJob.schedule(app, t)
        if (!rebuild) jobs.save(t) // a folder send can now be resumed, even after this process is gone
        return true
    }

    private fun offerCancelled(id: UUID, peerId: String) {
        val t = messages.firstOrNull { it.id == id && it.conv == peerId }?.transfer ?: return
        running[id]?.cancel() ?: run {
            if (t.paused) discardPaused(t)
            else if (t.status == null || t.status == FileTransfer.WAITING) finish(t, "Cancelled")
        }
    }

    /** An attempt ended. Paused keeps the journal; anything else ends the job. An attempt a newer one replaced changes nothing. */
    fun transferEnded(t: FileTransfer, r: Running, status: String, paused: Boolean, cancelPeer: Boolean = false) {
        if (running[t.offer.id] !== r) return
        running.remove(t.offer.id)
        if (cancelPeer) links[t.peerId]?.send(Frame.OfferCancel(t.offer.id))
        if (paused) {
            t.active = false
            t.paused = true
            t.status = "Paused · $status"
            jobs.save(t)
        } else {
            finish(t, status)
        }
        t.watcher?.invoke(t.done, true)
    }

    fun clearNotice(conv: String) {
        noticeLines.remove(conv)
        app.getSystemService(NotificationManager::class.java).cancel(conv.hashCode())
    }

    private fun acked(id: UUID, peerId: String) {
        val m = messages.lastOrNull { it.id == id && it.outgoing && peerId in it.recipients } ?: return
        if (peerId !in m.acked) m.acked += peerId
    }

    companion object {
        fun validName(name: String) = name.trim().length in 1..32
        /** A Mac sends its hello before checking ours, so a peer that rejects us (a key it pinned differently, say)
         *  still looks online for a moment: only a link that lasted starts the back-off over. */
        fun nextAttempt(previous: Int, lasted: Boolean) = if (lasted) 1 else previous + 1
        fun retryDelay(attempts: Int) = (min(30.0, 2.0.pow(attempts - 1)) * 1000).toLong()
    }
}

/** One chat connection: connects and handshakes on its own thread, then reads frames until it fails. */
class Link(private val open: () -> SSLSocket, val expectedId: String?, private val node: Node) {
    /** Main thread only. Set once the hello is accepted. */
    var peer: Peer? = null
    /** Peer's pinned-key value, set before the first frame is delivered. */
    @Volatile var keyHash: String? = null
    @Volatile var lastSeen = SystemClock.elapsedRealtime()
    /** When we last sent a ping (main thread). */
    var pinged = 0L
    val opened = lastSeen
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var socket: SSLSocket? = null
    /** The peer's address, for dialing its transfer port. */
    val address: InetAddress? get() = socket?.inetAddress
    @Volatile private var closed = false

    fun start(hello: Frame.Hello) {
        thread(name = "nextroom-link") {
            try {
                val s = open().also { socket = it }
                if (closed) return@thread s.close()
                s.enabledProtocols = TLS13
                s.startHandshake()
                keyHash = s.session.peerCertificates.firstOrNull()?.let(Identity::keyHash)
                send(hello)
                val input = DataInputStream(BufferedInputStream(s.inputStream))
                while (true) {
                    val frame = Wire.read(input)
                    lastSeen = SystemClock.elapsedRealtime()
                    if (frame != null) node.post { node.received(frame, this) }
                }
            } catch (e: Exception) {
                Log.i(TAG, "link ended: $e")
            }
            node.post { close() }
        }
    }

    fun send(frame: Frame) {
        if (closed) return
        val bytes = Wire.encode(frame)
        runCatching {
            writer.execute {
                try { socket?.outputStream?.apply { write(bytes); flush() } } catch (e: Exception) { node.post { close() } }
            }
        }
    }

    /** Main thread. */
    fun close() {
        if (closed) return
        closed = true
        writer.execute { runCatching { socket?.close() } }
        writer.shutdown()
        node.closed(this)
    }
}
