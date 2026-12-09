package com.filetransfer.app.domain.security

import com.filetransfer.app.domain.model.DomainError
import com.filetransfer.app.domain.model.SessionQrPayload
import com.filetransfer.app.domain.model.TransferChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Unit Tests cho Phase 1: RFC 5869 HKDF-SHA256 `SessionSecretDeriver` & QR Schema v2 (`ADR-01`, `ADR-02`, `ADR-11`).
 */
class SessionSecretDeriverTest {

    @Test
    fun deriveFromOobSecret_isDeterministicAndDomainSeparated() {
        val kOob = ByteArray(32) { (it + 1).toByte() }
        val d1 = SessionSecretDeriver.deriveFromOobSecret(kOob)
        val d2 = SessionSecretDeriver.deriveFromOobSecret(kOob)

        assertEquals(d1, d2)
        assertEquals(22, d1.sessionId.length)          // 16 bytes Base64URL no-pad
        assertEquals(43, d1.sessionToken.length)       // 32 bytes Base64URL no-pad
        assertEquals(22, d1.relayTicketSender.length)  // 16 bytes Base64URL no-pad
        assertEquals(22, d1.relayTicketReceiver.length)// 16 bytes Base64URL no-pad
        assertEquals(64, d1.peerTicketHash.length)     // 32 bytes SHA-256 lowercase hex

        // All derived outputs must be distinct (domain separation)
        assertNotEquals(d1.sessionId, d1.relayTicketSender)
        assertNotEquals(d1.sessionId, d1.relayTicketReceiver)
        assertNotEquals(d1.relayTicketSender, d1.relayTicketReceiver)
        assertNotEquals(d1.sessionToken, d1.relayTicketSender)
        assertNotEquals(d1.sessionToken, d1.relayTicketReceiver)

        // peerTicketHash must equal SHA-256(UTF8(relayTicketReceiver))
        val expectedHash = SessionSecretDeriver.sha256LowerHex(d1.relayTicketReceiver.toByteArray(Charsets.UTF_8))
        assertEquals(expectedHash, d1.peerTicketHash)
    }

    @Test
    fun deriveFromOobSecret_rejectsWrongLength() {
        try {
            SessionSecretDeriver.deriveFromOobSecret(ByteArray(16))
            fail("Must reject K_oob != 32 bytes")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun qrPayloadV2_roundTrip_omitsLegacyPkSigStreamIdAndFileName() {
        val kOob = SessionSecretDeriver.generateOobSecret()
        val fp = ByteArray(32) { (0xA0 + it).toByte() }
        val (payload, derived) = SessionQrPayload.createV2(
            oobSecretBytes = kOob,
            senderCertSha256 = fp,
            senderIp = "192.168.1.50",
            senderPort = 8889,
            channel = TransferChannel.DIRECT_LAN,
            totalBytes = 1048576L,
            itemCount = 2,
            senderDeviceModel = "Pixel 8",
            relayUrl = "wss://relay.filetransfer.app/v1/stream"
        )

        val json = payload.toJson()
        assertTrue(json.contains("\"v\":2"))
        assertTrue(json.contains("\"fp\":"))
        assertTrue(json.contains("\"k\":"))
        // Security & Privacy checks: NO pk, sig, streamId, fn on QR v2 wire!
        assertFalse("QR v2 must not contain pk", json.contains("\"pk\""))
        assertFalse("QR v2 must not contain sig", json.contains("\"sig\""))
        assertFalse("QR v2 must not contain streamId", json.contains("\"streamId\""))
        assertFalse("QR v2 must not contain fn (ADR-11 11A)", json.contains("\"fn\""))

        // Round-trip URI & Share Code
        val parsedFromUri = SessionQrPayload.parse(payload.toQrString())
        val parsedFromCode = SessionQrPayload.parse(payload.toShareCode())
        assertEquals(derived.sessionId, parsedFromUri.sessionId)
        assertEquals(derived.sessionToken, parsedFromUri.sessionToken)
        assertEquals(derived.relayTicketSender, parsedFromUri.relayTicketSender)
        assertEquals(derived.relayTicketReceiver, parsedFromUri.relayTicketReceiver)
        assertEquals(derived.peerTicketHash, parsedFromUri.peerTicketHash)
        assertEquals(payload.senderCertFingerprint, parsedFromUri.senderCertFingerprint)
        assertEquals(parsedFromUri, parsedFromCode)

        // Optional verification code 11D
        val code1 = payload.computeOptionalVerificationCode()!!
        val code2 = parsedFromUri.computeOptionalVerificationCode()!!
        assertEquals(code1, code2)
        assertTrue(code1.matches(Regex("\\d{3} \\d{3}")))
    }

    @Test
    fun qrPayloadParse_rejectsLegacyV1WithProtocolVersionMismatch() {
        val legacyUri = "filetransfer://drop?payload=eyJzaWQiOiIxMjMiLCJ0b2siOiJhYmMifQ"
        try {
            SessionQrPayload.parse(legacyUri)
            fail("Legacy v1 URI must be rejected with ProtocolVersionMismatch")
        } catch (e: DomainError.ProtocolVersionMismatch) {
            assertEquals("0x107", e.code)
        }

        val legacyJson = """{"sid":"old-sid","tok":"old-tok","ip":"192.168.1.5","port":8889,"pk":"abc","sig":"def"}"""
        try {
            SessionQrPayload.parse(legacyJson)
            fail("Legacy v1 JSON must be rejected with ProtocolVersionMismatch")
        } catch (e: DomainError.ProtocolVersionMismatch) {
            assertEquals("0x107", e.code)
        }
    }
}
