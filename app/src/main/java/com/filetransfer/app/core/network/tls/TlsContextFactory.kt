package com.filetransfer.app.core.network.tls

import java.io.InputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Khởi tạo [SSLContext] chuẩn TLS 1.3 cho [TlsSocketFactory] từ KeyStore/TrustStore PKCS12
 * hoặc chứng chỉ ghim SHA-256 (không sử dụng cơ chế bỏ qua xác thực chứng chỉ).
 */
object TlsContextFactory {

    private const val KEYSTORE_TYPE_PKCS12 = "PKCS12"
    private const val PROTOCOL_TLS_1_3 = "TLSv1.3"
    private const val PROTOCOL_TLS_FALLBACK = "TLS"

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
