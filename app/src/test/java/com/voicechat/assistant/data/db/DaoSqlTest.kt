package com.voicechat.assistant.data.db

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tombstone filters, asserted at the SQL level.
 *
 * The DAO annotations reference these constants directly, so the strings below
 * are exactly the queries Room compiles. This is the module's substitute for an
 * instrumentation DAO test (see AGENTS.md "Tests"): it fails if someone drops
 * `deleted = 0` from a read, or turns a delete back into a `DELETE FROM`.
 */
class DaoSqlTest {

    private val userReads = listOf(
        "chats list" to ChatQueries.LIST_LIVE,
        "chat find" to ChatQueries.FIND_LIVE,
        "chat count" to ChatQueries.COUNT_LIVE,
        "messages list" to MessageQueries.LIST_LIVE,
        "message find" to MessageQueries.FIND_LIVE,
        "message last" to MessageQueries.LAST_LIVE,
        "memory list" to MemoryQueries.LIST_LIVE,
        "memory find" to MemoryQueries.FIND_LIVE,
        "memory by subject" to MemoryQueries.FIND_BY_SUBJECT_LIVE,
        "memory count" to MemoryQueries.COUNT_LIVE,
        "memory live ids" to MemoryQueries.LIVE_IDS,
    )

    private val userWrites = listOf(
        "chat rename" to ChatQueries.RENAME_LIVE,
        "chat touch" to ChatQueries.TOUCH_LIVE,
        "message tombstone" to MessageQueries.TOMBSTONE,
        "memory edit" to MemoryQueries.EDIT_LIVE,
    )

    @Test
    fun `every user-facing read hides tombstones`() {
        userReads.forEach { (name, sql) ->
            assertTrue("$name must filter deleted = 0: $sql", sql.contains("deleted = 0"))
        }
    }

    @Test
    fun `every user-facing write refuses to touch a deleted row`() {
        userWrites.forEach { (name, sql) ->
            assertTrue("$name must filter deleted = 0: $sql", sql.contains("deleted = 0"))
        }
    }

    @Test
    fun `a delete is a tombstone, never a DELETE FROM`() {
        val tombstones = listOf(
            "chat" to ChatQueries.TOMBSTONE,
            "messages of a chat" to MessageQueries.TOMBSTONE_CHAT,
            "memory fact" to MemoryQueries.TOMBSTONE,
            "all memory" to MemoryQueries.TOMBSTONE_ALL,
        )
        tombstones.forEach { (name, sql) ->
            assertTrue("$name must set deleted = 1: $sql", sql.contains("deleted = 1"))
            assertFalse("$name is still a hard delete: $sql", sql.startsWith("DELETE"))
        }
    }

    @Test
    fun `a tombstone records the clock and the device`() {
        listOf(
            ChatQueries.TOMBSTONE,
            MessageQueries.TOMBSTONE,
            MessageQueries.TOMBSTONE_CHAT,
            MemoryQueries.TOMBSTONE,
            MemoryQueries.TOMBSTONE_ALL,
        ).forEach { sql ->
            assertTrue("$sql must stamp updatedAt", sql.contains("updatedAt = :updatedAt"))
            assertTrue("$sql must stamp updatedBy", sql.contains("updatedBy = :updatedBy"))
        }
    }

    @Test
    fun `the sync adapters have an unfiltered way to read a row`() {
        listOf(
            ChatQueries.FIND_ANY,
            MessageQueries.FIND_ANY,
            MemoryQueries.FIND_ANY,
            MemoryQueries.FIND_BY_SUBJECT_ANY,
        ).forEach { sql ->
            assertFalse("a pull must be able to see a tombstone: $sql", sql.contains("deleted = 0"))
        }
    }

    @Test
    fun `only the purge hard-deletes, and only a tombstone`() {
        val purgeQueries = listOf(
            ChatQueries.DELETE_TOMBSTONE,
            MessageQueries.DELETE_TOMBSTONE,
            MemoryQueries.DELETE_TOMBSTONE,
        )
        purgeQueries.forEach { sql ->
            assertTrue("$sql must be a hard delete", sql.startsWith("DELETE FROM"))
            assertTrue("$sql must require deleted = 1", sql.contains("deleted = 1"))
        }
    }

    @Test
    fun `the incremental pull reads tombstones too and is bounded`() {
        listOf(
            ChatQueries.UPDATED_AFTER,
            MessageQueries.UPDATED_AFTER,
            MemoryQueries.UPDATED_AFTER,
        ).forEach { sql ->
            assertTrue("$sql must be ordered by updatedAt", sql.contains("ORDER BY updatedAt ASC"))
            assertTrue("$sql must take a limit", sql.contains("LIMIT :limit"))
        }
    }

    @Test
    fun `the memory cap counts live facts only and prunes nothing by hand`() {
        assertTrue(MemoryQueries.COUNT_LIVE.contains("deleted = 0"))
        // Eviction is a tombstone now, so the old hard-delete prune query must be gone.
        assertFalse(MemoryQueries::class.java.declaredFields.any { it.name.contains("PRUNE") })
    }
}
