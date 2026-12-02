package com.voicechat.assistant.data.db

/**
 * The SQL of `MIGRATION_2_3`, kept as plain strings so a JVM unit test can
 * assert the exact statements without Android's SQLite driver (this module has
 * no instrumentation tests, see AGENTS.md "Tests").
 *
 * Rules for editing this list:
 *
 * - Every `ADD COLUMN` must match the entity property exactly: name, SQLite
 *   type (`INTEGER NOT NULL DEFAULT 0` for `Boolean`, `TEXT NOT NULL DEFAULT ''`
 *   for `String`) and the same default, because Room compares the migrated
 *   schema with the entity and a missing default fails on the next open.
 * - Every index added here must also be declared in the entity, and Room's
 *   index names follow `index_<table>_<column>`.
 * - Columns are added with a `DEFAULT`, so existing chat and memory rows keep
 *   their data; the backfill after the `messages` columns gives old messages a
 *   real `updatedAt` instead of 1970.
 */
object SyncMigrations {

    val V2_TO_V3: List<String> = listOf(
        "ALTER TABLE `chats` ADD COLUMN `deleted` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `chats` ADD COLUMN `updatedBy` TEXT NOT NULL DEFAULT ''",
        "CREATE INDEX IF NOT EXISTS `index_chats_updatedAt` ON `chats` (`updatedAt`)",
        "ALTER TABLE `messages` ADD COLUMN `updatedAt` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `messages` ADD COLUMN `deleted` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `messages` ADD COLUMN `updatedBy` TEXT NOT NULL DEFAULT ''",
        "UPDATE `messages` SET `updatedAt` = `createdAt` WHERE `updatedAt` = 0",
        "CREATE INDEX IF NOT EXISTS `index_messages_updatedAt` ON `messages` (`updatedAt`)",
        "ALTER TABLE `memory_facts` ADD COLUMN `deleted` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `memory_facts` ADD COLUMN `updatedBy` TEXT NOT NULL DEFAULT ''",
        "CREATE INDEX IF NOT EXISTS `index_memory_facts_updatedAt` ON `memory_facts` (`updatedAt`)",
    )
}
