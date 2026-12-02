package com.voicechat.assistant.cloud

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Keeps `docs/firestore.rules` and the documents the code writes in step.
 *
 * The rules are deployed by hand and are not exercised by a test on the device,
 * so this checks the two facts that a mismatch would break on the very first
 * call of a cycle:
 *
 * - the profile create rule may only require fields the code actually writes;
 * - a tombstone (metadata only) must be accepted by the document validators,
 *   and the purge must be allowed to delete it.
 *
 * It is intentionally a source-level check: it compares the rules text with the
 * keys the adapter writes, not a second copy of the rule logic that could drift
 * on its own.
 */
class FirestoreContractTest {

    private val moduleDir = File(".").absoluteFile
    private val rules = File(moduleDir, "../docs/firestore.rules")
    private val adapter = File(
        moduleDir,
        "src/main/java/com/voicechat/assistant/cloud/FirestoreSyncRemote.kt",
    )

    private fun read(file: File): String {
        assertTrue("missing ${file.path}", file.isFile)
        return file.readText()
    }

    /** Keys of a `keys().hasAll([...])` list in the rules. */
    private fun requiredKeys(block: String, marker: String): Set<String> {
        val start = block.indexOf(marker)
        assertTrue("rules are missing '$marker'", start >= 0)
        val end = block.indexOf(')', start)
        return Regex("'([a-zA-Z0-9_]+)'")
            .findAll(block.substring(start, end))
            .map { it.groupValues[1] }
            .toSet()
    }

    private fun rulesFunction(name: String): String {
        val text = read(rules)
        val start = text.indexOf("function $name(")
        assertTrue("rules are missing function $name", start >= 0)
        val end = text.indexOf("\n    }", start)
        return text.substring(start, if (end > start) end else text.length)
    }

    /** Keys the adapter writes into a document (live body and the profile). */
    private fun writtenKeys(): Set<String> {
        val source = read(adapter)
        return Regex("""document\["([a-zA-Z0-9_]+)"\]\s*=""")
            .findAll(source)
            .map { it.groupValues[1] }
            .toSet()
    }

    @Test
    fun `the profile create rule only requires fields the code writes`() {
        val text = read(rules)
        val createRule = text.substringAfter("match /users/{uid} {")
            .substringBefore("allow update")
        val required = Regex("hasAll\\(\\[([^\\]]*)\\]")
            .find(createRule)
            ?.groupValues
            ?.get(1)
            ?.let { list ->
                Regex("'([a-zA-Z0-9_]+)'").findAll(list).map { it.groupValues[1] }.toSet()
            }
            .orEmpty()
        assertTrue("the profile create rule must list its required fields", required.isNotEmpty())
        val written = writtenKeys()
        val missing = required - written
        assertTrue(
            "the profile create rule requires $missing, which touchDevice never writes",
            missing.isEmpty(),
        )
        assertTrue("the adapter must write the account's email", "email" in written)
    }

    @Test
    fun `a tombstone is metadata only and the rules accept it`() {
        val metadata = requiredKeys(rulesFunction("hasSyncMetadata"), "hasAll")
        assertTrue(
            "hasSyncMetadata is the tombstone contract and must be the metadata the body writes",
            metadata.containsAll(setOf("updatedAt", "updatedBy", "deleted", "serverUpdatedAt")),
        )
        // The adapter must not put a live field in a delete body.
        val source = read(adapter)
        val deleteBody = source.substringAfter("if (entry.op == OutboxOp.DELETE)")
            .substringBefore("}")
        assertTrue(
            "a tombstone body must be empty before the metadata is added: $deleteBody",
            deleteBody.contains("mutableMapOf()"),
        )

        listOf("validChat", "validMessage", "validMemoryFact", "validProgress").forEach { validator ->
            val body = rulesFunction(validator)
            assertTrue(
                "$validator must accept a metadata-only tombstone",
                body.contains("deleted == true") ||
                    body.contains("tombstoneOnly()") ||
                    body.contains("isTombstone()"),
            )
        }
    }

    @Test
    fun `the rules allow deleting a tombstone so retention can run`() {
        val text = read(rules)
        listOf("chats", "messages", "memory", "tutor_progress").forEach { collection ->
            val block = text.substringAfter("match /users/{uid}/modes/{mode}/$collection/")
                .substringBefore("\n    }")
            val deleteRule = block.substringAfter("allow delete:", "").substringBefore("\n")
            assertTrue(
                "purging a tombstone in $collection must be allowed: $deleteRule",
                deleteRule.contains("deleted == true") && !deleteRule.contains("if false"),
            )
        }
    }

    @Test
    fun `every synced collection path in the rules matches the paths the code builds`() {
        val text = read(rules)
        val source = File(
            moduleDir,
            "src/main/java/com/voicechat/assistant/sync/SyncModel.kt",
        ).readText()
        assertTrue(source.contains("\"users/\$uid/settings/"))
        assertTrue(source.contains("modes/"))
        assertTrue(text.contains("match /users/{uid}/settings/{docId}"))
        assertTrue(text.contains("match /users/{uid}/modes/{mode}/chats/{chatId}"))
        assertTrue(text.contains("match /users/{uid}/modes/{mode}/messages/{messageId}"))
        assertTrue(text.contains("match /users/{uid}/modes/{mode}/memory/{factId}"))
        assertTrue(text.contains("match /users/{uid}/modes/{mode}/tutor_progress/{docId}"))
    }
}
