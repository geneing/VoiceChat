package com.voicechat.assistant.data.db

/**
 * The SQL of the DAO queries, kept as constants for two reasons: Room inlines a
 * compile-time constant into the annotation exactly like a literal, and a JVM
 * test can then assert the tombstone filter without an Android SQLite driver
 * (this module has no instrumentation tests — see AGENTS.md "Tests").
 *
 * Every user-facing read filters `deleted = 0`; the sync adapters use the
 * `ANY`/tombstone variants on purpose.
 */
internal object ChatQueries {
    const val LIVE = "deleted = 0"

    const val LIST_LIVE = "SELECT * FROM chats WHERE deleted = 0 ORDER BY updatedAt DESC"
    const val FIND_LIVE = "SELECT * FROM chats WHERE id = :id AND deleted = 0 LIMIT 1"
    const val FIND_ANY = "SELECT * FROM chats WHERE id = :id LIMIT 1"
    const val UPDATED_AFTER =
        "SELECT * FROM chats WHERE updatedAt > :since ORDER BY updatedAt ASC, id ASC LIMIT :limit"

    /** The tail of a millisecond a page boundary fell in, ordered by id. */
    const val SAME_MILLIS_AFTER =
        "SELECT * FROM chats WHERE updatedAt = :at AND id > :afterId " +
            "ORDER BY updatedAt ASC, id ASC LIMIT :limit"
    const val RENAME_LIVE =
        "UPDATE chats SET title = :title, updatedAt = :updatedAt, updatedBy = :updatedBy " +
            "WHERE id = :id AND deleted = 0"
    const val TOUCH_LIVE =
        "UPDATE chats SET updatedAt = :updatedAt, preview = :preview, updatedBy = :updatedBy " +
            "WHERE id = :id AND deleted = 0"
    const val TOMBSTONE =
        "UPDATE chats SET deleted = 1, updatedAt = :updatedAt, updatedBy = :updatedBy " +
            "WHERE id = :id AND deleted = 0"
    const val TOMBSTONES =
        "SELECT * FROM chats WHERE deleted = 1 ORDER BY updatedAt ASC LIMIT :limit"
    /** Tombstones old enough to purge whatever any device has seen (the backstop). */
    const val TOMBSTONES_OLDER =
        "SELECT * FROM chats WHERE deleted = 1 AND updatedAt < :cutoff " +
            "ORDER BY updatedAt ASC LIMIT :limit"
    const val DELETE_TOMBSTONE = "DELETE FROM chats WHERE id = :id AND deleted = 1"
    const val COUNT_LIVE = "SELECT COUNT(*) FROM chats WHERE deleted = 0"
}

internal object MessageQueries {
    const val LIST_LIVE =
        "SELECT * FROM messages WHERE chatId = :chatId AND deleted = 0 ORDER BY createdAt ASC"
    const val FIND_LIVE = "SELECT * FROM messages WHERE id = :id AND deleted = 0 LIMIT 1"
    const val FIND_ANY = "SELECT * FROM messages WHERE id = :id LIMIT 1"
    const val UPDATED_AFTER =
        "SELECT * FROM messages WHERE updatedAt > :since ORDER BY updatedAt ASC, id ASC LIMIT :limit"

    const val SAME_MILLIS_AFTER =
        "SELECT * FROM messages WHERE updatedAt = :at AND id > :afterId " +
            "ORDER BY updatedAt ASC, id ASC LIMIT :limit"
    const val LAST_LIVE =
        "SELECT * FROM messages WHERE chatId = :chatId AND deleted = 0 " +
            "ORDER BY createdAt DESC LIMIT 1"
    const val IDS_FOR_CHAT = "SELECT id FROM messages WHERE chatId = :chatId"
    const val TOMBSTONE =
        "UPDATE messages SET deleted = 1, updatedAt = :updatedAt, updatedBy = :updatedBy " +
            "WHERE id = :id AND deleted = 0"
    const val TOMBSTONE_CHAT =
        "UPDATE messages SET deleted = 1, updatedAt = :updatedAt, updatedBy = :updatedBy " +
            "WHERE chatId = :chatId AND deleted = 0"
    const val TOMBSTONES =
        "SELECT * FROM messages WHERE deleted = 1 ORDER BY updatedAt ASC LIMIT :limit"
    const val TOMBSTONES_OLDER =
        "SELECT * FROM messages WHERE deleted = 1 AND updatedAt < :cutoff " +
            "ORDER BY updatedAt ASC LIMIT :limit"
    const val DELETE_TOMBSTONE = "DELETE FROM messages WHERE id = :id AND deleted = 1"
}

internal object MemoryQueries {
    const val LIST_LIVE = "SELECT * FROM memory_facts WHERE deleted = 0"
    const val FIND_LIVE =
        "SELECT * FROM memory_facts WHERE id = :id AND deleted = 0 LIMIT 1"
    const val FIND_ANY = "SELECT * FROM memory_facts WHERE id = :id LIMIT 1"
    const val FIND_BY_SUBJECT_LIVE =
        "SELECT * FROM memory_facts WHERE kind = :kind AND subject = :subject " +
            "AND deleted = 0 LIMIT 1"
    const val FIND_BY_SUBJECT_ANY =
        "SELECT * FROM memory_facts WHERE kind = :kind AND subject = :subject LIMIT 1"
    const val UPDATED_AFTER =
        "SELECT * FROM memory_facts WHERE updatedAt > :since ORDER BY updatedAt ASC, id ASC LIMIT :limit"

    const val SAME_MILLIS_AFTER =
        "SELECT * FROM memory_facts WHERE updatedAt = :at AND id > :afterId " +
            "ORDER BY updatedAt ASC, id ASC LIMIT :limit"
    const val EDIT_LIVE =
        "UPDATE memory_facts SET text = :text, keywords = :keywords, updatedAt = :updatedAt, " +
            "updatedBy = :updatedBy WHERE id = :id AND deleted = 0"
    const val MARK_USED =
        "UPDATE memory_facts SET lastUsedAt = :now, useCount = useCount + 1 WHERE id IN (:ids)"
    const val TOMBSTONE =
        "UPDATE memory_facts SET deleted = 1, updatedAt = :updatedAt, updatedBy = :updatedBy " +
            "WHERE id = :id AND deleted = 0"
    const val TOMBSTONE_ALL =
        "UPDATE memory_facts SET deleted = 1, updatedAt = :updatedAt, updatedBy = :updatedBy " +
            "WHERE deleted = 0"
    const val TOMBSTONES =
        "SELECT * FROM memory_facts WHERE deleted = 1 ORDER BY updatedAt ASC LIMIT :limit"
    const val TOMBSTONES_OLDER =
        "SELECT * FROM memory_facts WHERE deleted = 1 AND updatedAt < :cutoff " +
            "ORDER BY updatedAt ASC LIMIT :limit"
    const val DELETE_TOMBSTONE = "DELETE FROM memory_facts WHERE id = :id AND deleted = 1"
    const val COUNT_LIVE = "SELECT COUNT(*) FROM memory_facts WHERE deleted = 0"
    const val LIVE_IDS = "SELECT id FROM memory_facts WHERE deleted = 0"
}
