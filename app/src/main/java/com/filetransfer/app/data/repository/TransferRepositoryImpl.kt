package com.filetransfer.app.data.repository

import com.filetransfer.app.data.local.db.dao.SessionReceiverDao
import com.filetransfer.app.data.local.db.dao.TransferSessionDao
import com.filetransfer.app.data.local.db.mapper.toDomain
import com.filetransfer.app.data.local.db.mapper.toEntity
import com.filetransfer.app.domain.model.ApprovalMode
import com.filetransfer.app.domain.model.SessionReceiver
import com.filetransfer.app.domain.model.SessionStatus
import com.filetransfer.app.domain.model.TransferChannel
import com.filetransfer.app.domain.model.TransferSession
import com.filetransfer.app.domain.repository.ITransferRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Hiện thực hóa ITransferRepository quản lý các Phiên truyền tải Secure Drop và Checkpoint ghi đĩa.
 */
class TransferRepositoryImpl(
    private val sessionDao: TransferSessionDao,
    private val receiverDao: SessionReceiverDao? = null
) : ITransferRepository {

    override suspend fun createSession(session: TransferSession): Unit = withContext(Dispatchers.IO) {
        sessionDao.insertSession(session.toEntity())
    }

    override suspend fun getSessionById(sessionId: String): TransferSession? = withContext(Dispatchers.IO) {
        sessionDao.getSessionById(sessionId)?.toDomain()
    }

    override fun observeSessionById(sessionId: String): Flow<TransferSession?> {
        return sessionDao.observeSessionById(sessionId).map { it?.toDomain() }
    }

    override suspend fun findByToken(token: String): TransferSession? = withContext(Dispatchers.IO) {
        sessionDao.findByToken(token)?.toDomain()
    }

    override fun getActiveSessions(): Flow<List<TransferSession>> {
        return sessionDao.getActiveSessions().map { list -> list.map { it.toDomain() } }
    }

    override fun getAllSessions(): Flow<List<TransferSession>> {
        return sessionDao.getAllSessions().map { list -> list.map { it.toDomain() } }
    }

    override suspend fun updateCheckpoint(sessionId: String, confirmedOffset: Long): Unit = withContext(Dispatchers.IO) {
        sessionDao.updateCheckpoint(sessionId, confirmedOffset)
    }

    override suspend fun updateApprovalMode(sessionId: String, mode: ApprovalMode): Unit = withContext(Dispatchers.IO) {
        sessionDao.updateApprovalMode(sessionId, mode.name)
    }

    override suspend fun updatePeerInfo(
        sessionId: String,
        peerModel: String,
        peerFingerprint: String
    ): Unit = withContext(Dispatchers.IO) {
        sessionDao.updatePeerInfo(sessionId, peerModel, peerFingerprint)
    }

    override suspend fun updateSessionFile(
        sessionId: String,
        filePath: String
    ): Unit = withContext(Dispatchers.IO) {
        sessionDao.updateSessionFile(sessionId, filePath)
    }

    override suspend fun updateSessionManifest(
        sessionId: String,
        manifestJson: String
    ): Unit = withContext(Dispatchers.IO) {
        sessionDao.updateSessionManifest(sessionId, manifestJson)
    }

    override suspend fun updateSessionChannel(
        sessionId: String,
        channel: TransferChannel
    ): Unit = withContext(Dispatchers.IO) {
        sessionDao.updateSessionChannel(sessionId, channel.name)
    }

    override suspend fun updateRelayClientId(
        sessionId: String,
        relayClientId: String
    ): Unit = withContext(Dispatchers.IO) {
        sessionDao.updateRelayClientId(sessionId, relayClientId)
    }

    override suspend fun markExportedToDownloads(
        sessionId: String,
        exported: Boolean
    ): Unit = withContext(Dispatchers.IO) {
        sessionDao.markExportedToDownloads(sessionId, exported)
    }

    override suspend fun updateSessionStatus(
        sessionId: String,
        status: SessionStatus,
        errorCode: String?
    ): Unit = withContext(Dispatchers.IO) {
        val completedAt = if (status == SessionStatus.COMPLETED || status == SessionStatus.PARTIALLY_COMPLETED || status == SessionStatus.EXPIRED || status == SessionStatus.FAILED || status == SessionStatus.CANCELLED) {
            System.currentTimeMillis()
        } else {
            null
        }
        sessionDao.updateSessionStatus(sessionId, status.name, completedAt, errorCode)
    }

    override suspend fun closeSessionWithOutcome(
        sessionId: String,
        status: SessionStatus,
        closeReason: String?,
        errorCode: String?
    ): Unit = withContext(Dispatchers.IO) {
        val completedAt = System.currentTimeMillis()
        sessionDao.closeSessionWithOutcome(
            sessionId = sessionId,
            status = status.name,
            completedAt = completedAt,
            closeReason = closeReason,
            errorCode = errorCode
        )
    }

    override suspend fun deleteSession(sessionId: String): Unit = withContext(Dispatchers.IO) {
        sessionDao.deleteSession(sessionId)
    }

    override suspend fun upsertSessionReceiver(receiver: SessionReceiver): Unit = withContext(Dispatchers.IO) {
        receiverDao?.insertOrUpdateReceiver(receiver.toEntity())
    }

    override fun observeSessionReceivers(sessionId: String): Flow<List<SessionReceiver>> {
        return receiverDao?.observeReceiversBySessionId(sessionId)?.map { list -> list.map { it.toDomain() } } ?: emptyFlow()
    }

    override suspend fun getSessionReceivers(sessionId: String): List<SessionReceiver> = withContext(Dispatchers.IO) {
        receiverDao?.getReceiversBySessionId(sessionId)?.map { it.toDomain() } ?: emptyList()
    }

    override suspend fun countCompletedReceivers(sessionId: String): Int = withContext(Dispatchers.IO) {
        receiverDao?.countCompletedReceivers(sessionId) ?: 0
    }
}
