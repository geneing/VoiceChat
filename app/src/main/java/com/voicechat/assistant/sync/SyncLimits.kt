package com.voicechat.assistant.sync

/**
 * The maximum lengths the Firestore rules accept, applied to outgoing documents.
 *
 * They are a **guard**, not behaviour: the caps sit far above anything a real
 * conversation produces (a 500 000-character answer, an 800 000-character tutor
 * record, both well inside Firestore's 1 MiB document limit), so a normal value is
 * never altered. Truncating a message used to manufacture two versions of it under
 * one `updatedAt`, and truncating the tutor JSON produced a document no device
 * could parse, so neither is a silent no-op: [SyncRecorder] logs when a cap fires,
 * with the record id, and a tutor record over its cap is not queued at all.
 *
 * The numbers are **characters** (Kotlin string length); Firestore's document
 * limit is 1 MiB of **bytes**, which a UTF-8 character can use up to four of. The
 * caps below stay far under that even for emoji and CJK text.
 *
 * Keep in step with `docs/firestore.rules`.
 */
object SyncLimits {
    const val CHAT_TITLE = 500
    const val CHAT_PREVIEW = 500
    const val MESSAGE_TEXT = 500_000
    const val MEMORY_KIND = 32
    const val MEMORY_SUBJECT = 300
    const val MEMORY_TEXT = 1_000
    const val MEMORY_KEYWORDS = 2_000
    const val TUTOR_PROGRESS_JSON = 800_000
    const val EMAIL = 320
    const val DISPLAY_NAME = 120

    /** Truncates without splitting a surrogate pair. */
    fun cap(value: String, max: Int): String = when {
        value.length <= max -> value
        max <= 0 -> ""
        Character.isHighSurrogate(value[max - 1]) -> value.substring(0, max - 1)
        else -> value.substring(0, max)
    }

    /** True when [cap] would drop characters, so the caller can log it. */
    fun overflows(value: String, max: Int): Boolean = value.length > max
}
