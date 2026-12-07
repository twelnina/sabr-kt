package io.github.twelnina.sabr.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class InnerTubeClientTest {
    @Test
    fun sendsPlayerConfigAndReturnsTransformedSabrUrl() = runTest {
        mockHttpClient(
            { request ->
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("https://www.youtube.com/youtubei/v1/player", request.url.toString())

                val body = assertIs<TextContent>(request.body)
                assertEquals(ContentType.Application.Json, body.contentType)
                val expectedBody = Json.parseToJsonElement(
                    """
                    {
                      "videoId": "testVideoId",
                      "context": {"client": {"clientName": "WEB", "clientVersion": "test-version"}},
                      "playbackContext": {"contentPlaybackContext": {"signatureTimestamp": 12345}}
                    }
                    """.trimIndent()
                )
                assertEquals(expectedBody, Json.parseToJsonElement(body.text))

                respond(playerResponse("https://example.com/sabr?token=123&n=raw"))
            },
            baseJsResponse()
        ).use { httpClient ->
            assertEquals(
                "https://example.com/sabr?token=123&n=transformed-raw",
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            )
        }
    }

    @Test
    fun trimsSabrUrlAndPreservesOtherQueryParameters() = runTest {
        mockHttpClient(
            { respond(playerResponse("  https://example.com/sabr?token=a%2Fb%2Bc&n=raw  ")) },
            baseJsResponse()
        ).use { httpClient ->
            assertEquals(
                "https://example.com/sabr?token=a%2Fb%2Bc&n=transformed-raw",
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            )
        }
    }

    @Test
    fun passesEmptyNToTransform() = runTest {
        mockHttpClient(
            { respond(playerResponse("https://example.com/sabr?n=")) },
            baseJsResponse()
        ).use { httpClient ->
            assertEquals(
                "https://example.com/sabr?n=transformed-",
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            )
        }
    }

    @Test
    fun replacesRepeatedNWithOneValueTransformedFromTheFirst() = runTest {
        mockHttpClient(
            { respond(playerResponse("https://example.com/sabr?token=123&n=first&n=second")) },
            baseJsResponse()
        ).use { httpClient ->
            assertEquals(
                "https://example.com/sabr?token=123&n=transformed-first",
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            )
        }
    }

    @Test
    fun rejectsMissingOrUnusableSabrUrls() = runTest {
        val responses = listOf(
            "[]",
            "{}",
            """{"streamingData":[]}""",
            """{"streamingData":{}}""",
            """{"streamingData":{"serverAbrStreamingUrl":null}}""",
            """{"streamingData":{"serverAbrStreamingUrl":123}}""",
            playerResponse("   "),
            playerResponse("not-a-url"),
            playerResponse("//example.com/sabr"),
            playerResponse("https:///sabr"),
            playerResponse("https://example.com/s abr"),
            playerResponse("https://example.com/sabr?token=%GG"),
            playerResponse("https://example.com:65536/sabr"),
            playerResponse("ftp://example.com/sabr")
        )

        for (body in responses) {
            mockHttpClient({ respond(body) }).use { httpClient ->
                assertFailsWith<InnerTubeResponseException>("Response: $body") {
                    InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
                }
            }
        }
    }

    @Test
    fun rejectsMissingNBeforeFetchingBaseJs() = runTest {
        mockHttpClient(
            { respond(playerResponse("https://example.com/sabr?token=123")) }
        ).use { httpClient ->
            val error = assertFailsWith<InnerTubeResponseException> {
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            }
            assertTrue(error.message.orEmpty().contains("Missing 'n' query parameter"))
        }
    }

    @Test
    fun reportsWatchPageHttpError() = runTest {
        mockHttpClient(watchStatus = HttpStatusCode.ServiceUnavailable).use { httpClient ->
            val error = assertFailsWith<IOException> {
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            }
            assertEquals("YouTube watch page returned HTTP 503", error.message)
        }
    }

    @Test
    fun rejectsMissingSignatureTimestampBeforeRequestingPlayer() = runTest {
        val watchHtml = """
            <script>ytcfg.set({
                "INNERTUBE_CLIENT_VERSION": "test-version",
                "PLAYER_JS_URL": "/s/player/test-player/player_ias.vflset/ja_JP/base.js"
            });</script>
        """.trimIndent()

        mockHttpClient(watchHtml = watchHtml).use { httpClient ->
            val error = assertFailsWith<IOException> {
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            }
            assertEquals("YouTube ytcfg is missing a valid STS", error.message)
        }
    }

    @Test
    fun throwsPlayerHttpExceptionBeforeParsingResponse() = runTest {
        mockHttpClient({ respond("Forbidden", HttpStatusCode.Forbidden) }).use { httpClient ->
            val error = assertFailsWith<InnerTubeHttpException> {
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            }
            assertEquals(403, error.statusCode)
        }
    }

    @Test
    fun rejectsMalformedJsonInSuccessfulPlayerResponse() = runTest {
        mockHttpClient({ respond("{") }).use { httpClient ->
            assertFailsWith<SerializationException> {
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            }
        }
    }

    @Test
    fun reportsBaseJsHttpError() = runTest {
        mockHttpClient(
            { respond(playerResponse("https://example.com/sabr?n=raw")) },
            baseJsResponse(HttpStatusCode.NotFound)
        ).use { httpClient ->
            val error = assertFailsWith<IOException> {
                InnerTubeClient(httpClient).fetchSabrUrl("testVideoId")
            }
            assertEquals("Failed to fetch player base.js (HTTP 404)", error.message)
        }
    }

    private fun mockHttpClient(
        vararg handlers: MockRequestHandler,
        watchStatus: HttpStatusCode = HttpStatusCode.OK,
        watchHtml: String = """
            <script>ytcfg.set({
                "INNERTUBE_CLIENT_VERSION": "test-version",
                "STS": 12345,
                "PLAYER_JS_URL": "/s/player/test-player/player_ias.vflset/ja_JP/base.js"
            });</script>
        """.trimIndent()
    ) = HttpClient(MockEngine) {
        engine {
            reuseHandlers = false
            addHandler { request ->
                assertEquals(HttpMethod.Get, request.method)
                assertEquals("https://www.youtube.com/watch?v=testVideoId", request.url.toString())
                respond(watchHtml, watchStatus)
            }
            handlers.forEach { addHandler(it) }
        }
    }

    private fun playerResponse(url: String): String =
        """{"streamingData":{"serverAbrStreamingUrl":"$url"}}"""

    private fun baseJsResponse(
        status: HttpStatusCode = HttpStatusCode.OK
    ): MockRequestHandler = { request ->
        assertEquals(HttpMethod.Get, request.method)
        assertEquals(
            "https://www.youtube.com/s/player/test-player/player-plasma-es6-en_US.vflset/base.js",
            request.url.toString()
        )
        respond(
            """
            const fields = ["set", "n"];
            function transform(first, second, input) {
                return "transformed-" + input;
            }
            function updateUrl(url, input) {
                const index = 0;
                const result = transform(1, 2, input);
                url[fields[index ^ 0]](fields[index ^ 1], result);
            }
            """.trimIndent(),
            status
        )
    }
}
