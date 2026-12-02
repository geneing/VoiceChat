package com.voicechat.assistant.data.repo

import com.voicechat.assistant.cloud.SyncRecorder
import com.voicechat.assistant.core.AppLog
import com.voicechat.assistant.core.LogCategory
import com.voicechat.assistant.data.db.AppDatabase
import com.voicechat.assistant.data.db.ChatEntity
import com.voicechat.assistant.data.db.MessageEntity
import com.voicechat.assistant.data.model.Attachment
import com.voicechat.assistant.data.model.Chat
import com.voicechat.assistant.data.model.Message
import com.voicechat.assistant.data.model.MessageKind
import com.voicechat.assistant.data.model.MessageRole
import com.voicechat.assistant.sync.VersionStamp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.util.UUID

class ChatRepository(
    private val db: AppDatabase,
    private val onMessageSaved: suspend (Message) -> Unit = {},
    /**
     * Queues every write for cloud sync. Optional so a repository can be built
     * without the sync layer (tests, tools); when it is absent the writes still
     * carry a clock and a device id, they are simply not queued.
     */
    private val sync: SyncRecorder? = null,
) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private suspend fun stamp(): VersionStamp =
        sync?.stamp() ?: VersionStamp(System.currentTimeMillis(), "")

    val chats: Flow<List<Chat>> = db.chatDao().observeAll().map { list ->
        list.map { it.toDomain() }
    }

    fun messages(chatId: String): Flow<List<Message>> =
        db.messageDao().observeForChat(chatId).map { list ->
            list.map { it.toDomain(json) }
        }

    suspend fun chat(id: String): Chat? = db.chatDao().find(id)?.toDomain()

    suspend fun createChat(title: String = "New chat"): String {
        val id = UUID.randomUUID().toString()
        val at = stamp()
        val row = ChatEntity(
            id = id,
            title = title,
            createdAt = at.updatedAt,
            updatedAt = at.updatedAt,
            preview = "",
            updatedBy = at.updatedBy,
        )
        db.chatDao().upsert(row)
        sync?.chat(row)
        AppLog.debug(LogCategory.DB, "Created chat $id")
        return id
    }

    suspend fun ensureChat(chatId: String?): String {
        if (chatId != null && db.chatDao().find(chatId) != null) return chatId
        return createChat()
    }

    suspend fun renameChat(chatId: String, title: String) {
        val clean = title.trim().ifBlank { "Untitled" }
        val at = stamp()
        db.chatDao().rename(chatId, clean, at.updatedAt, at.updatedBy)
        db.chatDao().findRow(chatId)?.let { sync?.chat(it) }
    }

    /**
     * A delete is a tombstone now, for the chat and for its messages: the rows
     * must survive to be uploaded, and the remote documents must go too. The
     * user sees exactly what they saw before — every query filters
     * `deleted = 0` — but the next device learns about the delete.
     */
    suspend fun deleteChat(chatId: String) {
        val at = stamp()
        val messageIds = db.messageDao().idsForChat(chatId)
        db.messageDao().tombstoneChat(chatId, at.updatedAt, at.updatedBy)
        db.chatDao().tombstone(chatId, at.updatedAt, at.updatedBy)
        messageIds.forEach { id -> sync?.messageDeleted(id, at) }
        sync?.chatDeleted(chatId, at)
        AppLog.debug(LogCategory.DB, "Deleted chat $chatId", "messages=${messageIds.size}")
    }

    suspend fun addMessage(message: Message) {
        val at = stamp()
        val entity = message.toEntity(json).copy(
            updatedAt = at.updatedAt,
            updatedBy = at.updatedBy,
        )
        db.messageDao().upsert(entity)
        db.chatDao().touch(entity.chatId, at.updatedAt, message.text.take(120), at.updatedBy)
        maybeTitle(message, at)
        if (!entity.streaming) sync?.message(entity)
        db.chatDao().findRow(entity.chatId)?.let { sync?.chat(it) }
        onMessageSaved(message)
    }

    suspend fun updateMessage(
        id: String,
        text: String? = null,
        streaming: Boolean? = null,
        inputTokens: Int? = null,
        outputTokens: Int? = null,
        ttftMs: Long? = null,
        costUsd: Double? = null,
    ) {
        val existing = db.messageDao().find(id) ?: return
        val at = stamp()
        val updated = existing.copy(
            text = text ?: existing.text,
            streaming = streaming ?: existing.streaming,
            inputTokens = inputTokens ?: existing.inputTokens,
            outputTokens = outputTokens ?: existing.outputTokens,
            ttftMs = ttftMs ?: existing.ttftMs,
            costUsd = costUsd ?: existing.costUsd,
            updatedAt = at.updatedAt,
            updatedBy = at.updatedBy,
        )
        db.messageDao().upsert(updated)
        if (updated.role == MessageRole.ASSISTANT.name) {
            db.chatDao().touch(
                id = updated.chatId,
                updatedAt = at.updatedAt,
                preview = updated.text.take(120),
                updatedBy = at.updatedBy,
            )
            db.chatDao().findRow(updated.chatId)?.let { sync?.chat(it) }
        }
        // A message that is still streaming is not a fact yet: queue the final
        // version once, not one write per token.
        if (!updated.streaming) sync?.message(updated)
    }

    suspend fun deleteMessage(id: String) {
        val at = stamp()
        db.messageDao().tombstone(id, at.updatedAt, at.updatedBy)
        sync?.messageDeleted(id, at)
    }

    suspend fun message(id: String): Message? = db.messageDao().find(id)?.toDomain(json)

    suspend fun lastMessage(chatId: String): Message? =
        db.messageDao().lastForChat(chatId)?.toDomain(json)

    private suspend fun maybeTitle(message: Message, at: VersionStamp) {
        if (message.role != MessageRole.USER || message.text.isBlank()) return
        val existing = db.chatDao().find(message.chatId) ?: return
        if (existing.title == "New chat" || existing.title.isBlank()) {
            val title = message.text
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(48)
                .ifBlank { "New chat" }
            db.chatDao().rename(message.chatId, title, at.updatedAt, at.updatedBy)
        }
    }
}

internal fun ChatEntity.toDomain(): Chat = Chat(
    id = id,
    title = title,
    createdAt = createdAt,
    updatedAt = updatedAt,
    preview = preview,
)

internal fun MessageEntity.toDomain(json: Json): Message = Message(
    id = id,
    chatId = chatId,
    role = MessageRole.entries.firstOrNull { it.name == role } ?: MessageRole.USER,
    kind = MessageKind.entries.firstOrNull { it.name == kind } ?: MessageKind.TEXT,
    text = text,
    attachments = runCatching {
        json.decodeFromString<List<Attachment>>(attachmentsJson)
    }.getOrDefault(emptyList()),
    createdAt = createdAt,
    streaming = streaming,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    ttftMs = ttftMs,
    costUsd = costUsd,
)

internal fun Message.toEntity(json: Json): MessageEntity = MessageEntity(
    id = id,
    chatId = chatId,
    role = role.name,
    kind = kind.name,
    text = text,
    attachmentsJson = json.encodeToString(attachments),
    createdAt = createdAt,
    updatedAt = createdAt,
    streaming = streaming,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    ttftMs = ttftMs,
    costUsd = costUsd,
)
