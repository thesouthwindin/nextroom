import Foundation
import Network

/// Control frames on the chat link. File contents will use a separate connection (page 10).
enum Frame: Codable, Equatable {
    /// platform (protocol 4+): "mac", "android" or "ios"; nil from older builds.
    case hello(id: String, name: String, color: Int, session: String, version: Int, platform: String? = nil)
    case profile(name: String, color: Int)
    /// dest is "flat" or the recipient's install ID; session is the recipient's session ID.
    case msg(id: UUID, dest: String, session: String, body: String)
    case ack(id: UUID)
    case ping
    /// A file offer to one peer: up to `maxOfferNames` top-level names, item count and total bytes.
    case offer(id: UUID, names: [String], itemCount: Int, totalBytes: Int64)
    /// On accept: the port of a one-use transfer listener and the token the sender must present.
    case offerReply(id: UUID, accepted: Bool, port: UInt16?, token: String?)
    case offerCancel(id: UUID)
    /// Receiver -> sender: a paused job can continue on this fresh one-use listener.
    case resumeRequest(id: UUID, port: UInt16, token: String)
    /// Sender -> receiver: please resume this paused job.
    case resumeAsk(id: UUID)
    /// Network speed test: asker -> peer, open a sink (direct = Mac-to-Mac Wi-Fi, like AirDrop).
    case speedAsk(id: UUID, direct: Bool)
    /// Peer -> asker: the sink is listening on `port` (and advertised as `id` when direct).
    case speedReady(id: UUID, port: UInt16)
    /// Voice (protocol 3+): room is "flat" or "direct" (a 1:1 call on this link). Port is unused since WebRTC (always 0).
    case voiceJoin(room: String, port: UInt16)
    case voiceLeave(room: String)
    /// WebRTC offer, answer ("kind") or ICE candidate ("candidate", with mid and line) for the call in `room`.
    case voiceSignal(room: String, kind: String, sdp: String, mid: String?, line: Int?)
    /// Protocol 3+: the sender's profile photo (small JPEG), or nil when removed.
    case avatar(jpeg: Data?)
    /// Protocol 4+: the sender is typing in `dest` ("flat" or the recipient's install ID). Repeated while typing; lapses after a few seconds.
    case typing(dest: String)
    /// Protocol 4+: the recipient has seen these messages (read receipts).
    case read(ids: [UUID])
}

enum WireError: Error { case tooLarge }

/// Versioned, length-prefixed frames: [version:1][length:4 big-endian][JSON].
enum Wire {
    static let version: UInt8 = 1
    static let protocolVersion = 4 // 2: native voice, 3: WebRTC voice and profile photos, 4: typing, read receipts, platform
    static let platform = "mac"
    static let maxReadIDs = 200 // keeps a read frame well under maxFrame
    static let maxFrame = 16 * 1024
    static let maxText = 8 * 1024
    static let headerSize = 5
    static let maxOfferNames = 10 // keeps an offer well under the 16 KiB control-frame cap

    static func encode(_ frame: Frame) throws -> Data {
        let body = try JSONEncoder().encode(frame)
        guard body.count <= maxFrame else { throw WireError.tooLarge }
        var data = Data([version])
        withUnsafeBytes(of: UInt32(body.count).bigEndian) { data.append(contentsOf: $0) }
        data.append(body)
        return data
    }

    /// Body length from a header, or nil if the version is unknown or the frame is over the cap.
    static func bodyLength(header: Data) -> Int? {
        let bytes = [UInt8](header)
        guard bytes.count == headerSize, bytes[0] == version else { return nil }
        let length = bytes[1...].reduce(0) { $0 << 8 | Int($1) }
        return length <= maxFrame ? length : nil
    }

    static func decode(_ body: Data) throws -> Frame {
        try JSONDecoder().decode(Frame.self, from: body)
    }
}

/// One authenticated-hello chat connection to a peer. Runs on the main queue (chat traffic is tiny).
final class Link {
    let connection: NWConnection
    /// Set once the hello arrives; the peer counts as Online only after that.
    var peer: Peer?
    var expectedID: String?
    var lastSeen = Date()
    let opened = Date()
    private var closed = false
    private let onFrame: (Link, Frame) -> Void
    private let onClose: (Link) -> Void

    init(_ connection: NWConnection, expectedID: String? = nil,
         onFrame: @escaping (Link, Frame) -> Void, onClose: @escaping (Link) -> Void) {
        self.connection = connection
        self.expectedID = expectedID
        self.onFrame = onFrame
        self.onClose = onClose
    }

    func start() {
        connection.stateUpdateHandler = { [weak self] state in
            switch state {
            case .failed, .cancelled: self?.close()
            default: break
            }
        }
        connection.start(queue: .main)
        readHeader()
    }

    func send(_ frame: Frame) {
        guard !closed, let data = try? Wire.encode(frame) else { return }
        connection.send(content: data, completion: .contentProcessed { _ in })
    }

    func close() {
        guard !closed else { return }
        closed = true
        connection.cancel()
        onClose(self)
    }

    private func readHeader() {
        connection.receive(minimumIncompleteLength: Wire.headerSize, maximumLength: Wire.headerSize) { [weak self] data, _, _, error in
            guard let self, !self.closed else { return }
            guard error == nil, let data, let length = Wire.bodyLength(header: data), length > 0 else { return self.close() }
            self.readBody(length)
        }
    }

    private func readBody(_ length: Int) {
        connection.receive(minimumIncompleteLength: length, maximumLength: length) { [weak self] data, _, _, error in
            guard let self, !self.closed else { return }
            guard error == nil, let data, data.count == length else { return self.close() }
            self.lastSeen = Date()
            if let frame = try? Wire.decode(data) { self.onFrame(self, frame) }
            // A frame kind from a newer build is skipped (1.0–1.4.3 closed the link); anything that isn't JSON still closes it.
            else if !((try? JSONSerialization.jsonObject(with: data)) is [String: Any]) { return self.close() }
            self.readHeader()
        }
    }
}
