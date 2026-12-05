import SwiftUI
import ServiceManagement

struct MenuBarLabel: View {
    @Environment(AppModel.self) private var model
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        let count = model.onlineCount
        Group {
            if let icon = MenuBarIcon.image(online: count > 0) { Image(nsImage: icon) }
            else { Image(systemName: count > 0 ? "bubble.left.and.bubble.right.fill" : "bubble.left.and.bubble.right") }
        }
        .accessibilityLabel(count == 0 ? "Nextroom, nobody online" : "Nextroom, \(count) online")
        .onAppear {
            model.openWindowByID = { openWindow(id: $0) }
            DispatchQueue.main.async { StatusDrop.shared.install() }
        }
    }
}

/// The Nextroom mark drawn by Resources/make-icon.swift, in the menu bar's text colour, with a
/// green dot while anyone is online.
enum MenuBarIcon {
    private static let glyph: NSImage? = Bundle.main.url(forResource: "MenuBarIcon", withExtension: "png").flatMap(NSImage.init(contentsOf:))
    private static let images: [Bool: NSImage] = [true, false].reduce(into: [:]) { images, online in
        guard let glyph else { return }
        let image = NSImage(size: NSSize(width: 20, height: 18), flipped: false) { rect in
            // Redrawn per appearance, so the colour follows a light or dark menu bar.
            let mark = NSRect(x: 0, y: 0, width: 18, height: 18)
            glyph.draw(in: mark)
            // Solid like the system's own menu bar icons (labelColor is slightly translucent).
            let dark = NSAppearance.currentDrawing().bestMatch(from: [.darkAqua, .aqua]) == .darkAqua
            (dark ? NSColor.white : NSColor.black).set()
            mark.fill(using: .sourceAtop)
            if online {
                let dot = NSRect(x: rect.maxX - 8, y: 0, width: 7, height: 7)
                NSGraphicsContext.current?.compositingOperation = .clear
                NSBezierPath(ovalIn: dot.insetBy(dx: -1.5, dy: -1.5)).fill() // gap so the dot reads on the glyph
                NSGraphicsContext.current?.compositingOperation = .sourceOver
                NSColor(Palette.online).setFill()
                NSBezierPath(ovalIn: dot).fill()
            }
            return true
        }
        image.isTemplate = false
        images[online] = image
    }
    static func image(online: Bool) -> NSImage? { images[online] }
}

/// Files dropped on the menu bar icon: straight to the only person online, else the send window.
/// The status item's window forwards drag-destination calls to its delegate.
final class StatusDrop: NSObject, NSWindowDelegate {
    static let shared = StatusDrop()
    private weak var window: NSWindow?

    func install() {
        guard window == nil, let w = NSApp.windows.first(where: { $0.className.contains("StatusBarWindow") }) else { return }
        w.registerForDraggedTypes([.fileURL])
        if w.delegate == nil { w.delegate = self }
        window = w
    }

    private func urls(_ info: NSDraggingInfo) -> [URL] {
        info.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
    }

    func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        urls(sender).isEmpty || !AppModel.shared.online ? [] : .copy
    }

    func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        let model = AppModel.shared, dropped = urls(sender)
        guard !dropped.isEmpty, model.online else { return false }
        let people = model.onlinePeers
        if people.count == 1 { model.sendNow(dropped, to: people[0].id) } else { model.prepareSend(dropped, to: nil) }
        return true
    }
}

struct MenuBarView: View {
    @Environment(AppModel.self) private var model
    @State private var query = ""

    private var people: [Peer] {
        let online = model.onlinePeers
        return query.isEmpty ? online : online.filter { $0.name.localizedCaseInsensitiveContains(query) }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Image(systemName: "bubble.left.and.bubble.right.fill").foregroundStyle(Palette.accent).accessibilityHidden(true)
                Text("Nextroom").font(.headline)
                Spacer()
                Menu {
                    SettingsLink { Text("Settings…") }
                    Button("Check for Updates…") { Updates.check() }
                    if model.online {
                        Button("Go Offline") { model.goOffline() }
                    } else if model.profile != nil {
                        Button("Go Online") { model.goOnline() }
                    }
                    Divider()
                    Button("Quit Nextroom") { NSApp.terminate(nil) }
                } label: { Image(systemName: "ellipsis") }
                .menuStyle(.borderlessButton)
                .menuIndicator(.hidden)
                .fixedSize()
                .accessibilityLabel("More")
            }

            if !model.online {
                Text(model.profile == nil ? "Set up your profile to join." : "You’re offline.")
                    .foregroundStyle(.secondary)
                Button(model.profile == nil ? "Open Nextroom" : "Go Online") {
                    if model.profile == nil { model.open(.flat) } else { model.goOnline() }
                }
                .buttonStyle(.borderedProminent)
            } else {
                TextField("Find a person", text: $query).textFieldStyle(.roundedBorder)
                HStack {
                    Text("People online")
                    Spacer()
                    Text("\(model.onlineCount)")
                }
                .font(.caption)
                .foregroundStyle(.secondary)
                .accessibilityElement(children: .combine)

                if people.isEmpty {
                    Text(query.isEmpty ? "Nobody online yet" : "No matches").foregroundStyle(.secondary)
                }
                ForEach(people) { peer in
                    let unread = model.unread[.direct(peer.id)] ?? 0
                    HStack {
                    Button { model.open(.direct(peer.id)) } label: {
                        HStack(spacing: 8) {
                            AvatarView(name: peer.name, color: peer.color, id: peer.id, size: 26, online: true)
                            Text(model.displayName(peer))
                            PlatformMark(peer: peer)
                            if unread > 0 {
                                Text("\(unread)").font(.caption2.bold()).padding(.horizontal, 6).padding(.vertical, 2)
                                    .background(Palette.accent.opacity(0.8), in: Capsule())
                            }
                            Spacer()
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Chat with \(model.displayName(peer))\(unread > 0 ? ", \(unread) unread" : "")")
                    Button { MiniChat.show(.direct(peer.id)) } label: { Image(systemName: "bubble.left") }
                        .buttonStyle(.borderless)
                        .help("Open mini chat")
                        .accessibilityLabel("Mini chat with \(model.displayName(peer))")
                    Button { model.chooseAndSend(to: peer.id) } label: { Image(systemName: "paperclip") }
                        .buttonStyle(.borderless)
                        .help("Send files")
                        .accessibilityLabel("Send files to \(model.displayName(peer))")
                    }
                    .dropDestination(for: URL.self) { urls, _ in
                        model.sendNow(urls, to: peer.id)
                        return !urls.isEmpty
                    }
                }
                if model.voice != nil || !model.ringing.isEmpty {
                    Divider()
                    if let conv = model.voice?.conv { VoiceBar(conv: conv, showTitle: true) }
                    ForEach(model.ringing) { VoiceBar(conv: .direct($0.id), showTitle: true) }
                }
                Divider()
                if model.voice?.casting != true {
                    Button("Broadcast to \(model.title(.flat))") { model.broadcast(.flat) }.buttonStyle(.plain)
                        .disabled(!model.canVoice(.flat))
                }
                Button("Open \(model.title(.flat))") { model.open(.flat) }.buttonStyle(.plain)
            }
        }
        .padding(14)
        .frame(width: 280)
    }
}

struct SettingsView: View {
    @Environment(AppModel.self) private var model
    @State private var autoUpdate = Updates.updater.automaticallyChecksForUpdates

    var body: some View {
        @Bindable var model = model
        Form {
            TextField("Space name", text: $model.spaceName, prompt: Text("Everyone"))
            Toggle("Message Sounds", isOn: $model.soundsOn)
            Toggle("Show mini chat for new messages", isOn: $model.miniChatOn)
            Toggle("Hide Dock icon when closed", isOn: $model.hideDockWhenClosed)
            MicrophonePicker()
            LabeledContent("Voice mute shortcut") { ShortcutRecorder() }
            Toggle("Check for updates automatically", isOn: $autoUpdate)
                .onChange(of: autoUpdate) { Updates.updater.automaticallyChecksForUpdates = autoUpdate }
            LabeledContent("Version \(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "")") {
                Button("Check for Updates…") { Updates.check() }
            }
            Toggle("Open at login", isOn: Binding(get: { model.loginItemStatus != .notRegistered && model.loginItemStatus != .notFound },
                                                  set: { model.setOpenAtLogin($0) }))
            if model.loginItemStatus == .requiresApproval {
                HStack {
                    Text("Approve Nextroom in Login Items.").foregroundStyle(.secondary)
                    Button("Open Login Items") { SMAppService.openSystemSettingsLoginItems() }
                }
            }
            LabeledContent("Notifications") {
                switch model.notificationStatus {
                case .notDetermined: Button("Enable Notifications") { model.requestNotifications() }
                case .denied: Text("Off in System Settings › Notifications").foregroundStyle(.secondary)
                default: Text("On").foregroundStyle(.secondary)
                }
            }
        }
        .formStyle(.grouped)
        .frame(width: 380)
        .onAppear {
            model.refreshNotificationStatus()
            model.loginItemStatus = SMAppService.mainApp.status
        }
    }
}
