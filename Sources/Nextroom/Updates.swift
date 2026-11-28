import AppKit
import Sparkle

/// In-app updates with Sparkle. The feed is docs/appcast.xml on the GitHub Pages site (SUFeedURL),
/// written by release.sh; each update is checked against the EdDSA key in SUPublicEDKey.
/// Sparkle's installer runs outside the sandbox, so the new version opens without Gatekeeper's prompt.
enum Updates {
    private static let delegate = UpdaterDelegate()
    static let controller = SPUStandardUpdaterController(startingUpdater: true, updaterDelegate: delegate, userDriverDelegate: delegate)
    static var updater: SPUUpdater { controller.updater }

    static func start() { _ = controller }

    static func check() {
        NSApp.activate()
        controller.checkForUpdates(nil)
    }
}

private final class UpdaterDelegate: NSObject, SPUUpdaterDelegate, SPUStandardUserDriverDelegate {
    func feedURLString(for updater: SPUUpdater) -> String? { TestSeams.updateFeed }

    // Nextroom often runs from the menu bar only: bring the update window to the front when it appears.
    var supportsGentleScheduledUpdateReminders: Bool { true }

    func standardUserDriverWillHandleShowingUpdate(_ handleShowingUpdate: Bool, forUpdate update: SUAppcastItem, state: SPUUserUpdateState) {
        NSApp.activate()
    }
}
