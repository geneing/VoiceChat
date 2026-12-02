package com.voicechat.assistant.cloud

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The only bridge between a JSON document body and what Firestore stores.
 *
 * Kept pure (and tested) because it is where a silent type change would corrupt
 * every synced record: Firestore stores longs as `Long`, doubles as `Double`, and
 * a `Timestamp` would come back as a `com.google.firebase.Timestamp`, which is
 * why the adapter reads `serverUpdatedAt` itself instead of round-tripping it
 * through here.
 */
object FirestoreDocuments {

    fun toFirestoreMap(json: JsonObject): Map<String, Any?> =
        json.entries.associate { (key, value) -> key to toFirestore(value) }

    fun toFirestore(value: JsonElement): Any? = when (value) {
        is JsonNull -> null
        is JsonPrimitive -> when {
            value.isString -> value.content
            value.booleanOrNull != null -> value.booleanOrNull
            value.longOrNull != null -> value.longOrNull
            else -> value.doubleOrNull
        }
        is JsonArray -> value.map { toFirestore(it) }
        is JsonObject -> toFirestoreMap(value)
    }

    fun fromFirestoreMap(map: Map<*, *>): JsonObject =
        JsonObject(map.entries.associate { (key, value) -> key.toString() to fromFirestore(value) })

    fun fromFirestore(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Float -> JsonPrimitive(value.toDouble())
        is Double -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value.toDouble())
        is String -> JsonPrimitive(value)
        is Map<*, *> -> fromFirestoreMap(value)
        is List<*> -> JsonArray(value.map { fromFirestore(it) })
        else -> JsonPrimitive(value.toString())
    }
}
