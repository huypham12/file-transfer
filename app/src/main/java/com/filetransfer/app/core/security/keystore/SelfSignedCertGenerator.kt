package com.filetransfer.app.core.security.keystore

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Bộ sinh chứng chỉ X.509 v3 tự ký chuẩn RFC 5280 (DER) thuần Java cho cặp khóa ECDSA secp256r1.
 * Chỉ phục vụ [SoftwareKeyManager] trong môi trường Unit Test JVM (trên thiết bị Android thật,
 * `AndroidKeyStore` tự động tạo chứng chỉ X.509 gắn với khóa phần cứng TEE/StrongBox).
 */
internal object SelfSignedCertGenerator {

    private val OID_ECDSA_WITH_SHA256 = byteArrayOf(
        0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02
    ) // 1.2.840.10045.4.3.2
    private val OID_COMMON_NAME = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03) // 2.5.4.3

    fun generateEcSelfSignedCertificate(
        keyPair: KeyPair,
        commonName: String = "FileTransfer-Device",
        validityDays: Long = 3650L
    ): X509Certificate {
        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 24L * 60L * 60L * 1000L)
        val notAfter = Date(nowMs + validityDays * 24L * 60L * 60L * 1000L)

        // Serial number: positive 64-bit integer
        val serialBytes = ByteArray(8).apply { SecureRandom().nextBytes(this) }
        val serial = BigInteger(1, serialBytes).max(BigInteger.ONE)

        val versionExplicit0 = derExplicit(0, derInteger(BigInteger.valueOf(2))) // v3 = 2
        val serialDer = derInteger(serial)
        val sigAlgDer = derSequence(OID_ECDSA_WITH_SHA256)
        val dnDer = buildCommonNameDn(commonName)
        val validityDer = derSequence(derGeneralizedTime(notBefore), derGeneralizedTime(notAfter))
        val spkiDer = keyPair.public.encoded // Already valid DER SubjectPublicKeyInfo

        val tbsCert = derSequence(
            versionExplicit0,
            serialDer,
            sigAlgDer,
            dnDer,       // issuer
            validityDer,
            dnDer,       // subject
            spkiDer
        )

        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private)
            update(tbsCert)
        }.sign()

        val fullCertDer = derSequence(
            tbsCert,
            sigAlgDer,
            derBitString(signature)
        )

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
    }

    private fun buildCommonNameDn(cn: String): ByteArray {
        val cnUtf8 = derTag(0x0C, cn.toByteArray(StandardCharsets.UTF_8))
        val atv = derSequence(OID_COMMON_NAME, cnUtf8)
        val rdn = derTag(0x31, atv) // SET
        return derSequence(rdn)
    }

    private fun derGeneralizedTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x18, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
    }

    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())

    private fun derBitString(bytes: ByteArray): ByteArray {
        val content = ByteArray(bytes.size + 1)
        content[0] = 0x00 // 0 unused bits
        bytes.copyInto(content, 1)
        return derTag(0x03, content)
    }

    private fun derExplicit(tagNumber: Int, inner: ByteArray): ByteArray =
        derTag(0xA0 or tagNumber, inner)

    private fun derSequence(vararg elements: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (el in elements) out.write(el)
        return derTag(0x30, out.toByteArray())
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len shr 16) and 0xFF)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }
}
