import Foundation

/// The durable record of an accepted transfer. Chat lives in RAM; this survives quit and crash.
/// Completion, cancel or explicit discard deletes it.
struct JobJournal: Codable, Equatable {
    enum Role: String, Codable { case send, receive }
    let id: UUID
    let role: Role
    let peerID: String   // pinned install ID; resume only talks to this peer
    let peerName: String
    let names: [String]
    let itemCount: Int
    let totalBytes: Int64
    /// Send: security-scoped bookmarks of the selected items.
    var sources: [Data] = []
    /// Receive: bookmark of the chosen folder; nil means Downloads.
    var destination: Data?
    /// Receive: first manifest entry not yet durably complete, and verified bytes within it.
    var cursor = 0
    var offset: Int64 = 0
    var doneBytes: Int64 = 0
}

/// One JSON file per job plus its manifest, under Application Support, per install.
final class JournalStore {
    let directory: URL
    private let lock = NSLock()

    init(installID: String) {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        directory = base.appending(path: "Nextroom/\(installID)/Jobs", directoryHint: .isDirectory)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    private func url(_ id: UUID, _ suffix: String) -> URL { directory.appending(path: "\(id.uuidString).\(suffix)") }

    func save(_ journal: JobJournal) {
        guard let data = try? JSONEncoder().encode(journal) else { return }
        lock.withLock { try? data.write(to: url(journal.id, "job.json"), options: .atomic) }
    }

    func saveManifest(_ id: UUID, _ entries: [ManifestEntry]) {
        guard let data = try? JSONEncoder().encode(entries) else { return }
        lock.withLock { try? data.write(to: url(id, "manifest.json"), options: .atomic) }
    }

    func manifest(_ id: UUID) -> [ManifestEntry]? {
        lock.withLock { (try? Data(contentsOf: url(id, "manifest.json"))).flatMap { try? JSONDecoder().decode([ManifestEntry].self, from: $0) } }
    }

    func journal(_ id: UUID) -> JobJournal? {
        lock.withLock { (try? Data(contentsOf: url(id, "job.json"))).flatMap { try? JSONDecoder().decode(JobJournal.self, from: $0) } }
    }

    func all() -> [JobJournal] {
        let files = (try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)) ?? []
        return files.filter { $0.lastPathComponent.hasSuffix(".job.json") }
            .compactMap { UUID(uuidString: String($0.lastPathComponent.dropLast(".job.json".count))) }
            .compactMap(journal)
    }

    func delete(_ id: UUID) {
        lock.withLock {
            try? FileManager.default.removeItem(at: url(id, "job.json"))
            try? FileManager.default.removeItem(at: url(id, "manifest.json"))
        }
    }
}
