package dev.dertyp.services.oidc

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val MAX_LOG_LENGTH = 200

fun JsonObject.text(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

fun JsonObject.texts(name: String): Set<String>? = when (val value = get(name)) {
    null, JsonNull -> null
    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }.toSet()
    is JsonPrimitive -> setOfNotNull(value.content.takeIf { it.isNotBlank() })
    is JsonObject -> null
}

fun String.forLog(): String = filter { it in ' '..'~' }.take(MAX_LOG_LENGTH)
