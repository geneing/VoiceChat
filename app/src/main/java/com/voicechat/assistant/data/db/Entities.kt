package com.voicechat.assistant.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Sync columns shared by every synced table (see `docs/cloud-sync.md`):
 *
 * - [deleted] is the tombstone. A delete is a row that stays behind so another
 *   device learns about it instead of re-uploading the record it still holds.
 * - [updatedBy] is the install id that wrote the current version. It breaks a
 *   tie between two edits made in the same millisecond; the local clock alone
 *   cannot, and two devices must converge on the same winner.
 *
 * `updatedAt` already exists on chats and memory facts and is added to messages
 * by `MIGRATION_2_3`. Ids are client-generated UUIDs and were already stable, so
 * they double as the remote document id; nothing is re-keyed.
 *
 * The `@ColumnInfo(defaultValue = ...)` annotations are not decoration: SQLite
 * needs a default to add a NOT NULL column to a table with rows, and Room compares
 * the migrated column's default with the entity's. Without them the migration
 * runs and Room then rejects the resulting schema. Keep them in sync with
 * [SyncMigrations.V2_TO_V3].
 */

@Entity(tableName = "chats", indices = [Index("updatedAt")])
data class ChatEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val preview: String = "",
    @ColumnInfo(defaultValue = "0") val deleted: Boolean = false,
    @ColumnInfo(defaultValue = "''") val updatedBy: String = "",
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chatId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("chatId"),
        Index("createdAt"),
        Index("updatedAt"),
    ],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val chatId: String,
    val role: String,
    val kind: String,
    val text: String,
    val attachmentsJson: String = "[]",
    val createdAt: Long,
    /**
     * Last local modification. A message used to be immutable after it was
     * written, which is why it only carried `createdAt`; a streamed answer keeps
     * changing, so sync needs its own clock. Defaults to `createdAt` for rows
     * inserted without one.
     */
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = createdAt,
    val streaming: Boolean = false,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val ttftMs: Long = -1,
    val costUsd: Double = 0.0,
    @ColumnInfo(defaultValue = "0") val deleted: Boolean = false,
    @ColumnInfo(defaultValue = "''") val updatedBy: String = "",
)

/**
 * One remembered fact about the user.
 *
 * Deliberately plain: no foreign key, so deleting a chat never deletes what was
 * learned from it, and no vector column, because the whole table is small enough
 * to rank with a single lexical pass in memory.
 */
@Entity(
    tableName = "memory_facts",
    indices = [
        Index(value = ["kind", "subject"], unique = true),
        Index("updatedAt"),
    ],
)
data class MemoryFactEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val subject: String,
    val text: String,
    val keywords: String = "",
    val confidence: Float = 0.6f,
    val pinned: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
    val lastUsedAt: Long = 0L,
    val useCount: Int = 0,
    val sourceChatId: String? = null,
    @ColumnInfo(defaultValue = "0") val deleted: Boolean = false,
    @ColumnInfo(defaultValue = "''") val updatedBy: String = "",
)
