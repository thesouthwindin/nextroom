import AppKit
import Network
import UserNotifications

enum TransferEngine {
    case sender(TransferSender)
    case receiver(TransferReceiver)
}

struct SelectionSummary: Equatable {
    var bytes: Int64 = 0
    var entries = 0
    var unreadable = 0
}

struct SendDraft {
    var recipient: String?
    var urls: [URL] = []
    var summary: SelectionSummary?
}

enum OfferState { case waiting, accepted, declined, cancelled }

struct OutgoingOffer: Identifiable {
    let id: UUID
    let peerID: String
    var peerName = ""
    let urls: [URL]
    let names: [String]
    let totalBytes: Int64
    var state: OfferState = .waiting
    var date = Date()
}

struct IncomingOffer: Identifiable {
    let id: UUID
    let peerID: String
    let senderName: String
    let names: [String]
    let itemCount: Int
    let totalBytes: Int64
    var state: OfferState = .waiting
    var date = Date()
}

enum Inventory {
    /// Exact duplicates and items inside another selected folder are dropped; order is kept.
    static func topLevel(_ urls: [URL]) -> [URL] {
        var seen = Set<String>()
        let unique = urls.map(\.standardizedFileURL).filter { seen.insert($0.path).inserted }
        return unique.filter { url in
            !unique.contains { other in other != url && url.path.hasPrefix(other.path.hasSuffix("/") ? other.path : other.path + "/") }
        }
    }

    /// Byte and entry totals. Includes dotfiles, empty folders and package contents; never follows symlinks.
    static func summarize(_ urls: [URL]) -> SelectionSummary {
        var summary = SelectionSummary()
        let keys: Set<URLResourceKey> = [.fileSizeKey, .isDirectoryKey, .isSymbolicLinkKey]
        for url in urls {
            summary.entries += 1
            guard FileManager.default.isReadableFile(atPath: url.path),
                  let values = try? url.resourceValues(forKeys: keys) else { summary.unreadable += 1; continue }
            if values.isSymbolicLink == true { continue }
            guard values.isDirectory == true else { summary.bytes += Int64(values.fileSize ?? 0); continue }
            var unreadable = 0
            let walker = FileManager.default.enumerator(at: url, includingPropertiesForKeys: Array(keys), options: []) { _, _ in
                unreadable += 1
                return true
            }
            while let child = walker?.nextObject() as? URL {
                summary.entries += 1
                if let v = try? child.resourceValues(forKeys: keys), v.isDirectory != true, v.isSymbolicLink != true {
                    summary.bytes += Int64(v.fileSize ?? 0)
                }
            }
            summary.unreadable += unreadable
        }
        return summary
    }

    static func bytes(_ count: Int64) -> String { ByteCountFormatter.string(fromByteCount: count, countStyle: .file) }
}

extension AppModel {
    func show(_ windowID: String) {
        if let open = openWindowByID { open(windowID) } else { pendingWindow = windowID }
    }

    // MARK: Sending

    /// Finder service, roster drops, folder buttons and the chat + button all land here.
    func prepareSend(_ urls: [URL], to recipient: String?) {
        if let recipient { sendDraft.recipient = recipient }
        if !urls.isEmpty { sendDraft.urls = [] }
        addItems(urls)
        show("send")
        NSApp.activate()
    }

    func addItems(_ urls: [URL]) {
        sendDraft.urls = Inventory.topLevel(sendDraft.urls + urls)
        refreshSummary()
    }

    func removeItem(_ url: URL) {
        sendDraft.urls.removeAll { $0 == url }
        refreshSummary()
    }

    private func refreshSummary() {
        let urls = sendDraft.urls
        sendDraft.summary = urls.isEmpty ? SelectionSummary() : nil
        guard !urls.isEmpty else { return }
        Task.detached(priority: .userInitiated) {
            let summary = Inventory.summarize(urls)
            await MainActor.run {
                if self.sendDraft.urls == urls { self.sendDraft.summary = summary }
            }
        }
    }

    func chooseItems(near url: URL? = nil) {
        addItems(pickItems(near: url))
    }

    func pickItems(near url: URL? = nil) -> [URL] {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = true
        panel.treatsFilePackagesAsDirectories = false
        panel.prompt = "Add"
        if let url { panel.directoryURL = url.deletingLastPathComponent() }
        return panel.runModal() == .OK ? panel.urls : []
    }

    var canSendOffer: Bool {
        guard let id = sendDraft.recipient, let summary = sendDraft.summary else { return false }
        return isOnline(id) && !sendDraft.urls.isEmpty && summary.unreadable == 0
    }

    func sendOffer() {
        guard canSendOffer, let id = sendDraft.recipient, let summary = sendDraft.summary else { return }
        offer(sendDraft.urls, summary: summary, to: id)
        sendDraft = SendDraft()
        open(.direct(id)) // the transfer card lives in that chat
    }

    /// Drops and the chat + button: count, then offer straight away. Falls back to the send
    /// window only when something can't be read, so the user sees which.
    /// shortcut: the card appears once counting finishes (a second or two for huge folders); show a
    /// "Counting…" card first if that delay bothers anyone.
    func sendNow(_ urls: [URL], to id: String) {
        let urls = Inventory.topLevel(urls.filter(\.isFileURL))
        guard !urls.isEmpty, isOnline(id) else { return }
        Task.detached(priority: .userInitiated) {
            let summary = Inventory.summarize(urls)
            await MainActor.run {
                guard summary.unreadable == 0 else { return self.prepareSend(urls, to: id) }
                self.offer(urls, summary: summary, to: id)
            }
        }
    }

    func chooseAndSend(to id: String) {
        NSApp.activate()
        let urls = pickItems()
        if !urls.isEmpty { sendNow(urls, to: id) }
    }

    private func offer(_ urls: [URL], summary: SelectionSummary, to id: String) {
        guard let link = links[id] else { return }
        let names = urls.map(\.lastPathComponent)
        let offer = OutgoingOffer(id: UUID(), peerID: id, peerName: known[id]?.name ?? "", urls: urls, names: names, totalBytes: summary.bytes)
        outgoing.append(offer)
        link.send(.offer(id: offer.id, names: Array(names.prefix(Wire.maxOfferNames)).map { String($0.prefix(255)) },
                         itemCount: names.count, totalBytes: summary.bytes))
    }

    func cancelOffer(_ offer: OutgoingOffer) {
        setOutgoing(offer.id) { $0.state = .cancelled }
        links[offer.peerID]?.send(.offerCancel(id: offer.id))
    }

    func setOutgoing(_ id: UUID, _ change: (inout OutgoingOffer) -> Void) {
        if let i = outgoing.firstIndex(where: { $0.id == id }) { change(&outgoing[i]) }
    }

    func setIncoming(_ id: UUID, _ change: (inout IncomingOffer) -> Void) {
        if let i = incoming.firstIndex(where: { $0.id == id }) { change(&incoming[i]) }
    }

    // MARK: Receiving

    func receivedOffer(id: UUID, names: [String], itemCount: Int, totalBytes: Int64, from peer: Peer) {
        guard !names.isEmpty, names.count <= Wire.maxOfferNames, itemCount >= names.count, totalBytes >= 0,
              !incoming.contains(where: { $0.id == id }) else { return }
        incoming.append(IncomingOffer(id: id, peerID: peer.id, senderName: peer.name,
                                      names: names.map { $0.replacingOccurrences(of: "/", with: ":") },
                                      itemCount: itemCount, totalBytes: totalBytes))
        // Test seam for scripted end-to-end runs of a second instance on one Mac.
        if TestSeams.autoAccept, let offer = incoming.last { return accept(offer) }
        arrived(in: .direct(peer.id), title: "Incoming files in Nextroom", id: id)
    }

    func receivedReply(id: UUID, accepted: Bool, port: UInt16?, token: String?, from peerID: String) {
        guard let offer = outgoing.first(where: { $0.id == id && $0.peerID == peerID && $0.state == .waiting }) else { return }
        setOutgoing(id) { $0.state = accepted ? .accepted : .declined }
        guard accepted, let port, let token else { return }
        // Bookmarks let a paused job find the originals again after a relaunch.
        let sources = offer.urls.map {
            (try? $0.bookmarkData(options: .withSecurityScope, includingResourceValuesForKeys: nil, relativeTo: nil))
                ?? (try? $0.bookmarkData()) ?? Data()
        }
        let journal = JobJournal(id: id, role: .send, peerID: peerID, peerName: offer.peerName, names: offer.names,
                                 itemCount: offer.names.count, totalBytes: offer.totalBytes, sources: sources)
        journals.save(journal)
        let job = TransferJob(id: id)
        job.total = offer.totalBytes
        jobs[id] = job
        startSender(journal, port: port, token: token)
        testSeamOfferAccepted(by: peerID)
    }

    func accept(_ offer: IncomingOffer) {
        guard links[offer.peerID] != nil else { return }
        setIncoming(offer.id) { $0.state = .accepted }
        let journal = JobJournal(id: offer.id, role: .receive, peerID: offer.peerID, peerName: offer.senderName,
                                 names: offer.names, itemCount: offer.itemCount, totalBytes: offer.totalBytes,
                                 destination: defaults.data(forKey: "destination.bookmark"))
        journals.save(journal)
        let job = TransferJob(id: offer.id)
        job.total = offer.totalBytes
        jobs[offer.id] = job
        startReceiver(journal, resuming: false)
    }

    func decline(_ offer: IncomingOffer) {
        setIncoming(offer.id) { $0.state = .declined }
        links[offer.peerID]?.send(.offerReply(id: offer.id, accepted: false, port: nil, token: nil))
    }

    /// The user's real Downloads folder (the sandbox container links to it via the downloads entitlement).
    static var downloadsURL: URL {
        FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
            ?? FileManager.default.homeDirectoryForCurrentUser.appending(path: "Downloads")
    }

    /// Lets the user pick another save folder and keeps a security-scoped bookmark to it.
    @discardableResult
    func chooseDestination() -> Bool {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = true
        panel.prompt = "Choose Folder"
        panel.message = "Choose where Nextroom saves files people send you."
        panel.directoryURL = Self.downloadsURL
        guard panel.runModal() == .OK, let url = panel.url,
              let bookmark = try? url.bookmarkData(options: .withSecurityScope, includingResourceValuesForKeys: nil, relativeTo: nil)
        else { return false }
        defaults.set(bookmark, forKey: "destination.bookmark")
        destinationName = url.lastPathComponent
        return true
    }

    static func destinationName(_ defaults: UserDefaults) -> String {
        guard let data = defaults.data(forKey: "destination.bookmark") else { return "Downloads" }
        var stale = false
        return (try? URL(resolvingBookmarkData: data, options: .withSecurityScope, relativeTo: nil, bookmarkDataIsStale: &stale))?.lastPathComponent
            ?? "Downloads"
    }
}
