import Foundation
import Network

extension AppModel {
    static let serviceType = "_nextroom._tcp"
    /// kDNSServiceErr_PolicyDenied: the user denied Local Network access.
    static let policyDenied: Int32 = -65570

    /// Mutual TLS 1.3 with this install's identity. Both ends must present a certificate.
    var parameters: NWParameters {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true // small chat frames and flow-control acks must not wait for Nagle coalescing
        let params = NWParameters(tls: tlsOptions(), tcp: tcp)
        params.includePeerToPeer = false // route through the discovered LAN, not AWDL
        return params
    }

    func tlsOptions() -> NWProtocolTLS.Options {
        let tls = NWProtocolTLS.Options()
        let sec = tls.securityProtocolOptions
        if let identity, let secIdentity = sec_identity_create(identity) {
            sec_protocol_options_set_local_identity(sec, secIdentity)
        }
        sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_set_peer_authentication_required(sec, true)
        // Self-signed certs: TLS proves the peer holds the key; trust is the pin checked at hello.
        sec_protocol_options_set_verify_block(sec, { _, _, complete in complete(true) }, .main)
        return tls
    }

    func startSession() {
        guard !online, profile != nil else { return }
        if identity == nil {
            do {
                identity = try DeviceIdentity.load(label: "Nextroom \(installID)", file: journals.directory
                    .deletingLastPathComponent().appending(path: "identity.p12"))
                identityFailed = false
            } catch {
                NSLog("Nextroom: device identity unavailable: %@", String(describing: error))
                identityFailed = true
                return
            }
        }
        sessionID = UUID().uuidString
        localNetworkDenied = false
        online = true

        do {
            let listener = try NWListener(using: parameters)
            var txt = NWTXTRecord()
            txt["id"] = installID
            txt["v"] = String(Wire.protocolVersion)
            listener.service = NWListener.Service(name: installID, type: Self.serviceType, domain: "local.", txtRecord: txt)
            listener.stateUpdateHandler = { [weak self] state in self?.networkState(state) }
            listener.newConnectionHandler = { [weak self] connection in self?.adopt(connection) }
            listener.start(queue: .main)
            self.listener = listener
        } catch {
            NSLog("Nextroom: listener failed to start")
        }

        let browser = NWBrowser(for: .bonjourWithTXTRecord(type: Self.serviceType, domain: "local."), using: parameters)
        browser.stateUpdateHandler = { [weak self] state in
            switch state {
            case .waiting(let error), .failed(let error): self?.checkDenied(error)
            case .ready: self?.localNetworkDenied = false
            default: break
            }
        }
        browser.browseResultsChangedHandler = { [weak self] results, _ in self?.discovered(results) }
        browser.start(queue: .main)
        self.browser = browser

        heartbeat = Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { [weak self] _ in self?.tick() }
    }

    /// The user confirmed the replacement key; the next hello from that install will be accepted.
    func trustNewKey(_ conflict: PinConflict) {
        pins[conflict.id] = conflict.keyHash
        pinConflict = nil
        backoff[conflict.id] = nil
        dialListed()
    }

    func retryNetwork() {
        let keep = wantsOnline
        endSession()
        wantsOnline = keep
        startSession()
    }

    private func networkState(_ state: NWListener.State) {
        switch state {
        case .waiting(let error), .failed(let error): checkDenied(error)
        default: break
        }
    }

    private func checkDenied(_ error: NWError) {
        if case .dns(let code) = error, code == Self.policyDenied { localNetworkDenied = true }
    }

    // MARK: Discovery

    private func discovered(_ results: Set<NWBrowser.Result>) {
        var found: [String: NWEndpoint] = [:]
        for result in results {
            guard case .bonjour(let txt) = result.metadata, let id = txt["id"], id != installID else { continue }
            // One endpoint per install; prefer Ethernet so chat and transfers don't land on Wi-Fi.
            let wired = result.interfaces.contains { $0.type == .wiredEthernet }
            if found[id] == nil || wired { found[id] = result.endpoint }
        }
        listed = found
        dialListed()
    }

    /// The lower install ID dials. Retry with backoff while discovery still lists the peer.
    func dialListed() {
        let dialing = Set(pending.values.compactMap(\.expectedID))
        let now = Date()
        for (id, endpoint) in listed where installID < id && links[id] == nil && !dialing.contains(id) {
            if let b = backoff[id], b.next > now { continue }
            adopt(NWConnection(to: endpoint, using: parameters), expectedID: id)
        }
    }

    private func adopt(_ connection: NWConnection, expectedID: String? = nil) {
        guard online, let profile else { return connection.cancel() }
        let link = Link(connection, expectedID: expectedID,
                        onFrame: { [weak self] link, frame in self?.received(frame, on: link) },
                        onClose: { [weak self] link in self?.closed(link) })
        pending[ObjectIdentifier(link)] = link
        link.start()
        link.send(.hello(id: installID, name: profile.name, color: profile.color, session: sessionID,
                         version: Wire.protocolVersion, platform: Wire.platform))
    }

    private func closed(_ link: Link) {
        pending[ObjectIdentifier(link)] = nil
        let id = link.peer?.id ?? link.expectedID
        if let id, links[id] === link { links[id] = nil; voicePeerGone(id) }
        if let id, installID < id, online {
            // A peer sends its hello before checking ours, so only a link that lasted proves it accepts us.
            let lasted = link.peer != nil && Date().timeIntervalSince(link.opened) > 30
            let attempts = Self.nextAttempt(backoff[id]?.attempts ?? 0, lasted: lasted)
            backoff[id] = (attempts, Date().addingTimeInterval(Self.retryDelay(attempts)))
        }
    }

    static func nextAttempt(_ previous: Int, lasted: Bool) -> Int { lasted ? 1 : previous + 1 }
    static func retryDelay(_ attempts: Int) -> TimeInterval { min(30, pow(2, Double(attempts - 1))) }

    private func tick() {
        let now = Date()
        for link in links.values {
            // Three missed five-second heartbeats clears the dot.
            if now.timeIntervalSince(link.lastSeen) > 15 { link.close() } else { link.send(.ping) }
        }
        for link in pending.values where link.peer == nil && now.timeIntervalSince(link.opened) > 10 { link.close() }
        dialListed()
    }

    // MARK: Frames

    private func received(_ frame: Frame, on link: Link) {
        if case .hello(let id, let name, let color, let session, let version, let platform) = frame {
            return hello(link, id: id, name: name, color: color, session: session, version: version, platform: platform)
        }
        guard let peer = link.peer, links[peer.id] === link else { return link.close() } // hello first
        switch frame {
        case .hello: break
        case .ping: break
        case .profile(let name, let color):
            guard Profile.isValid(name) else { return }
            var updated = peer
            updated.name = Profile.clean(name); updated.color = color
            link.peer = updated; known[peer.id] = updated
        case .msg(let id, let dest, let session, let body):
            incoming(id: id, dest: dest, session: session, body: body, from: peer, on: link)
        case .ack(let id):
            acked(id, by: peer.id)
        case .offer(let id, let names, let itemCount, let totalBytes):
            receivedOffer(id: id, names: names, itemCount: itemCount, totalBytes: totalBytes, from: peer)
        case .offerReply(let id, let accepted, let port, let token):
            receivedReply(id: id, accepted: accepted, port: port, token: token, from: peer.id)
        case .offerCancel(let id):
            receivedCancel(id: id, from: peer.id)
        case .resumeRequest(let id, let port, let token):
            receivedResumeRequest(id: id, port: port, token: token, from: peer.id)
        case .resumeAsk(let id):
            receivedResumeAsk(id: id, from: peer.id)
        case .speedAsk(let id, let direct):
            openSpeedSink(id: id, direct: direct, for: peer.id, on: link)
        case .speedReady(let id, let port):
            speedSinkReady(id: id, port: port, from: peer.id)
        case .voiceJoin(let room, _):
            voiceJoined(room: room, from: peer)
        case .voiceSignal(let room, let kind, let sdp, let mid, let line):
            voiceSignal(room: room, kind: kind, sdp: sdp, mid: mid, line: line, from: peer)
        case .avatar(let jpeg):
            avatars[peer.id] = jpeg.flatMap(Avatar.checked)
        case .voiceLeave(let room):
            voiceLeft(room: room, from: peer)
        case .typing(let dest):
            typing(dest: dest, from: peer)
        case .read(let ids):
            readBy(peer.id, ids: ids)
        }
    }

    private func hello(_ link: Link, id: String, name: String, color: Int, session: String, version: Int, platform: String?) {
        guard link.peer == nil, id != installID, Profile.isValid(name),
              link.expectedID == nil || link.expectedID == id else { return link.close() }
        if let existing = links[id] {
            // Same session on a second endpoint is redundant; a new session replaces a stale link.
            if existing.peer?.sessionID == session { return link.close() }
            links[id] = nil
            existing.close()
        }
        // Trust the first key seen for an install ID; block the link if it later changes.
        guard let key = DeviceIdentity.peerKeyHash(link.connection) else { return link.close() }
        if let pinned = pins[id], pinned != key {
            pinConflict = PinConflict(id: id, name: Profile.clean(name), keyHash: key)
            return link.close()
        }
        if pins[id] == nil { pins[id] = key }
        let peer = Peer(id: id, name: Profile.clean(name), color: color, sessionID: session, version: version,
                        platform: platform.map { String($0.prefix(16)) })
        link.peer = peer
        pending[ObjectIdentifier(link)] = nil
        links[id] = link
        known[id] = peer
        resumePaused(for: id) // reconnect to the pinned peer and request missing ranges only
        voiceLinkUp(link)
        if version >= 3, let photo { link.send(.avatar(jpeg: photo)) }
        testSeamPeerOnline(id)
    }
}
