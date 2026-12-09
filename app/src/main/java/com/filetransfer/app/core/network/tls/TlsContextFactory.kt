package com.filetransfer.app.core.network.tls

import java.io.InputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Khởi tạo [SSLContext] chuẩn TLS 1.3 cho [TlsSocketFactory] từ KeyStore/TrustStore PKCS12
 * hoặc chứng chỉ ghim SHA-256 (không sử dụng cơ chế bỏ qua xác thực chứng chỉ).
 */
object TlsContextFactory {

    private const val KEYSTORE_TYPE_PKCS12 = "PKCS12"
    private const val PROTOCOL_TLS_1_3 = "TLSv1.3"
    private const val PROTOCOL_TLS_1_2 = "TLSv1.2"
    private const val PROTOCOL_TLS_FALLBACK = "TLS"

    /** Danh sách giao thức TLS được phép (chặn hoàn toàn TLS 1.0/1.1/SSLv3). */
    val ALLOWED_PROTOCOLS = arrayOf(PROTOCOL_TLS_1_3, PROTOCOL_TLS_1_2)

    /**
     * Danh sách Cipher Suite hiện đại bắt buộc Forward Secrecy (ECDHE) + AEAD (GCM/ChaCha20-Poly1305).
     * Android 10+ (API 29+) dùng TLS 1.3; Android 7–9 (API 24–28) dùng TLS 1.2 ECDHE-ECDSA-AEAD.
     */
    val ALLOWED_CIPHER_SUITES = arrayOf(
        "TLS_AES_256_GCM_SHA384",
        "TLS_AES_128_GCM_SHA256",
        "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256"
    )

    /**
     * Khởi tạo [SSLContext] cho Sender (TLS Server, mTLS `needClientAuth = true`).
     * PrivateKey của Sender nằm trực tiếp trong AndroidKeyStore thông qua [keyManager].
     * TrustManager kiểm tra cấu trúc chứng chỉ X.509 ECDSA hợp lệ; chính TLS Engine xác minh
     * chữ ký `CertificateVerify` (PoP) của Receiver trước khi cho phép hoàn tất bắt tay.
     */
    fun createMtlsServerSslContext(keyManager: X509ExtendedKeyManager): SSLContext {
        val clientIdentityTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Thiết bị nhận không xuất trình chứng chỉ mTLS")
                }
                val leaf = chain[0]
                leaf.checkValidity()
                if (leaf.publicKey !is ECPublicKey) {
                    throw CertificateException("Chứng chỉ thiết bị nhận phải dùng khóa ECDSA")
                }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Server context không dùng để xác thực server")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        return createTlsContext().apply {
            init(arrayOf(keyManager), arrayOf(clientIdentityTrustManager), SecureRandom())
        }
    }

    /**
     * Khởi tạo [SSLContext] cho Receiver (TLS Client, mTLS + QR Certificate Fingerprint Pinning).
     * - Trình chứng chỉ thiết bị Receiver qua [keyManager] để TLS tự động thực hiện mTLS PoP.
     * - Ghim cứng SHA-256(senderLeafCert.encoded) == [expectedServerCertSha256] lấy từ QR v2
     *   nhằm chống Active MitM trên cả LAN lẫn Relay (mô hình chuẩn WebRTC RFC 8122).
     */
    fun createPinnedMtlsClientSslContext(
        keyManager: X509ExtendedKeyManager,
        expectedServerCertSha256: ByteArray
    ): SSLContext {
        require(expectedServerCertSha256.size == 32) {
            "SHA-256 fingerprint phải có đúng 32 bytes"
        }
        val pinningTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client context không xác thực client")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Chuỗi chứng chỉ máy chủ rỗng")
                }
                val leafCert = chain[0]
                leafCert.checkValidity()
                val actualSha256 = MessageDigest.getInstance("SHA-256").digest(leafCert.encoded)
                if (!MessageDigest.isEqual(actualSha256, expectedServerCertSha256)) {
                    throw CertificateException("Chứng chỉ TLS của người gửi không khớp dấu vân tay đã ghim trong mã QR")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        return createTlsContext().apply {
            init(arrayOf(keyManager), arrayOf(pinningTrustManager), SecureRandom())
        }
    }

    /**
     * Áp dụng chính sách giao thức & bộ mã nghiêm ngặt cho [SSLEngine] (T1).
     */
    fun configureMtlsEngine(engine: SSLEngine, isServer: Boolean) {
        engine.useClientMode = !isServer
        if (isServer) {
            engine.needClientAuth = true
        }
        val supportedProtocols = engine.supportedProtocols.toSet()
        val enabledProtocols = ALLOWED_PROTOCOLS.filter { it in supportedProtocols }.toTypedArray()
        check(enabledProtocols.isNotEmpty()) {
            "Nền tảng không hỗ trợ TLSv1.3 hoặc TLSv1.2"
        }
        engine.enabledProtocols = enabledProtocols

        val supportedCiphers = engine.supportedCipherSuites.toSet()
        val enabledCiphers = ALLOWED_CIPHER_SUITES.filter { it in supportedCiphers }.toTypedArray()
        check(enabledCiphers.isNotEmpty()) {
            "Nền tảng không hỗ trợ các bộ mã ECDHE-ECDSA-AEAD yêu cầu"
        }
        engine.enabledCipherSuites = enabledCiphers
    }

    fun loadPkcs12KeyStore(inputStream: InputStream, password: CharArray): KeyStore {
        return KeyStore.getInstance(KEYSTORE_TYPE_PKCS12).apply {
            load(inputStream, password)
        }
    }

    fun createServerSslContext(keyStore: KeyStore, keyPassword: CharArray): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, keyPassword)
        }
        return createTlsContext().apply {
            init(kmf.keyManagers, null, SecureRandom())
        }
    }

    fun createClientSslContext(trustStore: KeyStore): SSLContext {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        return createTlsContext().apply {
            init(null, tmf.trustManagers, SecureRandom())
        }
    }

    fun createPinnedClientSslContext(expectedCertSha256: ByteArray): SSLContext {
        require(expectedCertSha256.size == 32) {
            "SHA-256 fingerprint phải có đúng 32 bytes"
        }
        val pinningTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client authentication không được cấu hình")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Chuỗi chứng chỉ máy chủ rỗng")
                }
                val leafCert = chain[0]
                leafCert.checkValidity()
                val actualSha256 = MessageDigest.getInstance("SHA-256").digest(leafCert.encoded)
                if (!MessageDigest.isEqual(actualSha256, expectedCertSha256)) {
                    throw CertificateException("Chứng chỉ TLS không khớp SHA-256 fingerprint đã ghim")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        return createTlsContext().apply {
            init(null, arrayOf(pinningTrustManager), SecureRandom())
        }
    }

    private fun createTlsContext(): SSLContext {
        return try {
            SSLContext.getInstance(PROTOCOL_TLS_1_3)
        } catch (_: NoSuchAlgorithmException) {
            SSLContext.getInstance(PROTOCOL_TLS_FALLBACK)
        }
    }
}
