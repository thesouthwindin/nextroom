import SwiftUI

struct RootView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        Group {
            if model.online { MainView() } else { ProfileSetupView() }
        }
        .onAppear { model.openWindowByID = { openWindow(id: $0) } }
        .alert("\(model.pinConflict?.name ?? "A Mac") has a new identity",
               isPresented: Binding(get: { model.pinConflict != nil }, set: { if !$0 { model.pinConflict = nil } }),
               presenting: model.pinConflict) { conflict in
            Button("Keep Blocked", role: .cancel) { model.pinConflict = nil }
            Button("Trust New Identity") { model.trustNewKey(conflict) }
        } message: { conflict in
            Text("This Mac (device \(String(conflict.id.prefix(4)).uppercased())) presented a different key than before, so Nextroom blocked it. Trust it only if \(conflict.name) reinstalled Nextroom or set up a new Mac.")
        }
    }
}

struct MainView: View {
    @Environment(AppModel.self) private var model
    @State private var columns = NavigationSplitViewVisibility.all

    var body: some View {
        @Bindable var model = model
        GeometryReader { geo in
            if geo.size.width < 600 {
                // Compact: one pane with a native Back button.
                NavigationStack {
                    Sidebar()
                        .navigationDestination(item: $model.selection) { ChatView(conv: $0).id($0) }
                }
            } else {
                NavigationSplitView(columnVisibility: $columns) {
                    Sidebar().navigationSplitViewColumnWidth(min: 170, ideal: 196, max: 280)
                        .toolbar(removing: .sidebarToggle)
                } detail: {
                    if let conv = model.selection {
                        ChatView(conv: conv).id(conv)
                    } else {
                        ContentUnavailableView("Choose a conversation", systemImage: "bubble.left.and.bubble.right")
                    }
                }
                .toolbar {
                    ToolbarItem(placement: .navigation) {
                        Button { withAnimation { columns = columns == .detailOnly ? .all : .detailOnly } } label: {
                            Image(systemName: "sidebar.left")
                        }
                        .buttonStyle(.borderless)
                        .help("Show or hide the sidebar")
                        .accessibilityLabel("Toggle Sidebar")
                    }
                    .sharedBackgroundVisibility(.hidden)
                }
            }
        }
        .sheet(isPresented: $model.editingProfile) { EditProfileSheet() }
    }
}

struct Sidebar: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        @Bindable var model = model
        List(selection: $model.selection) {
            Label { HStack { Text(model.title(.flat)); InCallMark(conv: .flat) } } icon: { Image(systemName: "person.2.fill") }
                .badge(model.unread[.flat] ?? 0)
                .tag(Conv.flat)
            Section("People nearby") {
                if model.roster.isEmpty {
                    Text("Nobody online yet").foregroundStyle(.secondary)
                }
                ForEach(model.roster) { peer in
                    PersonRow(peer: peer).tag(Conv.direct(peer.id))
                }
            }
        }
        .safeAreaInset(edge: .bottom) { ProfileFooter() }
        .navigationTitle("Nextroom")
    }
}

struct PersonRow: View {
    @Environment(AppModel.self) private var model
    let peer: Peer

    var body: some View {
        let online = model.isOnline(peer.id)
        let unread = model.unread[.direct(peer.id)] ?? 0
        HStack(spacing: 8) {
            AvatarView(name: peer.name, color: peer.color, id: peer.id, size: 24, online: online)
            Text(model.displayName(peer)).lineLimit(1)
            PlatformMark(peer: peer)
            InCallMark(conv: .direct(peer.id))
        }
        .badge(unread)
        .dropDestination(for: URL.self) { urls, _ in
            guard online, !urls.isEmpty else { return false }
            model.sendNow(urls, to: peer.id)
            return true
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel("\(model.displayName(peer)), \(online ? "Online" : "Offline")\(unread > 0 ? ", \(unread) unread" : "")")
    }
}

/// A small phone or computer next to a name, so you know where your message lands. Nothing for builds before 1.4.4.
struct PlatformMark: View {
    let peer: Peer

    var body: some View {
        if let platform = peer.platform {
            Image(systemName: platform == "android" ? "smartphone" : platform == "ios" ? "iphone" : "laptopcomputer")
                .font(.system(size: 10))
                .foregroundStyle(.secondary)
                .help(peer.mobile ? "On a phone" : "On a computer")
                .accessibilityLabel(peer.mobile ? "Phone" : "Computer")
        }
    }
}

/// Green waveform on the sidebar row of the conversation you're in a call with.
struct InCallMark: View {
    @Environment(AppModel.self) private var model
    let conv: Conv

    var body: some View {
        if model.voice?.conv == conv {
            Image(systemName: "waveform").foregroundStyle(Palette.online).accessibilityLabel("In a call")
        }
    }
}

struct ProfileFooter: View {
    @Environment(AppModel.self) private var model
    @Environment(\.openSettings) private var openSettings

    var body: some View {
        if let profile = model.profile {
            HStack(spacing: 8) {
                AvatarView(name: profile.name, color: profile.color, id: model.installID, size: 26, online: true)
                VStack(alignment: .leading, spacing: 0) {
                    Text(profile.name).font(.system(size: 12, weight: .semibold)).lineLimit(1)
                    Text("Online").font(.system(size: 11)).foregroundStyle(.secondary)
                }
                Spacer()
                Menu {
                    Button("Edit Profile…") { model.editingProfile = true }
                    Button("Settings…") { openSettings() }
                    Divider()
                    Button("Go Offline") { model.goOffline() }
                } label: {
                    Image(systemName: "ellipsis")
                }
                .menuStyle(.borderlessButton)
                .menuIndicator(.hidden)
                .fixedSize()
                .accessibilityLabel("Profile menu")
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .overlay(alignment: .top) { Divider() }
        }
    }
}
