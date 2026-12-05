import SwiftUI

enum Conv: Hashable {
    case flat
    case direct(String)

    /// Used in notification userInfo. Contains no chat content.
    var key: String {
        switch self {
        case .flat: "flat"
        case .direct(let id): "d:" + id
        }
    }

    init?(key: String) {
        if key == "flat" { self = .flat }
        else if key.hasPrefix("d:") { self = .direct(String(key.dropFirst(2))) }
        else { return nil }
    }
}

struct Profile: Equatable {
    var name: String
    var color: Int

    static func clean(_ name: String) -> String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    static func isValid(_ name: String) -> Bool { (1...32).contains(clean(name).count) }

    var initials: String { Profile.initials(name) }

    static func initials(_ name: String) -> String {
        let words = clean(name).split(separator: " ")
        let letters = words.prefix(2).compactMap(\.first)
        return letters.isEmpty ? "?" : String(letters).uppercased()
    }
}

struct Peer: Identifiable, Equatable {
    let id: String
    var name: String
    var color: Int
    var sessionID: String
    /// Hello protocol version; voice frames go only to peers at 2 or later (older builds close on unknown frames).
    var version = 1
    /// "mac", "android" or "ios" from the hello (protocol 4+); nil from older builds.
    var platform: String?
    var mobile: Bool { platform == "android" || platform == "ios" }
    var shortID: String { String(id.prefix(4)).uppercased() }
}

/// A known install presented a different key than the one pinned.
struct PinConflict: Identifiable, Equatable {
    let id: String
    let name: String
    let keyHash: String
}

struct ChatMessage: Identifiable {
    let id: UUID
    let conv: Conv
    let senderID: String
    let senderName: String
    let senderColor: Int
    let body: String
    let date = Date()
    let outgoing: Bool
    /// Outgoing only: recipient install ID -> their session ID when sent.
    var recipients: [String: String] = [:]
    var acked: Set<String> = []
    /// Recipients that sent a read receipt (protocol 4+).
    var read: Set<String> = []
    /// True once the five-second delivery window has passed.
    var settled = false

    var fullyDelivered: Bool { acked.count >= recipients.count }
    var fullyRead: Bool { !recipients.isEmpty && read.count >= recipients.count }

    var statusText: String? {
        guard outgoing else { return nil }
        let total = recipients.count, done = acked.count
        if fullyRead { return "Read" }
        if done >= total { return conv == .flat && total > 1 ? "Delivered to \(total)" : "Delivered" }
        if !settled { return "Sending…" }
        if done == 0 { return "Unconfirmed" }
        return "Delivered to \(done) of \(total)"
    }
}

enum Palette {
    static let profile: [Color] = [
        Color(red: 0.66, green: 0.56, blue: 0.91),
        Color(red: 0.85, green: 0.60, blue: 0.65),
        Color(red: 0.89, green: 0.74, blue: 0.53),
        Color(red: 0.53, green: 0.77, blue: 0.66),
        Color(red: 0.56, green: 0.67, blue: 0.86),
    ]
    static let names = ["Violet", "Rose", "Amber", "Mint", "Blue"]
    static let chat = Color(red: 0.11, green: 0.11, blue: 0.13)
    static let incoming = Color(red: 0.17, green: 0.17, blue: 0.20)
    static let outgoing = Color(red: 0.35, green: 0.29, blue: 0.47)
    static let online = Color(red: 0.42, green: 0.80, blue: 0.52)
    static let accent = profile[0]

    static func color(_ index: Int) -> Color { profile[(0..<profile.count).contains(index) ? index : 0] }
}
