package com.whinechat.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Entity(tableName = "tags")
data class TagEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val canonicalKey: String,
    val category: String,
    val visibility: String,
    val scriptHint: String,
    val source: String,
)

@Entity(tableName = "passive_signals")
data class PassiveSignalEntity(
    @PrimaryKey val key: String,
    val title: String,
    val detectedValue: String,
    val explanation: String,
    val enabled: Boolean,
    val suggestedTag: String?,
)

@Entity(tableName = "threads")
data class ThreadEntity(
    @PrimaryKey val id: String,
    val peerOrGroupKeyHex: String,
    val title: String,
    val isGroup: Boolean,
    val isPendingRequest: Boolean,
    val requestReason: String,
    val memberCount: Int,
    val lastMessagePreview: String,
    val lastMessageState: String?,
    val lastActivityEpochSec: Long,
    val unreadCount: Int,
    val personalMailboxNodeId: String?,
)

@Entity(tableName = "messages")
data class MessageEntity(
    @PrimaryKey val id: String,
    val threadId: String,
    val senderKeyHex: String,
    val senderName: String,
    val body: String,
    val sequenceNumber: Long,
    val isOutgoing: Boolean,
    val deliveryState: String,
    val transportLabel: String,
    val mailboxCopies: Int,
    val createdAtEpochSec: Long,
)

@Entity(tableName = "linked_devices")
data class LinkedDeviceEntity(
    @PrimaryKey val deviceId: String,
    val name: String,
    val platform: String,
    val isCurrent: Boolean,
    val isNodeOnly: Boolean,
    val isOnline: Boolean,
    val isRevoked: Boolean,
    val lastSeenEpochSec: Long,
)

@Entity(tableName = "instances")
data class InstanceEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val address: String,
    val operator: String,
    val enabled: Boolean,
    val healthScore: Float,
    val latencyMs: Int,
    val userAdded: Boolean,
)

@Entity(tableName = "blocklist")
data class BlocklistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val peerKeyHex: String,
    val reason: String,
    val isMutedOnly: Boolean,
    val source: String,
)

@Dao
interface TagDao {
    @Query("SELECT * FROM tags ORDER BY displayName ASC")
    fun observeAll(): Flow<List<TagEntity>>

    @Query("SELECT * FROM tags")
    suspend fun getAll(): List<TagEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(tag: TagEntity)

    @Query("DELETE FROM tags WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE tags SET visibility = :visibility WHERE id = :id")
    suspend fun updateVisibility(id: String, visibility: String)
}

@Dao
interface PassiveSignalDao {
    @Query("SELECT * FROM passive_signals ORDER BY key ASC")
    fun observeAll(): Flow<List<PassiveSignalEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<PassiveSignalEntity>)

    @Query("UPDATE passive_signals SET enabled = :enabled WHERE key = :key")
    suspend fun setEnabled(key: String, enabled: Boolean)
}

@Dao
interface ChatDao {
    @Query("SELECT * FROM threads ORDER BY isPendingRequest DESC, lastActivityEpochSec DESC")
    fun observeThreads(): Flow<List<ThreadEntity>>

    @Query("SELECT * FROM messages WHERE threadId = :threadId ORDER BY sequenceNumber ASC, createdAtEpochSec ASC")
    fun observeMessages(threadId: String): Flow<List<MessageEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertThread(thread: ThreadEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(message: MessageEntity)

    @Query("DELETE FROM threads WHERE id = :threadId")
    suspend fun deleteThread(threadId: String)

    @Query("UPDATE threads SET isPendingRequest = 0 WHERE id = :threadId")
    suspend fun acceptRequest(threadId: String)

    @Query("UPDATE messages SET deliveryState = :state, mailboxCopies = :copies, transportLabel = :transport WHERE id = :id")
    suspend fun updateMessageDelivery(id: String, state: String, copies: Int, transport: String)
}

@Dao
interface DeviceDao {
    @Query("SELECT * FROM linked_devices ORDER BY isCurrent DESC, lastSeenEpochSec DESC")
    fun observeDevices(): Flow<List<LinkedDeviceEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(device: LinkedDeviceEntity)

    @Query("UPDATE linked_devices SET isRevoked = 1 WHERE deviceId = :deviceId")
    suspend fun revoke(deviceId: String)
}

@Dao
interface InstanceDao {
    @Query("SELECT * FROM instances ORDER BY kind ASC, healthScore DESC")
    fun observeAll(): Flow<List<InstanceEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: InstanceEntity)

    @Query("DELETE FROM instances WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE instances SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)
}

@Dao
interface BlocklistDao {
    @Query("SELECT * FROM blocklist ORDER BY name ASC")
    fun observeAll(): Flow<List<BlocklistEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: BlocklistEntity)

    @Query("DELETE FROM blocklist WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Database(
    entities = [
        TagEntity::class,
        PassiveSignalEntity::class,
        ThreadEntity::class,
        MessageEntity::class,
        LinkedDeviceEntity::class,
        InstanceEntity::class,
        BlocklistEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class WhineChatDatabase : RoomDatabase() {
    abstract fun tagDao(): TagDao
    abstract fun passiveSignalDao(): PassiveSignalDao
    abstract fun chatDao(): ChatDao
    abstract fun deviceDao(): DeviceDao
    abstract fun instanceDao(): InstanceDao
    abstract fun blocklistDao(): BlocklistDao

    companion object {
        fun build(context: Context, passphrase: ByteArray): WhineChatDatabase {
            System.loadLibrary("sqlcipher")
            val factory = SupportOpenHelperFactory(passphrase)
            return Room.databaseBuilder(
                context.applicationContext,
                WhineChatDatabase::class.java,
                "whinechat_encrypted.db",
            )
                .openHelperFactory(factory)
                .fallbackToDestructiveMigration(dropAllTables = false)
                .build()
        }
    }
}
