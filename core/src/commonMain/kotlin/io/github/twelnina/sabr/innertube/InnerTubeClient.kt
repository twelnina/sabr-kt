package io.github.twelnina.sabr.innertube

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.io.IOException
import kotlinx.serialization.json.*

internal class InnerTubeClient(
    private val httpClient: HttpClient,
    private val clientVersion: String,
    private val signatureTimestamp: Int
) {
    suspend fun fetchSabrUrl(videoID: String, playerJsUrl: String): String {
        val unTransformedUrl = findRawSabrUrl(videoID)
        return transformSabrUrl(unTransformedUrl, playerJsUrl)
    }

    private suspend fun findRawSabrUrl(videoId: String): String {
        val response = requestPlayer(videoId)
        if (!response.status.isSuccess()) {
            throw InnerTubeHttpException(response.status.value)
        }

        return extractSabrUrl(response.bodyAsText())
    }

    private suspend fun requestPlayer(videoId: String): HttpResponse {
        val body = buildJsonObject {
            put("videoId", videoId)
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB")
                    put("clientVersion", clientVersion)
                }
            }
            putJsonObject("playbackContext") {
                putJsonObject("contentPlaybackContext") {
                    put("signatureTimestamp", signatureTimestamp)
                }
            }
        }

        return httpClient.post("https://www.youtube.com/youtubei/v1/player") {
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
    }

    private fun extractSabrUrl(body: String): String {
        val response = Json.parseToJsonElement(body) as? JsonObject
            ?: throw InnerTubeResponseException("Expected a JSON object")
        val streamingData = response["streamingData"] as? JsonObject
            ?: throw InnerTubeResponseException("Expected a JSON object at streamingData")
        val url = (streamingData["serverAbrStreamingUrl"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?: throw InnerTubeResponseException("Expected a string at streamingData.serverAbrStreamingUrl")

        if (!isAbsoluteHttpUrl(url)) {
            throw InnerTubeResponseException(
                "Expected an absolute HTTP(S) URL at streamingData.serverAbrStreamingUrl"
            )
        }

        return url
    }

    private suspend fun transformSabrUrl(sabrUrl: String, baseJsUrl: String): String {
        val url = URLBuilder().takeFrom(sabrUrl)
        val n = url.parameters["n"]
            ?: throw InnerTubeResponseException("Missing 'n' query parameter at streamingData.serverAbrStreamingUrl")

        val baseJs = fetchBaseJs(baseJsUrl)
        val transformedN = extractNTransformScript(baseJs).evaluate(n)

        url.parameters["n"] = transformedN
        return url.buildString()
    }

    private suspend fun fetchBaseJs(playerJsUrl: String): String {
        val response = httpClient.get(playerJsUrl)
        if (!response.status.isSuccess()) {
            throw IOException("Failed to fetch player base.js (HTTP ${response.status.value})")
        }
        return response.bodyAsText()
    }
}


private fun isAbsoluteHttpUrl(value: String): Boolean {
    val authorityAndPath = value.substringAfter("://", missingDelimiterValue = "")
    if (authorityAndPath.isEmpty() || authorityAndPath.startsWith('/')) return false
    if (value.any { it.isWhitespace() || it.isISOControl() || it in "\\\"<>^`{|}" }) return false
    if (value.hasInvalidPercentEscape()) return false

    val url = try {
        URLBuilder().takeFrom(value)
    } catch (_: URLParserException) {
        return false
    }

    return (url.protocolOrNull == URLProtocol.HTTP || url.protocolOrNull == URLProtocol.HTTPS) &&
            url.host.isNotEmpty()
}

private fun String.hasInvalidPercentEscape(): Boolean {
    val invalidPercentEscape = Regex("%(?![0-9A-Fa-f]{2})")
    return invalidPercentEscape.containsMatchIn(this)
}

internal class InnerTubeHttpException(
    val statusCode: Int,
    resource: String = "Innertube Player API"
) : IOException("$resource returned HTTP $statusCode")

internal class InnerTubeResponseException(detail: String) :
    Exception("Innertube Player API returned an unexpected response. $detail")
