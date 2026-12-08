package io.github.twelnina.sabr.cli

import io.github.twelnina.sabr.innertube.InnerTubeClient
import io.github.twelnina.sabr.innertube.InnerTubeHttpException
import io.github.twelnina.sabr.innertube.InnerTubeResponseException
import io.github.twelnina.sabr.innertube.NTransformException
import io.github.twelnina.sabr.innertube.PlayerConfigException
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
    val client = InnerTubeClient(httpClient)

    try {
        val info = client.fetchSabrPlaybackInfo(videoId)
        println(info.serverAbrStreamingUrl)
    } catch (e: InnerTubeHttpException) {
        System.err.println(e.message)
    } catch (e: PlayerConfigException) {
        System.err.println(e.message)
    } catch (e: InnerTubeResponseException) {
        System.err.println(e.message)
    } catch (e: NTransformException) {
        System.err.println(e.message)
    } catch (e: IOException) {
        System.err.println("YouTube request failed: ${e.message}")
    } catch (_: SerializationException) {
        System.err.println("Player API returned invalid JSON.")
    } finally {
        httpClient.close()
    }
}
