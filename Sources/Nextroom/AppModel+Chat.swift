import AppKit
import UserNotifications

enum Sounds {
    private static let players: [String: NSSound] = Dictionary(uniqueKeysWithValues:
        ["chat-received", "message-sent", "notification", "typing"].compactMap { name in
            Bundle.main.url(forResource: name, withExtension: "wav")
                .flatMap { NSSound(contentsOf: $0, byReference: true) }
                .map { (name, $0) }
        })

    static func play(_ name: String) {
        guard let sound = players[name] else { return }
        sound.stop()
        sound.play()
    }
}

extension AppModel {
    func canSend(to conv: Conv) -> Bool {
        switch conv {
        case .flat: !links.isEmpty
        case .direct(let id): isOnline(id)
        }
    }

    func send(_ text: String, to conv: Conv) {
        let body = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard online, let profile, !body.isEmpty, body.utf8.count <= Wire.maxText else { return }
        // Snapshot the recipients connected right now.
        let targets: [Link] = switch conv {
        case .flat: Array(links.values)
        case .direct(let id): links[id].map { [$0] } ?? []
        }
        guard !targets.isEmpty else { return }

        var message = ChatMessage(id: UUID(), conv: conv, senderID: installID, senderName: profile.name,
                                  senderColor: profile.color, body: body, outgoing: true)
        for link in targets { if let p = link.peer { message.recipients[p.id] = p.sessionID } }
        messages[conv, default: []].append(message)
        seen.insert(message.id)
        transmit(message, to: targets)
        drafts[conv] = nil
        lastTypingSent[conv] = nil
        markRead(conv) // replying reads the conversation
        if soundsOn { Sounds.play("message-sent") }
    }

    /// Offer Retry for unconfirmed recipients whose session still matches. Reuses the original UUID.
    func retryTargets(_ message: ChatMessage) -> [Link] {
        message.recipients.compactMap { id, session in
            guard !message.acked.contains(id), let link = links[id], link.peer?.sessionID == session else { return nil }
            return link
        }
    }

    func retry(_ message: ChatMessage) {
        let targets = retryTargets(message)
        guard !targets.isEmpty else { return }
        update(message.id, in: message.conv) { $0.settled = false }
        transmit(message, to: targets) // silent: retries play no cue
    }

    private func transmit(_ message: ChatMessage, to targets: [Link]) {
        for link in targets {
            guard let peer = link.peer else { continue }
            let dest = message.conv == .flat ? "flat" : peer.id
            link.send(.msg(id: message.id, dest: dest, session: peer.sessionID, body: message.body))
        }
        let session = sessionID
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in
            guard let self, self.sessionID == session else { return }
            self.update(message.id, in: message.conv) { $0.settled = true }
        }
    }

    private func update(_ id: UUID, in conv: Conv, _ change: (inout ChatMessage) -> Void) {
        guard let i = messages[conv]?.firstIndex(where: { $0.id == id }) else { return }
        change(&messages[conv]![i])
    }

    func acked(_ id: UUID, by peerID: String) {
        for conv in messages.keys {
            if let i = messages[conv]?.firstIndex(where: { $0.id == id && $0.outgoing }),
               messages[conv]![i].recipients[peerID] != nil {
                if messages[conv]![i].acked.insert(peerID).inserted {
                    let ms = Date().timeIntervalSince(messages[conv]![i].date) * 1000
                    Metrics.log.notice("chat-ack ms=\(ms, format: .fixed(precision: 1), privacy: .public)")
                }
                return
            }
        }
    }

    func incoming(id: UUID, dest: String, session: String, body: String, from peer: Peer, on link: Link) {
        // Validate the destination on the authenticated link; reject retries to an expired session.
        guard session == sessionID, body.utf8.count <= Wire.maxText, !body.isEmpty else { return }
        let conv: Conv
        if dest == "flat" { conv = .flat }
        else if dest == installID { conv = .direct(peer.id) }
        else { return }

        link.send(.ack(id: id))
        guard seen.insert(id).inserted else { return } // duplicate: ACK again, show once

        messages[conv, default: []].append(ChatMessage(id: id, conv: conv, senderID: peer.id, senderName: peer.name,
                                                       senderColor: peer.color, body: body, outgoing: false))
        typingNow[conv]?[peer.id] = nil
        if onScreen(conv) { sendRead([peer.id: [id]]) } else { unreadIDs[conv, default: []].append((peer.id, id)) }
        arrived(in: conv, title: "New message in Nextroom", id: id)
    }

    /// The conversation is in front of the user: the main window's chat, or the mini chat they clicked into.
    func onScreen(_ conv: Conv) -> Bool { (selection == conv && mainWindowShowingChat) || MiniChat.isKey(showing: conv) }

    /// Read receipts, only to peers that understand them (older builds close the link on unknown frames).
    func sendRead(_ byPeer: [String: [UUID]]) {
        for (peerID, ids) in byPeer {
            guard let link = links[peerID], (link.peer?.version ?? 0) >= 4 else { continue }
            for start in stride(from: 0, to: ids.count, by: Wire.maxReadIDs) {
                link.send(.read(ids: Array(ids[start..<min(start + Wire.maxReadIDs, ids.count)])))
            }
        }
    }

    func readBy(_ peerID: String, ids: [UUID]) {
        let wanted = Set(ids)
        for conv in messages.keys {
            for i in messages[conv]!.indices where messages[conv]![i].outgoing && wanted.contains(messages[conv]![i].id)
                && messages[conv]![i].recipients[peerID] != nil {
                messages[conv]![i].read.insert(peerID)
                messages[conv]![i].acked.insert(peerID) // a read implies delivered, even if the ACK was lost
            }
        }
    }

    /// The draft changed: tell the others, at most every 3 seconds.
    func userTyped(in conv: Conv) {
        let now = Date()
        guard online, (drafts[conv] ?? "").contains(where: { !$0.isWhitespace }),
              now.timeIntervalSince(lastTypingSent[conv] ?? .distantPast) > 3 else { return }
        lastTypingSent[conv] = now
        let targets: [Link] = switch conv {
        case .flat: Array(links.values)
        case .direct(let id): links[id].map { [$0] } ?? []
        }
        for link in targets where (link.peer?.version ?? 0) >= 4 {
            guard let peer = link.peer else { continue }
            link.send(.typing(dest: conv == .flat ? "flat" : peer.id))
        }
    }

    func typing(dest: String, from peer: Peer) {
        let conv: Conv
        if dest == "flat" { conv = .flat } else if dest == installID { conv = .direct(peer.id) } else { return }
        let now = Date()
        let started = typingNow[conv]?[peer.id] == nil
        typingNow[conv, default: [:]][peer.id] = now
        if started && soundsOn && onScreen(conv) { Sounds.play("typing") }
        // Lapses 5 s after the last frame (the sender repeats every 3 s while typing).
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) { [weak self] in
            if self?.typingNow[conv]?[peer.id] == now { self?.typingNow[conv]?[peer.id] = nil }
        }
    }

    /// "Mira is typing…", "Mira and Theo are typing…", or nil.
    func typingText(_ conv: Conv) -> String? {
        let names = (typingNow[conv] ?? [:]).keys.compactMap { known[$0]?.name }.sorted()
        switch names.count {
        case 0: return nil
        case 1: return "\(names[0]) is typing…"
        case 2: return "\(names[0]) and \(names[1]) are typing…"
        default: return "\(names.count) people are typing…"
        }
    }

    /// One event, one cue: a message or file offer in `conv`. Pops the mini chat when the
    /// conversation isn't on screen; the system notice is the fallback when that's off.
    func arrived(in conv: Conv, title: String, id: UUID) {
        if onScreen(conv) {
            if soundsOn { Sounds.play("chat-received") }
            return
        }
        unread[conv, default: 0] += 1
        if miniChatOn && !mainWindowShowingChat {
            MiniChat.show(conv)
            if soundsOn { Sounds.play("notification") }
        } else {
            notify(title: title, key: conv.key, id: id)
        }
    }

    /// Generic notice: no names, bodies or filenames. The system plays the bundled chime once.
    /// `key` is a conversation key; clicking the notice opens it.
    func notify(title: String, key: String, id: UUID) {
        let content = UNMutableNotificationContent()
        content.title = "Nextroom"
        content.body = title
        content.userInfo = ["conv": key]
        content.sound = soundsOn ? UNNotificationSound(named: UNNotificationSoundName("notification.wav")) : nil
        // macOS 26 leaves the banner's app-icon slot blank for this app, so show the logo as an attachment.
        // The system moves the file into its own store, so each notice gets a fresh copy.
        let url = FileManager.default.temporaryDirectory.appending(path: "\(id.uuidString).png")
        if let png = Self.noticeIcon, (try? png.write(to: url)) != nil,
           let icon = try? UNNotificationAttachment(identifier: "icon", url: url) {
            content.attachments = [icon]
        }
        let request = UNNotificationRequest(identifier: id.uuidString, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
    }

    /// The app icon at 128 px as PNG, for notification attachments.
    static let noticeIcon: Data? = {
        guard let icon = NSApp.applicationIconImage else { return nil }
        let size = NSSize(width: 128, height: 128)
        let small = NSImage(size: size, flipped: false) { icon.draw(in: $0); return true }
        guard let tiff = small.tiffRepresentation else { return nil }
        return NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:])
    }()
}
