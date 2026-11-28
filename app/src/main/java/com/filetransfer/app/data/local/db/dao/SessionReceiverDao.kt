package com.filetransfer.app.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.filetransfer.app.data.local.db.entity.SessionReceiverEntity
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object cho bảng 'session_receivers'.
 */
@Dao
interface SessionReceiverDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdateReceiver(receiver: SessionReceiverEntity): Long

    @Query("SELECT * FROM session_receivers WHERE session_id = :sessionId ORDER BY connected_at ASC")
    fun observeReceiversBySessionId(sessionId: String): Flow<List<SessionReceiverEntity>>

    @Query("SELECT * FROM session_receivers WHERE session_id = :sessionId ORDER BY connected_at ASC")
    suspend fun getReceiversBySessionId(sessionId: String): List<SessionReceiverEntity>

    @Query("SELECT COUNT(*) FROM session_receivers WHERE session_id = :sessionId AND status = 'COMPLETED'")
    suspend fun countCompletedReceivers(sessionId: String): Int

    @Query("DELETE FROM session_receivers WHERE session_id = :sessionId")
    suspend fun deleteReceiversBySessionId(sessionId: String): Int
}
