package com.filetransfer.app.core.platform.network

import com.filetransfer.app.core.constant.AppConstants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NetworkConfigDiscoveryTest {

    private var previousConfiguredHost: String = ""

    @Before
    fun setUp() {
        previousConfiguredHost = NetworkConfig.configuredRelayHost
        NetworkConfig.configuredRelayHost = ""
        NetworkConfig.discoveredLanRelayUrl = ""
    }

    @After
    fun tearDown() {
        NetworkConfig.configuredRelayHost = previousConfiguredHost
        NetworkConfig.discoveredLanRelayUrl = ""
    }

    @Test
    fun `parseDiscoveryResponsePacket accepts valid response matching nonce and source IP`() {
        val nonce = "abc12345xyz67890"
        val json = """
            {
              "service": "${AppConstants.Network.RELAY_DISCOVERY_SERVICE_NAME}",
              "scheme": "ws",
              "port": 8080,
              "hostIp": "192.168.56.1",
              "nonce": "$nonce"
            }
        """.trimIndent()

        // Phải dùng sourceAddress thực tế của gói UDP (10.88.88.189), không tin mù quáng hostIp trong JSON
        val result = NetworkConfig.parseDiscoveryResponsePacket(
            jsonText = json,
            expectedNonce = nonce,
            sourceAddress = "10.88.88.189"
        )

        assertEquals("ws://10.88.88.189:8080/v1/stream", result)
    }

    @Test
    fun `parseDiscoveryResponsePacket rejects mismatched nonce, wrong service, invalid port, or loopback IP`() {
        val validJson = """
            {"service":"${AppConstants.Network.RELAY_DISCOVERY_SERVICE_NAME}","scheme":"ws","port":8080,"nonce":"expectedNonce123"}
        """.trimIndent()

        assertNull(NetworkConfig.parseDiscoveryResponsePacket(validJson, "otherNonce12345", "10.88.88.189"))
        assertNull(NetworkConfig.parseDiscoveryResponsePacket(validJson, "expectedNonce123", "127.0.0.1"))
        assertNull(NetworkConfig.parseDiscoveryResponsePacket(validJson, "expectedNonce123", "10.0.2.2"))
        assertNull(NetworkConfig.parseDiscoveryResponsePacket(validJson, "expectedNonce123", "169.254.10.5"))

        val badService = """{"service":"evil-relay","scheme":"ws","port":8080,"nonce":"expectedNonce123"}"""
        assertNull(NetworkConfig.parseDiscoveryResponsePacket(badService, "expectedNonce123", "10.88.88.189"))

        val badPort = """{"service":"${AppConstants.Network.RELAY_DISCOVERY_SERVICE_NAME}","scheme":"ws","port":99999,"nonce":"expectedNonce123"}"""
        assertNull(NetworkConfig.parseDiscoveryResponsePacket(badPort, "expectedNonce123", "10.88.88.189"))
    }

    @Test
    fun `getRelayCandidateUrls prioritizes configuredRelayHost over discovered URL`() {
        NetworkConfig.discoveredLanRelayUrl = "ws://10.88.88.189:8080/v1/stream"
        NetworkConfig.configuredRelayHost = "relay.custom.example"

        val candidates = NetworkConfig.getRelayCandidateUrls()
        assertEquals(1, candidates.size)
        assertTrue(candidates.first().contains("relay.custom.example"))
    }
}
