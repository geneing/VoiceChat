package com.voicechat.assistant.sync

import com.voicechat.assistant.data.db.ChatEntity
import com.voicechat.assistant.data.db.MemoryFactEntity
import com.voicechat.assistant.data.db.MessageEntity
import com.voicechat.assistant.tutor.ConversationMode
import com.voicechat.assistant.tutor.TutorProgress
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * The body of one Firestore document, one class per collection.
 *
 * `schemaVersion` lets a later phase read a document written by an older build:
 * the reader ignores unknown keys and fills missing ones with defaults, so a new
 * field never breaks an old device. It is written by every upload.
 *
 * Attachments are deliberately absent from [MessagePayload]: a photo copied to
 * one phone's private storage cannot be opened on another, so the sync keeps the
 * text and the other device shows the message without its images. The local row
 * keeps its own `attachmentsJson` when a remote message is imported.
 */
object PayloadSchema {
    const val VERSION = 1
}

@Serializable
data class ChatPayload(
    val id: String,
    val title: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val updatedBy: String = "",
    val deleted: Boolean = false,
    val preview: String = "",
    val schemaVersion: Int = PayloadSchema.VERSION,
)

@Serializable
data class MessagePayload(
    val id: String,
    val chatId: String,
    val role: String,
    val kind: String,
    val text: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val updatedBy: String = "",
    val deleted: Boolean = false,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val ttftMs: Long = -1,
    val costUsd: Double = 0.0,
    val schemaVersion: Int = PayloadSchema.VERSION,
)

/**
 * A remembered fact. `lastUsedAt` and `useCount` are not in the payload on
 * purpose: they are ranking hints that every recall bumps, so syncing them would
 * enqueue a write for a read and make the two devices fight over a counter. A
 * device keeps its own usage numbers and the fact text is what travels.
 */
@Serializable
data class MemoryFactPayload(
    val id: String,
    val kind: String,
    val subject: String = "",
    val text: String = "",
    val keywords: String = "",
    val confidence: Float = 0.6f,
    val pinned: Boolean = false,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val updatedBy: String = "",
    val sourceChatId: String? = null,
    val deleted: Boolean = false,
    val schemaVersion: Int = PayloadSchema.VERSION,
)

/**
 * The tutor learning record is one document and one value: it is already a
 * merged summary written incrementally on the device (`TutorProgress.updated`),
 * so it is stored as its JSON rather than field by field, and the whole record is
 * last-write-wins. Splitting it per topic would need a merge per list and buy
 * little: the model rewrites the summary, not a single field.
 */
@Serializable
data class TutorProgressPayload(
    val progressJson: String,
    val updatedAt: Long = 0,
    val updatedBy: String = "",
    val deleted: Boolean = false,
    val schemaVersion: Int = PayloadSchema.VERSION,
)

/** One preference inside the settings document. [d] is the device that wrote it. */
@Serializable
data class PreferenceValue(
    val v: String,
    val t: Long,
    val d: String = "",
)

/**
 * The settings document: every preference is its own last-write-wins entry, so
 * changing the voice on one phone does not overwrite the prompt written on
 * another. Values are strings on the wire ("0.35", "true", an enum name) and each
 * one is validated when it is applied, falling back to the current value when a
 * future build wrote something this one does not understand.
 */
@Serializable
data class SettingsPayload(
    val fields: Map<String, PreferenceValue> = emptyMap(),
    val updatedAt: Long = 0,
    val updatedBy: String = "",
    val schemaVersion: Int = PayloadSchema.VERSION,
)

/**
 * Row <-> document mapping. Pure: it takes an entity and returns a [SyncRecord]
 * and back, with no database and no Firebase.
 *
 * Decoding is tolerant in both directions. A payload from a newer build may carry
 * keys this one does not know (ignored) or lack keys this one expects (defaults),
 * and a tombstone only needs its stamp: when the body cannot be read, the local
 * row is kept and only the version metadata changes.
 */
object SyncMapper {

    val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    // --- chats -------------------------------------------------------------

    fun chat(mode: ConversationMode, entity: ChatEntity): SyncRecord = SyncRecord(
        key = SyncKey.record(SyncCollection.CHATS, mode, entity.id),
        stamp = VersionStamp(entity.updatedAt, entity.updatedBy, entity.deleted),
        payload = encode(
            ChatPayload(
                id = entity.id,
                // Capped to the rule's limit, so an over-long title can never be a
                // document the server refuses.
                title = SyncLimits.cap(entity.title, SyncLimits.CHAT_TITLE),
                createdAt = entity.createdAt,
                updatedAt = entity.updatedAt,
                updatedBy = entity.updatedBy,
                deleted = entity.deleted,
                preview = SyncLimits.cap(entity.preview, SyncLimits.CHAT_PREVIEW),
            ),
        ),
    )

    fun chatEntity(record: SyncRecord, local: ChatEntity? = null): ChatEntity {
        require(record.key.collection == SyncCollection.CHATS) { "not a chat record" }
        val body = decode<ChatPayload>(record.payload)
        return ChatEntity(
            id = record.key.recordId,
            title = body?.title ?: local?.title ?: "",
            createdAt = body?.createdAt?.takeIf { it > 0L } ?: local?.createdAt ?: record.updatedAt,
            updatedAt = record.updatedAt,
            preview = body?.preview ?: local?.preview ?: "",
            deleted = record.deleted,
            updatedBy = record.updatedBy,
        )
    }

    // --- messages ----------------------------------------------------------

    fun message(mode: ConversationMode, entity: MessageEntity): SyncRecord = SyncRecord(
        key = SyncKey.record(SyncCollection.MESSAGES, mode, entity.id),
        stamp = VersionStamp(entity.updatedAt, entity.updatedBy, entity.deleted),
        payload = encode(
            MessagePayload(
                id = entity.id,
                chatId = entity.chatId,
                role = entity.role,
                kind = entity.kind,
                text = SyncLimits.cap(entity.text, SyncLimits.MESSAGE_TEXT),
                createdAt = entity.createdAt,
                updatedAt = entity.updatedAt,
                updatedBy = entity.updatedBy,
                deleted = entity.deleted,
                inputTokens = entity.inputTokens,
                outputTokens = entity.outputTokens,
                ttftMs = entity.ttftMs,
                costUsd = entity.costUsd,
            ),
        ),
    )

    fun messageEntity(record: SyncRecord, local: MessageEntity? = null): MessageEntity {
        require(record.key.collection == SyncCollection.MESSAGES) { "not a message record" }
        val body = decode<MessagePayload>(record.payload)
        return MessageEntity(
            id = record.key.recordId,
            chatId = body?.chatId ?: local?.chatId.orEmpty(),
            role = body?.role ?: local?.role ?: "USER",
            kind = body?.kind ?: local?.kind ?: "TEXT",
            text = body?.text ?: local?.text.orEmpty(),
            // Attachments stay on the device that made them.
            attachmentsJson = local?.attachmentsJson ?: "[]",
            createdAt = body?.createdAt?.takeIf { it > 0L } ?: local?.createdAt ?: record.updatedAt,
            updatedAt = record.updatedAt,
            streaming = false,
            inputTokens = body?.inputTokens ?: local?.inputTokens ?: 0,
            outputTokens = body?.outputTokens ?: local?.outputTokens ?: 0,
            ttftMs = body?.ttftMs ?: local?.ttftMs ?: -1,
            costUsd = body?.costUsd ?: local?.costUsd ?: 0.0,
            deleted = record.deleted,
            updatedBy = record.updatedBy,
        )
    }

    // --- memory ------------------------------------------------------------

    fun memoryFact(mode: ConversationMode, entity: MemoryFactEntity): SyncRecord = SyncRecord(
        key = SyncKey.record(SyncCollection.MEMORY, mode, entity.id),
        stamp = VersionStamp(entity.updatedAt, entity.updatedBy, entity.deleted),
        payload = encode(
            MemoryFactPayload(
                id = entity.id,
                kind = SyncLimits.cap(entity.kind, SyncLimits.MEMORY_KIND),
                subject = SyncLimits.cap(entity.subject, SyncLimits.MEMORY_SUBJECT),
                text = SyncLimits.cap(entity.text, SyncLimits.MEMORY_TEXT),
                keywords = SyncLimits.cap(entity.keywords, SyncLimits.MEMORY_KEYWORDS),
                confidence = entity.confidence,
                pinned = entity.pinned,
                createdAt = entity.createdAt,
                updatedAt = entity.updatedAt,
                updatedBy = entity.updatedBy,
                sourceChatId = entity.sourceChatId,
                deleted = entity.deleted,
            ),
        ),
    )

    fun memoryFactEntity(record: SyncRecord, local: MemoryFactEntity? = null): MemoryFactEntity {
        require(record.key.collection == SyncCollection.MEMORY) { "not a memory record" }
        val body = decode<MemoryFactPayload>(record.payload)
        return MemoryFactEntity(
            id = record.key.recordId,
            kind = body?.kind ?: local?.kind ?: "NOTE",
            subject = body?.subject ?: local?.subject.orEmpty(),
            text = body?.text ?: local?.text.orEmpty(),
            keywords = body?.keywords ?: local?.keywords.orEmpty(),
            confidence = body?.confidence ?: local?.confidence ?: 0.6f,
            pinned = body?.pinned ?: local?.pinned ?: false,
            createdAt = body?.createdAt?.takeIf { it > 0L } ?: local?.createdAt ?: record.updatedAt,
            // The stamp is the version the merge chose, so it wins over the body.
            updatedAt = record.updatedAt,
            lastUsedAt = local?.lastUsedAt ?: 0L,
            useCount = local?.useCount ?: 0,
            sourceChatId = body?.sourceChatId ?: local?.sourceChatId,
            deleted = record.deleted,
            updatedBy = record.updatedBy,
        )
    }

    // --- tutor progress ----------------------------------------------------

    fun tutorProgress(
        progress: TutorProgress,
        stamp: VersionStamp,
        mode: ConversationMode = ConversationMode.SPANISH_TUTOR,
    ): SyncRecord = SyncRecord(
        key = SyncKey.progress(mode),
        stamp = stamp,
        payload = encode(
            TutorProgressPayload(
                // Never truncated: a cut JSON cannot be parsed on any device, so
                // the record would be unreadable everywhere. A record over the cap
                // is refused by SyncRecorder instead of being silently mangled.
                progressJson = TutorProgress.json.encodeToString(
                    TutorProgress.serializer(),
                    progress,
                ),
                updatedAt = stamp.updatedAt,
                updatedBy = stamp.updatedBy,
                deleted = stamp.deleted,
            ),
        ),
    )

    fun tutorProgress(record: SyncRecord, current: TutorProgress): TutorProgress? {
        require(record.key.collection == SyncCollection.TUTOR_PROGRESS) { "not a progress record" }
        if (record.deleted) return null
        val body = decode<TutorProgressPayload>(record.payload) ?: return null
        return runCatching {
            TutorProgress.json.decodeFromString(TutorProgress.serializer(), body.progressJson)
        }.getOrDefault(current)
    }

    // --- helpers -----------------------------------------------------------

    fun encode(payload: ChatPayload): JsonObject = json.encodeToJsonElement(payload).jsonObject

    fun encode(payload: MessagePayload): JsonObject = json.encodeToJsonElement(payload).jsonObject

    fun encode(payload: MemoryFactPayload): JsonObject = json.encodeToJsonElement(payload).jsonObject

    fun encode(payload: TutorProgressPayload): JsonObject = json.encodeToJsonElement(payload).jsonObject

    fun encode(payload: SettingsPayload): JsonObject = json.encodeToJsonElement(payload).jsonObject

    fun settings(record: SyncRecord): SettingsPayload? {
        require(record.key.collection == SyncCollection.SETTINGS) { "not a settings record" }
        return decode(record.payload)
    }

    inline fun <reified T> decode(element: JsonObject): T? = try {
        json.decodeFromJsonElement<T>(element)
    } catch (invalid: IllegalArgumentException) {
        null
    }
}
