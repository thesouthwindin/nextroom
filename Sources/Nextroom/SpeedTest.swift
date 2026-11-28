import Foundation
import Network

/// Built-in network speed test (stands in for iperf3): 6 s of data over the same parallel TLS
/// lanes a transfer uses, with no disk or hashing, first through the router, then Mac to Mac (AWDL, like AirDrop).
struct SpeedResult {
    var network: String?
    var direct: String?
    var running = true
}

extension AppModel {
    static let speedServiceType = "_nextroom-t._tcp"

    func testSpeed(with peerID: String) {
        guard links[peerID] != nil, speedTests[peerID]?.running != true else { return }
        speedTests[peerID] = SpeedResult()
        askSpeed(peerID, direct: false)
    }

    private func askSpeed(_ peerID: String, direct: Bool) {
        let id = UUID()
        speedPending[id] = (peerID, direct)
        links[peerID]?.send(.speedAsk(id: id, direct: direct))
        DispatchQueue.main.asyncAfter(deadline: .now() + 30) { [weak self] in
            guard let self, speedPending.removeValue(forKey: id) != nil else { return }
            speedFinished(peerID, direct: direct, rate: nil, via: "no answer")
        }
    }

    /// Asker: the peer's sink is listening; connect and measure.
    func speedSinkReady(id: UUID, port: UInt16, from peerID: String) {
        guard let (expected, direct) = speedPending[id], expected == peerID else { return }
        let done: (Double?, String) -> Void = { [weak self] rate, via in
            guard let self, speedPending.removeValue(forKey: id) != nil else { return }
            speedFinished(peerID, direct: direct, rate: rate, via: via)
        }
        if direct {
            DirectLink.find(service: id.uuidString, type: Self.speedServiceType, parameters: parameters) { [weak self] endpoint, params in
                guard let self else { return }
                guard let endpoint, let params else { return done(nil, "no direct Wi-Fi link") }
                SpeedSender.run(to: endpoint, using: params, expectedKey: pins[peerID], lanes: 1, completion: done)
            }
        } else {
            guard let nwPort = NWEndpoint.Port(rawValue: port),
                  case .hostPort(let host, _)? = links[peerID]?.connection.currentPath?.remoteEndpoint else { return }
            SpeedSender.run(to: .hostPort(host: host, port: nwPort), using: parameters, expectedKey: pins[peerID],
                            lanes: TransferWire.lanes, completion: done)
        }
    }

    private func speedFinished(_ peerID: String, direct: Bool, rate: Double?, via: String) {
        let text = rate.map { String(format: "%.0f Mbps", $0 * 8 / 1_000_000) + (via.isEmpty ? "" : " (\(via))") }
            ?? "not available" + (via.isEmpty ? "" : " (\(via))")
        Metrics.log.notice("speedtest direct=\(direct, privacy: .public) result=\(text, privacy: .public)")
        if direct {
            speedTests[peerID]?.direct = text
            speedTests[peerID]?.running = false
        } else {
            speedTests[peerID]?.network = text
            askSpeed(peerID, direct: true)
        }
    }

    /// Peer: open a one-use sink that discards what arrives, then say where it is.
    func openSpeedSink(id: UUID, direct: Bool, for peerID: String, on link: Link) {
        guard speedSinks[id] == nil, speedSinks.count < 2 else { return }
        let params = parameters
        params.includePeerToPeer = direct
        guard let sink = try? SpeedSink(params: params, advertise: direct ? id.uuidString : nil, expectedKey: pins[peerID]) else { return }
        speedSinks[id] = sink
        sink.start(ready: { port in
            if let port { link.send(.speedReady(id: id, port: port)) }
        }, ended: { [weak self] in self?.speedSinks[id] = nil })
    }
}

final class SpeedSink {
    private let listener: NWListener
    private var connections: [NWConnection] = []
    private let expectedKey: String?
    private let queue = DispatchQueue(label: "nextroom.speed.sink")
    private var ended: (() -> Void)?

    init(params: NWParameters, advertise name: String?, expectedKey: String?) throws {
        listener = try NWListener(using: params)
        if let name { listener.service = NWListener.Service(name: name, type: AppModel.speedServiceType) }
        self.expectedKey = expectedKey
    }

    /// `ready` and `ended` run on the main queue.
    func start(ready: @escaping (UInt16?) -> Void, ended: @escaping () -> Void) {
        self.ended = ended
        listener.newConnectionHandler = { [weak self] in self?.adopt($0) }
        listener.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready: DispatchQueue.main.async { ready(self?.listener.port?.rawValue) }
            case .failed: self?.stop()
            default: break
            }
        }
        listener.start(queue: queue)
        queue.asyncAfter(deadline: .now() + 30) { [weak self] in self?.stop() }
    }

    private func adopt(_ incoming: NWConnection) {
        guard connections.count < TransferWire.lanes else { return incoming.cancel() }
        connections.append(incoming)
        if connections.count == TransferWire.lanes { listener.cancel() }
        incoming.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready:
                // Only the Mac that asked may use the sink.
                guard let self, DeviceIdentity.peerKeyHash(incoming) == expectedKey else { return self?.stop() ?? () }
                drain(incoming)
            case .failed, .cancelled: self?.stop()
            default: break
            }
        }
        incoming.start(queue: DispatchQueue(label: "nextroom.speed.lane", target: queue))
    }

    private func drain(_ c: NWConnection) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 4 << 20) { [weak self] data, _, complete, error in
            if error != nil || complete || data == nil { return self?.stop() ?? () }
            self?.drain(c)
        }
    }

    private func stop() {
        listener.cancel()
        connections.forEach { $0.cancel() }
        if let ended { self.ended = nil; DispatchQueue.main.async(execute: ended) }
    }
}

enum SpeedSender {
    static let seconds = 6.0
    static let warmup = 1.0 // skip TCP slow start and the send buffer filling

    /// Calls back on the main queue with bytes per second (nil on failure) and the link used.
    static func run(to endpoint: NWEndpoint, using params: NWParameters, expectedKey: String?, lanes count: Int,
                    completion: @escaping (Double?, String) -> Void) {
        let queue = DispatchQueue(label: "nextroom.speed.send", qos: .userInitiated)
        let lanes = (0..<count).map { _ in NWConnection(to: endpoint, using: params) }
        let chunk = Data(count: 1 << 20)
        var done = false, counted: Int64 = 0
        var started = false, start = Date(), measureFrom = Date()
        var via = ""

        func finish(_ rate: Double?) {
            guard !done else { return }
            done = true
            lanes.forEach { $0.cancel() }
            DispatchQueue.main.async { completion(rate, via) }
        }

        /// Each lane keeps 4 MiB queued: every completed send starts the next.
        func pump(_ c: NWConnection) {
            guard !done else { return }
            let now = Date()
            if now.timeIntervalSince(start) >= seconds {
                return finish(Double(counted) / now.timeIntervalSince(measureFrom))
            }
            c.send(content: chunk, completion: .contentProcessed { error in
                if error != nil { return finish(nil) }
                if Date().timeIntervalSince(start) >= warmup { counted += Int64(chunk.count) }
                pump(c)
            })
        }

        for c in lanes { c.stateUpdateHandler = { state in
            switch state {
            case .ready:
                guard DeviceIdentity.peerKeyHash(c) == expectedKey else { return finish(nil) }
                guard !started else { return (0..<4).forEach { _ in pump(c) } } // the clock runs from the first lane
                started = true
                let path = c.currentPath
                let names = path?.availableInterfaces.map(\.name).joined(separator: ",") ?? ""
                via = names.contains("awdl") ? "Direct Wi-Fi"
                    : path?.usesInterfaceType(.wiredEthernet) == true ? "Ethernet"
                    : path?.usesInterfaceType(.wifi) == true ? "Wi-Fi" : names
                Metrics.log.notice("speedtest-ready interfaces=\(names, privacy: .public)")
                start = Date()
                measureFrom = start.addingTimeInterval(warmup)
                (0..<4).forEach { _ in pump(c) }
            case .failed, .cancelled: finish(nil)
            case .waiting(let error):
                Metrics.log.notice("speedtest-waiting \(String(describing: error), privacy: .public)")
            default: break
            }
        }
        c.start(queue: queue) }
        queue.asyncAfter(deadline: .now() + 20) { finish(nil) }
    }
}

/// Finds a Bonjour service on the Mac-to-Mac Wi-Fi interface (awdl, what AirDrop uses) and returns
/// connection parameters pinned to that interface, so the router is skipped.
enum DirectLink {
    static func find(service name: String, type: String, parameters: NWParameters,
                     timeout: Double = 8, completion: @escaping (NWEndpoint?, NWParameters?) -> Void) {
        let browseParams = NWParameters()
        browseParams.includePeerToPeer = true
        let browser = NWBrowser(for: .bonjour(type: type, domain: nil), using: browseParams)
        var finished = false
        func finish(_ endpoint: NWEndpoint?, _ params: NWParameters?) {
            guard !finished else { return }
            finished = true
            browser.cancel()
            completion(endpoint, params)
        }
        browser.browseResultsChangedHandler = { results, _ in
            for result in results {
                guard case .service(let found, _, _, _) = result.endpoint, found == name else { continue }
                let names = result.interfaces.map(\.name)
                Metrics.log.notice("direct-browse interfaces=\(names.joined(separator: ","), privacy: .public)")
                guard let awdl = result.interfaces.first(where: { $0.name.hasPrefix("awdl") }) else { continue }
                parameters.includePeerToPeer = true
                parameters.requiredInterface = awdl
                return finish(result.endpoint, parameters)
            }
        }
        browser.start(queue: .main)
        DispatchQueue.main.asyncAfter(deadline: .now() + timeout) { finish(nil, nil) }
    }
}
