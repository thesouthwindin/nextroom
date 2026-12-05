import Foundation
import ImageIO
import UniformTypeIdentifiers
import Network
import CryptoKit

enum JobState: Equatable {
    case connecting, transferring, verifying, complete, failed(String), cancelled, paused(String)
    var finished: Bool {
        switch self {
        case .complete, .failed, .cancelled: true
        default: false
        }
    }
}

/// Live progress for one transfer. Updated on the main queue at most about four times a second.
@Observable
final class TransferJob {
    let id: UUID
    var total: Int64 = 0
    var done: Int64 = 0
    var rate: Double = 0 // smoothed bytes per second
    var state: JobState = .connecting
    var skipped = 0
    var published: URL?
    /// A single received image: a small preview for its card.
    var thumbnail: CGImage?
    /// Sender: the original items can't be found; offer Locate.
    var needsLocate = false
    /// The network the transfer runs over, e.g. "Ethernet" or "Wi-Fi".
    var via = ""
    @ObservationIgnored private var sample: (time: Date, bytes: Int64)?

    init(id: UUID) { self.id = id }

    func progress(_ bytes: Int64) {
        let now = Date()
        if let sample, now.timeIntervalSince(sample.time) > 0, bytes >= sample.bytes {
            let instant = Double(bytes - sample.bytes) / now.timeIntervalSince(sample.time)
            rate = rate == 0 ? instant : rate * 0.8 + instant * 0.2
        }
        sample = (now, bytes)
        done = bytes
    }

    /// A new connection starts a fresh speed estimate.
    func restart(at bytes: Int64) {
        sample = nil
        rate = 0
        done = bytes
    }
}

/// Throttles progress reports from a worker queue to the main queue (~4 per second).
private final class Reporter {
    private var last = Date.distantPast
    let job: TransferJob
    init(_ job: TransferJob) { self.job = job }

    func report(_ bytes: Int64, force: Bool = false) {
        let now = Date()
        guard force || now.timeIntervalSince(last) >= 0.25 else { return }
        last = now
        DispatchQueue.main.async { self.job.progress(bytes) }
    }

    func state(_ state: JobState) {
        DispatchQueue.main.async { if !self.job.state.finished { self.job.state = state } }
    }

    /// Records which link a ready connection uses, so a slow Wi-Fi path is visible in the chat.
    func via(_ connection: NWConnection) {
        let path = connection.currentPath
        let direct = path?.availableInterfaces.contains { $0.name.hasPrefix("awdl") } == true
        let name = direct ? "Direct Wi-Fi"
            : path?.usesInterfaceType(.wiredEthernet) == true ? "Ethernet"
            : path?.usesInterfaceType(.wifi) == true ? "Wi-Fi"
            : path?.usesInterfaceType(.loopback) == true ? "This Mac" : ""
        Metrics.log.notice("transfer-via \(name, privacy: .public)")
        DispatchQueue.main.async { self.job.via = name }
    }
}

// MARK: - Sender

/// Streams the selection disk-to-disk: read, hash while reading, send. Each attempt opens up to
/// `laneCount` connections; frames are numbered and go out on the least-busy lane, and the
/// receiver restores their order. After the manifest it waits for the resume point and sends only what's missing.
final class TransferSender {
    private let journal: JobJournal
    private let store: JournalStore
    private let connection: NWConnection // lane 0: hello and every receiver -> sender frame
    private let endpoint: NWEndpoint
    private let parameters: NWParameters
    private let laneCount: Int
    /// Ready lanes and the bytes each has queued but the stack hasn't taken yet (lock).
    private var lanes: [(connection: NWConnection, queued: Int)] = []
    private var extra: [NWConnection] = [] // every extra lane opened, ready or not (lock)
    private var seq: UInt64 = 0 // (lock)
    private let tops: [URL]
    private let token: String
    private let expectedKey: String?
    private let reporter: Reporter
    private let onEnd: (JobState) -> Void
    private let netQueue = DispatchQueue(label: "nextroom.send.net")
    private let ioQueue = DispatchQueue(label: "nextroom.send.io", qos: .userInitiated)
    /// Flow control: data sent this attempt may run at most one checkpoint window ahead of the
    /// receiver's verified acknowledgements, so memory stays bounded however big the file is.
    private let flow = NSCondition()
    private var sentData: Int64 = 0
    private var ackedData: Int64 = 0
    private let resumeSignal = DispatchSemaphore(value: 0)
    private let lock = NSLock()
    private var _stopped = false
    private var stopped: Bool { lock.withLock { _stopped } }
    private(set) var didRun = false
    private let connectTimeout: Double
    private var resumePoint: (cursor: Int, offset: Int64)?

    /// `tops` are already resolved and being accessed; the sender stops accessing them when it ends.
    init(job: TransferJob, journal: JobJournal, store: JournalStore, endpoint: NWEndpoint, parameters: NWParameters,
         tops: [URL], token: String, expectedKey: String?, laneCount: Int, connectTimeout: Double,
         onEnd: @escaping (JobState) -> Void) {
        reporter = Reporter(job)
        self.laneCount = laneCount
        self.connectTimeout = connectTimeout
        self.journal = journal
        self.store = store
        self.tops = tops
        self.token = token
        self.expectedKey = expectedKey
        self.onEnd = onEnd
        self.endpoint = endpoint
        self.parameters = parameters
        connection = NWConnection(to: endpoint, using: parameters)
    }

    func start() {
        reporter.state(.connecting)
        connection.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                guard !didRun else { return }
                didRun = true
                Metrics.log.notice("send-ready")
                reporter.via(connection)
                // The receiving Mac must present the key we pinned for it.
                guard let key = DeviceIdentity.peerKeyHash(connection), key == expectedKey else {
                    return finish(.paused("The other Mac’s identity didn’t match."))
                }
                lock.withLock { self.lanes.append((self.connection, 0)) }
                listen()
                ioQueue.async { self.run() }
                for _ in 1..<laneCount { openLane() }
            case .failed, .cancelled:
                finish(.paused("Connection lost."))
            default: break
            }
        }
        connection.start(queue: netQueue)
        // NWConnection can sit in .preparing/.waiting forever (often on awdl): that was the endless "Connecting".
        netQueue.asyncAfter(deadline: .now() + connectTimeout) { [weak self] in
            guard let self, !didRun else { return }
            Metrics.log.notice("send-connect-timeout")
            finish(.paused("Couldn’t connect to the other Mac."))
        }
    }

    /// An extra lane joins once it proves the same identity. One that never connects is skipped;
    /// one that drops after joining may have lost frames, so the attempt pauses.
    private func openLane() {
        let lane = NWConnection(to: endpoint, using: parameters)
        var joined = false
        lane.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                guard DeviceIdentity.peerKeyHash(lane) == expectedKey else { return lane.cancel() }
                lane.send(content: TransferWire.frame(.join, Data(token.utf8)), completion: .contentProcessed { _ in })
                joined = lock.withLock {
                    guard !self._stopped else { return false }
                    self.lanes.append((lane, 0))
                    return true
                }
            case .failed, .cancelled:
                if joined { finish(.paused("Connection lost.")) }
            default: break
            }
        }
        lock.withLock { extra.append(lane) }
        lane.start(queue: DispatchQueue(label: "nextroom.send.lane", qos: .userInitiated)) // TLS work in parallel
    }

    func cancel() {
        connection.send(content: TransferWire.frame(.cancel), completion: .contentProcessed { _ in })
        finish(.cancelled)
    }

    func pause(_ reason: String) { finish(.paused(reason)) }

    private func finish(_ state: JobState) {
        let first = lock.withLock { () -> Bool in
            defer { _stopped = true }
            return !_stopped
        }
        guard first else { return }
        if state.finished { store.delete(journal.id) } // paused keeps the journal
        reporter.state(state)
        DispatchQueue.main.async { self.onEnd(state) }
        let all = lock.withLock { extra }
        netQueue.asyncAfter(deadline: .now() + 0.5) { // let a final frame flush
            self.connection.cancel()
            all.forEach { $0.cancel() }
        }
        flow.broadcast() // unblock a reader waiting for the window
        resumeSignal.signal()
        ioQueue.async { self.tops.forEach { $0.stopAccessingSecurityScopedResource() } }
    }

    private func listen() {
        TransferWire.readLoop(connection, onFrame: { [weak self] kind, payload in
            guard let self else { return false }
            switch kind {
            case .resumeAt:
                guard let cursor = payload.get(UInt32.self, at: 0), let offset = payload.get(UInt64.self, at: 4) else {
                    finish(.paused("The other Mac sent a bad resume point.")); return false
                }
                resumePoint = (Int(cursor), Int64(offset))
                resumeSignal.signal()
                return true
            case .ack:
                guard let verified = payload.get(UInt64.self, at: 0) else { return true }
                flow.withLock { self.ackedData = max(self.ackedData, Int64(verified)) }
                flow.broadcast()
                return true
            case .complete: finish(.complete); return false
            case .cancel: finish(.cancelled); return false
            case .failure: finish(.failed(String(decoding: payload, as: UTF8.self))); return false
            default: return true
            }
        }, onEnd: { [weak self] in self?.finish(.paused("Connection lost.")) })
    }

    /// Unnumbered, on lane 0: only hello.
    private func sendControl(_ kind: TKind, _ payload: Data) {
        connection.send(content: TransferWire.frame(kind, payload), completion: .contentProcessed { [weak self] error in
            if error != nil { self?.finish(.paused("Connection lost.")) }
        })
    }

    /// Numbered and put on the lane with the least data still queued, so a congested lane gets less.
    @discardableResult
    private func send(_ kind: TKind, _ payload: Data = Data()) -> Bool {
        let picked = lock.withLock { () -> (NWConnection, Int, UInt64)? in
            guard !_stopped, let best = lanes.indices.min(by: { lanes[$0].queued < lanes[$1].queued }) else { return nil }
            lanes[best].queued += payload.count
            defer { seq += 1 }
            return (lanes[best].connection, best, seq)
        }
        guard let (lane, index, number) = picked else { return false }
        lane.send(content: TransferWire.sequenced(number, kind, payload), completion: .contentProcessed { [weak self] error in
            guard let self else { return }
            if error != nil { return finish(.paused("Connection lost.")) }
            lock.withLock { if self.lanes.indices.contains(index) { self.lanes[index].queued -= payload.count } }
        })
        return true
    }

    /// Blocks the reader until `bytes` more data fits in the unacknowledged window.
    private func reserveWindow(_ bytes: Int) -> Bool {
        flow.lock()
        defer { flow.unlock() }
        while !stopped && sentData + Int64(bytes) - ackedData > TransferWire.checkpointWindow { flow.wait() }
        sentData += Int64(bytes)
        return !stopped
    }

    private func run() {
        sendControl(.hello, Data(token.utf8))
        // Rebuilt every attempt so the receiver can spot items that changed while paused.
        let buildStart = Date()
        let (entries, sources, skipped) = Manifest.build(tops)
        Metrics.log.notice("send-manifest entries=\(entries.count, privacy: .public) build=\(Date().timeIntervalSince(buildStart), format: .fixed(precision: 3), privacy: .public)")
        let total = entries.reduce(Int64(0)) { $0 + $1.s }
        DispatchQueue.main.async { self.reporter.job.total = total; self.reporter.job.skipped = skipped }

        for start in stride(from: 0, to: entries.count, by: TransferWire.manifestBatch) {
            let batch = Array(entries[start..<min(start + TransferWire.manifestBatch, entries.count)])
            guard let json = try? JSONEncoder().encode(batch), send(.manifest, json) else { return }
        }
        var end = Data(); end.put(UInt32(skipped))
        guard send(.manifestEnd, end) else { return }

        guard resumeSignal.wait(timeout: .now() + 60) == .success, !stopped, let point = resumePoint,
              point.cursor <= entries.count else { return finish(.paused("The other Mac didn’t answer.")) }
        var sent = entries[..<point.cursor].reduce(Int64(0)) { $0 + $1.s } + point.offset
        let resumedAt = sent
        Metrics.log.notice("send-attempt resume-bytes=\(resumedAt, privacy: .public) total=\(total, privacy: .public)")
        DispatchQueue.main.async { self.reporter.job.restart(at: sent) }
        reporter.state(.transferring)

        for index in point.cursor..<entries.count {
            let entry = entries[index]
            let offset = index == point.cursor ? point.offset : 0
            if offset == 0 { // metadata travels before the first byte of an entry
                for (name, value) in Xattr.list(sources[index].path) {
                    var payload = Data()
                    payload.put(UInt32(index))
                    payload.put(UInt16(name.utf8.count))
                    payload.append(Data(name.utf8))
                    payload.append(value)
                    guard send(.xattr, payload) else { return }
                }
            }
            guard entry.k == .file else { continue }
            guard stream(index: index, entry: entry, from: offset, source: sources[index], sent: &sent) else { return }
        }
        guard send(.done) else { return }
        Metrics.log.notice("""
            send-done sent=\(sent - resumedAt, privacy: .public) lanes=\(self.lock.withLock { self.lanes.count }, privacy: .public) \
            peakMB=\(Metrics.peakMemoryMB(), format: .fixed(precision: 1), privacy: .public)
            """)
        reporter.report(sent, force: true)
        reporter.state(.verifying)
    }

    private func stream(index: Int, entry: ManifestEntry, from start: Int64, source: URL, sent: inout Int64) -> Bool {
        guard let handle = try? FileHandle(forReadingFrom: source) else {
            finish(.paused("An item couldn’t be read. Check that the original is still there, then resume.")); return false
        }
        defer { try? handle.close() }
        var offset = start, chunkStart = start
        var hasher = SHA256()
        var skipPacking = 0 // frames to send raw before trying LZ4 again
        do { try handle.seek(toOffset: UInt64(start)) } catch { finish(.paused("An item couldn’t be read.")); return false }

        func sendDigest() -> Bool {
            var payload = Data()
            payload.put(UInt32(index)); payload.put(UInt64(chunkStart)); payload.put(UInt64(offset - chunkStart))
            payload.append(contentsOf: hasher.finalize())
            hasher = SHA256(); chunkStart = offset
            return send(.digest, payload)
        }

        while true {
            let data: Data
            // The pool releases each chunk's autoreleased buffer now, not when the whole file is done.
            do { data = try autoreleasepool { try handle.read(upToCount: TransferWire.ioSize) } ?? Data() } // nil = end of file
            catch { finish(.paused("An item couldn’t be read.")); return false }
            if data.isEmpty { break }
            guard offset + Int64(data.count) <= entry.s else { break } // grew while sending; caught below
            hasher.update(data: data)
            // Video and archives don't shrink: after a miss, send raw for a while before trying again.
            let packed = skipPacking > 0 ? nil : TransferWire.pack(data)
            skipPacking = packed == nil ? (skipPacking > 0 ? skipPacking - 1 : 16) : 0
            var payload = Data(capacity: (packed?.count ?? data.count) + 16)
            payload.put(UInt32(index)); payload.put(UInt64(offset))
            if let packed { payload.put(UInt32(data.count)); payload.append(packed) } else { payload.append(data) }
            guard reserveWindow(data.count), send(packed == nil ? .data : .packed, payload) else { return false }
            offset += Int64(data.count); sent += Int64(data.count)
            reporter.report(sent)
            if offset - chunkStart >= TransferWire.chunkSize, !sendDigest() { return false }
        }
        if offset > chunkStart, !sendDigest() { return false }
        guard offset == entry.s else {
            // Resuming rebuilds the manifest, so the receiver will fetch the new version.
            finish(.paused("A file changed while it was being sent. Resume to send the new version.")); return false
        }
        return true
    }
}

// MARK: - Receiver

/// Accepts one authenticated connection, stages the tree on the destination volume, verifies
/// every chunk and checkpoints verified progress, then publishes with a single rename.
final class TransferReceiver {
    private var journal: JobJournal
    private let store: JournalStore
    private let token: String
    private let expectedKey: String?
    private let destination: URL
    private let scoped: Bool
    private let reporter: Reporter
    private let onEnd: (JobState) -> Void
    /// Pipeline: TLS decrypt on `netQueue` and one queue per extra lane, reordering, parsing and
    /// disk on `queue`, SHA-256 on `hashQueue`. Memory is bounded by the sender's ACK window, not
    /// by blocking readers: a blocked lane could hold the very frame the others are waiting for.
    private let queue = DispatchQueue(label: "nextroom.recv", qos: .userInitiated)
    private let netQueue = DispatchQueue(label: "nextroom.recv.net", qos: .userInitiated)
    private let hashQueue = DispatchQueue(label: "nextroom.recv.hash", qos: .userInitiated)
    private var lanes: [NWConnection] = [] // extra lanes (queue)
    private var reorder = Reorder()
    /// Closed files are fsynced in order off the critical path; checkpoints only cover synced files.
    private let syncQueue = DispatchQueue(label: "nextroom.recv.sync", qos: .utility)
    private let syncSlots = DispatchSemaphore(value: 64) // bounds open descriptors awaiting fsync
    private let syncLock = NSLock()
    private var syncedThrough = -1 // highest file index known durable (syncLock)
    private var syncFailed = false // (syncLock)
    private var lastClosed = -1    // highest file index handed to syncQueue (queue only)
    private let staging: URL
    private let payloadRoot: URL
    private var listener: NWListener?
    private var connection: NWConnection?
    private var incomingEntries: [ManifestEntry] = []
    private var entries: [ManifestEntry] = []
    private var written: [Int64] = []
    private var handle: FileHandle?
    private var handleIndex = -1
    private var hasher = SHA256()
    private var received: Int64 = 0
    private var sinceCheckpoint: Int64 = 0
    private var lastCheckpoint = Date()
    private var finished = false
    private var authenticated = false
    private var ready = false
    private var startedAt = Date()
    private var manifestSeconds = 0.0
    private var resumedFrom: Int64 = 0
    private var lastFrame = Date()

    static func stagingURL(in destination: URL, id: UUID) -> URL {
        destination.appending(path: ".nextroom-\(id.uuidString)", directoryHint: .isDirectory)
    }

    init(job: TransferJob, journal: JobJournal, store: JournalStore, destination: URL, scoped: Bool,
         token: String, expectedKey: String?, onEnd: @escaping (JobState) -> Void) {
        reporter = Reporter(job)
        self.journal = journal
        self.store = store
        self.destination = destination
        self.scoped = scoped
        self.token = token
        self.expectedKey = expectedKey
        self.onEnd = onEnd
        staging = Self.stagingURL(in: destination, id: journal.id)
        payloadRoot = staging.appending(path: "payload", directoryHint: .isDirectory)
    }

    /// Calls `ready` on the main queue with the listening port, or nil on failure.
    func start(parameters: NWParameters, advertise name: String? = nil, ready: @escaping (UInt16?) -> Void) {
        startedAt = Date()
        reporter.state(.connecting)
        do {
            try FileManager.default.createDirectory(at: payloadRoot, withIntermediateDirectories: true)
            let listener = try NWListener(using: parameters)
            if let name { listener.service = NWListener.Service(name: name, type: AppModel.speedServiceType) }
            listener.newConnectionHandler = { [weak self] in self?.adopt($0) }
            listener.stateUpdateHandler = { [weak self] state in
                switch state {
                case .ready: DispatchQueue.main.async { ready(listener.port?.rawValue) }
                case .failed:
                    self?.queue.async { self?.end(.paused("Couldn’t open a transfer connection.")) }
                    DispatchQueue.main.async { ready(nil) }
                default: break
                }
            }
            listener.start(queue: queue)
            self.listener = listener
            queue.asyncAfter(deadline: .now() + 60) { [weak self] in
                if self?.authenticated == false { self?.end(.paused("The other Mac didn’t connect.")) }
            }
            watch()
        } catch {
            queue.async { self.end(.paused("The destination folder isn’t available.")) }
            ready(nil)
        }
    }

    /// Runs on `queue`. A sender silent for 30 s once the manifest is in (stopped, asleep, or its Wi-Fi gone without a reset
    /// reaching us) pauses the receive; otherwise dead connections linger and its resume is ignored.
    private func watch() {
        queue.asyncAfter(deadline: .now() + 5) { [weak self] in
            guard let self, !finished else { return }
            if ready, Date().timeIntervalSince(lastFrame) > 30 { return end(.paused("Connection lost.")) }
            watch()
        }
    }

    func cancel() {
        queue.async {
            self.connection?.send(content: TransferWire.frame(.cancel), completion: .contentProcessed { _ in })
            self.end(.cancelled)
        }
    }

    func pause(_ reason: String) { queue.async { self.end(.paused(reason)) } }

    /// The first connection is lane 0 (hello, replies); up to `lanes - 1` more may join with the token.
    private func adopt(_ incoming: NWConnection) {
        guard !finished else { return incoming.cancel() }
        guard connection == nil else { return adoptLane(incoming) }
        connection = incoming
        incoming.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            queue.async {
                switch state {
                case .ready:
                    guard let key = DeviceIdentity.peerKeyHash(incoming), key == self.expectedKey else {
                        self.end(.paused("The other Mac’s identity didn’t match."))
                        return
                    }
                    self.reporter.via(incoming)
                    TransferWire.readLoop(incoming, onFrame: { [weak self] kind, payload in
                        self?.queue.async { self?.arrive(kind, payload) }
                        return self != nil
                    }, onEnd: { [weak self] in self?.queue.async { self?.mainLost(incoming) } })
                case .failed:
                    self.mainLost(incoming)
                default: break
                }
            }
        }
        incoming.start(queue: netQueue)
    }

    /// Runs on `queue`. Before hello, a dead lane 0 is usually the sender's direct (awdl) try that it gave up on;
    /// keep listening for its retry through the router instead of pausing.
    private func mainLost(_ lost: NWConnection) {
        guard lost === connection else { return }
        if authenticated { return end(.paused("Connection lost.")) }
        connection = nil
    }

    /// Runs on `queue`. A hello on what looked like an extra lane: the old lane 0 stalled and the sender came back
    /// by another route, so this connection becomes lane 0.
    private func promote(_ incoming: NWConnection, hello: Data) {
        guard !finished, !authenticated else { return incoming.cancel() }
        let old = connection
        connection = incoming
        old?.cancel()
        reporter.via(incoming)
        arrive(.hello, hello)
    }

    private func adoptLane(_ incoming: NWConnection) {
        guard lanes.count < TransferWire.lanes - 1 else { return incoming.cancel() }
        lanes.append(incoming)
        if lanes.count == TransferWire.lanes - 1 { listener?.cancel() } // every lane is in
        incoming.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            queue.async {
                guard case .ready = state else {
                    if case .failed = state { self.end(.paused("Connection lost.")) }
                    return
                }
                guard DeviceIdentity.peerKeyHash(incoming) == self.expectedKey else { return incoming.cancel() }
                var joined = false
                TransferWire.readLoop(incoming, onFrame: { [weak self] kind, payload in
                    guard let self else { return false }
                    if !joined { // the token proves this lane belongs to this transfer
                        if kind == .hello {
                            joined = true
                            queue.async { self.promote(incoming, hello: payload) }
                            return true
                        }
                        guard kind == .join, String(decoding: payload, as: UTF8.self) == token else {
                            incoming.cancel(); return false
                        }
                        joined = true
                        return true
                    }
                    queue.async { self.arrive(kind, payload) }
                    return true
                }, onEnd: { [weak self] in
                    if joined { self?.queue.async { self?.end(.paused("Connection lost.")) } }
                })
            }
        }
        incoming.start(queue: DispatchQueue(label: "nextroom.recv.lane", qos: .userInitiated))
    }

    /// Runs on `queue`. Numbered frames wait until every earlier one has been handled.
    private func arrive(_ kind: TKind, _ payload: Data) {
        guard !finished else { return }
        lastFrame = Date()
        guard kind == .seq else { _ = process(kind, payload); return drain() } // hello, cancel
        guard reorder.insert(payload) else {
            connection?.send(content: TransferWire.frame(.failure, Data("Damaged data from the other Mac.".utf8)),
                             completion: .contentProcessed { _ in })
            return end(.failed("Damaged data from the other Mac."))
        }
        drain()
    }

    private func drain() {
        guard authenticated else { return } // lanes can outrun hello on lane 0
        while !finished, let (kind, payload) = reorder.pop() {
            if !process(kind, payload) { return }
        }
    }

    private struct ReceiveError: Error {
        let message: String
        init(_ message: String) { self.message = message }
    }

    /// Runs on `queue`. Returns false to stop reading.
    private func process(_ kind: TKind, _ payload: Data) -> Bool {
        guard !finished else { return false }
        if !authenticated {
            guard kind == .hello, String(decoding: payload, as: UTF8.self) == token else {
                end(.paused("The transfer couldn’t be verified.")); return false
            }
            authenticated = true
            return true
        }
        do {
            switch kind {
            case .manifest where !ready:
                incomingEntries += try JSONDecoder().decode([ManifestEntry].self, from: payload)
            case .manifestEnd where !ready:
                DispatchQueue.main.async { [n = payload.get(UInt32.self, at: 0) ?? 0] in self.reporter.job.skipped = Int(n) }
                try prepareTree()
            case .xattr where ready: try applyXattr(payload)
            case .data where ready: try write(payload)
            case .packed where ready:
                guard let rawLength = payload.get(UInt32.self, at: 12), let packed = payload.slice(from: 16),
                      let raw = TransferWire.unpack(packed, rawLength: Int(rawLength)) else { throw ReceiveError("Damaged file data.") }
                try write(payload.prefix(12) + raw)
            case .digest where ready: try verifyDigest(payload)
            case .done where ready: try commit(); return false
            case .cancel: end(.cancelled); return false
            default: throw ReceiveError("Unexpected data from the other Mac.")
            }
            return true
        } catch let error as ReceiveError {
            // Integrity problems: nothing trustworthy to resume from.
            connection?.send(content: TransferWire.frame(.failure, Data(error.message.utf8)), completion: .contentProcessed { _ in })
            end(.failed(error.message))
        } catch {
            end(.paused(Self.isDiskFull(error) ? "The destination drive is full. Free some space, then resume."
                                               : "Couldn’t write to the destination. Check the drive, then resume."))
        }
        return false
    }

    static func posix(_ ok: Bool) throws { if !ok { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) } }

    static func isDiskFull(_ error: Error) -> Bool {
        let ns = error as NSError
        if ns.domain == NSCocoaErrorDomain && ns.code == NSFileWriteOutOfSpaceError { return true }
        if ns.domain == NSPOSIXErrorDomain && ns.code == Int(ENOSPC) { return true }
        return (ns.userInfo[NSUnderlyingErrorKey] as? Error).map(isDiskFull) ?? false
    }

    private func url(_ relative: String) -> URL { payloadRoot.appending(path: relative) }

    /// Validates the manifest, reuses verified staging from an earlier attempt when the tree is
    /// unchanged, and tells the sender where to resume.
    private func prepareTree() throws {
        let prepareStart = Date()
        defer { Metrics.log.notice("recv-prepare entries=\(self.incomingEntries.count, privacy: .public) received-list-at=\(prepareStart.timeIntervalSince(self.startedAt), format: .fixed(precision: 3), privacy: .public) prepare=\(Date().timeIntervalSince(prepareStart), format: .fixed(precision: 3), privacy: .public)") }
        var seen = Set<String>()
        var tops = 0
        for entry in incomingEntries {
            guard Manifest.isSafeRelative(entry.p) else { throw ReceiveError("The other Mac sent an unsafe path.") }
            // APFS is usually case-insensitive: flag collisions before anything is published.
            guard seen.insert(entry.p.lowercased()).inserted else {
                throw ReceiveError("Two items have the same name apart from capitalisation.")
            }
            if entry.p.contains("/") {
                guard seen.contains((entry.p as NSString).deletingLastPathComponent.lowercased()) else {
                    throw ReceiveError("The other Mac sent an incomplete folder list.")
                }
            } else {
                tops += 1
            }
            if entry.k == .symlink {
                let top = url(String(entry.p.split(separator: "/").first!))
                guard let link = entry.t, !link.hasPrefix("/"),
                      Manifest.isInside(url(entry.p).deletingLastPathComponent().appending(path: link), top) else {
                    throw ReceiveError("The other Mac sent a link that points outside the folder.")
                }
            }
        }
        guard tops >= 1, tops <= journal.itemCount else { throw ReceiveError("The other Mac sent different items than it offered.") }

        let fm = FileManager.default
        var cursor = 0, offset: Int64 = 0
        if let previous = store.manifest(journal.id), previous.map(\.p) == incomingEntries.map(\.p),
           previous.map(\.k) == incomingEntries.map(\.k) {
            // Same tree: keep verified work up to the first entry that changed (size, date or link).
            let changed = incomingEntries.indices.first { previous[$0] != incomingEntries[$0] } ?? incomingEntries.count
            cursor = min(journal.cursor, changed, incomingEntries.count)
            offset = cursor == journal.cursor && cursor < incomingEntries.count ? journal.offset : 0
        } else if fm.fileExists(atPath: payloadRoot.path) {
            try fm.removeItem(at: payloadRoot)
            try fm.createDirectory(at: payloadRoot, withIntermediateDirectories: true)
        }
        if cursor < incomingEntries.count, incomingEntries[cursor].k != .file || offset > incomingEntries[cursor].s { offset = 0 }

        // (Re)create everything from the cursor on; entries before it are verified and kept.
        // POSIX calls: FileManager.createFile writes each empty file atomically, ~0.3 ms apiece.
        // Files with data are created by their first write; each sandboxed open costs a permission check.
        let posix = Self.posix
        for (index, entry) in incomingEntries.enumerated() {
            let target = url(entry.p)
            switch entry.k {
            case .directory:
                try posix(mkdir(target.path, 0o755) == 0 || errno == EEXIST)
            case .file where entry.s == 0 && index >= cursor:
                let fd = open(target.path, O_WRONLY | O_CREAT | O_TRUNC, 0o644)
                try posix(fd >= 0)
                close(fd)
            case .file where index > cursor || (index == cursor && offset == 0):
                break // written from offset 0, which truncates anything left by an earlier attempt
            case .file where index == cursor:
                let h = try FileHandle(forWritingTo: target) // drop any unverified tail past the checkpoint
                try h.truncate(atOffset: UInt64(offset))
                try h.close()
            case .file:
                try posix(access(target.path, F_OK) == 0)
            case .symlink where index >= cursor || (try? fm.destinationOfSymbolicLink(atPath: target.path)) == nil:
                try? fm.removeItem(at: target)
                try fm.createSymbolicLink(atPath: target.path, withDestinationPath: entry.t!)
            case .symlink: break
            }
        }

        entries = incomingEntries
        written = entries.enumerated().map { index, entry in
            index < cursor ? entry.s : (index == cursor ? offset : 0)
        }
        received = written.reduce(0, +)
        resumedFrom = received
        manifestSeconds = Date().timeIntervalSince(startedAt)
        journal.cursor = cursor
        journal.offset = offset
        journal.doneBytes = received
        store.saveManifest(journal.id, entries)
        store.save(journal)
        ready = true
        DispatchQueue.main.async { [received] in self.reporter.job.restart(at: received) }
        reporter.state(.transferring)

        var point = Data(); point.put(UInt32(cursor)); point.put(UInt64(offset))
        connection?.send(content: TransferWire.frame(.resumeAt, point), completion: .contentProcessed { _ in })
    }

    private func applyXattr(_ payload: Data) throws {
        guard let index = payload.get(UInt32.self, at: 0).map(Int.init), entries.indices.contains(index),
              let nameLength = payload.get(UInt16.self, at: 4).map(Int.init),
              let name = payload.slice(from: 6, length: nameLength).map({ String(decoding: $0, as: UTF8.self) }),
              let value = payload.slice(from: 6 + nameLength) else { throw ReceiveError("Damaged file metadata.") }
        guard !TransferWire.skippedXattrs.contains(name) else { return }
        // Metadata that this volume can't store is skipped rather than failing the project.
        let path = url(entries[index].p).path
        if entries[index].k == .file { // metadata arrives before data; files are created on first write
            let fd = open(path, O_WRONLY | O_CREAT, 0o644)
            if fd >= 0 { close(fd) }
        }
        Xattr.set(path, name, value)
    }

    private func write(_ payload: Data) throws {
        guard let index = payload.get(UInt32.self, at: 0).map(Int.init), entries.indices.contains(index),
              entries[index].k == .file, let offset = payload.get(UInt64.self, at: 4).map(Int64.init),
              let bytes = payload.slice(from: 12) else { throw ReceiveError("Damaged file data.") }
        guard offset == written[index], offset + Int64(bytes.count) <= entries[index].s else {
            throw ReceiveError("File data arrived out of order.")
        }
        if handleIndex != index {
            try closeHandle()
            let fd = open(url(entries[index].p).path, O_WRONLY | O_CREAT | (offset == 0 ? O_TRUNC : 0), 0o644)
            try Self.posix(fd >= 0)
            let h = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
            try h.seek(toOffset: UInt64(offset))
            handle = h
            handleIndex = index
            hashQueue.async { self.hasher = SHA256() }
        }
        hashQueue.async { self.hasher.update(data: bytes) } // overlaps with the write below
        try handle!.write(contentsOf: bytes)
        written[index] += Int64(bytes.count)
        received += Int64(bytes.count)
        sinceCheckpoint += Int64(bytes.count)
        reporter.report(received)
    }

    private func verifyDigest(_ payload: Data) throws {
        guard let index = payload.get(UInt32.self, at: 0).map(Int.init), index == handleIndex,
              let digest = payload.slice(from: 20, length: 32) else { throw ReceiveError("Damaged checksum.") }
        let matches = hashQueue.sync { () -> Bool in // waits for this chunk's queued hashing
            defer { hasher = SHA256() }
            return Data(hasher.finalize()) == digest
        }
        guard matches else { throw ReceiveError("A file didn’t match its checksum. Nothing was saved.") }
        var ack = Data(); ack.put(UInt64(received - resumedFrom))
        connection?.send(content: TransferWire.frame(.ack, ack), completion: .contentProcessed { _ in })
        if sinceCheckpoint >= TransferWire.checkpointWindow || Date().timeIntervalSince(lastCheckpoint) >= 1 {
            try checkpoint(index: index)
        }
    }

    /// Makes verified bytes durable, then records them. Everything before `index` is already
    /// closed and synced, so after a crash at most one window is sent again.
    private func checkpoint(index: Int) throws {
        try handle?.synchronize()
        let synced = syncLock.withLock { syncedThrough }
        if lastClosed > synced {
            // Earlier files are still flushing: record only what is already durable.
            journal.cursor = synced + 1
            journal.offset = 0
        } else if written[index] >= entries[index].s {
            journal.cursor = index + 1
            journal.offset = 0
        } else {
            journal.cursor = index
            journal.offset = written[index]
        }
        journal.doneBytes = received
        store.save(journal)
        sinceCheckpoint = 0
        lastCheckpoint = Date()
    }

    private func closeHandle() throws {
        guard let closing = handle else { return }
        let index = handleIndex
        handle = nil
        handleIndex = -1
        lastClosed = index
        syncSlots.wait()
        syncQueue.async {
            let ok = (try? closing.synchronize()) != nil
            try? closing.close()
            self.syncLock.withLock { if ok { self.syncedThrough = index } else { self.syncFailed = true } }
            self.syncSlots.signal()
        }
    }

    private func commit() throws {
        try closeHandle()
        syncQueue.sync {} // every file durable before anything is published
        if syncLock.withLock({ syncFailed }) { throw CocoaError(.fileWriteUnknown) }
        reporter.report(received, force: true)
        reporter.state(.verifying)
        guard entries.indices.allSatisfy({ entries[$0].k != .file || written[$0] == entries[$0].s }) else {
            throw ReceiveError("Some files arrived incomplete. Nothing was saved.")
        }
        let fm = FileManager.default
        // The owner always keeps read/write (and search on folders) so the tree can be moved and replaced.
        for entry in entries where entry.k != .symlink {
            guard let mode = entry.x else { continue }
            chmod(url(entry.p).path, mode_t(mode & 0o777 | (entry.k == .directory ? 0o700 : 0o600)))
        }
        // Timestamps last, deepest first, so writing children doesn't bump a folder's date.
        for entry in entries.reversed() where entry.k != .symlink {
            try? fm.setAttributes([.modificationDate: Date(timeIntervalSince1970: entry.m)], ofItemAtPath: url(entry.p).path)
        }
        let tops = entries.filter { !$0.p.contains("/") }
        let source = tops.count == 1 ? url(tops[0].p) : payloadRoot
        let name = tops.count == 1 ? tops[0].p : "From \(journal.peerName)"
        let published = Self.freeURL(in: destination, name: name)
        // Same volume, so this rename publishes the whole tree at once.
        try fm.moveItem(at: source, to: published)
        try? fm.removeItem(at: staging)
        connection?.send(content: TransferWire.frame(.complete), completion: .contentProcessed { _ in })
        let elapsed = Date().timeIntervalSince(startedAt)
        let total = entries.reduce(Int64(0)) { $0 + $1.s }
        Metrics.log.notice("""
            recv-complete bytes=\(total, privacy: .public) attempt-bytes=\(total - self.resumedFrom, privacy: .public) \
            entries=\(self.entries.count, privacy: .public) elapsed=\(elapsed, format: .fixed(precision: 3), privacy: .public) \
            manifest=\(self.manifestSeconds, format: .fixed(precision: 3), privacy: .public) \
            goodput=\(Metrics.mbps(total - self.resumedFrom, elapsed), format: .fixed(precision: 1), privacy: .public) \
            peakMB=\(Metrics.peakMemoryMB(), format: .fixed(precision: 1), privacy: .public)
            """)
        let thumbnail = tops.count == 1 && tops[0].k == .file ? Thumbnail.make(published) : nil
        DispatchQueue.main.async { self.reporter.job.published = published; self.reporter.job.thumbnail = thumbnail }
        end(.complete)
    }

    /// "Name", then "Name 2", "Name 3"… keeping the extension, so existing items stay intact.
    static func freeURL(in folder: URL, name: String) -> URL {
        let fm = FileManager.default
        var candidate = folder.appending(path: name)
        let ext = (name as NSString).pathExtension
        let base = (name as NSString).deletingPathExtension
        var n = 2
        while fm.fileExists(atPath: candidate.path) || (try? fm.destinationOfSymbolicLink(atPath: candidate.path)) != nil {
            candidate = folder.appending(path: ext.isEmpty ? "\(base) \(n)" : "\(base) \(n).\(ext)")
            n += 1
        }
        return candidate
    }

    /// Runs on `queue`. Paused keeps staging and the journal; complete, cancelled and failed clear them.
    private func end(_ state: JobState) {
        guard !finished else { return }
        finished = true
        try? handle?.close()
        handle = nil
        listener?.cancel()
        let lanes = lanes
        queue.asyncAfter(deadline: .now() + 0.5) { lanes.forEach { $0.cancel() } }
        switch state {
        case .complete:
            store.delete(journal.id)
        case .paused:
            store.save(journal)
            DispatchQueue.main.async { [done = journal.doneBytes] in self.reporter.job.restart(at: done) }
        default:
            try? FileManager.default.removeItem(at: staging)
            store.delete(journal.id)
        }
        if scoped { destination.stopAccessingSecurityScopedResource() }
        reporter.state(state)
        DispatchQueue.main.async { self.onEnd(state) }
        queue.asyncAfter(deadline: .now() + 0.5) { self.connection?.cancel() }
    }
}

/// Small previews of image files for transfer cards (ImageIO: no full decode of big photos).
enum Thumbnail {
    static func make(_ url: URL, maxPixels: Int = 640) -> CGImage? {
        guard UTType(filenameExtension: url.pathExtension)?.conforms(to: .image) == true,
              let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                        kCGImageSourceCreateThumbnailWithTransform: true,
                                        kCGImageSourceThumbnailMaxPixelSize: maxPixels]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
    }
}
