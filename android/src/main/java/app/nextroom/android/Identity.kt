package app.nextroom.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * This install's P-256 key lives in the Android Keystore, which also makes the self-signed certificate.
 * Trust is trust-on-first-use, as on the Mac: TLS proves the peer holds its key, the pin is checked at hello.
 */
object Identity {
    private const val ALIAS = "nextroom-identity"

    fun sslContext(installId: String): SSLContext {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(ALIAS)) {
            val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            gen.initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // NONE too: Conscrypt signs TLS handshakes with keystore keys as NONEwithECDSA over its own digest.
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(X500Principal("CN=Nextroom $installId"))
                .setCertificateSerialNumber(BigInteger.ONE)
                .setCertificateNotBefore(Date(1735689600000)) // 2025-01-01, like the Mac's certificate
                .setCertificateNotAfter(Date(2524607999000))  // 2049-12-31
                .build())
            gen.generateKeyPair()
        }
        val key = store.getKey(ALIAS, null) as PrivateKey
        val chain = arrayOf(store.getCertificate(ALIAS) as X509Certificate)
        val keys = object : X509ExtendedKeyManager() {
            override fun getClientAliases(type: String?, issuers: Array<Principal>?) = arrayOf(ALIAS)
            override fun chooseClientAlias(type: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = ALIAS
            override fun getServerAliases(type: String?, issuers: Array<Principal>?) = arrayOf(ALIAS)
            override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?) = ALIAS
            override fun getCertificateChain(alias: String?) = chain
            override fun getPrivateKey(alias: String?) = key
        }
        // Self-signed certificates on both ends: accept any, the pin is the trust (see Node.hello).
        val anyone = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        return SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(keys), arrayOf(anyone), null) }
    }

    /** SHA-256 of the raw 65-byte uncompressed P-256 point, hex: the same value the Mac pins. */
    fun keyHash(cert: Certificate): String? {
        val spki = cert.publicKey.encoded
        if (spki.size != 91 || spki[26] != 0x04.toByte()) return null // not a P-256 SubjectPublicKeyInfo
        return MessageDigest.getInstance("SHA-256").digest(spki.copyOfRange(26, 91)).joinToString("") { "%02x".format(it) }
    }
}
