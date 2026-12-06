package io.github.twelnina.sabr.innertube

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

internal data class PlayerConfig(
    val clientVersion: String,
    val signatureTimestamp: Int,
    val baseJsUrl: String? = null
)

internal suspend fun fetchPlayerConfig(httpClient: HttpClient, videoId: String): PlayerConfig {
    val ytcfg = extractYtcfg(fetchYoutubeHtml(httpClient, videoId))
    return PlayerConfig(
        clientVersion = extractClientVersion(ytcfg),
        signatureTimestamp = extractSignatureTimestamp(ytcfg),
        baseJsUrl = extractBaseJsUrl(ytcfg)
    )
}

private fun extractClientVersion(ytcfg: JsonObject): String =
    (ytcfg["INNERTUBE_CLIENT_VERSION"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.takeIf { it.isNotBlank() }
        ?: throw IOException("YouTube ytcfg is missing a valid INNERTUBE_CLIENT_VERSION")

private fun extractSignatureTimestamp(ytcfg: JsonObject): Int =
    (ytcfg["STS"] as? JsonPrimitive)
        ?.takeUnless { it.isString }
        ?.intOrNull
        ?.takeIf { it > 0 }
        ?: throw IOException("YouTube ytcfg is missing a valid STS")

private fun extractBaseJsUrl(ytcfg: JsonObject): String? {
    val contexts = ytcfg["WEB_PLAYER_CONTEXT_CONFIGS"] as? JsonObject
    val candidates = sequenceOf(ytcfg["PLAYER_JS_URL"]) +
            contexts.orEmpty().values.asSequence().map { (it as? JsonObject)?.get("jsUrl") }

    return candidates
        .filterIsInstance<JsonPrimitive>()
        .filter { it.isString }
        .map { it.content.trim() }
        .filter { it.isNotEmpty() }
        .firstNotNullOfOrNull { path ->
            val url = try {
                URLBuilder().takeFrom("https://www.youtube.com").takeFrom(path)
            } catch (_: URLParserException) {
                return@firstNotNullOfOrNull null
            }

            url.takeIf { it.protocolOrNull == URLProtocol.HTTPS && it.host.isNotBlank() }?.buildString()
        }
}

private suspend fun fetchYoutubeHtml(httpClient: HttpClient, videoId: String): String {
    val response = httpClient.get("https://www.youtube.com/watch") {
        parameter("v", videoId)
    }
    if (!response.status.isSuccess()) {
        throw IOException("YouTube watch page returned HTTP ${response.status.value}")
    }
    return response.bodyAsText()
}

private val ytcfgSet = Regex("""\bytcfg\s*\.\s*set\s*\(\s*(?=\{)""")

private fun extractYtcfg(html: String): JsonObject = buildJsonObject {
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
