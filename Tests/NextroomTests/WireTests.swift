import XCTest
import CryptoKit
@testable import Nextroom

final class WireTests: XCTestCase {
    func testRoundTrip() throws {
        let frame = Frame.msg(id: UUID(), dest: "flat", session: "s1", body: "Meet you there")
        let data = try Wire.encode(frame)
        let length = try XCTUnwrap(Wire.bodyLength(header: data.prefix(Wire.headerSize)))
        XCTAssertEqual(length, data.count - Wire.headerSize)
        XCTAssertEqual(try Wire.decode(data.dropFirst(Wire.headerSize)), frame)
    }

    func testRejectsOversizeAndUnknownVersion() {
        XCTAssertNil(Wire.bodyLength(header: Data([1, 0, 0, 0x40, 0x01]))) // 16 KiB + 1
        XCTAssertNil(Wire.bodyLength(header: Data([2, 0, 0, 0, 5])))
        XCTAssertThrowsError(try Wire.encode(.msg(id: UUID(), dest: "flat", session: "s", body: String(repeating: "x", count: 17_000))))
    }

    func testReconnectBackoff() {
        var attempts = 0
        let delays = (1...7).map { _ in attempts = AppModel.nextAttempt(attempts, lasted: false); return AppModel.retryDelay(attempts) }
        XCTAssertEqual(delays, [1, 2, 4, 8, 16, 30, 30])
        XCTAssertEqual(AppModel.retryDelay(AppModel.nextAttempt(attempts, lasted: true)), 1)
    }

    func testDeliveryStatus() {
        var m = ChatMessage(id: UUID(), conv: .flat, senderID: "me", senderName: "Amal", senderColor: 0, body: "hi", outgoing: true)
        m.recipients = ["a": "1", "b": "2", "c": "3"]
        XCTAssertEqual(m.statusText, "Sending…")
        m.settled = true
        XCTAssertEqual(m.statusText, "Unconfirmed")
        m.acked = ["a", "b"]
        XCTAssertEqual(m.statusText, "Delivered to 2 of 3")
        m.acked.insert("c")
        XCTAssertEqual(m.statusText, "Delivered to 3")
    }

    func testSelfSignedCertificateCarriesItsKey() throws {
        let attrs: [String: Any] = [kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeySizeInBits as String: 256]
        let key = try XCTUnwrap(SecKeyCreateRandomKey(attrs as CFDictionary, nil))
        let cert = try DeviceIdentity.certificate(commonName: "Nextroom test", privateKey: key)
        XCTAssertEqual(SecCertificateCopySubjectSummary(cert) as String?, "Nextroom test")
        let pub = try XCTUnwrap(SecKeyCopyPublicKey(key))
        XCTAssertEqual(SecCertificateCopyKey(cert).flatMap { SecKeyCopyExternalRepresentation($0, nil) } as Data?,
                       SecKeyCopyExternalRepresentation(pub, nil) as Data?)
        XCTAssertEqual(DeviceIdentity.keyHash(cert)?.count, 64)
    }

    func testTopLevelDropsDescendantsAndDuplicates() {
        let urls = ["/v/Shoot", "/v/Shoot/A001.mov", "/v/Shoot", "/v/Shoot2", "/v/notes.txt"].map { URL(fileURLWithPath: $0) }
        XCTAssertEqual(Inventory.topLevel(urls).map(\.path), ["/v/Shoot", "/v/Shoot2", "/v/notes.txt"])
    }

    func testSummarizeCountsHiddenEmptyAndSkipsSymlinks() throws {
        let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        let fm = FileManager.default
        try fm.createDirectory(at: root.appending(path: "Empty"), withIntermediateDirectories: true)
        try Data(count: 100).write(to: root.appending(path: ".hidden"))
        try Data(count: 50).write(to: root.appending(path: "clip.mov"))
        try fm.createSymbolicLink(at: root.appending(path: "outside"), withDestinationURL: URL(fileURLWithPath: "/usr"))
        defer { try? fm.removeItem(at: root) }
        let summary = Inventory.summarize([root])
        XCTAssertEqual(summary.bytes, 150)
        XCTAssertEqual(summary.entries, 5) // root, Empty, .hidden, clip.mov, outside
        XCTAssertEqual(summary.unreadable, 0)
    }

    func testOfferFrameFitsControlCap() throws {
        let names = (0..<Wire.maxOfferNames).map { _ in String(repeating: "é", count: 255) }
        XCTAssertNoThrow(try Wire.encode(.offer(id: UUID(), names: names, itemCount: 5000, totalBytes: 64_000_000_000)))
    }

    func testUnsafePathsRejected() {
        for bad in ["", "/etc/passwd", "a/../../x", "a//b", "./a", "a/..", "a\0b"] {
            XCTAssertFalse(Manifest.isSafeRelative(bad), bad)
        }
        XCTAssertTrue(Manifest.isSafeRelative("Day 03/.notes/Clip ✨.mov"))
    }

    func testManifestKeepsTreeAndSkipsExternalLinks() throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appending(path: UUID().uuidString).appending(path: "Shoot")
        try fm.createDirectory(at: root.appending(path: "Empty"), withIntermediateDirectories: true)
        try fm.createDirectory(at: root.appending(path: "Lib.fcpbundle"), withIntermediateDirectories: true)
        try Data(count: 10).write(to: root.appending(path: "Lib.fcpbundle/db"))
        try Data(count: 3).write(to: root.appending(path: ".hidden"))
        try Data(count: 1).write(to: root.appending(path: "run.sh"))
        chmod(root.appending(path: "run.sh").path, 0o755)
        try fm.createSymbolicLink(atPath: root.appending(path: "inside").path, withDestinationPath: "Lib.fcpbundle/db")
        try fm.createSymbolicLink(atPath: root.appending(path: "escape").path, withDestinationPath: "../../etc")
        try fm.createSymbolicLink(atPath: root.appending(path: "absolute").path, withDestinationPath: "/usr")
        defer { try? fm.removeItem(at: root.deletingLastPathComponent()) }

        let (entries, sources, skipped) = Manifest.build([root])
        let byPath = Dictionary(uniqueKeysWithValues: entries.map { ($0.p, $0) })
        XCTAssertEqual(entries.count, sources.count)
        XCTAssertEqual(skipped, 2)
        XCTAssertEqual(byPath["Shoot"]?.k, .directory)
        XCTAssertEqual(byPath["Shoot/Empty"]?.k, .directory)
        XCTAssertEqual(byPath["Shoot/Lib.fcpbundle/db"]?.s, 10)
        XCTAssertEqual(byPath["Shoot/.hidden"]?.s, 3)
        XCTAssertEqual(byPath["Shoot/inside"]?.t, "Lib.fcpbundle/db")
        XCTAssertNil(byPath["Shoot/escape"])
        XCTAssertEqual(byPath["Shoot/run.sh"]?.x, 0o755) // executables stay executable
        let old = try JSONDecoder().decode(ManifestEntry.self, from: Data(#"{"p":"a","k":"f","s":1,"m":0}"#.utf8))
        XCTAssertNil(old.x) // manifests from older senders still decode
        XCTAssertTrue(entries.allSatisfy { Manifest.isSafeRelative($0.p) })
    }

    func testFreeNameKeepsExistingItems() throws {
        let dir = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        XCTAssertEqual(TransferReceiver.freeURL(in: dir, name: "a.mov").lastPathComponent, "a.mov")
        try Data().write(to: dir.appending(path: "a.mov"))
        try Data().write(to: dir.appending(path: "a 2.mov"))
        XCTAssertEqual(TransferReceiver.freeURL(in: dir, name: "a.mov").lastPathComponent, "a 3.mov")
    }

    func testBinaryFieldsRoundTrip() {
        var d = Data(); d.put(UInt32(7)); d.put(UInt64(1) << 40); d.append(Data([9]))
        let sliced = d.slice(from: 0)!
        XCTAssertEqual(sliced.get(UInt32.self, at: 0), 7)
        XCTAssertEqual(sliced.get(UInt64.self, at: 4), 1 << 40)
        XCTAssertEqual(sliced.slice(from: 12), Data([9]))
        XCTAssertNil(sliced.get(UInt64.self, at: 8))
    }

    func testJournalRoundTripAndDelete() {
        let store = JournalStore(installID: "test-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: store.directory.deletingLastPathComponent()) }
        var journal = JobJournal(id: UUID(), role: .receive, peerID: "p", peerName: "Mira", names: ["Shoot"],
                                 itemCount: 1, totalBytes: 100)
        journal.cursor = 3; journal.offset = 8 << 20
        store.save(journal)
        store.saveManifest(journal.id, [ManifestEntry(p: "Shoot", k: .directory, s: 0, m: 0, t: nil)])
        XCTAssertEqual(store.all(), [journal])
        XCTAssertEqual(store.manifest(journal.id)?.count, 1)
        store.delete(journal.id)
        XCTAssertTrue(store.all().isEmpty)
        XCTAssertNil(store.manifest(journal.id))
    }

    func testDiskFullDetection() {
        let posix = NSError(domain: NSPOSIXErrorDomain, code: Int(ENOSPC))
        XCTAssertTrue(TransferReceiver.isDiskFull(NSError(domain: NSCocoaErrorDomain, code: 1, userInfo: [NSUnderlyingErrorKey: posix])))
        XCTAssertTrue(TransferReceiver.isDiskFull(CocoaError(.fileWriteOutOfSpace)))
        XCTAssertFalse(TransferReceiver.isDiskFull(CocoaError(.fileWriteNoPermission)))
    }

    func testProfileRules() {
        XCTAssertFalse(Profile.isValid("   "))
        XCTAssertTrue(Profile.isValid(String(repeating: "a", count: 32)))
        XCTAssertFalse(Profile.isValid(String(repeating: "a", count: 33)))
        XCTAssertEqual(Profile.initials("mira lopez"), "ML")
        XCTAssertEqual(Conv(key: Conv.direct("x").key), .direct("x"))
    }

    func testReorderRestoresSequenceAcrossLanes() {
        func payload(_ n: UInt64, _ body: String) -> Data {
            let frame = TransferWire.sequenced(n, .data, Data(body.utf8))
            XCTAssertEqual(frame.first, TKind.seq.rawValue)
            XCTAssertEqual(frame.get(UInt32.self, at: 1), UInt32(frame.count - 5))
            return frame.dropFirst(5)
        }
        var r = Reorder()
        XCTAssertTrue(r.insert(payload(2, "c")))
        XCTAssertTrue(r.insert(payload(1, "b")))
        XCTAssertNil(r.pop()) // 0 hasn't arrived
        XCTAssertTrue(r.insert(payload(0, "a")))
        XCTAssertFalse(r.insert(payload(1, "b"))) // duplicate
        var out = ""
        while let (kind, body) = r.pop() { XCTAssertEqual(kind, .data); out += String(decoding: body, as: UTF8.self) }
        XCTAssertEqual(out, "abc")
        XCTAssertFalse(r.insert(payload(0, "a"))) // already handled
        XCTAssertFalse(r.insert(Data([0, 1])))     // damaged
    }

    func testPackOnlyWhenItShrinks() {
        let text = Data(String(repeating: "Nextroom project file ", count: 50_000).utf8.prefix(TransferWire.ioSize))
        let packed = try! XCTUnwrap(TransferWire.pack(text))
        XCTAssertLessThan(packed.count, text.count / 2)
        XCTAssertEqual(TransferWire.unpack(packed, rawLength: text.count), text)
        XCTAssertNil(TransferWire.unpack(packed, rawLength: text.count - 1))
        var noise = Data(count: 1 << 20)
        noise.withUnsafeMutableBytes { _ = SecRandomCopyBytes(kSecRandomDefault, $0.count, $0.baseAddress!) }
        XCTAssertNil(TransferWire.pack(noise))
        XCTAssertNil(TransferWire.pack(Data(count: 10)))
    }

    /// Writes one JSON body per Frame case to android/fixtures/ (Swift's synthesized enum shape);
    /// the Android app's round-trip test reads them.
    func testWriteAndroidFixtures() throws {
        let id = UUID(uuidString: "6F9619FF-8B86-4011-B42D-00C04FC964FF")!
        let samples: [(String, Frame)] = [
            ("hello", .hello(id: "0b6c2a8e-31f4-4c5e-9d0a-5e1f2b3c4d5e", name: "Mira López", color: 3,
                             session: "A1B2C3D4-0000-4000-8000-000000000001", version: 4, platform: "mac")),
            ("hello-v3", .hello(id: "0b6c2a8e-31f4-4c5e-9d0a-5e1f2b3c4d5e", name: "Mira", color: 0,
                                session: "A1B2C3D4-0000-4000-8000-000000000001", version: 3)),
            ("profile", .profile(name: "Mira ✨", color: 1)),
            ("msg", .msg(id: id, dest: "flat", session: "A1B2C3D4-0000-4000-8000-000000000001",
                         body: "Quote \" slash / back \\ tab\t newline\n emoji 🎬 é")),
            ("ack", .ack(id: id)),
            ("ping", .ping),
            ("offer", .offer(id: id, names: ["Shoot", "notes.txt"], itemCount: 5000, totalBytes: 64_000_000_000)),
            ("offerReply", .offerReply(id: id, accepted: true, port: 61234, token: "tok-123")),
            ("offerReply-declined", .offerReply(id: id, accepted: false, port: nil, token: nil)),
            ("offerCancel", .offerCancel(id: id)),
            ("resumeRequest", .resumeRequest(id: id, port: 65535, token: "tok-456")),
            ("resumeAsk", .resumeAsk(id: id)),
            ("speedAsk", .speedAsk(id: id, direct: false)),
            ("speedReady", .speedReady(id: id, port: 50000)),
            ("voiceJoin", .voiceJoin(room: "flat", port: 0)),
            ("voiceLeave", .voiceLeave(room: "direct")),
            ("voiceSignal", .voiceSignal(room: "direct", kind: "candidate", sdp: "candidate:1 1 udp 1 10.0.0.2 9 typ host",
                                         mid: "0", line: 0)),
            ("voiceSignal-offer", .voiceSignal(room: "flat", kind: "offer", sdp: "v=0\r\n", mid: nil, line: nil)),
            ("avatar", .avatar(jpeg: Data([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10]))),
            ("avatar-removed", .avatar(jpeg: nil)),
            ("typing", .typing(dest: "flat")),
            ("read", .read(ids: [id, UUID(uuidString: "00000000-0000-4000-8000-000000000002")!])),
        ]
        XCTAssertEqual(Set(samples.map { Self.caseName($0.1) }).count, 18) // every case has a fixture
        let dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appending(path: "../../android/fixtures").standardized
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys // stable files; the app itself sends unsorted keys
        for (name, frame) in samples {
            let body = try encoder.encode(frame)
            XCTAssertEqual(try Wire.decode(body), frame)
            try body.write(to: dir.appending(path: "\(name).json"))
        }
    }

    /// Writes android/fixtures/transfer-stream.bin: what a receiver reads on lane 0 for a two-file folder plus an
    /// empty file, framed like TransferSender.run/stream (hello, then numbered manifest, xattr, data, packed, digest, done).
    /// Deterministic bytes so the file only changes when the wire does.
    func testWriteAndroidTransferFixture() throws {
        var state: UInt64 = 42
        func noise(_ n: Int) -> Data {
            Data((0..<n).map { _ in state = state &* 6364136223846793005 &+ 1442695040888963407; return UInt8(state >> 56) })
        }
        let words = Data(String(repeating: "Nextroom project file ", count: 60_000).utf8)
        // 1 MiB that packs (text with a noisy middle), then a 300 KB tail that packs too; raw.bin never packs.
        let notes = words.prefix(400_000) + noise(200_000) + words.prefix(TransferWire.ioSize - 600_000) + words.prefix(300_000)
        let raw = noise(70_000)
        let m = 1_700_000_000.0
        let entries = [
            ManifestEntry(p: "Shoot", k: .directory, s: 0, m: m, t: nil, x: 0o755),
            ManifestEntry(p: "Shoot/notes.txt", k: .file, s: Int64(notes.count), m: m, t: nil, x: 0o644),
            ManifestEntry(p: "Shoot/raw.bin", k: .file, s: Int64(raw.count), m: m, t: nil, x: 0o755),
            ManifestEntry(p: "Shoot/sub", k: .directory, s: 0, m: m, t: nil, x: 0o755),
            ManifestEntry(p: "Shoot/sub/empty.txt", k: .file, s: 0, m: m, t: nil, x: 0o644),
            ManifestEntry(p: "Shoot/sub/link", k: .symlink, s: 0, m: m, t: "../notes.txt"),
        ]
        var stream = TransferWire.frame(.hello, Data("tok-transfer".utf8))
        var seq: UInt64 = 0
        func send(_ kind: TKind, _ payload: Data = Data()) { stream += TransferWire.sequenced(seq, kind, payload); seq += 1 }
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        send(.manifest, try encoder.encode(Array(entries.prefix(3)))) // two batches, like a long manifest
        send(.manifest, try encoder.encode(Array(entries.dropFirst(3))))
        var skipped = Data(); skipped.put(UInt32(0)); send(.manifestEnd, skipped)
        let name = Data("com.apple.metadata:_kMDItemUserTags".utf8)
        var xattr = Data(); xattr.put(UInt32(1)); xattr.put(UInt16(name.count)); xattr.append(name); xattr.append(Data([1, 2]))
        send(.xattr, xattr)
        var packedFrames = 0
        for (index, file) in [(1, notes), (2, raw)] {
            var offset = 0
            while offset < file.count {
                let chunk = file.subdata(in: offset..<min(offset + TransferWire.ioSize, file.count))
                var payload = Data(); payload.put(UInt32(index)); payload.put(UInt64(offset))
                if let packed = TransferWire.pack(chunk) {
                    payload.put(UInt32(chunk.count)); payload.append(packed); send(.packed, payload); packedFrames += 1
                } else {
                    payload.append(chunk); send(.data, payload)
                }
                offset += chunk.count
            }
            var digest = Data(); digest.put(UInt32(index)); digest.put(UInt64(0)); digest.put(UInt64(file.count))
            digest.append(contentsOf: SHA256.hash(data: file))
            send(.digest, digest)
        }
        send(.done)
        XCTAssertEqual(packedFrames, 2) // notes.txt packs, raw.bin goes raw
        let dir = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appending(path: "../../android/fixtures").standardized
        try stream.write(to: dir.appending(path: "transfer-stream.bin"))
    }

    /// Exhaustive on purpose: a new Frame case won't compile until it gets a fixture above.
    static func caseName(_ frame: Frame) -> String {
        switch frame {
        case .hello: "hello"
        case .profile: "profile"
        case .msg: "msg"
        case .ack: "ack"
        case .ping: "ping"
        case .offer: "offer"
        case .offerReply: "offerReply"
        case .offerCancel: "offerCancel"
        case .resumeRequest: "resumeRequest"
        case .resumeAsk: "resumeAsk"
        case .speedAsk: "speedAsk"
        case .speedReady: "speedReady"
        case .voiceJoin: "voiceJoin"
        case .voiceLeave: "voiceLeave"
        case .voiceSignal: "voiceSignal"
        case .avatar: "avatar"
        case .typing: "typing"
        case .read: "read"
        }
    }

    func testVoiceAndAvatarFrames() throws {
        let sdp = String(repeating: "a=candidate:1 1 udp 2122260223 192.168.1.20 5000 typ host\r\n", count: 40)
        for frame in [Frame.voiceJoin(room: "flat", port: 0), .voiceLeave(room: "direct"),
                      .voiceSignal(room: "flat", kind: "offer", sdp: sdp, mid: nil, line: nil),
                      .voiceSignal(room: "direct", kind: "candidate", sdp: "candidate:1 1 udp 1 10.0.0.2 9 typ host", mid: "0", line: 0),
                      .avatar(jpeg: Data(repeating: 7, count: Avatar.maxBytes)), .avatar(jpeg: nil)] {
            let data = try Wire.encode(frame) // a full-size photo must fit the 16 KiB control cap
            XCTAssertEqual(try Wire.decode(data.dropFirst(Wire.headerSize)), frame)
        }
        let tuned = VoiceEngine.tune("a=fmtp:111 minptime=10;useinbandfec=1\r\n")
        XCTAssertEqual(tuned, "a=fmtp:111 minptime=10;useinbandfec=1;maxaveragebitrate=64000\r\n")
        XCTAssertEqual(VoiceEngine.tune(tuned), tuned)
        XCTAssertNil(Avatar.checked(Data(repeating: 0, count: 100))) // not an image
    }
}
