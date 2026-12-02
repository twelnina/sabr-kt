package io.github.twelnina.sabr.cli

import io.github.twelnina.sabr.innertube.InnerTubeClient
import io.github.twelnina.sabr.innertube.InnerTubeHttpException
import io.github.twelnina.sabr.innertube.fetchPlayerConfig
import io.github.twelnina.sabr.innertube.transformSabrNParameter
import io.ktor.client.*
import io.ktor.client.engine.java.*
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException

suspend fun main() {
    print("Enter a YouTube video id: ")
    val videoId = readlnOrNull()?.trim().orEmpty()
    if (videoId.isEmpty()) {
        System.err.println("Enter a YouTube video ID.")
        return
    }

    val httpClient = HttpClient(Java)
    try {
        val config = fetchPlayerConfig(httpClient, videoId)
        val innerTube = InnerTubeClient(
            httpClient = httpClient,
            clientVersion = config.clientVersion,
            signatureTimestamp = config.signatureTimestamp
        )
        val url = innerTube.findSabrUrl(videoId)?.let(::transformSabrNParameter)
        if (url == null) {
            System.err.println("No SABR URL found for $videoId")
        } else {
            println(url)
        }
    } catch (e: InnerTubeHttpException) {
        System.err.println("Innertube Player API returned HTTP ${e.statusCode}.")
    } catch (e: IOException) {
        System.err.println("YouTube request failed: ${e.message}")
    } catch (_: SerializationException) {
        System.err.println("Player API returned invalid JSON.")
    } finally {
        httpClient.close()
    }
}