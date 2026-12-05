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

class Peer(val id: String, val name: String, val color: Int, val session: String, val version: Int)

/** conv is "flat" or the other person's install ID. */
class ChatMessage(val id: UUID, val conv: String, val senderName: String, val senderColor: Int, val body: String,
                  val outgoing: Boolean, val recipients: Map<String, String> = emptyMap(),
                  val transfer: FileTransfer? = null) {
    val acked = mutableStateListOf<String>()
    /** True once the five-second delivery window has passed. */
    var settled by mutableStateOf(false)

    /** Same wording as the Mac. */
    val status: String?
        get() {
            if (!outgoing) return null
            val total = recipients.size
            val done = acked.size
            return when {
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
    private val app = context.applicationContext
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
    /** The conversation on screen; it gets no unread count. */
    var showing: String? = null

    private var session = ""
    private val links = HashMap<String, Link>()
    private val pending = HashSet<Link>()
    /** NSD service name -> (install ID, address). */
    private val listed = HashMap<String, Pair<String, InetSocketAddress>>()
    private val backoff = HashMap<String, Pair<Int, Long>>()
    private val seen = HashSet<UUID>()
    internal val tls by lazy { Identity.sslContext(installId) } // keystore work: touch off the main thread only
    private val running = HashMap<UUID, Running>()
    /** Offers made while that person's link was down (the folder picker's turn on screen drops links). */
    private val unsent = HashSet<UUID>()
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

    fun post(block: () -> Unit) { main.post(block) }

    fun setProfile(newName: String, newColor: Int) {
        name = newName.trim(); color = newColor
        prefs.edit().putString("name", name).putInt("color", color).apply()
        for (link in links.values) link.send(Frame.Profile(name, color))
    }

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
        listed.clear(); backoff.clear()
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
        link.start(Frame.Hello(installId, name, color, session, Wire.PROTOCOL))
    }

    fun closed(link: Link) {
        pending -= link
        val id = link.peer?.id ?: link.expectedId ?: return
        if (links[id] === link) { links.remove(id); peers.remove(id) }
        if (installId < id && online) {
            val attempts = (backoff[id]?.first ?: 0) + 1
            backoff[id] = attempts to SystemClock.elapsedRealtime() + (min(30.0, 2.0.pow(attempts - 1)) * 1000).toLong()
        }
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        // Three missed five-second heartbeats clears the dot.
        for (link in links.values.toList()) if (now - link.lastSeen > 15_000) link.close() else link.send(Frame.Ping)
        for (link in pending.toList()) if (link.peer == null && now - link.opened > 10_000) link.close()
        dialListed()
    }

    // MARK: Frames

    fun received(frame: Frame, link: Link) {
        if (frame !is Frame.Ping) Log.d(TAG, "rx ${frame::class.simpleName} from ${link.peer?.name ?: link.expectedId}")
        if (frame is Frame.Hello) return hello(link, frame)
        val peer = link.peer
        if (peer == null || links[peer.id] !== link) return link.close() // hello first
        when (frame) {
            is Frame.Profile -> if (validName(frame.name)) {
                val updated = Peer(peer.id, frame.name.trim(), frame.color, peer.session, peer.version)
                link.peer = updated; peers[peer.id] = updated; known[peer.id] = updated
            }
            is Frame.Msg -> incoming(frame, peer, link)
            is Frame.Ack -> acked(frame.id, peer.id)
            is Frame.Offer -> offered(frame, peer)
            is Frame.OfferReply -> replied(frame, peer, link)
            is Frame.OfferCancel -> offerCancelled(frame.id, peer.id)
            // No resume journal yet: a paused transfer can't continue, so the Mac drops it (its own rule for unknown jobs).
            is Frame.ResumeAsk -> link.send(Frame.OfferCancel(frame.id))
            is Frame.ResumeRequest -> link.send(Frame.OfferCancel(frame.id))
            else -> {} // transfer, speed and voice frames: this build announces protocol 1 and ignores them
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
        val peer = Peer(f.id, f.name.trim(), f.color, f.session, f.version)
        link.peer = peer
        pending -= link
        links[f.id] = link
        peers[f.id] = peer
        known[f.id] = peer
        backoff.remove(f.id)
        Log.i(TAG, "online: ${peer.name} v${peer.version}")
        for (m in messages) if (m.conv == f.id && unsent.remove(m.id)) m.transfer?.let { link.send(it.offer) }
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
            targets.mapNotNull { it.peer }.associate { it.id to it.session })
        messages += message
        seen += message.id
        transmit(message, targets)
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
        messages += ChatMessage(f.id, conv, peer.name, peer.color, f.body, false)
        if (showing != conv) { unread[conv] = (unread[conv] ?: 0) + 1; notify(conv) }
    }

    // MARK: Files

    private fun offered(f: Frame.Offer, peer: Peer) {
        // The Mac's receivedOffer checks.
        if (f.names.isEmpty() || f.itemCount < f.names.size || f.totalBytes < 0 || messages.any { it.id == f.id }) return
        val t = FileTransfer(f.copy(names = f.names.map { it.replace('/', ':') }), peer.id)
        messages += ChatMessage(f.id, peer.id, peer.name, peer.color, "", false, transfer = t)
        if (showing != peer.id) { unread[peer.id] = (unread[peer.id] ?: 0) + 1; notify(peer.id, "Incoming files in Nextroom") }
    }

    fun accept(t: FileTransfer) {
        val key = pins.getString(t.peerId, null)
        if (t.peerId !in links || key == null) return run { t.status = "Not connected" }
        val r = Receiver(this, t, known[t.peerId]?.name ?: "Mac", key, app)
        running[t.offer.id] = r
        t.status = "Receiving"
        t.active = true
        r.start { port -> links[t.peerId]?.send(Frame.OfferReply(t.offer.id, true, port, r.token)) ?: r.cancel() }
        TransferJob.schedule(app, t)
    }

    /** A receive or send still running, for its job. */
    fun running(id: UUID): FileTransfer? = if (id in running) messages.firstOrNull { it.id == id }?.transfer else null

    fun decline(t: FileTransfer) {
        links[t.peerId]?.send(Frame.OfferReply(t.offer.id, false, null, null))
        t.status = "Declined"
    }

    fun cancel(t: FileTransfer) {
        running[t.offer.id]?.cancel() ?: run {
            if (!t.outgoing || t.status != FileTransfer.WAITING) return
            if (!unsent.remove(t.offer.id)) links[t.peerId]?.send(Frame.OfferCancel(t.offer.id))
            t.active = false
            t.status = "Cancelled"
        }
    }

    /** Offers files to one person (never the flat chat), like the Mac's offer(_:summary:to:). False if they're unknown. */
    fun sendFiles(peerId: String, entries: List<SendEntry>): Boolean {
        if (peerId !in known) return false
        val tops = entries.filter { '/' !in it.p }.map { it.p }
        if (tops.isEmpty()) return true
        val f = Frame.Offer(UUID.randomUUID(), tops.take(Wire.MAX_OFFER_NAMES).map { it.take(255) }, tops.size, entries.sumOf { it.s })
        val t = FileTransfer(f, peerId, outgoing = true, entries = entries).apply { status = FileTransfer.WAITING; active = true }
        messages += ChatMessage(f.id, peerId, name, color, "", true, transfer = t)
        links[peerId]?.send(f) ?: unsent.add(f.id)
        return true
    }

    /** The Mac's answer to our offer (Mac: receivedReply). Online means on screen, so the job can be scheduled. */
    private fun replied(f: Frame.OfferReply, peer: Peer, link: Link) {
        val t = messages.firstOrNull { it.id == f.id && it.conv == peer.id && it.outgoing }?.transfer ?: return
        if (t.status != FileTransfer.WAITING) return
        val key = pins.getString(peer.id, null)
        val host = link.address
        if (!f.accepted || f.port == null || f.token == null || key == null || host == null) {
            t.active = false
            t.status = if (f.accepted) "Couldn’t connect" else "Declined"
            return
        }
        Log.i(TAG, "offer accepted: ${host.hostAddress} port ${f.port}")
        t.status = "Sending"
        val s = Sender(this, t, host, f.port, f.token, key, app)
        running[f.id] = s
        s.start()
        TransferJob.schedule(app, t)
    }

    private fun offerCancelled(id: UUID, peerId: String) {
        val t = messages.firstOrNull { it.id == id && it.conv == peerId }?.transfer ?: return
        running[id]?.cancel() ?: run {
            if (t.status == null || t.status == FileTransfer.WAITING) { t.active = false; t.status = "Cancelled" }
        }
    }

    fun transferEnded(id: UUID) { running.remove(id) }

    /** Generic notice like the Mac: no names or bodies. One per conversation; tapping opens it. */
    private fun notify(conv: String, text: String = "New message in Nextroom") {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("messages", "Messages", NotificationManager.IMPORTANCE_HIGH))
        val open = Intent(app, MainActivity::class.java).putExtra("conv", conv)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val tap = PendingIntent.getActivity(app, conv.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice = Notification.Builder(app, "messages")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Nextroom")
            .setContentText(text)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(conv.hashCode(), notice) } // no POST_NOTIFICATIONS grant: unread badge only
    }

    fun clearNotice(conv: String) { app.getSystemService(NotificationManager::class.java).cancel(conv.hashCode()) }

    private fun acked(id: UUID, peerId: String) {
        val m = messages.lastOrNull { it.id == id && it.outgoing && peerId in it.recipients } ?: return
        if (peerId !in m.acked) m.acked += peerId
    }

    companion object {
        fun validName(name: String) = name.trim().length in 1..32
    }
}

/** One chat connection: connects and handshakes on its own thread, then reads frames until it fails. */
class Link(private val open: () -> SSLSocket, val expectedId: String?, private val node: Node) {
    /** Main thread only. Set once the hello is accepted. */
    var peer: Peer? = null
    /** Peer's pinned-key value, set before the first frame is delivered. */
    @Volatile var keyHash: String? = null
    @Volatile var lastSeen = SystemClock.elapsedRealtime()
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
