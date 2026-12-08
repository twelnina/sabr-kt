package io.github.twelnina.sabr.innertube

import io.ktor.http.URLBuilder
import io.ktor.http.URLParserException
import io.ktor.http.URLProtocol
import io.ktor.http.takeFrom
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class SabrPlaybackInfo(
    val serverAbrStreamingUrl: String,
    val adaptiveFormats: JsonArray,
    val videoPlaybackUstreamerConfig: String
)

internal fun extractStreamingData(playerResponse: JsonObject): JsonObject =
    playerResponse["streamingData"] as? JsonObject
        ?: throw InnerTubeResponseException("Expected a JSON object at streamingData")

internal fun extractPlayerConfig(playerResponse: JsonObject): JsonObject =
    playerResponse["playerConfig"] as? JsonObject
        ?: throw InnerTubeResponseException("Expected a JSON object at playerResponse")

internal fun extractServerAbrStreamingUrl(streamingData: JsonObject): String {
    val rawUrl = (streamingData["serverAbrStreamingUrl"] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.trim()
        ?: throw InnerTubeResponseException("Expected a string at streamingData.serverAbrStreamingUrl")

    val url = parseAbsoluteHttpUrl(rawUrl)
        ?: throw InnerTubeResponseException(
            "Expected an absolute HTTP(S) URL at streamingData.serverAbrStreamingUrl"
        )

    if (url.parameters["n"] == null) {
        throw InnerTubeResponseException(
            "Missing 'n' query parameter at streamingData.serverAbrStreamingUrl"
        )
    }

    return rawUrl
}

internal fun extractAdaptiveFormats(streamingData: JsonObject): JsonArray =
    streamingData["adaptiveFormats"] as? JsonArray
        ?: throw InnerTubeResponseException("Expected a JSON array at streamingData.adaptiveFormats")

internal fun extractVideoPlaybackUstreamerConfig(playerConfig: JsonObject): String {
    val mediaCommonConfig = playerConfig["mediaCommonConfig"] as? JsonObject
        ?: throw InnerTubeResponseException("Expected a JSON object at playerConfig.mediaCommonConfig")
    val requestConfig = mediaCommonConfig["mediaUstreamerRequestConfig"] as? JsonObject
        ?: throw InnerTubeResponseException("Expected a JSON object at playerConfig.mediaCommonConfig.mediaUstreamerRequestConfig")

    return (requestConfig["videoPlaybackUstreamerConfig"] as? JsonPrimitive)
        ?.takeIf { it.isString && it.content.isNotBlank() }
        ?.content
        ?: throw InnerTubeResponseException("Expected a non-blank string at videoPlaybackUstreamerConfig")
}

private fun parseAbsoluteHttpUrl(value: String): URLBuilder? {
    val authorityAndPath = value.substringAfter("://", missingDelimiterValue = "")
    if (authorityAndPath.isEmpty() || authorityAndPath.startsWith('/')) return null
    if (value.any { it.isWhitespace() || it.isISOControl() || it in "\\\"<>^`{|}" }) return null
    if (value.hasInvalidPercentEscape()) return null

    val url = try {
        URLBuilder().takeFrom(value)
    } catch (_: URLParserException) {
        return null
    }

    val protocol = url.protocolOrNull
    return url.takeIf {
        (protocol == URLProtocol.HTTP || protocol == URLProtocol.HTTPS) &&
            it.host.isNotEmpty()
    }
}

private fun String.hasInvalidPercentEscape(): Boolean {
    val invalidPercentEscape = Regex("%(?![0-9A-Fa-f]{2})")
    return invalidPercentEscape.containsMatchIn(this)
}
