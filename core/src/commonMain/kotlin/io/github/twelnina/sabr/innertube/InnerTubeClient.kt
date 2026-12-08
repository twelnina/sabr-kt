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
    suspend fun fetchSabrPlaybackInfo(videoId: String): SabrPlaybackInfo {
        val wathPageConfig = fetchPlayerConfig(videoId)
        val playerResponse = fetchPlayerResponseJson(
            videoId = videoId,
            clientVersion = wathPageConfig.clientVersion,
            signatureTimestamp = wathPageConfig.playerScriptConfig.signatureTimestamp
        )

        val streamingData = extractStreamingData(playerResponse)
        val playerConfig = extractPlayerConfig(playerResponse)

        val rawSabrUrl = extractServerAbrStreamingUrl(streamingData)
        val adaptiveFormats = extractAdaptiveFormats(streamingData)
        val ustreamerConfig = extractVideoPlaybackUstreamerConfig(playerConfig)

        val baseJs = fetchBaseJs(wathPageConfig.playerScriptConfig.baseJsUrl)

        return SabrPlaybackInfo(
            serverAbrStreamingUrl = transformSabrUrl(rawSabrUrl, baseJs),
            adaptiveFormats = adaptiveFormats,
            videoPlaybackUstreamerConfig = ustreamerConfig
        )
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


    private suspend fun fetchPlayerResponseJson(
        videoId: String,
        clientVersion: String,
        signatureTimestamp: Int
    ): JsonObject {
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
            return Json.parseToJsonElement(response.bodyAsText()) as? JsonObject
                ?: throw InnerTubeResponseException("Expected a JSON object")
        } else {
            throw InnerTubeHttpException(response.status.value)
        }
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


internal class InnerTubeHttpException(
    val statusCode: Int,
    resource: String = "Innertube Player API"
) : IOException("$resource returned HTTP $statusCode")

internal class InnerTubeResponseException(detail: String) :
    Exception("Innertube Player API returned an unexpected response. $detail")
