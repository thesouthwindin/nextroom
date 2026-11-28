import Foundation
import Network
import Darwin
import Compression

/// Frames on the dedicated transfer connection: [kind:1][length:4 big-endian][payload].
/// Binary payloads so 1 MiB data frames are not inflated by JSON/base64.
enum TKind: UInt8 {
    case hello = 0x10   // payload: one-use token (UTF-8)
    case manifest       // JSON [ManifestEntry]; indexes continue across batches
    case manifestEnd    // [skipped:4]
    case data           // [index:4][offset:8][bytes]
    case digest         // [index:4][offset:8][length:8][sha256:32] for the preceding logical chunk
    case xattr          // [index:4][nameLength:2][name][value]
    case done
    case cancel
    case complete       // receiver -> sender after publication
    case failure        // receiver -> sender, UTF-8 reason
    case resumeAt       // receiver -> sender after the manifest: [cursor:4][offset:8]
    case ack            // receiver -> sender after each verified chunk: [verified data bytes this attempt:8]
    case join           // first frame on each extra lane: the same one-use token
    case seq            // sender -> receiver after hello, on any lane: [seq:8][kind:1][payload]
    case packed         // LZ4 data: [index:4][offset:8][rawLength:4][compressed bytes]
}

enum TransferWire {
    static let ioSize = 1 << 20          // 1 MiB reads and data frames
    static let chunkSize: Int64 = 8 << 20 // SHA-256 per 8 MiB logical chunk
    static let maxXattr = 16 << 20
    static let maxFrame = maxXattr + 1024
    static let manifestBatch = 200
    /// Parallel TLS connections per transfer, like Blip's 8 striped TCP transports on a fast LAN:
    /// one TCP flow on Wi-Fi stalls on its own congestion window long before the link is full.
    static let lanes = 8
    static let checkpointWindow: Int64 = 32 << 20 // at most this much verified work is re-sent after a pause
    /// Never copied: these describe where the file came from on the sender's Mac.
    static let skippedXattrs: Set<String> = ["com.apple.quarantine", "com.apple.provenance"]

    static func frame(_ kind: TKind, _ payload: Data = Data()) -> Data {
        var out = Data([kind.rawValue])
        out.put(UInt32(payload.count))
        out.append(payload)
        return out
    }

    /// `.seq` frame built with one copy of the payload.
    static func sequenced(_ seq: UInt64, _ kind: TKind, _ payload: Data) -> Data {
        var out = Data(capacity: payload.count + 14)
        out.append(TKind.seq.rawValue)
        out.put(UInt32(payload.count + 9))
        out.put(seq)
        out.append(kind.rawValue)
        out.append(payload)
        return out
    }

    /// LZ4 when it saves at least 1/8 (Blip compresses its stream with s2); nil when not worth it.
    static func pack(_ raw: Data) -> Data? {
        guard raw.count >= 4096 else { return nil }
        var out = Data(count: raw.count - raw.count / 8)
        let n = out.withUnsafeMutableBytes { dst in raw.withUnsafeBytes { src in
            compression_encode_buffer(dst.bindMemory(to: UInt8.self).baseAddress!, dst.count,
                                      src.bindMemory(to: UInt8.self).baseAddress!, src.count, nil, COMPRESSION_LZ4)
        } }
        guard n > 0 else { return nil }
        out.count = n
        return out
    }

    static func unpack(_ packed: Data, rawLength: Int) -> Data? {
        guard rawLength > 0, rawLength <= ioSize, !packed.isEmpty else { return nil }
        var out = Data(count: rawLength + 1) // one spare byte: a too-short declared length can't truncate silently
        let n = out.withUnsafeMutableBytes { dst in packed.withUnsafeBytes { src in
            compression_decode_buffer(dst.bindMemory(to: UInt8.self).baseAddress!, dst.count,
                                      src.bindMemory(to: UInt8.self).baseAddress!, src.count, nil, COMPRESSION_LZ4)
        } }
        guard n == rawLength else { return nil }
        out.count = n
        return out
    }

    /// Reads frames until `onFrame` returns false or the connection ends. Pull-based, so a slow
    /// writer naturally applies backpressure to the sender.
    static func readLoop(_ connection: NWConnection, onFrame: @escaping (TKind, Data) -> Bool, onEnd: @escaping () -> Void) {
        connection.receive(minimumIncompleteLength: 5, maximumLength: 5) { header, _, _, error in
            guard error == nil, let header, header.count == 5, let kind = TKind(rawValue: header[header.startIndex]),
                  let length = header.get(UInt32.self, at: 1), Int(length) <= maxFrame else { return onEnd() }
            if length == 0 {
                if onFrame(kind, Data()) { readLoop(connection, onFrame: onFrame, onEnd: onEnd) }
                return
            }
            connection.receive(minimumIncompleteLength: Int(length), maximumLength: Int(length)) { body, _, _, error in
                guard error == nil, let body, body.count == Int(length) else { return onEnd() }
                if onFrame(kind, body) { readLoop(connection, onFrame: onFrame, onEnd: onEnd) }
            }
        }
    }
}

/// Puts frames that arrive on several lanes back into the order the sender numbered them.
struct Reorder {
    private var pending: [UInt64: (TKind, Data)] = [:]
    private(set) var next: UInt64 = 0

    /// Parses a `.seq` payload; false if it is damaged or a duplicate.
    mutating func insert(_ payload: Data) -> Bool {
        guard let seq = payload.get(UInt64.self, at: 0), seq >= next, pending[seq] == nil,
              payload.count >= 9, let kind = TKind(rawValue: payload[payload.startIndex + 8]),
              let inner = payload.slice(from: 9) else { return false }
        pending[seq] = (kind, inner)
        return true
    }

    mutating func pop() -> (TKind, Data)? {
        guard let frame = pending.removeValue(forKey: next) else { return nil }
        next += 1
        return frame
    }
}

extension Data {
    mutating func put<T: FixedWidthInteger>(_ value: T) {
        Swift.withUnsafeBytes(of: value.bigEndian) { append(contentsOf: $0) }
    }

    func get<T: FixedWidthInteger>(_: T.Type, at offset: Int) -> T? {
        let size = MemoryLayout<T>.size
        guard offset >= 0, offset + size <= count else { return nil }
        let start = startIndex + offset
        return self[start..<start + size].reduce(T(0)) { $0 << 8 | T($1) }
    }

    func slice(from offset: Int, length: Int? = nil) -> Data? {
        let end = length.map { offset + $0 } ?? count
        guard offset >= 0, end <= count, offset <= end else { return nil }
        return Data(self[(startIndex + offset)..<(startIndex + end)])
    }
}

/// One item in the project tree. `p` is relative and starts with the top-level item's name.
struct ManifestEntry: Codable, Equatable {
    enum Kind: String, Codable { case file = "f", directory = "d", symlink = "l" }
    let p: String
    let k: Kind
    let s: Int64
    let m: Double  // modification time, seconds since 1970
    let t: String? // symlink target (relative, inside the tree)
    /// Permission bits (0o777), so apps and scripts stay executable. Absent from older senders.
    var x: Int? = nil
}

enum Manifest {
    /// Built off the UI thread. Includes empty folders, dotfiles and package contents.
    /// Relative symlinks inside the tree are kept; external or absolute links are skipped and counted.
    static func build(_ tops: [URL]) -> (entries: [ManifestEntry], sources: [URL], skipped: Int) {
        var entries: [ManifestEntry] = []
        var sources: [URL] = []
        var skipped = 0
        let keys: Set<URLResourceKey> = [.isDirectoryKey, .isSymbolicLinkKey, .fileSizeKey, .contentModificationDateKey]

        func add(_ url: URL, relative: String, root: URL) {
            guard let values = try? url.resourceValues(forKeys: keys) else { skipped += 1; return }
            let modified = values.contentModificationDate?.timeIntervalSince1970 ?? 0
            var st = stat()
            let mode = lstat(url.path, &st) == 0 ? Int(st.st_mode & 0o777) : nil
            if values.isSymbolicLink == true {
                guard let target = try? FileManager.default.destinationOfSymbolicLink(atPath: url.path),
                      !target.hasPrefix("/"), isInside(url.deletingLastPathComponent().appending(path: target), root)
                else { skipped += 1; return }
                entries.append(ManifestEntry(p: relative, k: .symlink, s: 0, m: modified, t: target))
            } else if values.isDirectory == true {
                entries.append(ManifestEntry(p: relative, k: .directory, s: 0, m: modified, t: nil, x: mode))
            } else {
                entries.append(ManifestEntry(p: relative, k: .file, s: Int64(values.fileSize ?? 0), m: modified, t: nil, x: mode))
            }
            sources.append(url)
        }

        for top in tops {
            let root = top.standardizedFileURL
            add(root, relative: root.lastPathComponent, root: root)
            guard entries.last?.p == root.lastPathComponent, entries.last?.k == .directory else { continue }
            let walker = FileManager.default.enumerator(at: root, includingPropertiesForKeys: Array(keys), options: []) { _, _ in
                skipped += 1
                return true
            }
            while let child = walker?.nextObject() as? URL {
                let path = child.standardizedFileURL.path
                guard path.hasPrefix(root.path + "/") else { skipped += 1; continue }
                add(child, relative: root.lastPathComponent + "/" + path.dropFirst(root.path.count + 1), root: root)
            }
        }
        return (entries, sources, skipped)
    }

    static func isInside(_ url: URL, _ root: URL) -> Bool {
        let path = url.standardizedFileURL.path
        return path == root.path || path.hasPrefix(root.path + "/")
    }

    /// Relative, no empty, "." or ".." components: cannot escape the staging root.
    static func isSafeRelative(_ path: String) -> Bool {
        guard !path.isEmpty, !path.hasPrefix("/"), !path.contains("\0") else { return false }
        return path.split(separator: "/", omittingEmptySubsequences: false).allSatisfy { !$0.isEmpty && $0 != "." && $0 != ".." }
    }
}

enum Xattr {
    static func list(_ path: String) -> [(String, Data)] {
        let size = listxattr(path, nil, 0, XATTR_NOFOLLOW)
        guard size > 0 else { return [] }
        var buffer = [CChar](repeating: 0, count: size)
        guard listxattr(path, &buffer, size, XATTR_NOFOLLOW) == size else { return [] }
        let names = buffer.split(separator: 0).map { String(decoding: $0.map { UInt8(bitPattern: $0) }, as: UTF8.self) }
        return names.compactMap { name in
            guard !TransferWire.skippedXattrs.contains(name) else { return nil }
            let length = getxattr(path, name, nil, 0, 0, XATTR_NOFOLLOW)
            guard length >= 0, length <= TransferWire.maxXattr else { return nil }
            var value = Data(count: length)
            let read = value.withUnsafeMutableBytes { getxattr(path, name, $0.baseAddress, length, 0, XATTR_NOFOLLOW) }
            return read == length ? (name, value) : nil
        }
    }

    @discardableResult
    static func set(_ path: String, _ name: String, _ value: Data) -> Bool {
        value.withUnsafeBytes { setxattr(path, name, $0.baseAddress, value.count, 0, XATTR_NOFOLLOW) } == 0
    }
}
