import SwiftUI
import AppKit

struct ChatView: View {
    @Environment(AppModel.self) private var model
    let conv: Conv
    @FocusState private var composerFocused: Bool

    private var peerID: String? { if case .direct(let id) = conv { id } else { nil } }

    private var subtitle: String {
        if let peerID { return model.isOnline(peerID) ? "Direct message" : "Offline" }
        return model.onlineCount == 0 ? "Just you" : "\(model.onlineCount + 1) online"
    }

    var body: some View {
        VStack(spacing: 0) {
            Divider() // toolbar shares the chat colour and has no edge effect, so mark its edge
            VoiceBar(conv: conv).padding(.horizontal, 12).padding(.top, 6)
            if model.localNetworkDenied {
                DeniedView()
            } else {
                Transcript(conv: conv).overlay {
                    if conv == .flat && model.links.isEmpty && (model.messages[.flat] ?? []).isEmpty {
                        ContentUnavailableView("You’re the first one here", systemImage: "wifi",
                                               description: Text("Open Nextroom on another Mac on the same network."))
                    }
                }
            }
            if let peerID, let result = model.speedTests[peerID] { SpeedLine(peerID: peerID, result: result) }
            Composer(conv: conv, focused: $composerFocused)
        }
        .background(Palette.chat)
        .toolbar {
            if model.voice?.conv != conv {
                ToolbarItem {
                    Button { model.joinVoice(conv) } label: { Image(systemName: peerID == nil ? "waveform" : "phone") }
                        .disabled(!model.canVoice(conv))
                        .help(peerID == nil ? "Join Voice" : "Call")
                        .accessibilityLabel(peerID == nil ? "Join Voice" : "Call")
                }
                .sharedBackgroundVisibility(.hidden)
            }
            if model.voice?.conv != conv || model.voice?.casting == false {
                ToolbarItem {
                    Button { model.broadcast(conv) } label: { Image(systemName: "megaphone") }
                        .disabled(!model.canVoice(conv))
                        .help("Broadcast: talk now, they hear you without answering")
                        .accessibilityLabel("Broadcast")
                }
                .sharedBackgroundVisibility(.hidden)
            }
            if let peerID {
                ToolbarItem {
                    Button { model.testSpeed(with: peerID) } label: { Image(systemName: "speedometer") }
                        .disabled(!model.isOnline(peerID) || model.speedTests[peerID]?.running == true)
                        .help("Test network speed")
                        .accessibilityLabel("Test network speed")
                }
                .sharedBackgroundVisibility(.hidden)
            }
        }
        .toolbarBackground(Palette.chat, for: .windowToolbar)
        .toolbarBackgroundVisibility(.visible, for: .windowToolbar)
        .modifier(SendOnDrop(peerID: peerID))
        .navigationTitle(model.title(conv))
        .navigationSubtitle(subtitle)
        .onAppear {
            model.markRead(conv)
            composerFocused = true
        }
        .onChange(of: model.messages[conv]?.count) { if model.mainWindowShowingChat { model.markRead(conv) } }
    }
}

struct SpeedLine: View {
    @Environment(AppModel.self) private var model
    let peerID: String
    let result: SpeedResult

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: "speedometer").foregroundStyle(Palette.accent).accessibilityHidden(true)
            Text("Through router: \(result.network ?? "testing…")   Direct: \(result.direct ?? (result.network == nil ? "waiting" : "testing…"))")
            Spacer()
            if result.running { ProgressView().controlSize(.small) }
            else { Button { model.speedTests[peerID] = nil } label: { Image(systemName: "xmark") }.buttonStyle(.borderless)
                .accessibilityLabel("Dismiss speed test") }
        }
        .font(.system(size: 11))
        .foregroundStyle(.secondary)
        .padding(.horizontal, 16)
        .padding(.top, 6)
        .accessibilityElement(children: .combine)
    }
}

/// Dropping files on a direct chat offers them to that person straight away.
struct SendOnDrop: ViewModifier {
    @Environment(AppModel.self) private var model
    let peerID: String?
    @State private var targeted = false

    func body(content: Content) -> some View {
        content
            .overlay {
                if targeted {
                    RoundedRectangle(cornerRadius: 12).strokeBorder(Palette.accent, lineWidth: 2)
                        .background(Palette.accent.opacity(0.08)).padding(4).allowsHitTesting(false)
                }
            }
            .dropDestination(for: URL.self) { urls, _ in
                guard let peerID, model.isOnline(peerID), !urls.isEmpty else { return false }
                model.sendNow(urls, to: peerID)
                return true
            } isTargeted: { targeted = $0 && peerID.map(model.isOnline) == true }
    }
}

/// Messages and, in a direct chat, that person's file transfers, in time order.
enum TranscriptItem: Identifiable {
    case message(ChatMessage)
    case incoming(IncomingOffer)
    case outgoing(OutgoingOffer)

    var id: UUID {
        switch self {
        case .message(let m): m.id
        case .incoming(let o): o.id
        case .outgoing(let o): o.id
        }
    }

    var date: Date {
        switch self {
        case .message(let m): m.date
        case .incoming(let o): o.date
        case .outgoing(let o): o.date
        }
    }

    var message: ChatMessage? { if case .message(let m) = self { m } else { nil } }
}

extension AppModel {
    func transcript(_ conv: Conv) -> [TranscriptItem] {
        var items = (messages[conv] ?? []).map(TranscriptItem.message)
        if case .direct(let id) = conv {
            items += incoming.filter { $0.peerID == id }.map(TranscriptItem.incoming)
            items += outgoing.filter { $0.peerID == id }.map(TranscriptItem.outgoing)
            items.sort { $0.date < $1.date }
        }
        return items
    }
}

struct Transcript: View {
    @Environment(AppModel.self) private var model
    let conv: Conv
    var padding: CGFloat = 16

    var body: some View {
        let items = model.transcript(conv)
        let lastOutgoing = items.last(where: { $0.message?.outgoing == true })?.id
        ScrollView {
            // Not Lazy: estimated row heights + bottom anchor made layout loop forever (~55% CPU idle).
            // shortcut: lays out the whole history; switch to paging if chats reach thousands of messages.
            VStack(alignment: .leading, spacing: 6) {
                ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
                    switch item {
                    case .message(let message):
                        let previous = index > 0 ? items[index - 1].message : nil
                        let showSender = conv == .flat && !message.outgoing && previous?.senderID != message.senderID
                        Bubble(message: message, showSender: showSender,
                               showStatus: message.id == lastOutgoing || (message.settled && !message.fullyDelivered))
                    case .incoming(let offer): IncomingCard(offer: offer)
                    case .outgoing(let offer): OutgoingCard(offer: offer)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading) // VStack hugs its content; LazyVStack filled the width
            .padding(padding)
        }
        .defaultScrollAnchor(.bottom)
        .scrollEdgeEffectHidden(true, for: .top)
    }
}

struct Bubble: View {
    @Environment(AppModel.self) private var model
    @Environment(\.colorSchemeContrast) private var contrast
    let message: ChatMessage
    let showSender: Bool
    let showStatus: Bool

    var body: some View {
        let canRetry = message.settled && !message.fullyDelivered && !model.retryTargets(message).isEmpty
        HStack(alignment: .top, spacing: 8) {
            if message.outgoing { Spacer(minLength: 40) }
            if showSender {
                AvatarView(name: message.senderName, color: message.senderColor, id: message.senderID, size: 26).padding(.top, 16)
            } else if !message.outgoing && message.conv == .flat {
                Color.clear.frame(width: 26, height: 1)
            }
            VStack(alignment: message.outgoing ? .trailing : .leading, spacing: 3) {
                if showSender {
                    Text(message.senderName).font(.system(size: 11, weight: .medium)).foregroundStyle(.secondary)
                }
                Text(message.body)
                    .font(.system(size: 13))
                    .textSelection(.enabled)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(message.outgoing ? Palette.outgoing : Palette.incoming,
                                in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay {
                        if contrast == .increased {
                            RoundedRectangle(cornerRadius: 14, style: .continuous).stroke(.white.opacity(0.6))
                        }
                    }
                if showStatus, let status = message.statusText {
                    HStack(spacing: 6) {
                        Text(status)
                        if canRetry { Button("Retry") { model.retry(message) }.buttonStyle(.link) }
                    }
                    .font(.system(size: 11))
                    .foregroundStyle(.secondary)
                }
            }
            if !message.outgoing { Spacer(minLength: 40) }
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel("\(message.outgoing ? "You" : message.senderName): \(message.body)\(message.statusText.map { ", \($0)" } ?? "")")
        .accessibilityActions {
            if canRetry { Button("Retry") { model.retry(message) } }
        }
    }
}

struct Composer: View {
    @Environment(AppModel.self) private var model
    let conv: Conv
    var focused: FocusState<Bool>.Binding

    var body: some View {
        let canSend = model.canSend(to: conv)
        let draft = model.drafts[conv] ?? ""
        let hasText = !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        HStack(alignment: .bottom, spacing: 8) {
            if case .direct(let id) = conv {
                Button { model.chooseAndSend(to: id) } label: {
                    Image(systemName: "plus.circle.fill").font(.system(size: 22))
                }
                .buttonStyle(.plain)
                .foregroundStyle(.secondary)
                .disabled(!canSend)
                .accessibilityLabel("Send files to \(model.known[id]?.name ?? "this person")")
            }
            TextField(placeholder(canSend), text: Binding(get: { model.drafts[conv] ?? "" },
                                                          set: { model.drafts[conv] = $0 }),
                      axis: .vertical)
                .textFieldStyle(.plain)
                .font(.system(size: 13))
                .lineLimit(1...6)
                .focused(focused)
                .onKeyPress(.return, phases: .down) { press in handleReturn(press) }
                .onSubmit { send() } // fallback when the key press goes straight to the field editor
                .dropDestination(for: URL.self) { urls, _ in
                    guard case .direct(let id) = conv, urls.allSatisfy(\.isFileURL) else { return false }
                    model.sendNow(urls, to: id)
                    return true
                }
                .padding(.vertical, 4)
            Button { send() } label: {
                Image(systemName: "arrow.up.circle.fill").font(.system(size: 22))
            }
            .buttonStyle(.plain)
            .foregroundStyle(canSend && hasText ? Palette.accent : Color.secondary)
            .disabled(!canSend || !hasText)
            .accessibilityLabel("Send")
        }
        .padding(.leading, 14)
        .padding(.trailing, 6)
        .padding(.vertical, 6)
        .background(Palette.incoming, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).stroke(.white.opacity(0.08)))
        .padding(12)
    }

    private func placeholder(_ canSend: Bool) -> String {
        if case .direct(let id) = conv, let peer = model.known[id] {
            return canSend ? "Message \(peer.name)" : "\(peer.name) is offline"
        }
        return canSend ? "Message \(model.title(.flat))" : "Waiting for someone to join"
    }

    private func send() {
        guard model.canSend(to: conv) else { return }
        model.send(model.drafts[conv] ?? "", to: conv)
    }

    /// Return sends, Shift-Return adds a line; leave Return alone while an input method is composing.
    private func handleReturn(_ press: KeyPress) -> KeyPress.Result {
        let editor = NSApp.keyWindow?.firstResponder as? NSTextView
        if editor?.hasMarkedText() == true { return .ignored }
        if press.modifiers.contains(.shift) {
            editor?.insertNewlineIgnoringFieldEditor(nil)
            return .handled
        }
        send()
        return .handled
    }
}

struct DeniedView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        ContentUnavailableView {
            Label("Allow local network access", systemImage: "network.slash")
        } description: {
            Text("Turn on Nextroom under Privacy & Security › Local Network in System Settings.")
        } actions: {
            Button("Open System Settings") {
                NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_LocalNetwork")!)
            }
            Button("Retry") { model.retryNetwork() }.buttonStyle(.borderedProminent)
        }
    }
}
