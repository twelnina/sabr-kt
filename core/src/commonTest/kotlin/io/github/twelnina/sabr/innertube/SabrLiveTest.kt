package io.github.twelnina.sabr.innertube

import io.github.twelnina.sabr.network.createSabrHttpClient
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

class SabrLiveTest {
    @Test
    fun retrievesSabrUrlForPublicVideo() = runTest(timeout = 30.seconds) {
        val videoId = "jNQXAC9IVRw"
        createSabrHttpClient().use { httpClient ->
            val config = fetchPlayerConfig(httpClient, videoId)
            val client = InnerTubeClient(
                httpClient = httpClient,
                clientVersion = config.clientVersion,
                signatureTimestamp = config.signatureTimestamp
            )

            val sabrUrl = assertNotNull(client.findSabrUrl(videoId), "Player API returned no usable SABR URL")
            assertEquals(URLProtocol.HTTPS, Url(sabrUrl).protocol, "Expected an HTTPS SABR URL")
        }
    }
}
