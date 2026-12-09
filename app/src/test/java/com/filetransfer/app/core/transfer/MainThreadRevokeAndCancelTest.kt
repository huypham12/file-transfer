package com.filetransfer.app.core.transfer

import com.filetransfer.app.core.network.tls.TlsContextFactory
import com.filetransfer.app.core.network.tls.TlsSecureChannel
import com.filetransfer.app.core.network.transport.TcpByteTransport
import com.filetransfer.app.core.protocol.ChunkFrame
import com.filetransfer.app.core.protocol.ControlSignalPayload
import com.filetransfer.app.core.protocol.FrameSerializer
import com.filetransfer.app.core.security.keystore.SoftwareKeyManager
import com.filetransfer.app.core.transfer.lan.LanTransferEngine
import com.filetransfer.app.core.transfer.relay.RelayClientEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis

/**
 * Kiểm thử Phase 1 (P0): Đảm bảo `sendControlFrameBestEffortAndClose`, `revokeReceiver` và `cancel`
 * trên [TlsSecureChannel], [LanTransferEngine] và [RelayClientEngine] hoàn tất nhanh chóng không chặn caller thread
 * ngay cả khi `writeLock` đang bị luồng gửi chunk chiếm giữ.
 */
class MainThreadRevokeAndCancelTest {

    private suspend fun openLoopbackMtlsPair(): Pair<TlsSecureChannel, TlsSecureChannel> = coroutineScope {
        val senderKm = SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val receiverKm = SoftwareKeyManager().apply { generateDeviceKeyPair() }
        val senderFp = senderKm.getDeviceCertificateSha256()!!
        val ss = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = ss.localPort

        val serverCtx = TlsContextFactory.createMtlsServerSslContext(senderKm.getTlsKeyManager())
        val clientCtx = TlsContextFactory.createPinnedMtlsClientSslContext(receiverKm.getTlsKeyManager(), senderFp)

        val serverJob = async(Dispatchers.IO) {
            val sock = ss.accept().apply { tcpNoDelay = true }
            ss.close()
            TlsSecureChannel.openAsServer(TcpByteTransport(sock), serverCtx)
        }
        val clientJob = async(Dispatchers.IO) {
            val sock = Socket(InetAddress.getLoopbackAddress(), port).apply { tcpNoDelay = true }
            TlsSecureChannel.openAsClient(TcpByteTransport(sock), clientCtx)
        }
        Pair(serverJob.await(), clientJob.await())
    }

    @Test
    fun testSendControlFrameBestEffortAndClose_DoesNotHangWhenWriteLockContended() = runBlocking {
        val (serverCh, clientCh) = openLoopbackMtlsPair()
        val lockField = TlsSecureChannel::class.java.getDeclaredField("writeLock").apply { isAccessible = true }
        val writeLock = lockField.get(serverCh) as ReentrantLock

        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = thread(start = true) {
            writeLock.lock()
            try {
                lockAcquired.countDown()
                releaseLock.await(2, TimeUnit.SECONDS)
            } finally {
                writeLock.unlock()
            }
        }
        assertTrue(lockAcquired.await(1, TimeUnit.SECONDS))

        val serializer = FrameSerializer()
        val revokeFrame = serializer.buildControlSignalFrame(1, ControlSignalPayload(ControlSignalPayload.CMD_REVOKE))

        val elapsedMs = measureTimeMillis {
            serverCh.sendControlFrameBestEffortAndClose(revokeFrame, lockTimeoutMs = 40L)
        }

        releaseLock.countDown()
        holder.join(1000)
        clientCh.close()

        assertTrue("Phải tôn trọng timeout và đóng kênh nhanh (thực tế: ${elapsedMs}ms)", elapsedMs < 250L)
        assertTrue("Kênh phải đóng tức thì theo fail-closed", serverCh.isClosed)
    }

    @Test
    fun testLanAndRelayCancelAndRevoke_ReturnNonBlocking() {
        val lanEngine = LanTransferEngine()
        val relayEngine = RelayClientEngine()

        val lanRevokeMs = measureTimeMillis { lanEngine.revokeReceiver("deadbeef".repeat(8)) }
        val lanCancelMs = measureTimeMillis { lanEngine.cancel() }
        val relayRevokeMs = measureTimeMillis { relayEngine.revokeReceiver("deadbeef".repeat(8)) }
        val relayCancelMs = measureTimeMillis { relayEngine.cancel() }

        assertTrue("LanTransferEngine.revokeReceiver mất ${lanRevokeMs}ms", lanRevokeMs < 100L)
        assertTrue("LanTransferEngine.cancel mất ${lanCancelMs}ms", lanCancelMs < 100L)
        assertTrue("RelayClientEngine.revokeReceiver mất ${relayRevokeMs}ms", relayRevokeMs < 100L)
        assertTrue("RelayClientEngine.cancel mất ${relayCancelMs}ms", relayCancelMs < 100L)
    }
}
