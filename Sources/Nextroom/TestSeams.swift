import Foundation

/// Launch arguments for scripted runs (bench/run.sh). Inert unless passed.
///   --test-auto-accept       accept every incoming offer
///   --test-auto-send PATH    offer PATH to the first peer that comes online
///   --test-auto-send-to NAME only offer it to a peer with this display name
///   --test-chat-burst        once an offer is accepted, send 100 direct messages, 30 ms apart
///   --test-voice             join the space's voice room when the first peer comes online (no explainer alert)
///   --test-voice-unmute      and unmute straight away
///   --test-voice-cast        broadcast to the space when the first peer comes online
///   --test-voice-call        call the first peer that comes online, 1:1
///   --test-voice-call-to NAME  call only the peer with this display name when it comes online, 1:1
///   --test-update-feed URL   check this appcast instead of the published one, and check at launch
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
    static var voice: Bool { args.contains("--test-voice") }
    static var voiceUnmute: Bool { args.contains("--test-voice-unmute") }
    static var voiceCast: Bool { args.contains("--test-voice-cast") }
    static var voiceCall: Bool { args.contains("--test-voice-call") }
    static var voiceCallTo: String? {
        args.firstIndex(of: "--test-voice-call-to").flatMap { $0 + 1 < args.count ? args[$0 + 1] : nil }
    }
    static var updateFeed: String? {
        args.firstIndex(of: "--test-update-feed").flatMap { $0 + 1 < args.count ? args[$0 + 1] : nil }
    }
}

extension AppModel {
    func testSeamPeerOnline(_ peerID: String) {
        if TestSeams.voiceCall || (TestSeams.voiceCallTo != nil && TestSeams.voiceCallTo == known[peerID]?.name), voice == nil { DispatchQueue.main.asyncAfter(deadline: .now() + 1) { self.joinVoice(.direct(peerID)) } }
        if TestSeams.voiceCast, voice == nil { DispatchQueue.main.asyncAfter(deadline: .now() + 1) { self.broadcast(.flat) } }
        if TestSeams.voice, voice == nil { DispatchQueue.main.asyncAfter(deadline: .now() + 1) { self.joinVoice(.flat) } }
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
