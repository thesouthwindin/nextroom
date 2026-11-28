import Foundation
import Security
import CryptoKit
import Network

enum IdentityError: Error { case keychain(OSStatus), badCertificate, crypto(Error) }

/// Each install has a P-256 key and a self-signed certificate used for mutual TLS.
/// Trust is trust-on-first-use: the peer's key hash is pinned to its install ID (see AppModel+Network).
///
/// The identity lives in a PKCS#12 file in the app's sandbox container and is imported into memory
/// only. Keychain items are tied to the exact build that made them, so with an unsigned (non-Developer ID)
/// app every new version asked for the login password; the container file never prompts.
enum DeviceIdentity {
    // shortcut: fixed passphrase, the container's sandbox protection is what guards the file; derive one per install if that ever isn't enough.
    private static let passphrase = "nextroom-identity"

    static func load(label: String, file: URL) throws -> SecIdentity {
        if let data = try? Data(contentsOf: file), let identity = importP12(data) { return identity }
        // First launch of this version: copy the Keychain identity (made now if missing) into the
        // container, keeping the same key so peers' pins stay valid. One last prompt at most.
        let identity = try keychainIdentity(label: label)
        var params = SecItemImportExportKeyParameters()
        params.version = UInt32(SEC_KEY_IMPORT_EXPORT_PARAMS_VERSION)
        let phrase = passphrase as CFString
        params.passphrase = Unmanaged.passUnretained(phrase)
        var exported: CFData?
        let status = withExtendedLifetime(phrase) { SecItemExport(identity, .formatPKCS12, [], &params, &exported) }
        guard status == errSecSuccess, let p12 = exported as Data?, let copy = importP12(p12) else {
            Metrics.log.notice("identity-export failed status=\(status, privacy: .public)")
            return identity // still works, just keeps prompting on updates
        }
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        if FileManager.default.createFile(atPath: file.path, contents: p12, attributes: [.posixPermissions: 0o600]) {
            Metrics.log.notice("identity-moved-to-container")
        }
        return copy
    }

    static func importP12(_ data: Data) -> SecIdentity? {
        let options: [String: Any] = [kSecImportExportPassphrase as String: passphrase,
                                      kSecImportToMemoryOnly as String: true]
        var items: CFArray?
        guard SecPKCS12Import(data as CFData, options as CFDictionary, &items) == errSecSuccess,
              let first = (items as? [[String: Any]])?.first, let identity = first[kSecImportItemIdentity as String] else { return nil }
        return (identity as! SecIdentity)
    }

    private static func keychainIdentity(label: String) throws -> SecIdentity {
        // Identity queries ignore kSecAttrLabel, so find our certificate first, then pair it with its key.
        let query: [String: Any] = [kSecClass as String: kSecClassCertificate,
                                    kSecAttrLabel as String: label,
                                    kSecMatchLimit as String: kSecMatchLimitAll,
                                    kSecReturnRef as String: true]
        var items: CFTypeRef?
        if SecItemCopyMatching(query as CFDictionary, &items) == errSecSuccess,
           let certs = items as? [SecCertificate],
           let cert = certs.first(where: { SecCertificateCopySubjectSummary($0) as String? == label }) {
            var identity: SecIdentity?
            if SecIdentityCreateWithCertificate(nil, cert, &identity) == errSecSuccess, let identity { return identity }
        }
        return try create(label: label)
    }

    private static func create(label: String) throws -> SecIdentity {
        let attributes: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeySizeInBits as String: 256,
            kSecPrivateKeyAttrs as String: [kSecAttrIsPermanent as String: true, kSecAttrLabel as String: label],
        ]
        var error: Unmanaged<CFError>?
        guard let privateKey = SecKeyCreateRandomKey(attributes as CFDictionary, &error) else {
            throw IdentityError.crypto(error!.takeRetainedValue())
        }
        let cert = try certificate(commonName: label, privateKey: privateKey)
        let add: [String: Any] = [kSecClass as String: kSecClassCertificate,
                                  kSecValueRef as String: cert,
                                  kSecAttrLabel as String: label]
        let status = SecItemAdd(add as CFDictionary, nil)
        guard status == errSecSuccess || status == errSecDuplicateItem else { throw IdentityError.keychain(status) }
        var identity: SecIdentity?
        let found = SecIdentityCreateWithCertificate(nil, cert, &identity)
        guard found == errSecSuccess, let identity else { throw IdentityError.keychain(found) }
        return identity
    }

    /// Minimal X.509 v1 certificate: ecdsa-with-SHA256, CN = commonName, valid 2025–2049.
    static func certificate(commonName: String, privateKey: SecKey) throws -> SecCertificate {
        var error: Unmanaged<CFError>?
        guard let publicKey = SecKeyCopyPublicKey(privateKey),
              let point = SecKeyCopyExternalRepresentation(publicKey, &error) as Data? else {
            throw IdentityError.crypto(error!.takeRetainedValue())
        }
        let ecdsaSHA256 = DER.seq(DER.oid([0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02]))
        let name = DER.seq(DER.set(DER.seq(DER.oid([0x55, 0x04, 0x03]) + DER.tlv(0x0C, Data(commonName.utf8)))))
        let serial = DER.tlv(0x02, Data([0x01] + (0..<8).map { _ in UInt8.random(in: 0...255) }))
        let validity = DER.seq(DER.tlv(0x17, Data("250101000000Z".utf8)) + DER.tlv(0x17, Data("491231235959Z".utf8)))
        let spki = DER.seq(DER.seq(DER.oid([0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01]) +
                                   DER.oid([0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07])) + DER.bitString(point))
        let tbs = DER.seq(serial + ecdsaSHA256 + name + validity + name + spki)
        guard let signature = SecKeyCreateSignature(privateKey, .ecdsaSignatureMessageX962SHA256, tbs as CFData, &error) as Data? else {
            throw IdentityError.crypto(error!.takeRetainedValue())
        }
        guard let cert = SecCertificateCreateWithData(nil, DER.seq(tbs + ecdsaSHA256 + DER.bitString(signature)) as CFData) else {
            throw IdentityError.badCertificate
        }
        return cert
    }

    /// SHA-256 of the certificate's public key, hex. This is what gets pinned.
    static func keyHash(_ cert: SecCertificate) -> String? {
        guard let key = SecCertificateCopyKey(cert),
              let data = SecKeyCopyExternalRepresentation(key, nil) as Data? else { return nil }
        return SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    /// Key hash of the leaf certificate the peer presented in the TLS handshake.
    static func peerKeyHash(_ connection: NWConnection) -> String? {
        guard let meta = connection.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata else { return nil }
        var leaf: SecCertificate?
        _ = sec_protocol_metadata_access_peer_certificate_chain(meta.securityProtocolMetadata) { cert in
            if leaf == nil { leaf = sec_certificate_copy_ref(cert).takeRetainedValue() }
        }
        return leaf.flatMap(keyHash)
    }
}

enum DER {
    static func tlv(_ tag: UInt8, _ content: Data) -> Data {
        var out = Data([tag])
        let n = content.count
        if n < 0x80 { out.append(UInt8(n)) }
        else if n < 0x100 { out.append(contentsOf: [0x81, UInt8(n)]) }
        else { out.append(contentsOf: [0x82, UInt8(n >> 8), UInt8(n & 0xFF)]) }
        return out + content
    }
    static func seq(_ c: Data) -> Data { tlv(0x30, c) }
    static func set(_ c: Data) -> Data { tlv(0x31, c) }
    static func oid(_ bytes: [UInt8]) -> Data { tlv(0x06, Data(bytes)) }
    static func bitString(_ c: Data) -> Data { tlv(0x03, Data([0]) + c) }
}
