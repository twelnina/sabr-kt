package io.github.twelnina.sabr.innertube

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.io.IOException
import kotlinx.serialization.json.*

internal class InnerTubeClient(
    private val httpClient: HttpClient,
) {
    suspend fun fetchSabrUrl(videoID: String): String {
        val playerConfig = fetchPlayerConfig(videoID)
        val rawSabrUrl = fetchRawSabrUrl(
            videoId = videoID,
            clientVersion = playerConfig.clientVersion,
            signatureTimestamp = playerConfig.playerScriptConfig.signatureTimestamp
        )

        return transformSabrUrl(rawSabrUrl, playerConfig.playerScriptConfig.baseJsUrl)
    }

    private suspend fun fetchPlayerConfig(videoId: String): PlayerConfig {
        val ytcfg = fetchYoutubeHtml(videoId).let(::extractYtcfg)

        return PlayerConfig(
            clientVersion = extractClientVersion(ytcfg),
            playerScriptConfig = PlayerConfig.PlayerScriptConfig(
                signatureTimestamp = extractSignatureTimestamp(ytcfg),
                baseJsUrl = extractBaseJsUrl(ytcfg)
            )
        )
    }

    private suspend fun fetchYoutubeHtml(videoId: String): String {
        val response = httpClient.get("https://www.youtube.com/watch") {
            parameter("v", videoId)
        }
        if (!response.status.isSuccess()) {
            throw InnerTubeHttpException(
                statusCode = response.status.value,
                resource = "Youtube watch page"
            )
        }
        return response.bodyAsText()
    }


    private suspend fun fetchRawSabrUrl(videoId: String, clientVersion: String, signatureTimestamp: Int): String {
        val response = requestPlayer(videoId, clientVersion, signatureTimestamp)
        return extractSabrUrl(response.bodyAsText())
    }

    private suspend fun requestPlayer(videoId: String, clientVersion: String, signatureTimestamp: Int): HttpResponse {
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

        val response = httpClient.post("https://www.youtube.com/youtubei/v1/player") {
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }

        if (response.status.isSuccess()) {
            return response
        } else {
            throw InnerTubeHttpException(response.status.value)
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

    private suspend fun fetchBaseJs(baseJsUrl: String): String {
        val response = httpClient.get(baseJsUrl)
        if (!response.status.isSuccess()) {
            throw InnerTubeHttpException(
                statusCode = response.status.value,
                resource = "Youtube player base.js"
            )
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
