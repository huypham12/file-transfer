package com.filetransfer.app.domain.repository

import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.SessionReceiver
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferSession
import kotlinx.coroutines.flow.Flow

/**
 * Hợp đồng dữ liệu quản lý các Phiên truyền tải Secure Drop và Checkpoint ghi đĩa (SDD Chương 4 & 5).
 */
interface ITransferRepository {
    suspend fun createSession(session: TransferSession)
    suspend fun getSessionById(sessionId: String): TransferSession?
    fun observeSessionById(sessionId: String): Flow<TransferSession?>
    suspend fun findByToken(token: String): TransferSession?
    fun getActiveSessions(): Flow<List<TransferSession>>
    fun getAllSessions(): Flow<List<TransferSession>>
    suspend fun updateCheckpoint(sessionId: String, confirmedOffset: Long)
    suspend fun updateApprovalMode(sessionId: String, mode: ApprovalMode)
    suspend fun updatePeerInfo(sessionId: String, peerModel: String, peerFingerprint: String)
    suspend fun updateSessionFile(sessionId: String, filePath: String)
    suspend fun updateSessionManifest(sessionId: String, manifestJson: String) {}
    suspend fun updateSessionChannel(sessionId: String, channel: TransferChannel)
    suspend fun updateRelayClientId(sessionId: String, relayClientId: String) {}
    suspend fun markExportedToDownloads(sessionId: String, exported: Boolean = true) {}
    suspend fun updateSessionStatus(sessionId: String, status: SessionStatus, errorCode: String? = null)
    suspend fun closeSessionWithOutcome(sessionId: String, status: SessionStatus, closeReason: String? = null, errorCode: String? = null)
    suspend fun deleteSession(sessionId: String)

    // Session Receivers
    suspend fun upsertSessionReceiver(receiver: SessionReceiver)
    fun observeSessionReceivers(sessionId: String): Flow<List<SessionReceiver>>
    suspend fun getSessionReceivers(sessionId: String): List<SessionReceiver>
    suspend fun countCompletedReceivers(sessionId: String): Int
}
