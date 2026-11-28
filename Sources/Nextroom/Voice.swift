import AVFoundation
import AppKit
import Carbon
import LiveKitWebRTC


/// Voice (page 14): one room in the space chat, or a 1:1 call in a direct chat. Everyone starts muted.
/// Each pair in a call shares a WebRTC peer connection, set up over their chat link (see `VoiceEngine`).
/// A broadcast is the same room, but the others are pulled in (muted, listening) without answering.
struct VoiceState: Equatable {
    var conv: Conv
    var muted = true
    /// This Mac started a broadcast.
    var casting = false
    /// Joined automatically because this peer is broadcasting; leaves when they stop.
    var castBy: String?
    /// Unmute was refused: microphone access is off.
    var micBlocked = false
}

extension AppModel {
    private func voiceLinks(_ conv: Conv) -> [Link] {
        let all: [Link] = switch conv {
        case .flat: Array(links.values)
        case .direct(let id): links[id].map { [$0] } ?? []
        }
        return all.filter { ($0.peer?.version ?? 1) >= 3 } // protocol 2 was the old native audio
    }

    /// Room names on the wire: "flat" / "direct", with "-cast" when the sender is broadcasting.
    private static func room(_ conv: Conv, cast: Bool = false) -> String { (conv == .flat ? "flat" : "direct") + (cast ? "-cast" : "") }
    private static func conv(_ room: String, _ peer: Peer) -> Conv { room.hasPrefix("flat") ? .flat : .direct(peer.id) }

    /// Online people in a room, not counting this Mac.
    func voiceMembers(_ conv: Conv) -> [Peer] {
        voiceIn.filter { $0.value == conv && links[$0.key] != nil }.compactMap { known[$0.key] }
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    /// People calling this Mac 1:1 who haven't been answered.
    var ringing: [Peer] {
        voiceIn.compactMap { id, conv in conv == .direct(id) && voice?.conv != conv && links[id] != nil ? known[id] : nil }
    }

    func canVoice(_ conv: Conv) -> Bool { online && !voiceLinks(conv).isEmpty || voice?.conv == conv }

    /// Joining only listens, so it needs no microphone; access is asked for on the first unmute.
    func joinVoice(_ conv: Conv) {
        guard online, voice?.conv != conv else { return }
        startVoice(conv)
    }

    /// Talk to everyone in this conversation at once: their Macs join muted and play it, no answering.
    func broadcast(_ conv: Conv) {
        guard online else { return }
        if voice?.conv != conv { startVoice(conv, casting: true) }
        else if voice?.casting == false { voice?.casting = true; announceVoice() }
        if voice?.muted == true { toggleMute() }
    }

    func leaveVoice() {
        guard let current = voice else { return }
        for link in voiceLinks(current.conv) { link.send(.voiceLeave(room: Self.room(current.conv))) }
        voiceEngine?.stop()
        voiceEngine = nil; voice = nil
        MuteHotKey.unregister()
    }

    /// Decline a 1:1 call without joining it.
    func declineCall(_ peerID: String) {
        links[peerID]?.send(.voiceLeave(room: "direct"))
        voiceIn[peerID] = nil
    }

    func toggleMute() {
        guard let state = voice else { return }
        if !state.muted { return setMuted(true) }
        withMicrophone { [weak self] granted in
            guard let self, voice?.conv == state.conv else { return }
            voice?.micBlocked = !granted
            if granted { setMuted(false) }
        }
    }

    private func setMuted(_ on: Bool) {
        voice?.muted = on
        voiceEngine?.setMuted(on)
    }

    /// Settings › Microphone; nil is the system default.
    var voiceInput: String? {
        get { defaults.string(forKey: "voiceInput") }
        set { defaults.set(newValue, forKey: "voiceInput"); VoiceEngine.useInput(newValue) }
    }

    /// macOS shows its own prompt with NSMicrophoneUsageDescription the first time.
    private func withMicrophone(_ then: @escaping (Bool) -> Void) {
        let status = AVCaptureDevice.authorizationStatus(for: .audio)
        Metrics.log.notice("voice mic status=\(status.rawValue, privacy: .public)")
        switch status {
        case .authorized: then(true)
        case .notDetermined:
            NSApp.activate() // the prompt can open behind other apps when Nextroom is menu-bar only
            AVCaptureDevice.requestAccess(for: .audio) { granted in
                Metrics.log.notice("voice mic granted=\(granted, privacy: .public)")
                DispatchQueue.main.async { then(granted) }
            }
        default: then(false)
        }
    }

    func openMicrophoneSettings() {
        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Microphone") {
            NSWorkspace.shared.open(url)
        }
    }

    private func startVoice(_ conv: Conv, casting: Bool = false, castBy: String? = nil) {
        guard online, voice?.conv != conv else { return }
        leaveVoice()
        voiceEngine = VoiceEngine { [weak self] id, signal in
            guard let link = self?.links[id], let room = self?.voice.map({ Self.room($0.conv) }) else { return }
            switch signal {
            case .sdp(let type, let sdp): link.send(.voiceSignal(room: room, kind: type, sdp: sdp, mid: nil, line: nil))
            case .candidate(let sdp, let mid, let line): link.send(.voiceSignal(room: room, kind: "candidate", sdp: sdp, mid: mid, line: Int(line)))
            }
        }
        voice = VoiceState(conv: conv, casting: casting, castBy: castBy)
        announceVoice()
        reconcileVoice()
        if TestSeams.voiceUnmute { toggleMute() }
        MuteHotKey.register(defaults)
    }

    private func announceVoice() {
        guard let current = voice else { return }
        for link in voiceLinks(current.conv) { link.send(.voiceJoin(room: Self.room(current.conv, cast: current.casting), port: 0)) }
    }

    func voiceJoined(room: String, from peer: Peer) {
        let conv = Self.conv(room, peer)
        let wasIn = voiceIn[peer.id] == conv
        voiceIn[peer.id] = conv
        if room.hasSuffix("-cast"), voice == nil {
            // Pulled in without answering; a call already in progress is left alone.
            if soundsOn { Sounds.play("chat-received") }
            startVoice(conv, castBy: peer.id)
        } else if !wasIn, conv != .flat, voice?.conv != conv {
            ring(peer)
        }
        reconcileVoice()
    }

    func voiceLeft(room: String, from peer: Peer) {
        let conv = Self.conv(room, peer)
        if voiceIn[peer.id] == conv { voiceIn[peer.id] = nil }
        // A 1:1 call ends when the other side hangs up or declines; a broadcast ends with its sender.
        if voice?.conv == conv, conv != .flat || voice?.castBy == peer.id { leaveVoice() } else { reconcileVoice() }
    }

    /// A new link: tell them which room we're in.
    func voiceLinkUp(_ link: Link) {
        guard let current = voice, let id = link.peer?.id, (link.peer?.version ?? 1) >= 3,
              current.conv == .flat || current.conv == .direct(id) else { return }
        link.send(.voiceJoin(room: Self.room(current.conv, cast: current.casting), port: 0))
    }

    func voicePeerGone(_ id: String) {
        voiceIn[id] = nil
        if voice?.castBy == id { return leaveVoice() }
        reconcileVoice()
    }

    /// Media links to everyone in the same room. The lower install ID makes the offer, like chat dials.
    func reconcileVoice() {
        guard let engine = voiceEngine, let current = voice else { return }
        var members: [String: Bool] = [:]
        for (id, conv) in voiceIn where conv == current.conv && links[id] != nil { members[id] = installID < id }
        engine.setMembers(members)
    }

    func voiceSignal(room: String, kind: String, sdp: String, mid: String?, line: Int?, from peer: Peer) {
        guard voice?.conv == Self.conv(room, peer), sdp.utf8.count <= 12_000 else { return }
        let signal: VoiceEngine.Signal = kind == "candidate" ? .candidate(sdp: sdp, mid: mid, line: Int32(clamping: line ?? 0)) : .sdp(type: kind, sdp: sdp)
        voiceEngine?.received(signal, from: peer.id)
    }

    private func ring(_ peer: Peer) {
        if soundsOn { Sounds.play("notification") }
        if !mainWindowShowingChat { notify(title: "\(displayName(peer)) is calling", key: Conv.direct(peer.id).key, id: UUID()) }
    }
}

/// WebRTC audio for one call (page 14): Opus with in-band FEC, NetEQ's adaptive jitter buffer and loss
/// concealment, and Apple voice processing (echo cancellation, noise suppression) on one audio engine that
/// both plays and records, so the canceller hears what the speakers play. Offers and ICE candidates travel
/// on the pinned TLS chat links, so the DTLS fingerprints in them are as trusted as the chat itself.
/// No STUN or TURN servers: only host candidates, so media stays on the LAN. Main queue only.
final class VoiceEngine: NSObject {
    enum Signal: Equatable {
        case sdp(type: String, sdp: String)
        case candidate(sdp: String, mid: String?, line: Int32)
    }

    static let factory: LKRTCPeerConnectionFactory = {
        LKRTCInitializeSSL()
        let f = LKRTCPeerConnectionFactory(audioDeviceModuleType: .audioEngine, bypassVoiceProcessing: false,
                                           encoderFactory: nil, decoderFactory: nil, audioProcessingModule: nil)
        let options = LKRTCPeerConnectionFactoryOptions()
        options.ignoreVPNNetworkAdapter = true
        options.ignoreCellularNetworkAdapter = true
        f.setOptions(options)
        let adm = f.audioDeviceModule
        adm.setMuteMode(.restartEngine) // muted: the input side of the engine is off, so is the microphone
        adm.setMicrophoneMuted(true)
        adm.isAdvancedDuckingEnabled = false
        adm.duckingLevel = .min // keep the game loud
        return f
    }()
    private static let none = LKRTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)

    /// Microphones for Settings; nil or an unplugged one means the system default.
    static var inputs: [LKRTCIODevice] { factory.audioDeviceModule.inputDevices }
    static func useInput(_ deviceID: String?) {
        let adm = factory.audioDeviceModule
        adm.inputDevice = adm.inputDevices.first { $0.deviceId == deviceID } ?? LKRTCIODevice.defaultDevice(with: .input)
    }

    fileprivate final class Member: NSObject, LKRTCPeerConnectionDelegate {
        let id: String
        let offerer: Bool
        var pc: LKRTCPeerConnection?
        /// Candidates wait until our description has gone out, or the other side can't use them yet.
        var described = false
        var outbox: [VoiceEngine.Signal] = []
        weak var engine: VoiceEngine?
        init(id: String, offerer: Bool, engine: VoiceEngine) { self.id = id; self.offerer = offerer; self.engine = engine }

        func peerConnection(_ pc: LKRTCPeerConnection, didGenerate candidate: LKRTCIceCandidate) {
            let signal = VoiceEngine.Signal.candidate(sdp: candidate.sdp, mid: candidate.sdpMid, line: candidate.sdpMLineIndex)
            DispatchQueue.main.async { [self] in
                guard self.pc === pc else { return }
                if described { engine?.deliver(id, signal) } else { outbox.append(signal) }
            }
        }
        func peerConnection(_ pc: LKRTCPeerConnection, didChange state: LKRTCIceConnectionState) {
            DispatchQueue.main.async { [self] in
                guard self.pc === pc else { return }
                Metrics.log.notice("voice ice peer=\(self.id.prefix(4), privacy: .public) state=\(state.rawValue, privacy: .public)")
                if state == .failed, offerer { engine?.redial(self) }
                if state == .connected { engine?.applyMute() } // starting to record clears the module's mute
            }
        }
        func peerConnection(_ pc: LKRTCPeerConnection, didChange stateChanged: LKRTCSignalingState) {}
        func peerConnection(_ pc: LKRTCPeerConnection, didAdd stream: LKRTCMediaStream) {}
        func peerConnection(_ pc: LKRTCPeerConnection, didRemove stream: LKRTCMediaStream) {}
        func peerConnectionShouldNegotiate(_ pc: LKRTCPeerConnection) {}
        func peerConnection(_ pc: LKRTCPeerConnection, didChange newState: LKRTCIceGatheringState) {}
        func peerConnection(_ pc: LKRTCPeerConnection, didRemove candidates: [LKRTCIceCandidate]) {}
        func peerConnection(_ pc: LKRTCPeerConnection, didOpen dataChannel: LKRTCDataChannel) {}
    }

    private let track: LKRTCAudioTrack
    fileprivate let deliver: (String, Signal) -> Void
    private var members: [String: Member] = [:]
    private var statsTimer: Timer?
    private var muted = true

    /// `send` delivers a signal to that install ID over its chat link.
    init(send: @escaping (String, Signal) -> Void) {
        deliver = send
        let f = Self.factory
        f.audioDeviceModule.setMicrophoneMuted(true)
        track = f.audioTrack(with: f.audioSource(with: Self.none), trackId: "voice")
        track.isEnabled = false
        super.init()
        var ticks = 0
        // shortcut: polls the module's mute, because starting to record clears it; upgrade to its observer if it gets noisy.
        statsTimer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            self?.applyMute()
            ticks += 1
            if ticks % 10 == 0 { self?.logStats() }
        }
    }

    func stop() {
        statsTimer?.invalidate()
        members.values.forEach { $0.pc?.close() }
        members = [:]
        Self.factory.audioDeviceModule.setMicrophoneMuted(true)
    }

    func setMuted(_ on: Bool) {
        muted = on
        applyMute()
        Metrics.log.notice("voice muted=\(on, privacy: .public)")
    }

    fileprivate func applyMute() {
        track.isEnabled = !muted
        let adm = Self.factory.audioDeviceModule
        if adm.engineState.inputMuted.boolValue != muted { adm.setMicrophoneMuted(muted) }
    }

    /// The people in this room: install ID -> whether this Mac makes the offer (the lower ID, like chat).
    func setMembers(_ list: [String: Bool]) {
        for (id, m) in members where list[id] == nil { m.pc?.close(); members[id] = nil }
        for (id, offerer) in list where members[id] == nil {
            let m = Member(id: id, offerer: offerer, engine: self)
            members[id] = m
            if offerer { offer(m) }
        }
    }

    func received(_ signal: Signal, from id: String) {
        guard let m = members[id] else { return }
        switch signal {
        case .sdp(type: "offer", let sdp) where !m.offerer:
            // Every offer starts afresh: the other side made a new connection (first try or after a failure).
            guard let pc = connection(m) else { return }
            pc.setRemoteDescription(LKRTCSessionDescription(type: .offer, sdp: sdp)) { [weak self] error in
                guard error == nil else { return Metrics.log.error("voice offer rejected: \(String(describing: error), privacy: .public)") }
                pc.answer(for: Self.none) { answer, _ in
                    guard let answer else { return }
                    self?.describe(m, pc, LKRTCSessionDescription(type: .answer, sdp: Self.tune(answer.sdp)), "answer")
                }
            }
        case .sdp(type: "answer", let sdp) where m.offerer:
            m.pc?.setRemoteDescription(LKRTCSessionDescription(type: .answer, sdp: sdp)) { error in
                if let error { Metrics.log.error("voice answer rejected: \(String(describing: error), privacy: .public)") }
            }
        case .candidate(let sdp, let mid, let line):
            m.pc?.add(LKRTCIceCandidate(sdp: sdp, sdpMLineIndex: line, sdpMid: mid)) { _ in }
        default: break
        }
    }

    private func connection(_ m: Member) -> LKRTCPeerConnection? {
        m.pc?.close()
        m.described = false
        m.outbox = []
        let config = LKRTCConfiguration()
        config.iceServers = []
        config.sdpSemantics = .unifiedPlan
        config.tcpCandidatePolicy = .disabled
        config.bundlePolicy = .maxBundle
        config.rtcpMuxPolicy = .require
        config.continualGatheringPolicy = .gatherContinually // a new address after a Wi-Fi roam
        let pc = Self.factory.peerConnection(with: config, constraints: Self.none, delegate: m)
        pc?.add(track, streamIds: ["voice"])
        m.pc = pc
        return pc
    }

    private func offer(_ m: Member) {
        guard let pc = connection(m) else { return }
        pc.offer(for: Self.none) { [weak self] sdp, _ in
            guard let sdp else { return }
            self?.describe(m, pc, LKRTCSessionDescription(type: .offer, sdp: Self.tune(sdp.sdp)), "offer")
        }
    }

    fileprivate func redial(_ m: Member) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) { [weak self] in
            guard let self, members[m.id] === m else { return }
            offer(m)
        }
    }

    private func describe(_ m: Member, _ pc: LKRTCPeerConnection, _ local: LKRTCSessionDescription, _ type: String) {
        pc.setLocalDescription(local) { [weak self] error in
            DispatchQueue.main.async {
                guard let self, error == nil, m.pc === pc else { return }
                self.deliver(m.id, .sdp(type: type, sdp: local.sdp))
                m.described = true
                m.outbox.forEach { self.deliver(m.id, $0) }
                m.outbox = []
            }
        }
    }


    /// 64 kbit/s Opus: full-band voice is cheap on a LAN. In-band FEC rebuilds a lost packet from the next one.
    static func tune(_ sdp: String) -> String {
        guard !sdp.contains("maxaveragebitrate") else { return sdp }
        return sdp.replacingOccurrences(of: "useinbandfec=1", with: "useinbandfec=1;maxaveragebitrate=64000")
    }

    /// Every 10 s per person: loss, concealment (heard glitches), jitter buffer delay and round trip.
    private func logStats() {
        for m in members.values {
            let e = Self.factory.audioDeviceModule.engineState
            let p = Self.factory.audioDeviceModule.platformAudioProcessingState
            let mic = "\(e.inputRunning.boolValue && !e.inputMuted.boolValue ? "on" : "off") aec=\(p.echoCancellation.isActive) ns=\(p.noiseSuppression.isActive)"
            m.pc?.statistics { report in
                var line = "voice stats peer=\(m.id.prefix(4)) mic=\(mic)"
                var rtt = false
                for s in report.statistics.values {
                    let v = s.values
                    func n(_ k: String) -> Double { (v[k] as? NSNumber)?.doubleValue ?? 0 }
                    if s.type == "inbound-rtp", v["kind"] as? String == "audio" {
                        let total = max(1, n("totalSamplesReceived")), emitted = max(1, n("jitterBufferEmittedCount"))
                        line += String(format: " rx=%.0f lost=%.0f concealed=%.2f%% jitter_ms=%.1f buffer_ms=%.0f",
                                       n("packetsReceived"), n("packetsLost"), 100 * n("concealedSamples") / total,
                                       1000 * n("jitter"), 1000 * n("jitterBufferDelay") / emitted)
                    } else if s.type == "outbound-rtp", v["kind"] as? String == "audio" {
                        line += String(format: " tx=%.0f", n("packetsSent"))
                    } else if s.type == "candidate-pair", !rtt, v["nominated"] as? Bool == true, v["state"] as? String == "succeeded" {
                        rtt = true
                        line += String(format: " rtt_ms=%.0f", 1000 * n("currentRoundTripTime"))
                    }
                }
                Metrics.log.notice("\(line, privacy: .public)")
            }
        }
    }
}

/// System-wide mute shortcut while in a call (works over a full-screen game). Carbon hot keys
/// need no Accessibility permission and work in the sandbox.
enum MuteHotKey {
    static let defaultKey = 46 // M
    static let defaultMods = controlKey | optionKey
    private static var ref: EventHotKeyRef?
    private static var handler: EventHandlerRef?

    static func label(_ defaults: UserDefaults) -> String { defaults.string(forKey: "muteLabel") ?? "⌃⌥M" }

    static func register(_ defaults: UserDefaults) {
        unregister()
        if handler == nil {
            var spec = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
            InstallEventHandler(GetApplicationEventTarget(), { _, _, _ in
                DispatchQueue.main.async { AppModel.shared.toggleMute() }
                return noErr
            }, 1, &spec, nil, &handler)
        }
        let key = defaults.object(forKey: "muteKey") as? Int ?? defaultKey
        let mods = defaults.object(forKey: "muteMods") as? Int ?? defaultMods
        RegisterEventHotKey(UInt32(key), UInt32(mods), EventHotKeyID(signature: 0x4E58_4D54, id: 1), GetApplicationEventTarget(), 0, &ref)
    }

    static func unregister() {
        if let ref { UnregisterEventHotKey(ref) }
        ref = nil
    }

    /// Carbon modifier bits for an NSEvent's flags.
    static func carbon(_ flags: NSEvent.ModifierFlags) -> Int {
        (flags.contains(.command) ? cmdKey : 0) | (flags.contains(.shift) ? shiftKey : 0)
            | (flags.contains(.option) ? optionKey : 0) | (flags.contains(.control) ? controlKey : 0)
    }

    static func symbols(_ flags: NSEvent.ModifierFlags) -> String {
        (flags.contains(.control) ? "⌃" : "") + (flags.contains(.option) ? "⌥" : "")
            + (flags.contains(.shift) ? "⇧" : "") + (flags.contains(.command) ? "⌘" : "")
    }
}
