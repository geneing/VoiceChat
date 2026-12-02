package com.voicechat.assistant.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A **lint** over `docs/firestore.rules`, not an evaluation of it.
 *
 * Firestore rules can only be executed by Firestore; this class compares the
 * rules text with the documents the adapter writes, which catches the mismatch
 * that a string assertion can catch (a required field the client never writes, a
 * validator that rejects the tombstone body, a delete rule that forbids the
 * purge). The behaviour is covered by
 * `tools/firestore-rules-test/rules.test.cjs`, which runs the same cases on the
 * Firestore emulator; keep both. If you change a rule, run that script.
 */
class FirestoreRulesLintTest {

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

    /** Keys the adapter writes into a document (metadata, profile and per-field). */
    private fun writtenKeys(): Set<String> {
        val source = read(adapter)
        return Regex("""document\["([a-zA-Z0-9_]+)"\]\s*=""")
            .findAll(source)
            .map { it.groupValues[1] }
            .toSet()
    }

    private fun function(name: String): String {
        val text = read(rules)
        val start = text.indexOf("function $name(")
        assertTrue("rules are missing function $name", start >= 0)
        val end = text.indexOf("\n    }", start)
        return text.substring(start, if (end > start) end else text.length)
    }

    private fun ruleFor(path: String, verb: String): String {
        val text = read(rules)
        val block = text.substringAfter("match /$path {").substringBefore("\n    }")
        // A rule can span several lines; it ends at its semicolon.
        return block.substringAfter("$verb:", "").substringBefore(";")
    }

    @Test
    fun `the profile create rule only requires fields the code writes`() {
        val text = read(rules)
        val createRule = text.substringAfter("match /users/{uid} {").substringBefore("allow update")
        val required = Regex("hasAll\\(\\[([^\\]]*)\\]")
            .find(createRule)
            ?.groupValues
            ?.get(1)
            ?.let { list -> Regex("'([a-zA-Z0-9_]+)'").findAll(list).map { it.groupValues[1] }.toSet() }
            .orEmpty()
        assertTrue("the profile create rule must list its required fields", required.isNotEmpty())
        val missing = required - writtenKeys()
        assertTrue(
            "the profile create rule requires $missing, which touchDevice never writes",
            missing.isEmpty(),
        )
        assertTrue("the adapter must write the account's email", "email" in writtenKeys())
        assertTrue("the adapter must write the display name", "displayName" in writtenKeys())
    }

    @Test
    fun `the profile update may change the Google identity`() {
        // A pinned email/name denies every write after the user renames the account.
        val update = ruleFor("users/{uid}", "allow update")
        assertFalse(
            "the update rule pins email: $update",
            update.contains("data.email == resource.data") ||
                update.contains("email == resource.data"),
        )
        assertFalse(
            "the update rule pins displayName: $update",
            update.contains("displayName == resource.data"),
        )
        assertTrue(
            "the identity fields must stay bounded: $update",
            update.contains("boundedProfile()"),
        )
        val bounded = function("boundedProfile")
        assertTrue(bounded.contains("320"))
        assertTrue(bounded.contains("120"))
    }

    @Test
    fun `a tombstone is metadata only, bounded, and accepted by the validators`() {
        val metadata = function("hasSyncMetadata")
        assertTrue(metadata.contains("'updatedAt'"))
        assertTrue(metadata.contains("'deleted'"))
        assertTrue(metadata.contains("'serverUpdatedAt'"))

        val tombstone = function("isTombstone")
        assertTrue("a tombstone must be bounded: $tombstone", tombstone.contains("keys().size()"))
        assertTrue(tombstone.contains("deleted == true"))

        listOf("validChat", "validMessage", "validMemoryFact", "validProgress").forEach { validator ->
            assertTrue("$validator must accept a metadata-only tombstone", function(validator).contains("isTombstone()"))
        }
    }

    @Test
    fun `the rules allow deleting a tombstone so retention can run`() {
        listOf(
            "users/{uid}/modes/{mode}/chats/{chatId}",
            "users/{uid}/modes/{mode}/messages/{messageId}",
            "users/{uid}/modes/{mode}/memory/{factId}",
            "users/{uid}/modes/{mode}/tutor_progress/{docId}",
        ).forEach { path ->
            val deleteRule = ruleFor(path, "allow delete")
            assertTrue(
                "purging a tombstone in $path must be allowed: $deleteRule",
                deleteRule.contains("deleted == true") && !deleteRule.contains("if false"),
            )
        }
    }

    @Test
    fun `every synced collection path matches the paths the code builds`() {
        val text = read(rules)
        assertTrue(text.contains("match /users/{uid}/settings/{docId}"))
        assertTrue(text.contains("match /users/{uid}/modes/{mode}/chats/{chatId}"))
        assertTrue(text.contains("match /users/{uid}/modes/{mode}/messages/{messageId}"))
        assertTrue(text.contains("match /users/{uid}/modes/{mode}/memory/{factId}"))
        assertTrue(text.contains("match /users/{uid}/modes/{mode}/tutor_progress/{docId}"))
    }

    @Test
    fun `the rule caps are the caps the mapper applies`() {
        // Keep the writer's limits in step with the rules; otherwise the client
        // would queue a document the server rejects.
        val caps = com.voicechat.assistant.sync.SyncLimits
        val rules = read(rules)
        assertTrue("the message cap must match the rule (500000): $rules", rules.contains("500000"))
        assertTrue(caps.MESSAGE_TEXT <= 500_000)
        assertTrue("the tutor record must fit its rule", caps.TUTOR_PROGRESS_JSON <= 800_000)
        assertTrue(caps.MEMORY_TEXT <= 1_000)
        assertTrue(caps.MEMORY_KEYWORDS <= 2_000)
        assertTrue(caps.CHAT_TITLE <= 500)
        assertTrue(caps.CHAT_PREVIEW <= 500)
        assertTrue(caps.EMAIL <= 320)
        assertTrue(caps.DISPLAY_NAME <= 120)
    }
}
