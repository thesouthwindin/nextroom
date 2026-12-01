import AppKit
import SwiftUI

/// A small floating chat at the bottom right of the screen that pops up for an incoming message,
/// so the user can reply without opening the main window. It doesn't activate the app.
enum MiniChat {
    private static var panel: NSPanel?
    private static let size = NSSize(width: 320, height: 300)

    static func show(_ conv: Conv) {
        AppModel.shared.miniConv = conv
        let panel = panel ?? make()
        self.panel = panel
        if let screen = NSScreen.main?.visibleFrame {
            panel.setFrameOrigin(NSPoint(x: screen.maxX - size.width - 16, y: screen.minY + 16))
        }
        panel.orderFrontRegardless()
    }

    static func close() {
        panel?.orderOut(nil)
        AppModel.shared.miniConv = nil
    }

    static func isKey(showing conv: Conv) -> Bool {
        panel?.isKeyWindow == true && AppModel.shared.miniConv == conv
    }

    private static func make() -> NSPanel {
        let panel = NSPanel(contentRect: NSRect(origin: .zero, size: size),
                            styleMask: [.nonactivatingPanel, .titled, .fullSizeContentView],
                            backing: .buffered, defer: false)
        panel.titleVisibility = .hidden
        panel.titlebarAppearsTransparent = true
        panel.isMovableByWindowBackground = true
        panel.level = .floating
        panel.hidesOnDeactivate = false
        panel.isReleasedWhenClosed = false
        panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        panel.standardWindowButton(.closeButton)?.isHidden = true
        panel.standardWindowButton(.miniaturizeButton)?.isHidden = true
        panel.standardWindowButton(.zoomButton)?.isHidden = true
        panel.contentView = NSHostingView(rootView: MiniChatView().environment(AppModel.shared).preferredColorScheme(.dark))
        return panel
    }
}

struct MiniChatView: View {
    @Environment(AppModel.self) private var model
    @FocusState private var focused: Bool

    var body: some View {
        VStack(spacing: 0) {
            if let conv = model.miniConv {
                HStack(spacing: 8) {
                    if case .direct(let id) = conv, let peer = model.known[id] {
                        AvatarView(name: peer.name, color: peer.color, id: peer.id, size: 22, online: model.isOnline(id))
                    } else {
                        Image(systemName: "bubble.left.and.bubble.right.fill").foregroundStyle(Palette.accent)
                            .accessibilityHidden(true)
                    }
                    Text(model.title(conv)).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                    Spacer()
                    VoiceButtons(conv: conv)
                    Button { model.open(conv) } label: { Image(systemName: "arrow.up.left.and.arrow.down.right") }
                        .help("Open in Nextroom").accessibilityLabel("Open in Nextroom")
                    Button { MiniChat.close() } label: { Image(systemName: "xmark") }
                        .keyboardShortcut(.cancelAction)
                        .help("Close").accessibilityLabel("Close mini chat")
                }
                .buttonStyle(.borderless)
                .padding(.horizontal, 12)
                .padding(.top, 10)
                .padding(.bottom, 6)
                Divider()
                CallBars(conv: conv).padding(.horizontal, 8).padding(.top, 6)
                VStack(spacing: 0) {
                    Transcript(conv: conv, padding: 10).id(conv)
                    Composer(conv: conv, focused: $focused)
                }
                .modifier(SendOnDrop(peerID: { if case .direct(let id) = conv { id } else { nil } }()))
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Palette.chat)
        .ignoresSafeArea() // the hidden title bar would otherwise leave an empty strip on top
    }
}
