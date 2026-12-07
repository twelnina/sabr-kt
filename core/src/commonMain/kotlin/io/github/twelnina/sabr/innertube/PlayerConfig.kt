package io.github.twelnina.sabr.innertube

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

internal data class PlayerConfig(
    val clientVersion: String,
    val playerScriptConfig: PlayerScriptConfig
) {
    class PlayerScriptConfig(
        val signatureTimestamp: Int,
        val baseJsUrl: String
    )
}

internal class PlayerConfigException(message: String) : Exception(message)

internal fun extractYtcfg(html: String): JsonObject = buildJsonObject {
    val ytcfgSet = Regex("""\bytcfg\s*\.\s*set\s*\(\s*(?=\{)""")

    for (match in ytcfgSet.findAll(html)) {
        val start = match.range.last + 1
        val end = findJsonObjectEnd(html, start) ?: continue
        val config = try {
            Json.parseToJsonElement(html.substring(start, end + 1)) as JsonObject
        } catch (_: SerializationException) {
            continue
        }
        for ((key, value) in config) {
            put(key, value)
        }
    }
}

internal fun extractClientVersion(ytcfg: JsonObject): String =
    (ytcfg["INNERTUBE_CLIENT_VERSION"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.takeIf { it.isNotBlank() }
        ?: throw PlayerConfigException("YouTube ytcfg is missing a valid INNERTUBE_CLIENT_VERSION")

internal fun extractSignatureTimestamp(ytcfg: JsonObject): Int =
    (ytcfg["STS"] as? JsonPrimitive)
        ?.takeUnless { it.isString }
        ?.intOrNull
        ?.takeIf { it > 0 }
        ?: throw PlayerConfigException("YouTube ytcfg is missing a valid STS")

internal fun extractBaseJsUrl(ytcfg: JsonObject): String {
    val playerIdPattern = Regex("""^(?:(?:https:)?//[^/\s?#]+)?/s/player/([A-Za-z0-9_-]+)/""")

    val contexts = ytcfg["WEB_PLAYER_CONTEXT_CONFIGS"] as? JsonObject
    val candidates = sequenceOf(ytcfg["PLAYER_JS_URL"]) +
            contexts.orEmpty().values.asSequence().map { (it as? JsonObject)?.get("jsUrl") }

    val playerId = candidates
        .filterIsInstance<JsonPrimitive>()
        .filter { it.isString }
        .firstNotNullOfOrNull { candidate ->
            playerIdPattern.find(candidate.content.trim())?.groupValues?.get(1)
        } ?: throw PlayerConfigException("Youtube ytcfg is missing a valid player ID")

    return "https://www.youtube.com/s/player/$playerId/player-plasma-es6-en_US.vflset/base.js"
}

private fun findJsonObjectEnd(html: String, start: Int): Int? {
    var depth = 0
    var inString = false
    var escaped = false
    for (index in start until html.length) {
        val char = html[index]
        if (inString) {
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == '"' -> inString = false
            }
        } else {
            when (char) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
    }
    return null
}
