package dev.dertyp.services.youtube

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

object InnerTube {
    const val API = "https://music.youtube.com/youtubei/v1"
    const val API_KEY = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30"
    const val WEB_CLIENT = "WEB_REMIX"
    const val WEB_VERSION = "1.20261020.10.00"
    const val ARTIST_PAGE = "MUSIC_PAGE_TYPE_ARTIST"

    fun context(client: String, version: String): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", client)
            put("clientVersion", version)
            put("hl", "en")
        }
    }

    fun flexColumnRuns(renderer: JsonElement?, column: Int): List<JsonElement> =
        (renderer.at("flexColumns", column, "musicResponsiveListItemFlexColumnRenderer", "text", "runs") as? JsonArray).orEmpty()

    fun pageType(element: JsonElement, nested: Boolean = true): String? {
        val endpoint = if (nested) element.at("navigationEndpoint", "browseEndpoint") else element
        return endpoint.at("browseEndpointContextSupportedConfigs", "browseEndpointContextMusicConfig", "pageType").stringValue()
    }

    fun parseClock(text: String): Int? {
        val parts = text.trim().split(':')
        if (parts.size !in 2..3) return null
        return parts.fold(0) { acc, part -> acc * 60 + (part.toIntOrNull() ?: return null) }
    }
}

fun JsonElement?.at(vararg path: Any): JsonElement? = path.fold(this) { current, key ->
    when (key) {
        is String -> (current as? JsonObject)?.get(key)
        is Int -> (current as? JsonArray)?.getOrNull(key)
        else -> null
    }
}

fun JsonElement?.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

fun JsonElement?.longValue(): Long? = (this as? JsonPrimitive)?.content?.toLongOrNull()
