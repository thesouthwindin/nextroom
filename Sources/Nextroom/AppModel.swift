import SwiftUI
import Network
import AppKit
import UserNotifications
import ServiceManagement

/// App state. All mutation happens on the main queue (Network callbacks are scheduled on .main).
@Observable
final class AppModel {
    static let shared = AppModel()

    // Persisted on this Mac
    @ObservationIgnored let defaults: UserDefaults
    @ObservationIgnored let installID: String
    var profile: Profile? { didSet { saveProfile() } }
    var wantsOnline: Bool { didSet { defaults.set(wantsOnline, forKey: "wantsOnline") } }
    var soundsOn: Bool { didSet { defaults.set(soundsOn, forKey: "soundsOn") } }
    var hideDockWhenClosed: Bool { didSet { defaults.set(hideDockWhenClosed, forKey: "hideDockWhenClosed"); updateDockIcon() } }
    /// What this Mac calls the shared group chat, e.g. "Studio". Local to this Mac.
    var spaceName: String { didSet { defaults.set(spaceName, forKey: "spaceName") } }
    var miniChatOn: Bool { didSet { defaults.set(miniChatOn, forKey: "miniChatOn") } }
    /// install ID -> SHA-256 of the peer's public key, pinned on first contact.
    @ObservationIgnored var pins: [String: String] { didSet { defaults.set(pins, forKey: "pins") } }
    @ObservationIgnored var identity: SecIdentity?
    var identityFailed = false
    var pinConflict: PinConflict?

    // Session state: RAM only, cleared at session end
    var online = false
    var localNetworkDenied = false
    var selection: Conv? = .flat
    var messages: [Conv: [ChatMessage]] = [:]
    var unread: [Conv: Int] = [:]
    var drafts: [Conv: String] = [:]
    var known: [String: Peer] = [:]
    var links: [String: Link] = [:]
    /// Who is typing where (install ID -> last typing frame), cleared after a few seconds or by their message.
    var typingNow: [Conv: [String: Date]] = [:]
    var editingProfile = false
    var notificationStatus: UNAuthorizationStatus = .notDetermined
    var loginItemStatus: SMAppService.Status = SMAppService.mainApp.status

    @ObservationIgnored var sessionID = ""
    @ObservationIgnored var pending: [ObjectIdentifier: Link] = [:]
    @ObservationIgnored var listener: NWListener?
    @ObservationIgnored var browser: NWBrowser?
    @ObservationIgnored var heartbeat: Timer?
    @ObservationIgnored var listed: [String: NWEndpoint] = [:]
    @ObservationIgnored var backoff: [String: (attempts: Int, next: Date)] = [:]
    @ObservationIgnored var seen: Set<UUID> = []
    /// Incoming messages not yet on screen: their read receipts go out when the conversation is viewed.
    @ObservationIgnored var unreadIDs: [Conv: [(peer: String, id: UUID)]] = [:]
    @ObservationIgnored var lastTypingSent: [Conv: Date] = [:]
    @ObservationIgnored var previewScope: URL?
    @ObservationIgnored var pathMonitor: NWPathMonitor?
    @ObservationIgnored var pathUp = true
    /// Set by an always-present view (the menu bar label) so the model can open scenes by ID.
    @ObservationIgnored var openWindowByID: ((String) -> Void)? {
        didSet { if let id = pendingWindow, let open = openWindowByID { pendingWindow = nil; open(id) } }
    }
    @ObservationIgnored var pendingWindow: String?

    // Files: the send draft and offers. Offers end with the session until resumable jobs land (milestone 6).
    var sendDraft = SendDraft()
    var outgoing: [OutgoingOffer] = []
    var incoming: [IncomingOffer] = []
    var destinationName = "Downloads"
    var jobs: [UUID: TransferJob] = [:]
    @ObservationIgnored var engines: [UUID: TransferEngine] = [:] { didSet { holdAwakeForTransfers() } }
    @ObservationIgnored var transferActivity: NSObjectProtocol?
    /// Network speed test results per peer, and the tests in flight.
    var speedTests: [String: SpeedResult] = [:]
    @ObservationIgnored var speedPending: [UUID: (String, Bool)] = [:]
    @ObservationIgnored var speedSinks: [UUID: SpeedSink] = [:]
    /// The conversation shown in the mini chat panel, if it is open.
    var miniConv: Conv?
    /// The call this Mac is in, and which room each peer is in (as seen from here: .flat or .direct(peer)).
    var voice: VoiceState?
    var voiceIn: [String: Conv] = [:]
    @ObservationIgnored var voiceEngine: VoiceEngine?
    /// This Mac's profile photo (small JPEG), sent to peers at protocol 3+; theirs are kept in RAM only.
    var photo: Data? {
        didSet {
            defaults.set(photo, forKey: "profile.photo")
            for link in links.values where (link.peer?.version ?? 1) >= 3 { link.send(.avatar(jpeg: photo)) }
        }
    }
    var avatars: [String: Data] = [:]
    @ObservationIgnored let journals: JournalStore

    init() {
        // `--instance B` gives a second copy on one Mac its own identity, for testing.
        let args = CommandLine.arguments
        if let i = args.firstIndex(of: "--instance"), i + 1 < args.count,
           let suite = UserDefaults(suiteName: "nextroom.instance.\(args[i + 1])") {
            defaults = suite
        } else {
            defaults = .standard
        }
        if let id = defaults.string(forKey: "installID") {
            installID = id
        } else {
            installID = UUID().uuidString.lowercased()
            defaults.set(installID, forKey: "installID")
        }
        if let name = defaults.string(forKey: "profile.name") {
            profile = Profile(name: name, color: defaults.integer(forKey: "profile.color"))
        }
        photo = defaults.data(forKey: "profile.photo").flatMap(Avatar.checked)
        wantsOnline = defaults.object(forKey: "wantsOnline") as? Bool ?? false
        soundsOn = defaults.object(forKey: "soundsOn") as? Bool ?? true
        hideDockWhenClosed = defaults.object(forKey: "hideDockWhenClosed") as? Bool ?? true
        miniChatOn = defaults.object(forKey: "miniChatOn") as? Bool ?? true
        spaceName = defaults.string(forKey: "spaceName") ?? ""
        pins = defaults.dictionary(forKey: "pins") as? [String: String] ?? [:]
        destinationName = AppModel.destinationName(defaults)
        journals = JournalStore(installID: installID)
        restoreJobs()
    }

    private func saveProfile() {
        defaults.set(profile?.name, forKey: "profile.name")
        defaults.set(profile?.color, forKey: "profile.color")
    }

    // MARK: Lifecycle

    func launch() {
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            pathUp = path.status == .satisfied
            if pathUp { if wantsOnline && profile != nil { startSession() } }
            else { endSession() } // loss of LAN clears chat
        }
        monitor.start(queue: .main)
        pathMonitor = monitor
        refreshNotificationStatus()
    }

    func goOnline(_ newProfile: Profile? = nil, openAtLogin: Bool? = nil) {
        if let newProfile { profile = Profile(name: Profile.clean(newProfile.name), color: newProfile.color) }
        guard profile != nil else { return }
        if let openAtLogin { setOpenAtLogin(openAtLogin) }
        wantsOnline = true
        selection = .flat
        startSession()
        if !defaults.bool(forKey: "askedNotifications") { requestNotifications() }
    }

    func goOffline() {
        wantsOnline = false
        endSession()
    }

    func suspend() { endSession() }
    func resume() { if wantsOnline && pathUp && profile != nil { startSession() } }

    func updateProfile(_ p: Profile) {
        profile = Profile(name: Profile.clean(p.name), color: p.color)
        for link in links.values { link.send(.profile(name: profile!.name, color: profile!.color)) }
    }

    /// Quit, Go Offline, sleep or loss of LAN: drop links and clear all chat state.
    func endSession() {
        leaveVoice()
        heartbeat?.invalidate(); heartbeat = nil
        listener?.cancel(); listener = nil
        browser?.cancel(); browser = nil
        let all = Array(links.values) + Array(pending.values)
        links = [:]; pending = [:]
        all.forEach { $0.close() }
        listed = [:]; backoff = [:]; seen = []
        messages = [:]; unread = [:]; drafts = [:]; known = [:]; voiceIn = [:]; avatars = [:]
        typingNow = [:]; unreadIDs = [:]; lastTypingSent = [:]
        pauseAllJobs("Paused while offline.")
        MiniChat.close()
        online = false
        UNUserNotificationCenter.current().removeAllDeliveredNotifications()
    }

    func open(_ conv: Conv) {
        selection = conv
        markRead(conv)
        MiniChat.close()
        show("main")
        NSApp.activate()
    }

    // MARK: Settings

    func setOpenAtLogin(_ on: Bool) {
        do {
            if on { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() }
        } catch {
            NSLog("Nextroom: login item change failed: %@", error.localizedDescription)
        }
        loginItemStatus = SMAppService.mainApp.status
    }

    func requestNotifications() {
        defaults.set(true, forKey: "askedNotifications")
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in
            DispatchQueue.main.async { self.refreshNotificationStatus() }
        }
    }

    func refreshNotificationStatus() {
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            DispatchQueue.main.async { self.notificationStatus = settings.authorizationStatus }
        }
    }

    // MARK: Roster

    var onlineCount: Int { links.count }

    func isOnline(_ id: String) -> Bool { links[id] != nil }

    /// Online people plus anyone we have a direct conversation with this session.
    var roster: [Peer] {
        known.values
            .filter { isOnline($0.id) || messages[.direct($0.id)] != nil }
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    var onlinePeers: [Peer] { roster.filter { isOnline($0.id) } }

    /// Self-chosen names can collide; add a short device ID when they do.
    func displayName(_ peer: Peer) -> String {
        known.values.filter { $0.name == peer.name }.count > 1 ? "\(peer.name) · \(peer.shortID)" : peer.name
    }

    func title(_ conv: Conv) -> String {
        switch conv {
        case .flat: spaceName.trimmingCharacters(in: .whitespaces).isEmpty ? "Everyone" : spaceName
        case .direct(let id): known[id].map(displayName) ?? "Direct message"
        }
    }

    var mainWindowShowingChat: Bool {
        NSApp.isActive && NSApp.windows.contains {
            $0.identifier?.rawValue.hasPrefix("main") == true && $0.isKeyWindow && $0.isVisible && !$0.isMiniaturized
        }
    }

    var mainWindowVisible: Bool {
        NSApp.windows.contains { $0.identifier?.rawValue.hasPrefix("main") == true && $0.isVisible && !$0.isMiniaturized }
    }

    /// Received files in a folder the user chose need its security scope for Quick Look; Downloads needs nothing.
    /// shortcut: the scope stays open for the rest of the run; fine for one folder, revisit if the folder changes often.
    func previewable(_ url: URL) -> URL {
        if previewScope == nil, let data = defaults.data(forKey: "destination.bookmark") {
            var stale = false
            if let folder = try? URL(resolvingBookmarkData: data, options: .withSecurityScope, relativeTo: nil, bookmarkDataIsStale: &stale),
               folder.startAccessingSecurityScopedResource() { previewScope = folder }
        }
        return url
    }

    func markRead(_ conv: Conv) {
        unread[conv] = nil
        guard let pendingIDs = unreadIDs.removeValue(forKey: conv) else { return }
        sendRead(Dictionary(grouping: pendingIDs, by: \.peer).mapValues { $0.map(\.id) })
    }

    /// Without this, a Nextroom with no window open gets App Nap: throttled CPU and disk I/O
    /// slow transfers to a crawl. Held while any transfer connection is running.
    func holdAwakeForTransfers() {
        if engines.isEmpty, let activity = transferActivity {
            ProcessInfo.processInfo.endActivity(activity)
            transferActivity = nil
        } else if !engines.isEmpty, transferActivity == nil {
            transferActivity = ProcessInfo.processInfo.beginActivity(options: .userInitiated, reason: "Transferring files")
        }
    }

    /// Dock icon only while a regular window is open, when the user chose that.
    func updateDockIcon() {
        let windowOpen = NSApp.windows.contains {
            !($0 is NSPanel) && $0.styleMask.contains(.titled) && ($0.isVisible || $0.isMiniaturized)
        }
        let policy: NSApplication.ActivationPolicy = windowOpen || !hideDockWhenClosed ? .regular : .accessory
        if NSApp.activationPolicy() != policy { NSApp.setActivationPolicy(policy) }
    }
}
