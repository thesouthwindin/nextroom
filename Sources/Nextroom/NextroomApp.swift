import SwiftUI
import UserNotifications

@main
struct NextroomApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @State private var model = AppModel.shared

    var body: some Scene {
        Window("Nextroom", id: "main") {
            RootView()
                .environment(model)
                .frame(minWidth: 380, minHeight: 360)
                .preferredColorScheme(.dark)
        }
        .defaultSize(width: 700, height: 440)
        .defaultLaunchBehavior(.presented)

        Window("Share with Nextroom", id: "send") {
            SendView().environment(model).preferredColorScheme(.dark)
        }
        .windowResizability(.contentSize)
        .defaultLaunchBehavior(.suppressed)

        .commands {
            CommandGroup(after: .appInfo) {
                Button("Check for Updates…") { Updates.check() }
            }
        }

        Settings {
            SettingsView().environment(model).preferredColorScheme(.dark)
        }

        MenuBarExtra {
            MenuBarView().environment(model).preferredColorScheme(.dark)
        } label: {
            MenuBarLabel().environment(model)
        }
        .menuBarExtraStyle(.window)
    }
}

/// Finder › Services › Share with Nextroom. Reads file URLs and returns promptly.
final class ServiceProvider: NSObject {
    @objc(shareWithNextroom:userData:error:)
    func shareWithNextroom(_ pboard: NSPasteboard, userData: String?, error: AutoreleasingUnsafeMutablePointer<NSString?>) {
        let urls = pboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
        guard !urls.isEmpty else {
            error.pointee = "Select files or folders to share with Nextroom."
            return
        }
        DispatchQueue.main.async { AppModel.shared.prepareSend(urls, to: nil) }
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate, UNUserNotificationCenterDelegate {
    private let services = ServiceProvider()

    func applicationWillFinishLaunching(_ notification: Notification) {
        // Registered before launch finishes so a cold launch from Finder still gets the selection.
        NSApp.servicesProvider = services
        NSUpdateDynamicServices()
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        center.removeAllDeliveredNotifications() // clear stale notices at startup

        let workspace = NSWorkspace.shared.notificationCenter
        workspace.addObserver(forName: NSWorkspace.willSleepNotification, object: nil, queue: .main) { _ in
            AppModel.shared.suspend()
        }
        workspace.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { _ in
            AppModel.shared.resume()
        }
        NotificationCenter.default.addObserver(forName: NSWindow.didBecomeKeyNotification, object: nil, queue: .main) { _ in
            let model = AppModel.shared
            if model.mainWindowShowingChat, let conv = model.selection { model.markRead(conv) }
            if let conv = model.miniConv, MiniChat.isKey(showing: conv) { model.markRead(conv) }
            model.updateDockIcon()
        }
        // After the window is gone, drop the Dock icon if the user asked for that.
        NotificationCenter.default.addObserver(forName: NSWindow.willCloseNotification, object: nil, queue: .main) { _ in
            DispatchQueue.main.async { AppModel.shared.updateDockIcon() }
        }
        AppModel.shared.launch()
        Updates.start()
        if TestSeams.updateFeed != nil { DispatchQueue.main.asyncAfter(deadline: .now() + 2) { Updates.check() } }
        // Launched quietly into the menu bar: no window, so no Dock icon either.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { AppModel.shared.updateDockIcon() }
    }

    /// Opening Nextroom again (Finder, Spotlight, Dock) while it runs in the menu bar shows the window.
    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows: Bool) -> Bool {
        if !hasVisibleWindows { AppModel.shared.show("main"); NSApp.activate() }
        return true
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    func applicationWillTerminate(_ notification: Notification) { AppModel.shared.endSession() }

    /// Foreground: request sound only, unless the chat window is hidden.
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler(AppModel.shared.mainWindowVisible ? [.sound] : [.banner, .sound])
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        let key = response.notification.request.content.userInfo["conv"] as? String
        if let key, let conv = Conv(key: key) {
            AppModel.shared.open(conv)
        }
        completionHandler()
    }
}
