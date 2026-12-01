import SwiftUI
import LiveKitWebRTC
import AppKit

/// Voice status for one conversation: who's in it, plus Join / Mute / Leave, or Answer / Decline for a 1:1 call.
/// Shows nothing when there is no voice activity in this conversation.
struct VoiceBar: View {
    @Environment(AppModel.self) private var model
    let conv: Conv
    var showTitle = false

    private var peerID: String? { if case .direct(let id) = conv { id } else { nil } }

    var body: some View {
        let members = model.voiceMembers(conv)
        let joined = model.voice?.conv == conv
        if joined || !members.isEmpty {
          VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 8) {
                Image(systemName: "waveform").foregroundStyle(joined ? Palette.online : Palette.accent).accessibilityHidden(true)
                Text(status(members, joined: joined)).lineLimit(1).truncationMode(.tail)
                Spacer(minLength: 4)
                if showTitle, joined {
                    Button { model.open(conv) } label: { Image(systemName: "arrow.up.forward") }
                        .help("Go to this call").accessibilityLabel("Go to this call")
                }
                if joined {
                    let muted = model.voice?.muted ?? true
                    Button { model.toggleMute() } label: {
                        Label(muted ? "Unmute" : "Mute", systemImage: muted ? "mic.slash.fill" : "mic.fill")
                    }
                    .help("\(muted ? "Unmute" : "Mute") (\(MuteHotKey.label(model.defaults)))")
                    Button(peerID == nil ? "Leave" : "End", role: .destructive) { model.leaveVoice() }
                } else if let peerID {
                    Button("Answer") { model.joinVoice(conv) }.buttonStyle(.borderedProminent)
                    Button("Decline") { model.declineCall(peerID) }
                } else {
                    Button("Join Voice") { model.joinVoice(conv) }
                }
            }
            if joined, model.voice?.micBlocked == true {
                HStack(spacing: 8) {
                    Text("Microphone access is off, so you can listen but not talk.").foregroundStyle(.secondary)
                    Button("Open Settings") { model.openMicrophoneSettings() }
                }
            }
          }
            .controlSize(.small)
            .font(.system(size: 12))
            .padding(.horizontal, 10).padding(.vertical, 6)
            .background(Palette.incoming, in: RoundedRectangle(cornerRadius: 8))
            .accessibilityElement(children: .contain)
        }
    }

    private func status(_ members: [Peer], joined: Bool) -> String {
        let names = members.map(model.displayName)
        let prefix = showTitle ? model.title(conv) + ": " : ""
        if let caster = model.voice?.castBy, joined {
            return prefix + "\(model.known[caster].map(model.displayName) ?? "Someone") is broadcasting"
        }
        if model.voice?.casting == true, joined {
            return prefix + "Broadcasting to " + (names.isEmpty ? "nobody yet" : names.joined(separator: ", "))
        }
        if let peerID {
            let name = model.known[peerID].map(model.displayName) ?? "Someone"
            if !joined { return "\(name) is calling" }
            return members.isEmpty ? "Calling \(name)…" : "In a call with \(name)" // the name already says which chat
        }
        if joined { return prefix + (names.isEmpty ? "Voice: just you" : "Voice: you, " + names.joined(separator: ", ")) }
        return prefix + "Voice: " + names.joined(separator: ", ")
    }
}

/// The call you're in stays visible in every chat (with a button back to it), above this chat's own voice bar.
struct CallBars: View {
    @Environment(AppModel.self) private var model
    let conv: Conv

    var body: some View {
        VStack(spacing: 4) {
            if let call = model.voice?.conv, call != conv { VoiceBar(conv: call, showTitle: true) }
            VoiceBar(conv: conv)
        }
    }
}

/// Call (or Join Voice) and Broadcast, for the mini chat header; the main window has the same in its toolbar.
struct VoiceButtons: View {
    @Environment(AppModel.self) private var model
    let conv: Conv

    var body: some View {
        let direct = if case .direct = conv { true } else { false }
        if model.voice?.conv != conv {
            Button { model.joinVoice(conv) } label: { Image(systemName: direct ? "phone" : "waveform") }
                .disabled(!model.canVoice(conv))
                .help(direct ? "Call" : "Join Voice").accessibilityLabel(direct ? "Call" : "Join Voice")
        }
        if model.voice?.conv != conv || model.voice?.casting == false {
            Button { model.broadcast(conv) } label: { Image(systemName: "megaphone") }
                .disabled(!model.canVoice(conv))
                .help("Broadcast: talk now, they hear you without answering").accessibilityLabel("Broadcast")
        }
    }
}

/// Settings › Microphone. Echo cancellation and noise suppression apply to whichever is chosen.
struct MicrophonePicker: View {
    @Environment(AppModel.self) private var model
    @State private var inputs: [(id: String, name: String)] = []
    @State private var chosen = ""

    var body: some View {
        Picker("Microphone", selection: $chosen) {
            Text("System default").tag("")
            ForEach(inputs, id: \.id) { Text($0.name).tag($0.id) }
            if !chosen.isEmpty, !inputs.contains(where: { $0.id == chosen }) { Text("Not connected").tag(chosen) }
        }
        .onAppear {
            inputs = VoiceEngine.inputs.filter { !$0.isDefault }.map { ($0.deviceId, $0.name) }
            chosen = model.voiceInput ?? ""
        }
        .onChange(of: chosen) { model.voiceInput = chosen.isEmpty ? nil : chosen }
    }
}

/// Click, then press the new shortcut (needs ⌃, ⌥ or ⌘). Esc cancels.
struct ShortcutRecorder: View {
    @Environment(AppModel.self) private var model
    @State private var recording = false
    @State private var label = ""
    @State private var monitor: Any?

    var body: some View {
        Button(recording ? "Press keys…" : label) { recording ? stop() : start() }
            .onAppear { label = MuteHotKey.label(model.defaults) }
            .onDisappear { stop() }
            .accessibilityLabel("Mute shortcut, \(label)")
    }

    private func start() {
        recording = true
        monitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { event in
            let flags = event.modifierFlags.intersection([.command, .option, .control, .shift])
            if event.keyCode == 53 { stop(); return nil } // Esc
            guard !flags.intersection([.command, .option, .control]).isEmpty,
                  let key = event.charactersIgnoringModifiers?.uppercased(), !key.isEmpty else { return nil }
            let d = model.defaults
            d.set(Int(event.keyCode), forKey: "muteKey")
            d.set(MuteHotKey.carbon(flags), forKey: "muteMods")
            d.set(MuteHotKey.symbols(flags) + key, forKey: "muteLabel")
            label = MuteHotKey.label(d)
            if model.voice != nil { MuteHotKey.register(d) }
            stop()
            return nil
        }
    }

    private func stop() {
        recording = false
        if let monitor { NSEvent.removeMonitor(monitor) }
        monitor = nil
    }
}
