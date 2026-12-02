package com.voicechat.assistant.sync

import com.voicechat.assistant.tutor.ConversationMode
import kotlinx.serialization.json.JsonObject
import java.util.Locale

/**
 * One synced collection. [flushOrder] writes parents before children, so a
 * reader never receives a message before the chat it belongs to; the same order
 * is used by the pull.
 */
enum class SyncCollection(
    val wire: String,
    val flushOrder: Int,
    /** True for collections that live directly under the user, not under a mode. */
    val accountLevel: Boolean = false,
) {
    CHATS("chats", 0),
    MESSAGES("messages", 1),
    MEMORY("memory", 2),
    TUTOR_PROGRESS("tutor_progress", 3),
    SETTINGS("settings", 4, accountLevel = true),
    ;

    companion object {
        fun fromWire(value: String): SyncCollection? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * Addresses one synced document. [mode] is null exactly for the account-level
 * collections (settings), and [field] is only used by settings: each preference
 * is its own last-write-wins entry inside one document, so changing the voice
 * on the phone never overwrites the prompt written on the tablet.
 */
data class SyncKey(
    val collection: SyncCollection,
    val mode: ConversationMode?,
    val recordId: String,
    val field: String? = null,
) {
    init {
        require(collection.accountLevel == (mode == null)) {
            "${collection.wire} takes ${if (collection.accountLevel) "no" else "a"} mode"
        }
        require(recordId.isNotBlank()) { "recordId must not be blank" }
        require((field != null) == (collection == SyncCollection.SETTINGS)) {
            "only settings entries carry a field"
        }
    }

    /** Stable ordering/log name; also the local stamp key for a settings field. */
    fun fieldName(): String = "${collection.wire}/${SyncPaths.modeKey(mode)}/$recordId/${field.orEmpty()}"

    companion object {
        const val SETTINGS_RECORD_ID = "state"
        const val PROGRESS_RECORD_ID = "state"

        fun settings(field: String): SyncKey =
            SyncKey(SyncCollection.SETTINGS, null, SETTINGS_RECORD_ID, field)

        fun progress(mode: ConversationMode = ConversationMode.SPANISH_TUTOR): SyncKey =
            SyncKey(SyncCollection.TUTOR_PROGRESS, mode, PROGRESS_RECORD_ID)

        fun record(collection: SyncCollection, mode: ConversationMode?, recordId: String): SyncKey =
            SyncKey(collection, mode, recordId)
    }
}

/**
 * The metadata every synced record carries.
 *
 * [updatedAt] is the device wall clock at the moment of the edit and decides the
 * merge. It can be wrong (phones drift), which is why [serverTime] exists: it is
 * the server's write time for a version this device pulled, and it only ever
 * breaks a tie between two versions that came from the server. It is never used
 * as a clock for local edits.
 *
 * [updatedBy] is the install id that wrote the version; it is the final
 * tie-break, because two edits made in the same millisecond by two devices must
 * still converge on the same winner.
 */
data class VersionStamp(
    val updatedAt: Long,
    val updatedBy: String = "",
    val deleted: Boolean = false,
    val serverTime: Long? = null,
)

/** One local or remote document. The same type serves both sides so the merge is symmetric. */
data class SyncRecord(
    val key: SyncKey,
    val stamp: VersionStamp,
    val payload: JsonObject,
    /** The server's write time, when this record came from the server. */
) {
    val updatedAt: Long get() = stamp.updatedAt
    val updatedBy: String get() = stamp.updatedBy
    val deleted: Boolean get() = stamp.deleted
    val serverTime: Long? get() = stamp.serverTime
}

/**
 * Firestore layout. Point paths are stable strings so they can be asserted
 * without the SDK, and so the design document and the code cannot drift.
 *
 * ```
 * users/{uid}/settings/state
 * users/{uid}/modes/{mode}/chats/{chatId}
 * users/{uid}/modes/{mode}/messages/{messageId}
 * users/{uid}/modes/{mode}/memory/{factId}
 * users/{uid}/modes/{mode}/tutor_progress
 * ```
 *
 * The mode segment is what keeps the assistant database and the tutor database
 * separate on the server: a query for assistant chats can never return a tutor
 * chat, and the tutor's memory tools never see assistant facts.
 */
object SyncPaths {

    fun modeKey(mode: ConversationMode?): String = when (mode) {
        ConversationMode.ASSISTANT -> "assistant"
        ConversationMode.SPANISH_TUTOR -> "spanish_tutor"
        null -> ""
    }

    fun modeFromKey(value: String): ConversationMode? = when (value.lowercase(Locale.ROOT)) {
        "assistant" -> ConversationMode.ASSISTANT
        "spanish_tutor" -> ConversationMode.SPANISH_TUTOR
        else -> null
    }

    fun path(uid: String, key: SyncKey): String = when (key.collection) {
        SyncCollection.SETTINGS -> "users/$uid/settings/${key.recordId}"
        // A document path needs an even number of segments: the tutor record is
        // `…/tutor_progress/state`, not `…/tutor_progress` (which Firestore rejects
        // as an invalid reference at runtime).
        SyncCollection.TUTOR_PROGRESS ->
            "users/$uid/modes/${modeKey(key.mode)}/tutor_progress/${key.recordId}"
        else ->
            "users/$uid/modes/${modeKey(key.mode)}/${key.collection.wire}/${key.recordId}"
    }

    /** Collection path, for a query. Settings and tutor progress are single documents. */
    fun collectionPath(uid: String, collection: SyncCollection, mode: ConversationMode?): String =
        when (collection) {
            SyncCollection.SETTINGS -> "users/$uid/settings"
            SyncCollection.TUTOR_PROGRESS ->
                "users/$uid/modes/${modeKey(mode)}/tutor_progress"
            else -> "users/$uid/modes/${modeKey(mode)}/${collection.wire}"
        }
}
