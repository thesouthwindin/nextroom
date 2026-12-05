package app.nextroom.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.graphics.drawable.Icon
import android.os.SystemClock
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.webrtc.AddIceObserver
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Voice (Mac: Voice.swift): one room in the Everyone chat ("flat") or a 1:1 call ("direct"). Everyone starts muted.
 * No broadcast on the phone (user's choice): it never sends one and ignores "-cast" joins.
 * conv is "flat" or the other person's install ID.
 */
class VoiceState(val conv: String) {
    var muted by mutableStateOf(true)
    /** Unmute was refused: microphone access is off. */
    var micBlocked by mutableStateOf(false)
    /** Where the call plays: "auto" (a headset if one is connected, else the earpiece), "earpiece", "speaker" or "headset". */
    var output by mutableStateOf("auto")
    /** The connected headset's name (Bluetooth or wired), or null. */
    var headset by mutableStateOf<String?>(null)
    /** When the other side first joined (elapsedRealtime), for the call timer. */
    var connectedAt by mutableStateOf<Long?>(null)
}

object Rooms {
    fun room(conv: String) = if (conv == "flat") "flat" else "direct"
    fun conv(room: String, peerId: String) = if (room.startsWith("flat")) "flat" else peerId
}

private fun Node.voiceLinks(conv: String): List<Link> =
    (if (conv == "flat") links.values.toList() else listOfNotNull(links[conv])).filter { (it.peer?.version ?: 1) >= 3 }

/** Reads Compose state. */
fun Node.canVoice(conv: String) =
    online && (if (conv == "flat") peers.values.any { it.version >= 3 } else (peers[conv]?.version ?: 0) >= 3) || voice?.conv == conv

/** Online people in a room, not counting this phone. */
fun Node.voiceMembers(conv: String): List<Peer> =
    voiceIn.filter { it.value == conv }.keys.mapNotNull { peers[it] }.sortedBy { it.name.lowercase() }

/** People calling this phone 1:1 who haven't been answered. */
val Node.ringing: List<Peer>
    get() = voiceIn.mapNotNull { (id, conv) -> if (conv == id && voice?.conv != conv) peers[id] else null }

/** Joining only listens; the microphone is asked for on the first unmute. */
fun Node.joinVoice(conv: String) {
    if (!online || voice?.conv == conv) return
    leaveVoice(stopNode = false)
    voiceEngine = VoiceEngine(app) { id, signal ->
        val link = links[id] ?: return@VoiceEngine
        val room = Rooms.room(voice?.conv ?: return@VoiceEngine)
        link.send(when (signal) {
            is VoiceEngine.Signal.Sdp -> Frame.VoiceSignal(room, signal.type, signal.sdp, null, null)
            is VoiceEngine.Signal.Candidate -> Frame.VoiceSignal(room, "candidate", signal.sdp, signal.mid, signal.line)
        })
    }
    voice = VoiceState(conv).apply { if (voiceMembers(conv).isNotEmpty()) connectedAt = SystemClock.elapsedRealtime() }
    voiceEngine?.let { e -> e.onHeadset = { name -> voice?.headset = name }; e.output = "auto" } // routes again, reporting the headset
    if (conv != "flat") clearNotice(callKey(conv))
    for (link in voiceLinks(conv)) link.send(Frame.VoiceJoin(Rooms.room(conv), 0))
    reconcileVoice()
    CallService.start(app)
}

/** Off screen with no call left, the phone goes offline (PLAN.md background option a). */
fun Node.leaveVoice(stopNode: Boolean = true) {
    val current = voice ?: return
    for (link in voiceLinks(current.conv)) link.send(Frame.VoiceLeave(Rooms.room(current.conv)))
    voiceEngine?.stop()
    voiceEngine = null
    voice = null
    app.stopService(Intent(app, CallService::class.java))
    if (stopNode && (app as NextroomApp).visible == 0 && !stayOnline) stop()
}

/** Decline a 1:1 call without joining it. */
fun Node.declineCall(peerId: String) {
    links[peerId]?.send(Frame.VoiceLeave("direct"))
    voiceIn.remove(peerId)
    clearNotice(callKey(peerId))
}

/** Unmuting needs the microphone permission (the UI asks first); without it the call bar says so. */
fun Node.setMuted(on: Boolean) {
    val v = voice ?: return
    if (!on && app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
        v.micBlocked = true
        return
    }
    v.micBlocked = false
    v.muted = on
    voiceEngine?.setMuted(on)
    CallService.refresh(app)
}

fun Node.setOutput(output: String) {
    val v = voice ?: return
    v.output = output
    voiceEngine?.output = output
}

fun Node.voiceJoined(room: String, peer: Peer) {
    if (room.endsWith("-cast")) return // broadcasts: the phone doesn't get pulled in
    val conv = Rooms.conv(room, peer.id)
    val wasIn = voiceIn[peer.id] == conv
    voiceIn[peer.id] = conv
    voice?.takeIf { it.conv == conv && it.connectedAt == null }?.let { it.connectedAt = SystemClock.elapsedRealtime(); CallService.refresh(app) }
    if (!wasIn && conv != "flat" && voice?.conv != conv) notifyCall(callKey(peer.id), peer.name)
    reconcileVoice()
}

fun Node.voiceLeft(room: String, peer: Peer) {
    val conv = Rooms.conv(room, peer.id)
    if (voiceIn[peer.id] == conv) voiceIn.remove(peer.id)
    if (conv != "flat") clearNotice(callKey(peer.id))
    // A 1:1 call ends when the other side hangs up or declines.
    if (voice?.conv == conv && conv != "flat") leaveVoice() else reconcileVoice()
}

/** A new link: tell them which room we're in. */
fun Node.voiceLinkUp(link: Link) {
    val current = voice ?: return
    val id = link.peer?.id ?: return
    if ((link.peer?.version ?: 1) >= 3 && (current.conv == "flat" || current.conv == id)) link.send(Frame.VoiceJoin(Rooms.room(current.conv), 0))
}

fun Node.voicePeerGone(id: String) {
    voiceIn.remove(id)
    clearNotice(callKey(id))
    reconcileVoice()
}

fun Node.voiceSignal(f: Frame.VoiceSignal, peer: Peer) {
    if (voice?.conv != Rooms.conv(f.room, peer.id) || f.sdp.length > 12_000) return
    val signal = if (f.kind == "candidate") VoiceEngine.Signal.Candidate(f.sdp, f.mid, f.line ?: 0) else VoiceEngine.Signal.Sdp(f.kind, f.sdp)
    voiceEngine?.received(signal, peer.id)
}

/** Media links to everyone in the same room. The lower install ID makes the offer, like chat dials. */
private fun Node.reconcileVoice() {
    val engine = voiceEngine ?: return
    val conv = voice?.conv ?: return
    engine.setMembers(voiceIn.filter { (id, c) -> c == conv && id in links }.mapValues { (id, _) -> installId < id })
}

private fun callKey(peerId: String) = "call:$peerId"

/**
 * WebRTC audio for one call, like the Mac's VoiceEngine: Opus with in-band FEC, NetEQ jitter buffer and concealment,
 * the phone's echo canceller. Offers and candidates travel on the pinned TLS chat links. Host candidates only (no
 * STUN/TURN), so media stays on the LAN. Also owns the call's audio routing and focus. Main thread only.
 */
class VoiceEngine(context: Context, private val deliver: (String, Signal) -> Unit) {
    sealed interface Signal {
        data class Sdp(val type: String, val sdp: String) : Signal
        data class Candidate(val sdp: String, val mid: String?, val line: Int) : Signal
    }

    private class Member(val id: String, val offerer: Boolean) {
        var pc: PeerConnection? = null
        /** Candidates wait until our description has gone out, or the other side can't use them yet. */
        var described = false
        val outbox = mutableListOf<Signal>()
    }

    private val main = Handler(Looper.getMainLooper())
    private val factory = factory(context)
    private val source = factory.createAudioSource(MediaConstraints())
    private val track = factory.createAudioTrack("voice", source)
    private val members = HashMap<String, Member>()
    private var muted = true
    private var stopped = false
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
    private val wifi = context.getSystemService(WifiManager::class.java)
        .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "nextroom-call").apply { setReferenceCounted(false) }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = route()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = route()
    }
    var output = "auto"
        set(v) { field = v; route() }
    /** Told about the connected headset's name (or null) whenever devices change. Main thread. */
    var onHeadset: (String?) -> Unit = {}
    private val stats = object : Runnable {
        override fun run() { logStats(); main.postDelayed(this, 10_000) }
    }

    init {
        adm?.setAudioRecordEnabled(false) // every call starts muted, even after an unmuted one
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        audio.requestAudioFocus(focus)
        audio.registerAudioDeviceCallback(devices, main) // called at once with today's devices, which routes
        wifi.acquire()
        main.postDelayed(stats, 10_000)
    }

    fun stop() {
        stopped = true
        main.removeCallbacks(stats)
        members.values.forEach { it.pc?.dispose() }
        members.clear()
        track.dispose()
        source.dispose()
        audio.unregisterAudioDeviceCallback(devices)
        if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice() else @Suppress("DEPRECATION") run { audio.isSpeakerphoneOn = false }
        audio.mode = AudioManager.MODE_NORMAL
        audio.abandonAudioFocusRequest(focus)
        wifi.release()
    }

    /** The user's choice if that device is there; otherwise a headset wins, else the earpiece. */
    private fun route() {
        if (stopped) return
        if (Build.VERSION.SDK_INT < 31) {
            // shortcut: Android 10–11 only get the speaker switch (wired headsets route themselves); add Bluetooth SCO if anyone runs one.
            @Suppress("DEPRECATION") run { audio.isSpeakerphoneOn = output == "speaker" }
            return
        }
        val list = audio.availableCommunicationDevices
        val headset = list.firstOrNull { it.type in HEADSETS }
        val earpiece = list.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        val pick = when (output) {
            "speaker" -> list.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            "earpiece" -> earpiece
            else -> null
        } ?: headset ?: earpiece
        onHeadset(headset?.productName?.toString()?.takeIf { it.isNotBlank() } ?: headset?.let { "Headset" })
        if (pick == null) audio.clearCommunicationDevice() else if (audio.communicationDevice?.id != pick.id) audio.setCommunicationDevice(pick)
        Log.i(TAG, "voice route ${pick?.type}")
    }

    fun setMuted(on: Boolean) {
        muted = on
        applyMute()
        Log.i(TAG, "voice muted=$on")
    }

    /**
     * Muted, the microphone is off for real and never opens without the permission, like the Mac's restart-engine mute.
     * WebRTC starts its recorder whenever a send stream starts (even with recording switched off), so: the module's
     * switch makes any recorder started while muted read silence, and a forced stop/start makes a change take effect.
     */
    private fun applyMute() {
        track.setEnabled(!muted)
        val pc = members.values.firstNotNullOfOrNull { it.pc } ?: return
        adm?.setAudioRecordEnabled(false)
        pc.setAudioRecording(true) // both switches apply to every connection of the factory
        pc.setAudioRecording(false)
        if (!muted) {
            adm?.setAudioRecordEnabled(true)
            pc.setAudioRecording(true)
        }
    }

    /** The people in this room: install ID -> whether this phone makes the offer. */
    fun setMembers(list: Map<String, Boolean>) {
        for ((id, m) in members.toMap()) if (id !in list) { m.pc?.dispose(); members.remove(id) }
        for ((id, offerer) in list) if (id !in members) {
            val m = Member(id, offerer)
            members[id] = m
            if (offerer) offer(m)
        }
    }

    fun received(signal: Signal, id: String) {
        val m = members[id] ?: return
        when {
            signal is Signal.Sdp && signal.type == "offer" && !m.offerer -> {
                // Every offer starts afresh: the other side made a new connection (first try or after a failure).
                val pc = connection(m) ?: return
                pc.setRemoteDescription(observer("offer", set = {
                    pc.createAnswer(observer("answer", created = { answer ->
                        describe(m, pc, SessionDescription(SessionDescription.Type.ANSWER, tune(answer.description)), "answer")
                    }), MediaConstraints())
                }), SessionDescription(SessionDescription.Type.OFFER, signal.sdp))
            }
            signal is Signal.Sdp && signal.type == "answer" && m.offerer ->
                m.pc?.setRemoteDescription(observer("answer"), SessionDescription(SessionDescription.Type.ANSWER, signal.sdp))
            signal is Signal.Candidate -> m.pc?.addIceCandidate(IceCandidate(signal.mid, signal.line, signal.sdp), object : AddIceObserver {
                override fun onAddSuccess() {}
                override fun onAddFailure(error: String?) {}
            })
        }
    }

    private fun connection(m: Member): PeerConnection? {
        m.pc?.dispose()
        m.described = false
        m.outbox.clear()
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY // a new address after a Wi-Fi roam
        }
        var pc: PeerConnection? = null
        pc = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                val signal = Signal.Candidate(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex)
                main.post {
                    if (m.pc !== pc || pc == null) return@post
                    if (m.described) deliver(m.id, signal) else m.outbox += signal
                }
            }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                main.post {
                    if (m.pc !== pc || pc == null) return@post
                    Log.i(TAG, "voice ice peer=${m.id.take(4)} state=$state")
                    if (state == PeerConnection.IceConnectionState.FAILED && m.offerer) redial(m)
                    if (state == PeerConnection.IceConnectionState.CONNECTED && muted) applyMute() // the send stream just started
                }
            }
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return null
        pc.addTrack(track, listOf("voice"))
        m.pc = pc
        return pc
    }

    private fun offer(m: Member) {
        val pc = connection(m) ?: return
        pc.createOffer(observer("offer", created = { sdp ->
            describe(m, pc, SessionDescription(SessionDescription.Type.OFFER, tune(sdp.description)), "offer")
        }), MediaConstraints())
    }

    private fun redial(m: Member) {
        main.postDelayed({ if (members[m.id] === m && !stopped) offer(m) }, 1000)
    }

    private fun describe(m: Member, pc: PeerConnection, local: SessionDescription, type: String) {
        pc.setLocalDescription(observer(type, set = {
            if (m.pc !== pc) return@observer
            deliver(m.id, Signal.Sdp(type, local.description))
            m.described = true
            m.outbox.forEach { deliver(m.id, it) }
            m.outbox.clear()
        }), local)
    }

    /** Callbacks come back on the main thread; failures are logged. */
    private fun observer(what: String, created: (SessionDescription) -> Unit = {}, set: () -> Unit = {}) = object : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) { main.post { if (!stopped) created(d) } }
        override fun onSetSuccess() { main.post { if (!stopped) set() } }
        override fun onCreateFailure(error: String?) { Log.i(TAG, "voice $what create failed: $error") }
        override fun onSetFailure(error: String?) { Log.i(TAG, "voice $what rejected: $error") }
    }

    /** Every 10 s per person, like the Mac: loss, concealment (heard glitches), jitter and round trip. */
    private fun logStats() {
        for (m in members.values) m.pc?.getStats { report ->
            val line = StringBuilder("voice stats peer=${m.id.take(4)} muted=$muted")
            var rtt = false
            for (s in report.statsMap.values) {
                val v = s.members
                fun n(k: String) = (v[k] as? Number)?.toDouble() ?: 0.0
                if (s.type == "inbound-rtp" && v["kind"] == "audio") {
                    val total = maxOf(1.0, n("totalSamplesReceived"))
                    line.append(" rx=%.0f lost=%.0f concealed=%.2f%% jitter_ms=%.1f".format(n("packetsReceived"), n("packetsLost"),
                        100 * n("concealedSamples") / total, 1000 * n("jitter")))
                } else if (s.type == "outbound-rtp" && v["kind"] == "audio") {
                    line.append(" tx=%.0f".format(n("packetsSent")))
                } else if (s.type == "candidate-pair" && !rtt && v["nominated"] == true && v["state"] == "succeeded") {
                    rtt = true
                    line.append(" rtt_ms=%.0f".format(1000 * n("currentRoundTripTime")))
                }
            }
            Log.i(TAG, line.toString())
        }
    }

    companion object {
        private val HEADSETS = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID)
        private var shared: PeerConnectionFactory? = null
        private var adm: JavaAudioDeviceModule? = null

        private fun factory(context: Context): PeerConnectionFactory = shared ?: run {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
            val options = PeerConnectionFactory.Options().apply {
                networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR or PeerConnectionFactory.Options.ADAPTER_TYPE_VPN
            }
            val module = JavaAudioDeviceModule.builder(context.applicationContext).createAudioDeviceModule()
                .apply { setAudioRecordEnabled(false); adm = this } // joining is muted
            PeerConnectionFactory.builder().setOptions(options).setAudioDeviceModule(module).createPeerConnectionFactory()
        }.also { shared = it }

        /** 64 kbit/s Opus, as on the Mac: full-band voice is cheap on a LAN. In-band FEC rebuilds a lost packet from the next. */
        fun tune(sdp: String): String =
            if ("maxaveragebitrate" in sdp) sdp else sdp.replace("useinbandfec=1", "useinbandfec=1;maxaveragebitrate=64000")
    }
}

/**
 * Keeps the node online while a call runs off screen. Started from the app (on screen), so the microphone type is
 * allowed; the type is added once the permission is granted. Ends with the call.
 */
class CallService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val node = (application as NextroomApp).node
        when (intent?.action) {
            MUTE -> node.voice?.let { node.setMuted(!it.muted) }
            LEAVE -> node.leaveVoice()
            else -> {
                val mic = Build.VERSION.SDK_INT >= 30 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                startForeground(ID, notice(this, node), ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                    if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
                if (node.voice == null) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val ID = 7
        private const val MUTE = "mute"
        private const val LEAVE = "leave"

        /** From the app on screen: starts the service, or adds the microphone type after a grant. */
        fun start(context: Context) { context.startForegroundService(Intent(context, CallService::class.java)) }

        /** New mute state on the notice. */
        fun refresh(context: Context) {
            val node = (context.applicationContext as NextroomApp).node
            if (node.voice != null) runCatching { context.getSystemService(NotificationManager::class.java).notify(ID, notice(context, node)) }
        }

        private fun notice(context: Context, node: Node): Notification {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("call", "Ongoing call", NotificationManager.IMPORTANCE_LOW))
            val v = node.voice
            val title = when (val conv = v?.conv) {
                null -> "Call"
                "flat" -> "Voice in ${node.spaceTitle}"
                else -> "Call with ${node.known[conv]?.name ?: "someone"}"
            }
            fun action(name: String) = PendingIntent.getService(context, name.hashCode(),
                Intent(context, CallService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
            val open = Intent(context, MainActivity::class.java).putExtra("conv", v?.conv)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val b = Notification.Builder(context, "call")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(if (v?.muted != false) "Muted" else "Microphone on")
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(context, 7, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            v?.connectedAt?.let { b.setUsesChronometer(true).setShowWhen(true).setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - it)) }
            node.avatars[v?.conv]?.takeIf { node.previews }?.let { b.setLargeIcon(Icon.createWithData(it, 0, it.size)) }
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                b.addAction(Notification.Action.Builder(null, if (v?.muted != false) "Unmute" else "Mute", action(MUTE)).build())
            }
            return b.addAction(Notification.Action.Builder(null, "Leave", action(LEAVE)).build()).build()
        }
    }
}
