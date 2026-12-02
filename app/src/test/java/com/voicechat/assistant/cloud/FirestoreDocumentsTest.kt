package com.voicechat.assistant.cloud

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bridge between a document body and Firestore. A silent type change here would
 * corrupt every synced record (an `Int` that comes back as a `Double`, a boolean
 * that becomes the string "true"), so the round trip is asserted explicitly.
 */
class FirestoreDocumentsTest {

    @Test
    fun `a document body round trips through the map`() {
        val payload = buildJsonObject {
            put("id", "chat-1")
            put("title", "Groceries")
            put("createdAt", 1_700_000_000_000)
            put("confidence", 0.9)
            put("pinned", true)
            put("deleted", false)
            put("sourceChatId", null as String?)
            put("tags", buildJsonArray { add(JsonPrimitive("a")); add(JsonPrimitive("b")) })
        }
        val map = FirestoreDocuments.toFirestoreMap(payload)
        assertEquals("chat-1", map["id"])
        assertEquals(1_700_000_000_000L, map["createdAt"])
        assertEquals(0.9, map["confidence"])
        assertEquals(true, map["pinned"])
        assertNull(map["sourceChatId"])
        assertTrue(map["tags"] is List<*>)

        val restored = FirestoreDocuments.fromFirestoreMap(map)
        assertEquals(payload, restored)
    }

    @Test
    fun `integers stay integers, not doubles`() {
        val map = FirestoreDocuments.toFirestoreMap(buildJsonObject { put("tokens", 42) })
        assertEquals(42L, map["tokens"])
    }

    @Test
    fun `a firestore long comes back as a json number`() {
        val json = FirestoreDocuments.fromFirestoreMap(mapOf("n" to 42L, "d" to 0.5, "b" to false))
        assertEquals("42", json["n"].toString())
        assertEquals("0.5", json["d"].toString())
        assertEquals("false", json["b"].toString())
    }

    @Test
    fun `nested maps and lists survive`() {
        val source = mapOf(
            "fields" to mapOf(
                "voice" to mapOf("v" to "herm", "t" to 5L, "d" to "device-a"),
            ),
        )
        val json = FirestoreDocuments.fromFirestoreMap(source)
        val fields = json["fields"] as? JsonObject
        val voice = fields?.get("voice") as? JsonObject
        assertEquals("herm", (voice?.get("v") as? JsonPrimitive)?.content)
        assertEquals("5", voice?.get("t").toString())
    }

    @Test
    fun `an unknown object is stored as text instead of disappearing`() {
        val json = FirestoreDocuments.fromFirestore(mapOf("x" to 1))
        assertTrue(json is JsonObject)
        val scalar = FirestoreDocuments.fromFirestore(java.math.BigDecimal("1.5"))
        assertEquals("1.5", (scalar as JsonPrimitive).content)
    }

    @Test
    fun `null stays null`() {
        assertTrue(FirestoreDocuments.fromFirestore(null) is JsonNull)
        assertNull(FirestoreDocuments.toFirestore(JsonNull))
    }

    @Test
    fun `an empty list is preserved`() {
        val json = FirestoreDocuments.fromFirestore(emptyList<Any>())
        assertTrue(json is JsonArray)
        assertEquals(0, (json as JsonArray).size)
    }
}
