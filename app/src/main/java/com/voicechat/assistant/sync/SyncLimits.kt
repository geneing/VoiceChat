package com.voicechat.assistant.sync

/**
 * The maximum lengths the Firestore rules accept, applied to outgoing documents.
 *
 * They exist so an over-long value can never become "a document the server
 * refuses": the write is capped client-side instead of producing a rejected
 * entry that stays in the outbox. Keep in step with `docs/firestore.rules`.
 */
object SyncLimits {
    const val CHAT_TITLE = 500
    const val CHAT_PREVIEW = 500
    const val MESSAGE_TEXT = 20_000
    const val MEMORY_KIND = 32
    const val MEMORY_SUBJECT = 300
    const val MEMORY_TEXT = 1_000
    const val MEMORY_KEYWORDS = 2_000
    const val TUTOR_PROGRESS_JSON = 200_000
    const val EMAIL = 320
    const val DISPLAY_NAME = 120

    /** Truncates without splitting a surrogate pair. */
    fun cap(value: String, max: Int): String = when {
        value.length <= max -> value
        max <= 0 -> ""
        Character.isHighSurrogate(value[max - 1]) -> value.substring(0, max - 1)
        else -> value.substring(0, max)
    }
}
