import Foundation

/// Launch arguments for scripted runs (bench/run.sh). Inert unless passed.
///   --test-auto-accept       accept every incoming offer
///   --test-auto-send PATH    offer PATH to the first peer that comes online
///   --test-auto-send-to NAME only offer it to a peer with this display name
///   --test-chat-burst        once an offer is accepted, send 100 direct messages, 30 ms apart
enum TestSeams {
    static let args = CommandLine.arguments
    static var autoAccept: Bool { args.contains("--test-auto-accept") }
    static var chatBurst: Bool { args.contains("--test-chat-burst") }
    static var autoSendPath: String? {
        args.firstIndex(of: "--test-auto-send").flatMap { $0 + 1 < args.count ? args[$0 + 1] : nil }
    }
    static var autoSendTo: String? {
        args.firstIndex(of: "--test-auto-send-to").flatMap { $0 + 1 < args.count ? args[$0 + 1] : nil }
    }
    static var autoSent = false
}

extension AppModel {
    func testSeamPeerOnline(_ peerID: String) {
        guard let path = TestSeams.autoSendPath, !TestSeams.autoSent,
              TestSeams.autoSendTo == nil || known[peerID]?.name == TestSeams.autoSendTo else { return }
        TestSeams.autoSent = true
        sendNow([URL(fileURLWithPath: path)], to: peerID)
    }

    func testSeamOfferAccepted(by peerID: String) {
        guard TestSeams.chatBurst else { return }
        for n in 0..<100 {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5 + Double(n) * 0.03) {
                self.send("bench \(n)", to: .direct(peerID))
            }
        }
    }
}
