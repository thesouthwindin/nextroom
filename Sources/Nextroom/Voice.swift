import AVFoundation
import AppKit
import Carbon
import Network


/// Voice (page 14): one room in the space chat, or a 1:1 call in a direct chat. Everyone starts muted.
/// Each pair in a call shares a DTLS link (same pinned keys as chat) carrying 20 ms Opus packets.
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
        return all.filter { ($0.peer?.version ?? 1) >= 2 }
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
        voiceEngine = nil; voice = nil; voicePort = nil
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
        let pins = self.pins
        guard let engine = try? VoiceEngine(parameters: voiceParameters, keyFor: { pins[$0] }) else {
            return NSLog("Nextroom: voice listener failed to start")
        }
        voiceEngine = engine
        voice = VoiceState(conv: conv, casting: casting, castBy: castBy)
        engine.start { [weak self] port in
            guard let self, voiceEngine === engine else { return }
            guard let port else { return leaveVoice() }
            voicePort = port
            announceVoice()
            reconcileVoice()
            if TestSeams.voiceUnmute, voice?.muted == true { toggleMute() }
        }
        MuteHotKey.register(defaults)
    }

    private func announceVoice() {
        guard let current = voice, let port = voicePort else { return }
        for link in voiceLinks(current.conv) { link.send(.voiceJoin(room: Self.room(current.conv, cast: current.casting), port: port)) }
    }

    func voiceJoined(room: String, port: UInt16, from peer: Peer) {
        let conv = Self.conv(room, peer)
        let wasIn = voiceIn[peer.id] == conv
        voiceIn[peer.id] = conv
        voicePorts[peer.id] = port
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
        guard let current = voice, let port = voicePort, let id = link.peer?.id, (link.peer?.version ?? 1) >= 2,
              current.conv == .flat || current.conv == .direct(id) else { return }
        link.send(.voiceJoin(room: Self.room(current.conv, cast: current.casting), port: port))
    }

    func voicePeerGone(_ id: String) {
        voiceIn[id] = nil
        voicePorts[id] = nil
        if voice?.castBy == id { return leaveVoice() }
        reconcileVoice()
    }

    /// Media links to everyone in the same room. The lower install ID dials, like chat.
    func reconcileVoice() {
        guard let engine = voiceEngine, let current = voice else { return }
        var members: [String: NWEndpoint?] = [:]
        for (id, conv) in voiceIn where conv == current.conv {
            guard let link = links[id] else { continue }
            var endpoint: NWEndpoint?
            if installID < id, let port = voicePorts[id].flatMap(NWEndpoint.Port.init(rawValue:)),
               case .hostPort(let host, _)? = link.connection.currentPath?.remoteEndpoint {
                endpoint = .hostPort(host: host, port: port)
            }
            members[id] = endpoint
        }
        engine.setMembers(members)
    }

    private func ring(_ peer: Peer) {
        if soundsOn { Sounds.play("notification") }
        if !mainWindowShowingChat { notify(title: "\(displayName(peer)) is calling", key: Conv.direct(peer.id).key, id: UUID()) }
    }
}

/// Audio and media links for one call. All state lives on `queue`; the capture tap only resamples.
final class VoiceEngine {
    static let pcm = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 48000, channels: 1, interleaved: false)!
    static let opus: AVAudioFormat = {
        var d = AudioStreamBasicDescription(mSampleRate: 48000, mFormatID: kAudioFormatOpus, mFormatFlags: 0, mBytesPerPacket: 0,
                                            mFramesPerPacket: 960, mBytesPerFrame: 0, mChannelsPerFrame: 1, mBitsPerChannel: 0, mReserved: 0)
        return AVAudioFormat(streamDescription: &d)!
    }()
    static let frame = 960 // 20 ms
    /// Packets queued per speaker beyond which new ones are dropped, so delay can't build up.
    static let maxQueued = 4

    final class Member {
        var endpoint: NWEndpoint?
        var connection: NWConnection?
        var player = AVAudioPlayerNode()
        let decoder = AVAudioConverter(from: VoiceEngine.opus, to: VoiceEngine.pcm)!
        var queued = 0
        var lastSeq: UInt16?
        var received = 0
        init(endpoint: NWEndpoint?) { self.endpoint = endpoint }
    }

    private let queue = DispatchQueue(label: "app.nextroom.voice", qos: .userInteractive)
    private let params: NWParameters
    private let listener: NWListener
    /// Install ID -> pinned key hash, read on the main queue's behalf when a link is checked.
    private let keyFor: (String) -> String?
    /// Playback. Capture is a separate engine that exists only while unmuted: voice processing fails
    /// to start on an engine that also drives output (seen on macOS 26 with 96 kHz devices).
    private var engine = AVAudioEngine()
    private var capture: AVAudioEngine?
    private var muted = true
    private var stopped = false
    private var members: [String: Member] = [:]
    private var keys: [String: String] = [:] // pinned key hash -> install ID, for incoming links
    private let encoder: AVAudioConverter
    private var samples: [Float] = []
    private var seq: UInt16 = 0
    private var sent = 0
    private var configObserver: NSObjectProtocol?
    private var captureObserver: NSObjectProtocol?

    init(parameters: NWParameters, keyFor: @escaping (String) -> String?) throws {
        params = parameters
        self.keyFor = keyFor
        listener = try NWListener(using: parameters)
        encoder = AVAudioConverter(from: Self.pcm, to: Self.opus)!
        encoder.bitRate = 32_000
    }

    func start(ready: @escaping (UInt16?) -> Void) {
        listener.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready: let port = self?.listener.port?.rawValue; DispatchQueue.main.async { ready(port) }
            case .failed: DispatchQueue.main.async { ready(nil) }
            default: break
            }
        }
        listener.newConnectionHandler = { [weak self] c in self?.accept(c) }
        listener.start(queue: queue)
        queue.async { self.rebuild() }
    }

    func stop() {
        queue.async { [self] in
            stopped = true
            listener.cancel()
            members.values.forEach { $0.connection?.cancel() }
            members = [:]
            stopCapture()
            if let configObserver { NotificationCenter.default.removeObserver(configObserver) }
            engine.stop()
        }
    }

    func setMuted(_ on: Bool) {
        queue.async { [self] in
            guard muted != on, !stopped else { return }
            muted = on
            if on { stopCapture() } else { startCapture() } // muted: no capture engine, so the microphone is off
        }
    }

    /// The people in this room; an endpoint means this Mac dials them.
    func setMembers(_ list: [String: NWEndpoint?]) {
        queue.async { [self] in
            guard !stopped else { return }
            for (id, member) in members where list[id] == nil {
                member.connection?.cancel()
                engine.detach(member.player)
                members[id] = nil
            }
            keys = [:]
            for (id, endpoint) in list {
                if let key = keyFor(id) { keys[key] = id }
                let member = members[id] ?? {
                    let m = Member(endpoint: endpoint)
                    members[id] = m
                    attach(m)
                    return m
                }()
                member.endpoint = endpoint
                if member.connection == nil, let endpoint { dial(id, endpoint) }
            }
        }
    }

    // MARK: Links

    private func dial(_ id: String, _ endpoint: NWEndpoint) {
        let c = NWConnection(to: endpoint, using: params)
        members[id]?.connection = c
        c.stateUpdateHandler = { [weak self, weak c] state in
            guard let self, let c else { return }
            switch state {
            case .ready:
                guard DeviceIdentity.peerKeyHash(c) == keyFor(id), let m = members[id], m.connection === c else { return c.cancel() }
                receive(c, m)
            case .failed, .cancelled:
                guard let m = members[id], m.connection === c else { return }
                m.connection = nil
                queue.asyncAfter(deadline: .now() + 1) { [weak self] in // the peer may not have listed us yet
                    guard let self, !stopped, let m = members[id], m.connection == nil, let e = m.endpoint else { return }
                    dial(id, e)
                }
            default: break
            }
        }
        c.start(queue: queue)
    }

    private func accept(_ c: NWConnection) {
        c.stateUpdateHandler = { [weak self, weak c] state in
            guard let self, let c else { return }
            switch state {
            case .ready:
                // Only someone pinned and in this room; the key proves who it is.
                guard let key = DeviceIdentity.peerKeyHash(c), let id = keys[key], let m = members[id], m.endpoint == nil
                else { return c.cancel() }
                if m.connection !== c { m.connection?.cancel(); m.connection = c }
                receive(c, m)
            case .failed: c.cancel()
            case .cancelled:
                for m in members.values where m.connection === c { m.connection = nil }
            default: break
            }
        }
        c.start(queue: queue)
    }

    private func receive(_ c: NWConnection, _ m: Member) {
        c.receiveMessage { [weak self] data, _, _, error in
            guard let self, error == nil, m.connection === c else { return }
            if let data { play(data, m) }
            receive(c, m)
        }
    }

    // MARK: Audio

    private func rebuild() {
        if let configObserver { NotificationCenter.default.removeObserver(configObserver) }
        engine.stop()
        for m in members.values { engine.detach(m.player) }
        engine = AVAudioEngine()
        for m in members.values { attach(m) }
        _ = engine.mainMixerNode
        engine.prepare()
        do { try engine.start() } catch { Metrics.log.error("voice playback failed: \(error.localizedDescription, privacy: .public)") }
        for m in members.values where engine.isRunning { m.player.play() }
        // A headset plugged in or out: start again on the new devices.
        configObserver = NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange, object: engine, queue: nil) { [weak self] _ in
            self?.queue.async { if self?.stopped == false { self?.rebuild() } }
        }
    }

    /// Microphone with Apple's voice processing (echo cancellation, noise suppression).
    private func startCapture() {
        stopCapture()
        let capture = AVAudioEngine()
        let input = capture.inputNode
        do {
            try input.setVoiceProcessingEnabled(true)
            input.voiceProcessingOtherAudioDuckingConfiguration = .init(enableAdvancedDucking: false, duckingLevel: .min) // keep the game loud
        } catch {
            Metrics.log.error("voice processing unavailable: \(error.localizedDescription, privacy: .public)")
        }
        installTap(input)
        capture.prepare()
        do { try capture.start() } catch {
            Metrics.log.error("voice capture failed: \(error.localizedDescription, privacy: .public)")
            return input.removeTap(onBus: 0)
        }
        self.capture = capture
        captureObserver = NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange, object: capture, queue: nil) { [weak self] _ in
            self?.queue.async { if let self, !self.stopped, !self.muted { self.startCapture() } }
        }
    }

    private func stopCapture() {
        if let captureObserver { NotificationCenter.default.removeObserver(captureObserver) }
        captureObserver = nil
        capture?.inputNode.removeTap(onBus: 0)
        capture?.stop()
        capture = nil
        samples = [] // nothing captured is kept
    }

    private func attach(_ m: Member) {
        m.player = AVAudioPlayerNode()
        m.queued = 0
        engine.attach(m.player)
        engine.connect(m.player, to: engine.mainMixerNode, format: Self.pcm)
        if engine.isRunning { m.player.play() }
    }

    private func installTap(_ input: AVAudioInputNode) {
        let format = input.outputFormat(forBus: 0)
        guard format.sampleRate > 0, format.channelCount > 0,
              let mono = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: format.sampleRate, channels: 1, interleaved: false),
              let resampler = AVAudioConverter(from: mono, to: Self.pcm) else { return }
        input.installTap(onBus: 0, bufferSize: AVAudioFrameCount(Self.frame), format: format) { [weak self] full, _ in
            // Voice processing returns several channels; the first is the processed voice.
            guard let buffer = AVAudioPCMBuffer(pcmFormat: mono, frameCapacity: full.frameLength),
                  let src = full.floatChannelData?[0] else { return }
            buffer.frameLength = full.frameLength
            buffer.floatChannelData![0].update(from: src, count: Int(full.frameLength))
            let capacity = AVAudioFrameCount(Double(full.frameLength) * 48_000 / format.sampleRate) + 64
            guard let out = AVAudioPCMBuffer(pcmFormat: Self.pcm, frameCapacity: capacity) else { return }
            var fed = false
            resampler.convert(to: out, error: nil) { _, status in
                if fed { status.pointee = .noDataNow; return nil }
                fed = true; status.pointee = .haveData; return buffer
            }
            let chunk = Array(UnsafeBufferPointer(start: out.floatChannelData![0], count: Int(out.frameLength)))
            self?.queue.async { self?.encode(chunk) }
        }
    }

    private func encode(_ chunk: [Float]) {
        guard !muted, !stopped else { return }
        samples += chunk
        while samples.count >= Self.frame {
            guard let pcm = AVAudioPCMBuffer(pcmFormat: Self.pcm, frameCapacity: AVAudioFrameCount(Self.frame)) else { return }
            pcm.frameLength = AVAudioFrameCount(Self.frame)
            samples.withUnsafeBufferPointer { pcm.floatChannelData![0].update(from: $0.baseAddress!, count: Self.frame) }
            samples.removeFirst(Self.frame)
            let out = AVAudioCompressedBuffer(format: Self.opus, packetCapacity: 1, maximumPacketSize: encoder.maximumOutputPacketSize)
            var fed = false
            encoder.convert(to: out, error: nil) { _, status in
                if fed { status.pointee = .noDataNow; return nil }
                fed = true; status.pointee = .haveData; return pcm
            }
            guard out.packetCount > 0, out.byteLength > 0 else { continue }
            var packet = Data([UInt8(seq >> 8), UInt8(seq & 0xff)])
            packet.append(Data(bytes: out.data, count: Int(out.byteLength)))
            seq &+= 1
            for m in members.values { m.connection?.send(content: packet, completion: .idempotent) }
            sent += 1
            if sent % 500 == 0 { Metrics.log.notice("voice tx packets=\(self.sent, privacy: .public)") }
        }
    }

    /// Sequence numbers wrap at 65,536 (about 22 minutes of 20 ms packets).
    static func isNewer(_ seq: UInt16, than last: UInt16) -> Bool { Int16(bitPattern: seq &- last) > 0 }

    private func play(_ data: Data, _ m: Member) {
        guard data.count > 2, !stopped else { return }
        let bytes = [UInt8](data)
        let seq = UInt16(bytes[0]) << 8 | UInt16(bytes[1])
        if let last = m.lastSeq, !Self.isNewer(seq, than: last) { return } // late or repeated
        m.lastSeq = seq
        m.received += 1
        if m.received % 500 == 0 { Metrics.log.notice("voice rx packets=\(m.received, privacy: .public)") }
        guard m.queued < Self.maxQueued, engine.isRunning else { return }
        let size = bytes.count - 2
        let packet = AVAudioCompressedBuffer(format: Self.opus, packetCapacity: 1, maximumPacketSize: size)
        bytes.withUnsafeBufferPointer { packet.data.copyMemory(from: $0.baseAddress! + 2, byteCount: size) }
        packet.byteLength = UInt32(size)
        packet.packetCount = 1
        packet.packetDescriptions![0] = AudioStreamPacketDescription(mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(size))
        guard let pcm = AVAudioPCMBuffer(pcmFormat: Self.pcm, frameCapacity: AVAudioFrameCount(Self.frame)) else { return }
        var fed = false
        m.decoder.convert(to: pcm, error: nil) { _, status in
            if fed { status.pointee = .noDataNow; return nil }
            fed = true; status.pointee = .haveData; return packet
        }
        guard pcm.frameLength > 0 else { return }
        m.queued += 1
        let player = m.player
        player.scheduleBuffer(pcm) { [weak self] in
            self?.queue.async { if m.player === player { m.queued = max(0, m.queued - 1) } }
        }
        if !player.isPlaying { player.play() }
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
