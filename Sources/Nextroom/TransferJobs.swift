import AppKit
import Network

/// Accepted transfers outlive the chat session: they pause on quit, sleep, Go Offline or a lost
/// link, come back in Transfers after relaunch, and resume from the receiver's last checkpoint.
extension AppModel {
    /// Paused jobs from earlier runs reappear in Transfers.
    func restoreJobs() {
        for journal in journals.all() where jobs[journal.id] == nil {
            let job = TransferJob(id: journal.id)
            job.total = journal.totalBytes
            job.done = journal.doneBytes
            job.state = .paused(journal.role == .receive ? "Resumes when \(journal.peerName) is online."
                                                         : "Resumes when \(journal.peerName) reconnects.")
            jobs[journal.id] = job
            switch journal.role {
            case .send:
                outgoing.append(OutgoingOffer(id: journal.id, peerID: journal.peerID, peerName: journal.peerName, urls: [],
                                              names: journal.names, totalBytes: journal.totalBytes, state: .accepted))
            case .receive:
                incoming.append(IncomingOffer(id: journal.id, peerID: journal.peerID, senderName: journal.peerName,
                                              names: journal.names, itemCount: journal.itemCount,
                                              totalBytes: journal.totalBytes, state: .accepted))
            }
        }
    }

    /// Receiver: open a fresh one-use listener and tell the sender where to connect.
    func startReceiver(_ journal: JobJournal, resuming: Bool) {
        guard engines[journal.id] == nil, let job = jobs[journal.id], links[journal.peerID] != nil else { return }
        var destination = Self.downloadsURL
        var scoped = false
        if let data = journal.destination {
            var stale = false
            guard let url = try? URL(resolvingBookmarkData: data, options: .withSecurityScope, relativeTo: nil,
                                     bookmarkDataIsStale: &stale) else {
                job.state = .paused("The destination folder isn’t available. Reconnect the drive, then resume.")
                return
            }
            scoped = url.startAccessingSecurityScopedResource()
            destination = url
        }
        let token = UUID().uuidString + UUID().uuidString
        let receiver = TransferReceiver(job: job, journal: journal, store: journals, destination: destination, scoped: scoped,
                                        token: token, expectedKey: pins[journal.peerID]) { [weak self] state in
            self?.engineEnded(journal.id, state)
        }
        engines[journal.id] = .receiver(receiver)
        // Also reachable Mac to Mac over Wi-Fi (awdl), which skips the router; see startSender.
        let params = parameters
        params.includePeerToPeer = true
        receiver.start(parameters: params, advertise: journal.id.uuidString) { [weak self] port in
            guard let self, let port, let link = links[journal.peerID] else { return }
            link.send(resuming ? .resumeRequest(id: journal.id, port: port, token: token)
                               : .offerReply(id: journal.id, accepted: true, port: port, token: token))
        }
    }

    /// Sender: resolve the originals and dial the receiver's listener on the chat link's address.
    func startSender(_ journal: JobJournal, port: UInt16, token: String) {
        Metrics.log.notice("send-start")
        guard engines[journal.id] == nil, let job = jobs[journal.id] else { return }
        guard let nwPort = NWEndpoint.Port(rawValue: port),
              case .hostPort(let host, _)? = links[journal.peerID]?.connection.currentPath?.remoteEndpoint else {
            job.state = .paused("Couldn’t reach \(journal.peerName).")
            return
        }
        var tops: [URL] = []
        for data in journal.sources {
            var stale = false
            let url = (try? URL(resolvingBookmarkData: data, options: .withSecurityScope, relativeTo: nil, bookmarkDataIsStale: &stale))
                ?? (try? URL(resolvingBookmarkData: data, relativeTo: nil, bookmarkDataIsStale: &stale))
            guard let url else { break }
            _ = url.startAccessingSecurityScopedResource()
            tops.append(url)
        }
        guard tops.count == journal.sources.count, !tops.isEmpty,
              tops.allSatisfy({ FileManager.default.isReadableFile(atPath: $0.path) }) else {
            tops.forEach { $0.stopAccessingSecurityScopedResource() }
            job.needsLocate = true
            job.state = .paused("Can’t find the original items. Locate them to resume.")
            return
        }
        job.needsLocate = false
        let routed = NWEndpoint.hostPort(host: host, port: nwPort)
        func launch(_ endpoint: NWEndpoint, _ params: NWParameters, direct: Bool = false) {
            weak var made: TransferSender?
            let sender = TransferSender(job: job, journal: journal, store: journals, endpoint: endpoint,
                                        parameters: params, tops: tops, token: token,
                                        expectedKey: pins[journal.peerID],
                                        // Measured 2026-11-28: direct Wi-Fi fell from 18 to 7-11 MB/s with 8 lanes.
                                        laneCount: direct ? 1 : TransferWire.lanes,
                                        connectTimeout: direct ? 5 : 20) { [weak self] state in
                guard let self else { return }
                let neverConnected = made?.didRun == false // read before engineEnded releases the sender
                engineEnded(journal.id, state)
                // The direct link was advertised but wouldn't connect: use the router instead.
                if direct, neverConnected, case .paused = state, links[journal.peerID] != nil {
                    Metrics.log.notice("direct-failed falling back to router")
                    launch(routed, parameters)
                }
            }
            made = sender
            engines[journal.id] = .sender(sender)
            sender.start()
        }
        // On Wi-Fi, Mac to Mac (like AirDrop) measured about 2x the router path (18 vs 8-10 MB/s);
        // on Ethernet the router path wins, so only Wi-Fi links look for the direct one.
        guard links[journal.peerID]?.connection.currentPath?.usesInterfaceType(.wiredEthernet) == false else {
            return launch(routed, parameters)
        }
        job.state = .connecting
        DirectLink.find(service: journal.id.uuidString, type: Self.speedServiceType, parameters: parameters, timeout: 3) { [weak self] endpoint, params in
            guard let self, engines[journal.id] == nil else { return }
            if let endpoint, let params { launch(endpoint, params, direct: true) } else { launch(routed, parameters) }
        }
    }

    func engineEnded(_ id: UUID, _ state: JobState) {
        engines[id] = nil
    }

    /// The receiver reopens; a sender asks its receiver to.
    func resumeJob(_ id: UUID) {
        guard engines[id] == nil, let journal = journals.journal(id), links[journal.peerID] != nil else { return }
        switch journal.role {
        case .receive: startReceiver(journal, resuming: true)
        case .send: links[journal.peerID]?.send(.resumeAsk(id: id))
        }
    }

    /// When a peer comes online, continue every paused job we're receiving from them.
    func resumePaused(for peerID: String) {
        for journal in journals.all() where journal.role == .receive && journal.peerID == peerID && engines[journal.id] == nil {
            resumeJob(journal.id)
        }
    }

    func receivedResumeRequest(id: UUID, port: UInt16, token: String, from peerID: String) {
        guard let journal = journals.journal(id), journal.role == .send, journal.peerID == peerID else {
            links[peerID]?.send(.offerCancel(id: id)) // we no longer have this job: let the receiver clean up
            return
        }
        if jobs[id] == nil { restoreJobs() }
        startSender(journal, port: port, token: token)
    }

    func receivedResumeAsk(id: UUID, from peerID: String) {
        guard let journal = journals.journal(id), journal.role == .receive, journal.peerID == peerID else { return }
        resumeJob(id)
    }

    /// Cancel or discard: both peers drop the job, its staging and checkpoints (eventually, if offline).
    func cancelJob(_ id: UUID) {
        switch engines[id] {
        case .sender(let sender): sender.cancel()
        case .receiver(let receiver): receiver.cancel()
        case nil:
            if let journal = journals.journal(id) {
                discardLocally(journal)
                links[journal.peerID]?.send(.offerCancel(id: id))
            }
            jobs[id]?.state = .cancelled
        }
    }

    func receivedCancel(id: UUID, from peerID: String) {
        setIncoming(id) { if $0.peerID == peerID { $0.state = .cancelled } }
        setOutgoing(id) { if $0.peerID == peerID { $0.state = .cancelled } }
        guard let journal = journals.journal(id), journal.peerID == peerID else { return }
        switch engines[id] {
        case .sender(let sender): sender.cancel()
        case .receiver(let receiver): receiver.cancel()
        case nil:
            discardLocally(journal)
            if let job = jobs[id], !job.state.finished { job.state = .cancelled }
        }
    }

    func discardLocally(_ journal: JobJournal) {
        if journal.role == .receive {
            var destination = Self.downloadsURL
            var scoped = false
            var stale = false
            if let data = journal.destination,
               let url = try? URL(resolvingBookmarkData: data, options: .withSecurityScope, relativeTo: nil, bookmarkDataIsStale: &stale) {
                destination = url
                scoped = url.startAccessingSecurityScopedResource()
            }
            try? FileManager.default.removeItem(at: TransferReceiver.stagingURL(in: destination, id: journal.id))
            if scoped { destination.stopAccessingSecurityScopedResource() }
        }
        journals.delete(journal.id)
    }

    /// Session end keeps accepted jobs: pause them and drop everything else.
    func pauseAllJobs(_ reason: String) {
        for engine in engines.values {
            switch engine {
            case .sender(let sender): sender.pause(reason)
            case .receiver(let receiver): receiver.pause(reason)
            }
        }
        engines = [:]
        let kept = Set(journals.all().map(\.id))
        jobs = jobs.filter { kept.contains($0.key) }
        outgoing = outgoing.filter { kept.contains($0.id) }
        incoming = incoming.filter { kept.contains($0.id) }
    }

    /// The sender's originals moved: pick them again and resume.
    func locateOriginals(_ id: UUID) {
        guard var journal = journals.journal(id), journal.role == .send else { return }
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = true
        panel.prompt = "Locate"
        panel.message = "Locate: " + journal.names.prefix(3).joined(separator: ", ")
        guard panel.runModal() == .OK, !panel.urls.isEmpty else { return }
        journal.sources = panel.urls.compactMap {
            try? $0.bookmarkData(options: .withSecurityScope, includingResourceValuesForKeys: nil, relativeTo: nil)
        }
        journals.save(journal)
        jobs[id]?.needsLocate = false
        jobs[id]?.state = .paused("Ready to resume.")
        resumeJob(id)
    }
}
