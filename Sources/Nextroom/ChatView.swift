import SwiftUI
import AppKit
import UniformTypeIdentifiers

struct ChatView: View {
    @Environment(AppModel.self) private var model
    let conv: Conv
    @FocusState private var composerFocused: Bool

    private var peerID: String? { if case .direct(let id) = conv { id } else { nil } }

    private var subtitle: String {
        if let typing = model.typingText(conv) { return typing }
        if let peerID { return model.isOnline(peerID) ? "Direct message" : "Offline" }
        return model.onlineCount == 0 ? "Just you" : "\(model.onlineCount + 1) online"
    }

    var body: some View {
        VStack(spacing: 0) {
            Divider() // toolbar shares the chat colour and has no edge effect, so mark its edge
            CallBars(conv: conv).padding(.horizontal, 12).padding(.top, 6)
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
            .onDrop(of: DropItems.types, isTargeted: Binding(get: { targeted },
                                                              set: { targeted = $0 && peerID.map(model.isOnline) == true })) { providers in
                guard let peerID, model.isOnline(peerID) else { return false }
                DropItems.load(providers) { urls in if !urls.isEmpty { model.sendNow(urls, to: peerID) } }
                return true
            }
    }
}

/// Dropped files as URLs. Files that don't exist yet, like the screenshot thumbnail or a photo from Photos, come as
/// promises or image data: they're saved to a temporary folder first.
enum DropItems {
    static let types: [UTType] = [.fileURL, .image]

    static func load(_ providers: [NSItemProvider], done: @escaping ([URL]) -> Void) {
        let group = DispatchGroup()
        var urls = [URL?](repeating: nil, count: providers.count)
        for (i, provider) in providers.enumerated() {
            group.enter()
            if provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
                _ = provider.loadObject(ofClass: URL.self) { url, _ in
                    DispatchQueue.main.async { urls[i] = url?.isFileURL == true ? url : nil; group.leave() }
                }
            } else if let type = provider.registeredTypeIdentifiers.first(where: { UTType($0)?.conforms(to: .image) == true }) {
                provider.loadFileRepresentation(forTypeIdentifier: type) { file, error in
                    // The file is deleted when this returns: copy it out under the name the source suggested.
                    let copy = file.flatMap { file -> URL? in
                        let folder = FileManager.default.temporaryDirectory.appending(path: "Dropped/\(UUID().uuidString)")
                        let name = provider.suggestedName.map { $0 + (file.pathExtension.isEmpty ? "" : "." + file.pathExtension) }
                            ?? file.lastPathComponent
                        let target = folder.appending(path: name)
                        do {
                            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                            try FileManager.default.copyItem(at: file, to: target)
                            return target
                        } catch { return nil }
                    }
                    if copy == nil { NSLog("Nextroom: drop of %@ failed: %@", type, String(describing: error)) }
                    DispatchQueue.main.async { urls[i] = copy; group.leave() }
                }
            } else {
                NSLog("Nextroom: drop with unsupported types %@", provider.registeredTypeIdentifiers)
                group.leave()
            }
        }
        group.notify(queue: .main) { done(urls.compactMap { $0 }) }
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
        ScrollView {
            // Not Lazy: estimated row heights + bottom anchor made layout loop forever (~55% CPU idle).
            // shortcut: lays out the whole history; switch to paging if chats reach thousands of messages.
            VStack(alignment: .leading, spacing: 2) {
                ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
                    switch item {
                    case .message(let message):
                        let previous = index > 0 ? items[index - 1].message : nil
                        // A run of messages from one sender: only the first gets the tail (and, in the space, the name).
                        let first = previous?.senderID != message.senderID
                        Bubble(message: message, first: first, showSender: first && conv == .flat && !message.outgoing)
                            .padding(.top, first && index > 0 ? 6 : 0)
                    case .incoming(let offer): IncomingCard(offer: offer).padding(.vertical, 4)
                    case .outgoing(let offer): OutgoingCard(offer: offer).padding(.vertical, 4)
                    }
                }
                if let typing = model.typingText(conv) { TypingLine(text: typing).padding(.top, 6) }
            }
            .frame(maxWidth: .infinity, alignment: .leading) // VStack hugs its content; LazyVStack filled the width
            .padding(padding)
        }
        .defaultScrollAnchor(.bottom)
        .scrollEdgeEffectHidden(true, for: .top)
    }
}

/// Three pulsing dots and "Mira is typing…".
struct TypingLine: View {
    let text: String

    var body: some View {
        // Each dot rises and brightens in turn on a smooth wave, like most messengers.
        TimelineView(.animation) { context in
            let t = context.date.timeIntervalSinceReferenceDate
            HStack(spacing: 4) {
                ForEach(0..<3) { i in
                    let wave = max(0, sin((t * 2 * .pi / 1.2) - Double(i) * 0.9))
                    Circle().frame(width: 7, height: 7)
                        .opacity(0.35 + 0.55 * wave)
                        .offset(y: -3 * wave)
                }
            }
            .foregroundStyle(.secondary)
            .padding(.horizontal, 12).padding(.vertical, 10)
            .background(Palette.incoming, in: Capsule())
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(text)
    }
}

/// Rounded bubble; the first of a run gets a tail at its top corner on the sender's side (like most messengers).
struct BubbleShape: Shape {
    let outgoing: Bool
    let tail: Bool
    static let tailWidth: CGFloat = 6
    var radius: CGFloat = 14

    func path(in rect: CGRect) -> Path {
        // The tail's room is always reserved, so bubbles in a run line up whether or not they have one.
        let body = outgoing ? CGRect(x: rect.minX, y: rect.minY, width: rect.width - Self.tailWidth, height: rect.height)
                            : CGRect(x: rect.minX + Self.tailWidth, y: rect.minY, width: rect.width - Self.tailWidth, height: rect.height)
        let r = min(radius, body.height / 2)
        let p = Path(roundedRect: body, cornerRadius: r, style: .continuous)
        guard tail else { return p }
        let edge = outgoing ? body.maxX : body.minX
        let dir: CGFloat = outgoing ? 1 : -1
        var t = Path()
        t.move(to: CGPoint(x: edge - dir * r, y: body.minY))
        t.addLine(to: CGPoint(x: edge + dir * Self.tailWidth, y: body.minY))
        t.addQuadCurve(to: CGPoint(x: edge, y: body.minY + 10), control: CGPoint(x: edge + dir * 1, y: body.minY + 2))
        t.addLine(to: CGPoint(x: edge, y: body.minY + r))
        t.closeSubpath()
        // A union, not addPath: the incoming tail winds the other way and would punch a hole in the body.
        return p.union(t)
    }
}

/// Sent (one tick), delivered (two), read (two, blue); a warning when unconfirmed.
struct Ticks: View {
    let message: ChatMessage
    static let readBlue = Color(red: 0.36, green: 0.74, blue: 1.0)

    var body: some View {
        if message.settled && !message.fullyDelivered {
            Image(systemName: "exclamationmark.circle").foregroundStyle(.orange)
        } else {
            let double = message.fullyDelivered
            HStack(spacing: -6) {
                Image(systemName: "checkmark")
                if double { Image(systemName: "checkmark") }
            }
            .font(.system(size: 9, weight: .bold))
            .foregroundStyle(message.fullyRead ? Self.readBlue : .white.opacity(0.55))
        }
    }
}

struct Bubble: View {
    @Environment(AppModel.self) private var model
    @Environment(\.colorSchemeContrast) private var contrast
    let message: ChatMessage
    let first: Bool
    let showSender: Bool

    private var time: String { message.date.formatted(date: .omitted, time: .shortened) }

    var body: some View {
        let unconfirmed = message.outgoing && message.settled && !message.fullyDelivered
        let canRetry = unconfirmed && !model.retryTargets(message).isEmpty
        let shape = BubbleShape(outgoing: message.outgoing, tail: first)
        HStack(alignment: .top, spacing: 2) {
            if message.outgoing { Spacer(minLength: 60) }
            if showSender {
                AvatarView(name: message.senderName, color: message.senderColor, id: message.senderID, size: 26).padding(.top, 16)
            } else if !message.outgoing && message.conv == .flat {
                Color.clear.frame(width: 26, height: 1)
            }
            VStack(alignment: message.outgoing ? .trailing : .leading, spacing: 3) {
                if showSender {
                    Text(message.senderName).font(.system(size: 11, weight: .medium)).foregroundStyle(.secondary)
                        .padding(.leading, BubbleShape.tailWidth + 4)
                }
                // Invisible copy of the time (and ticks) at the end of the text keeps room for the real one at the bottom right.
                Text("\(message.body)\(Text("  \(time)\(message.outgoing ? " ✓✓" : "")").font(.system(size: 10)).foregroundColor(.clear))")
                    .font(.system(size: 13))
                    .textSelection(.enabled)
                    .padding(.leading, 11 + (message.outgoing ? 0 : BubbleShape.tailWidth))
                    .padding(.trailing, 11 + (message.outgoing ? BubbleShape.tailWidth : 0))
                    .padding(.vertical, 7)
                    .overlay(alignment: .bottomTrailing) {
                        HStack(spacing: 3) {
                            Text(time)
                            if message.outgoing { Ticks(message: message) }
                        }
                        .font(.system(size: 10))
                        .foregroundStyle(.white.opacity(0.55))
                        .padding(.trailing, 9 + (message.outgoing ? BubbleShape.tailWidth : 0))
                        .padding(.bottom, 5)
                    }
                    .background(message.outgoing ? Palette.outgoing : Palette.incoming, in: shape)
                    .overlay { if contrast == .increased { shape.stroke(.white.opacity(0.6)) } }
                    .frame(maxWidth: 480, alignment: message.outgoing ? .trailing : .leading)
                if unconfirmed, let status = message.statusText {
                    HStack(spacing: 6) {
                        Text(status)
                        if canRetry { Button("Retry") { model.retry(message) }.buttonStyle(.link) }
                    }
                    .font(.system(size: 11))
                    .foregroundStyle(.secondary)
                    .padding(.trailing, BubbleShape.tailWidth)
                }
            }
            if !message.outgoing { Spacer(minLength: 60) }
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel("\(message.outgoing ? "You" : message.senderName): \(message.body), \(time)\(message.statusText.map { ", \($0)" } ?? "")")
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
                                                          set: { model.drafts[conv] = $0; model.userTyped(in: conv) }),
                      axis: .vertical)
                .textFieldStyle(.plain)
                .font(.system(size: 13))
                .lineLimit(1...6)
                .focused(focused)
                .onKeyPress(.return, phases: .down) { press in handleReturn(press) }
                .onSubmit { send() } // fallback when the key press goes straight to the field editor
                .onDrop(of: DropItems.types, isTargeted: nil) { providers in
                    guard case .direct(let id) = conv else { return false }
                    DropItems.load(providers) { urls in if !urls.isEmpty { model.sendNow(urls, to: id) } }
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
