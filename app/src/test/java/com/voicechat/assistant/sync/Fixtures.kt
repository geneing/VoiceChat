package com.voicechat.assistant.sync

import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Shared builders for the sync unit tests. Everything here is pure: no Android,
 * no Firebase, no database.
 */
internal const val DEVICE_A = "device-a"
internal const val DEVICE_B = "device-b"

internal val CHAT_KEY: SyncKey =
    SyncKey.record(SyncCollection.CHATS, ConversationMode.ASSISTANT, "chat-1")

internal val MESSAGE_KEY: SyncKey =
    SyncKey.record(SyncCollection.MESSAGES, ConversationMode.ASSISTANT, "msg-1")

internal fun payload(text: String = "body"): JsonObject = buildJsonObject { put("text", text) }

internal fun record(
    key: SyncKey = CHAT_KEY,
    updatedAt: Long,
    updatedBy: String = DEVICE_A,
    deleted: Boolean = false,
    serverTime: Long? = null,
    body: JsonObject = payload(),
): SyncRecord = SyncRecord(
    key = key,
    stamp = VersionStamp(
        updatedAt = updatedAt,
        updatedBy = updatedBy,
        deleted = deleted,
        serverTime = serverTime,
    ),
    payload = body,
)

internal fun outboxEntry(
    key: SyncKey = CHAT_KEY,
    updatedAt: Long,
    updatedBy: String = DEVICE_A,
    op: OutboxOp = OutboxOp.UPSERT,
    body: JsonObject? = payload(),
): OutboxEntry = OutboxEntry(
    key = key,
    op = op,
    updatedAt = updatedAt,
    updatedBy = updatedBy,
    payload = if (op == OutboxOp.DELETE) null else body,
    enqueuedAt = updatedAt,
)
