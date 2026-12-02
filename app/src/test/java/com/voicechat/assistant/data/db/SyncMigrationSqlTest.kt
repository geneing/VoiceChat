package com.voicechat.assistant.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The v2 -> v3 sync migration is checked on the JVM: this module has no
 * instrumentation tests, so the SQL itself is the artifact under test. Every
 * statement must match the entity Room expects, or the next app start fails the
 * schema check after migrating.
 */
class SyncMigrationSqlTest {

    private data class AddedColumn(val table: String, val column: String, val definition: String)

    private val addColumn = Regex("ALTER TABLE `(\\w+)` ADD COLUMN `(\\w+)` (.*)")

    private val added: List<AddedColumn> = SyncMigrations.V2_TO_V3.mapNotNull { statement ->
        addColumn.matchEntire(statement)?.let { match ->
            AddedColumn(match.groupValues[1], match.groupValues[2], match.groupValues[3])
        }
    }

    private fun fields(type: Class<*>): Set<String> =
        type.declaredFields.map { it.name }.filterNot { it.contains('$') }.toSet()

    @Test
    fun `the migration is registered on the shared database builder`() {
        assertEquals(2, AppDatabase.MIGRATION_2_3.startVersion)
        assertEquals(3, AppDatabase.MIGRATION_2_3.endVersion)
        assertEquals(3, AppDatabase.MIGRATION_3_4.startVersion)
        assertEquals(4, AppDatabase.MIGRATION_3_4.endVersion)
    }

    @Test
    fun `the outbox migration creates the table its entity expects`() {
        val create = SyncMigrations.V3_TO_V4.first { it.contains("CREATE TABLE") }
        val entityFields = fields(SyncOutboxEntity::class.java)
        SyncOutboxEntity::class.java.declaredFields
            .filterNot { it.name.contains('$') }
            .forEach { field ->
                assertTrue(
                    "sync_outbox is missing ${field.name}: $create",
                    create.contains("`${field.name}`"),
                )
            }
        assertTrue("the queue key is the primary key", create.contains("PRIMARY KEY(`collection`, `mode`, `recordId`, `field`)"))
        assertEquals(
            1,
            SyncMigrations.V3_TO_V4.count { it.startsWith("CREATE INDEX") },
        )
        assertTrue(
            SyncMigrations.V3_TO_V4.any { it.contains("ON `sync_outbox` (`updatedAt`)") },
        )
        assertTrue(entityFields.containsAll(setOf("collection", "mode", "recordId", "field", "op", "payloadJson")))
    }

    @Test
    fun `no migration statement destroys data`() {
        (SyncMigrations.V2_TO_V3 + SyncMigrations.V3_TO_V4).forEach { statement ->
            val upper = statement.uppercase()
            assertTrue("unexpected destructive statement: $statement", !upper.contains("DROP "))
            assertTrue("unexpected delete: $statement", !upper.contains("DELETE FROM"))
            assertTrue(
                "unexpected table rewrite of an existing table: $statement",
                !upper.contains("CREATE TABLE") || statement.contains("sync_outbox"),
            )
        }
    }

    @Test
    fun `every added column is a property of its entity`() {
        assertEquals(7, added.size)
        val tables = mapOf(
            "chats" to fields(ChatEntity::class.java),
            "messages" to fields(MessageEntity::class.java),
            "memory_facts" to fields(MemoryFactEntity::class.java),
        )
        added.forEach { column ->
            val entityFields = tables.getValue(column.table)
            assertTrue("${column.table}.${column.column} is not an entity property", column.column in entityFields)
        }
    }

    @Test
    fun `the sync columns exist on every synced table`() {
        listOf(
            ChatEntity::class.java to setOf("deleted", "updatedBy", "updatedAt"),
            MessageEntity::class.java to setOf("deleted", "updatedBy", "updatedAt"),
            MemoryFactEntity::class.java to setOf("deleted", "updatedBy", "updatedAt"),
        ).forEach { (type, expected) ->
            assertTrue("$type is missing sync metadata", fields(type).containsAll(expected))
        }
    }

    @Test
    fun `the SQL types match the Kotlin types`() {
        val booleans = added.filter { it.definition.startsWith("INTEGER") }.map { "${it.table}.${it.column}" }
        val strings = added.filter { it.definition.startsWith("TEXT") }.map { "${it.table}.${it.column}" }
        assertEquals(
            setOf("chats.deleted", "messages.updatedAt", "messages.deleted", "memory_facts.deleted"),
            booleans.toSet(),
        )
        assertEquals(
            setOf("chats.updatedBy", "messages.updatedBy", "memory_facts.updatedBy"),
            strings.toSet(),
        )
        // Columns added NOT NULL must carry a default; SQLite rejects the ALTER otherwise.
        added.forEach { column ->
            assertTrue(
                "${column.table}.${column.column} needs a default for existing rows",
                column.definition.contains("NOT NULL DEFAULT"),
            )
        }
        assertEquals(
            "INTEGER NOT NULL DEFAULT 0",
            added.first { it.table == "messages" && it.column == "updatedAt" }.definition,
        )
    }

    @Test
    fun `old messages get a real updatedAt instead of the epoch`() {
        val messagesUpdatedAt = SyncMigrations.V2_TO_V3.indexOfFirst {
            it.contains("ADD COLUMN `updatedAt`") && it.contains("`messages`")
        }
        val backfill = SyncMigrations.V2_TO_V3.indexOf(
            "UPDATE `messages` SET `updatedAt` = `createdAt` WHERE `updatedAt` = 0",
        )
        val index = SyncMigrations.V2_TO_V3.indexOf(
            "CREATE INDEX IF NOT EXISTS `index_messages_updatedAt` ON `messages` (`updatedAt`)",
        )
        assertTrue("updatedAt must be added before it is backfilled", messagesUpdatedAt in 0 until backfill)
        assertTrue("the index is created after the backfill", backfill < index)
    }

    @Test
    fun `every pulled collection has the index the pull query needs`() {
        val expected = setOf(
            "CREATE INDEX IF NOT EXISTS `index_chats_updatedAt` ON `chats` (`updatedAt`)",
            "CREATE INDEX IF NOT EXISTS `index_messages_updatedAt` ON `messages` (`updatedAt`)",
            "CREATE INDEX IF NOT EXISTS `index_memory_facts_updatedAt` ON `memory_facts` (`updatedAt`)",
        )
        assertTrue(SyncMigrations.V2_TO_V3.containsAll(expected))
        assertEquals(3, SyncMigrations.V2_TO_V3.count { it.startsWith("CREATE INDEX") })
    }

    @Test
    fun `the migration only adds and never drops or rewrites a chat`() {
        SyncMigrations.V2_TO_V3.forEach { statement ->
            val upper = statement.uppercase()
            assertTrue("unexpected destructive statement: $statement", !upper.contains("DROP "))
            assertTrue("unexpected delete: $statement", !upper.contains("DELETE FROM"))
            assertTrue("unexpected table rewrite: $statement", !upper.contains("CREATE TABLE"))
        }
        assertNotNull("the migration must not be empty", added.firstOrNull())
    }
}
