package com.wristai.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
fun JsonArray.objects(): List<JsonObject> = mapNotNull { it as? JsonObject }

fun parseObj(text: String): JsonObject? =
    runCatching { Http.json.parseToJsonElement(text) as? JsonObject }.getOrNull()

/** 工具参数 JSON：空串 / 非法 JSON 时退回空对象 */
fun parseArgs(text: String): JsonObject = parseObj(text.ifBlank { "{}" }) ?: JsonObject(emptyMap())

fun JsonElement?.asText(): String = when (this) {
    null -> ""
    is JsonPrimitive -> contentOrNull ?: ""
    else -> toString()
}
