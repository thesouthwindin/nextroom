import SwiftUI

/// The drop window: Finder service, folder buttons, roster drops and the chat + button all open this.
struct SendView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismissWindow) private var dismissWindow
    @State private var targeted = false

    private var recipientName: String? {
        model.sendDraft.recipient.flatMap { model.known[$0] }.map(model.displayName)
    }

    var body: some View {
        @Bindable var model = model
        let draft = model.sendDraft
        VStack(alignment: .leading, spacing: 12) {
            if !model.online {
                Label("Go online to send files.", systemImage: "wifi.slash").foregroundStyle(.secondary)
                Button("Go Online") { model.goOnline() }.disabled(model.profile == nil)
            } else if model.onlinePeers.isEmpty {
                Label("Nobody online yet", systemImage: "person.2.slash").foregroundStyle(.secondary)
            } else {
                Picker("To", selection: $model.sendDraft.recipient) {
                    Text("Choose a person").tag(String?.none)
                    ForEach(model.onlinePeers) { peer in
                        Text(model.displayName(peer)).tag(Optional(peer.id))
                    }
                }
            }

            dropZone

            if !draft.urls.isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(draft.urls, id: \.self) { url in
                        HStack {
                            Image(nsImage: NSWorkspace.shared.icon(forFile: url.path)).resizable().frame(width: 16, height: 16)
                                .accessibilityHidden(true)
                            Text(url.lastPathComponent).lineLimit(1).truncationMode(.middle)
                            Spacer()
                            Button { model.removeItem(url) } label: { Image(systemName: "xmark.circle.fill") }
                                .buttonStyle(.plain).foregroundStyle(.secondary)
                                .accessibilityLabel("Remove \(url.lastPathComponent)")
                        }
                        .font(.system(size: 12))
                    }
                }
                summaryLine(draft)
            }

            HStack {
                Spacer()
                Button("Cancel") { model.sendDraft = SendDraft(); dismissWindow(id: "send") }
                    .keyboardShortcut(.cancelAction)
                Button("Send") { model.sendOffer(); dismissWindow(id: "send") }
                    .keyboardShortcut(.defaultAction)
                    .buttonStyle(.borderedProminent)
                    .disabled(!model.canSendOffer)
            }
        }
        .padding(16)
        .frame(width: 340)
        .background(Palette.chat)
        .navigationTitle(recipientName.map { "Send to \($0)" } ?? "Share with Nextroom")
    }

    private var dropZone: some View {
        VStack(spacing: 8) {
            Image(systemName: "folder.fill.badge.plus").font(.system(size: 34)).foregroundStyle(Palette.accent)
                .accessibilityHidden(true)
            Text("Drop files or folders").font(.headline)
            Button("Choose Items…") { model.chooseItems() }
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 22)
        .background(RoundedRectangle(cornerRadius: 12).fill(targeted ? Palette.accent.opacity(0.15) : Palette.incoming))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(targeted ? Palette.accent : .white.opacity(0.12),
                                                                style: StrokeStyle(lineWidth: 1, dash: [5])))
        .dropDestination(for: URL.self) { urls, _ in
            model.addItems(urls.filter(\.isFileURL))
            return true
        } isTargeted: { targeted = $0 }
    }

    @ViewBuilder
    private func summaryLine(_ draft: SendDraft) -> some View {
        let count = draft.urls.count
        if let summary = draft.summary {
            Text("\(count) item\(count == 1 ? "" : "s") · \(Inventory.bytes(summary.bytes))")
                .font(.system(size: 12)).foregroundStyle(.secondary)
            if summary.unreadable > 0 {
                HStack {
                    Label("Nextroom can’t read some of these items.", systemImage: "exclamationmark.triangle")
                        .foregroundStyle(.orange)
                    Button("Choose Again…") { model.chooseItems(near: draft.urls.first) }
                }
                .font(.system(size: 12))
            }
        } else {
            HStack(spacing: 6) {
                ProgressView().controlSize(.small)
                Text("Counting \(count) item\(count == 1 ? "" : "s")…")
            }
            .font(.system(size: 12)).foregroundStyle(.secondary)
        }
    }
}

/// A file transfer shown in the chat with that person, on the sender's side of the transcript.
private struct TransferCard<Content: View>: View {
    let outgoing: Bool
    let names: [String]
    let count: Int
    let bytes: Int64
    @ViewBuilder let content: Content
    @Environment(\.colorSchemeContrast) private var contrast

    private var title: String {
        guard let first = names.first else { return "Files" }
        return count > 1 ? "\(first) and \(count - 1) more" : first
    }

    var body: some View {
        HStack {
            if outgoing { Spacer(minLength: 40) }
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 10) {
                    Image(systemName: outgoing ? "arrow.up.doc.fill" : "arrow.down.doc.fill")
                        .font(.system(size: 20)).foregroundStyle(Palette.accent).frame(width: 26)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(title).font(.system(size: 13, weight: .semibold)).lineLimit(1).truncationMode(.middle)
                        Text("\(count) item\(count == 1 ? "" : "s") · \(Inventory.bytes(bytes))")
                            .font(.system(size: 11)).foregroundStyle(.secondary)
                    }
                }
                content
            }
            .padding(12)
            .frame(maxWidth: 300, alignment: .leading)
            .background(outgoing ? Palette.outgoing.opacity(0.6) : Palette.incoming,
                        in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).stroke(.white.opacity(contrast == .increased ? 0.6 : 0.06)))
            if !outgoing { Spacer(minLength: 40) }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel("\(outgoing ? "Sending" : "Receiving") \(title), \(Inventory.bytes(bytes))")
    }
}

/// Progress, smoothed MB/s, the link in use, time left, and Verifying / Complete / Paused states.
struct JobProgress: View {
    @Environment(AppModel.self) private var model
    let job: TransferJob
    let incoming: Bool
    let peerID: String

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            switch job.state {
            case .connecting:
                ProgressView().progressViewStyle(.linear)
                line("Connecting…")
            case .transferring, .verifying:
                HStack(spacing: 6) {
                    ProgressView(value: Double(job.done), total: Double(max(job.total, 1)))
                    Button { model.cancelJob(job.id) } label: { Image(systemName: "xmark.circle.fill") }
                        .buttonStyle(.plain).foregroundStyle(.secondary)
                        .accessibilityLabel("Cancel transfer")
                }
                HStack {
                    Text("\(Inventory.bytes(job.done)) of \(Inventory.bytes(job.total))")
                    Spacer()
                    Text(job.state == .verifying ? "Verifying…" : speed)
                }
                .font(.system(size: 11)).foregroundStyle(.secondary)
            case .complete:
                HStack {
                    Label("Complete", systemImage: "checkmark.circle.fill").font(.system(size: 11))
                        .foregroundStyle(Palette.online)
                    Spacer()
                    if incoming, let url = job.published {
                        Button("Show in Finder") { NSWorkspace.shared.activateFileViewerSelecting([url]) }.controlSize(.small)
                    }
                }
                if job.skipped > 0 {
                    line("\(job.skipped) item\(job.skipped == 1 ? "" : "s") skipped (links outside the folder or unreadable)")
                }
            case .failed(let reason):
                line("Failed: \(reason)").foregroundStyle(.orange)
            case .cancelled:
                line("Cancelled")
            case .paused(let reason):
                ProgressView(value: Double(job.done), total: Double(max(job.total, 1)))
                line("Paused · \(reason)")
                HStack {
                    Spacer()
                    Button("Discard") { model.cancelJob(job.id) }.controlSize(.small)
                    if job.needsLocate {
                        Button("Locate…") { model.locateOriginals(job.id) }.controlSize(.small)
                    } else {
                        Button("Resume") { model.resumeJob(job.id) }.controlSize(.small)
                            .disabled(!model.isOnline(peerID))
                    }
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityValue(job.total > 0 ? "\(Int(Double(job.done) / Double(job.total) * 100)) percent" : "")
    }

    private func line(_ text: String) -> some View {
        Text(text).font(.system(size: 11)).foregroundStyle(.secondary)
    }

    private var speed: String {
        guard job.rate > 0 else { return job.via }
        let mbps = String(format: "%.0f Mbps", job.rate * 8 / 1_000_000)
        let left = Double(job.total - job.done) / job.rate
        let eta = Duration.seconds(left).formatted(.units(allowed: [.hours, .minutes, .seconds], width: .abbreviated, maximumUnitCount: 2))
        return ([mbps, job.via, "\(eta) left"].filter { !$0.isEmpty }).joined(separator: " · ")
    }
}

struct IncomingCard: View {
    @Environment(AppModel.self) private var model
    let offer: IncomingOffer

    var body: some View {
        let online = model.isOnline(offer.peerID)
        TransferCard(outgoing: false, names: offer.names, count: offer.itemCount, bytes: offer.totalBytes) {
            switch offer.state {
            case .waiting:
                HStack(spacing: 4) {
                    Text("Save to \(model.destinationName)")
                    Button("Change…") { model.chooseDestination() }.buttonStyle(.link)
                }
                .font(.system(size: 11)).foregroundStyle(.secondary)
                HStack {
                    if !online { Text("\(offer.senderName) is offline").font(.system(size: 11)).foregroundStyle(.secondary) }
                    Spacer()
                    Button("Decline") { model.decline(offer) }
                    Button("Accept") { model.accept(offer) }.buttonStyle(.borderedProminent).disabled(!online)
                }
                .controlSize(.small)
            case .accepted:
                if let job = model.jobs[offer.id] { JobProgress(job: job, incoming: true, peerID: offer.peerID) }
            case .declined:
                Text("Declined").font(.system(size: 11)).foregroundStyle(.secondary)
            case .cancelled:
                Text("\(offer.senderName) cancelled this").font(.system(size: 11)).foregroundStyle(.secondary)
            }
        }
    }
}

struct OutgoingCard: View {
    @Environment(AppModel.self) private var model
    let offer: OutgoingOffer

    var body: some View {
        let name = model.known[offer.peerID].map(model.displayName) ?? (offer.peerName.isEmpty ? "them" : offer.peerName)
        TransferCard(outgoing: true, names: offer.names, count: offer.names.count, bytes: offer.totalBytes) {
            if offer.state == .accepted, let job = model.jobs[offer.id] {
                JobProgress(job: job, incoming: false, peerID: offer.peerID)
            } else {
                HStack {
                    Text(status(name)).font(.system(size: 11)).foregroundStyle(.secondary)
                    Spacer()
                    if offer.state == .waiting { Button("Cancel") { model.cancelOffer(offer) }.controlSize(.small) }
                }
            }
        }
    }

    private func status(_ name: String) -> String {
        switch offer.state {
        case .waiting: "Waiting for \(name) to accept"
        case .accepted: "\(name) accepted"
        case .declined: "\(name) declined"
        case .cancelled: "Cancelled"
        }
    }
}
