package com.example.data.local

import com.example.dvr.RecordingItem
import com.example.model.AppConfig
import com.example.model.Channel
import com.example.model.StreamSource
import com.example.model.UserScript
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Shared kotlinx.serialization JSON codec replacing legacy Gson across storage, parsing, and LAN API.
 */
object JsonCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
        coerceInputValues = true
    }

    val prettyJson: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
        coerceInputValues = true
        prettyPrint = true
    }

    fun toJsonString(value: Any?): String = json.encodeToString(JsonElement.serializer(), toJsonElement(value))

    fun toJsonElement(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Enum<*> -> JsonPrimitive(value.name)
        is Channel -> json.encodeToJsonElement(value)
        is StreamSource -> json.encodeToJsonElement(value)
        is UserScript -> json.encodeToJsonElement(value)
        is AppConfig -> json.encodeToJsonElement(value)
        is RecordingItem -> json.encodeToJsonElement(value)
        is Map<*, *> -> buildJsonObject {
            for ((k, v) in value) {
                if (k != null) put(k.toString(), toJsonElement(v))
            }
        }
        is Iterable<*> -> buildJsonArray {
            for (item in value) add(toJsonElement(item))
        }
        is Array<*> -> buildJsonArray {
            for (item in value) add(toJsonElement(item))
        }
        else -> {
            // Fallback reflection-free representation for dynamic DTO maps
            val kClass = value::class
            val propMap = runCatching {
                kClass.java.declaredFields
                    .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) || it.isSynthetic }
                    .associate { field ->
                        field.isAccessible = true
                        field.name to toJsonElement(field.get(value))
                    }
            }.getOrNull()
            if (!propMap.isNullOrEmpty()) JsonObject(propMap) else JsonPrimitive(value.toString())
        }
    }
}
