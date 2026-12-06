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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class InnerTubeClientTest {
    @Test
    fun sendsPlayerRequestAndReturnsSabrUrl() = runTest {
        val sabrUrl = "https://example.com/sabr?token=123"
        val client = mockHttpClient { request ->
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

            respond("""{"streamingData":{"serverAbrStreamingUrl":"$sabrUrl"}}""")
        }

        client.use { httpClient ->
            assertEquals(sabrUrl, createClient(httpClient).fetchSabrUrl("testVideoId", null))
        }
    }

    @Test
    fun trimsWhitespaceAroundSabrUrl() = runTest {
        val sabrUrl = "https://example.com/sabr?token=a%2Fb%2Bc"
        val client = mockHttpClient {
            respond("""{"streamingData":{"serverAbrStreamingUrl":"  $sabrUrl  "}}""")
        }

        client.use { httpClient ->
            assertEquals(sabrUrl, createClient(httpClient).fetchSabrUrl("testVideoId", null))
        }
    }

    @Test
    fun returnsNullWhenSabrUrlIsMissingOrUnusable() = runTest {
        val responses = listOf(
            "{}",
            """{"streamingData":{}}""",
            """{"streamingData":{"serverAbrStreamingUrl":"   "}}""",
            """{"streamingData":{"serverAbrStreamingUrl":null}}""",
            """{"streamingData":{"serverAbrStreamingUrl":123}}""",
            """{"streamingData":{"serverAbrStreamingUrl":"not-a-url"}}""",
            """{"streamingData":{"serverAbrStreamingUrl":"//example.com/sabr"}}""",
            """{"streamingData":{"serverAbrStreamingUrl":"https:///sabr"}}""",
            """{"streamingData":{"serverAbrStreamingUrl":"https://example.com/s abr"}}""",
            """{"streamingData":{"serverAbrStreamingUrl":"https://example.com/sabr?token=%GG"}}""",
            """{"streamingData":{"serverAbrStreamingUrl":"https://example.com:65536/sabr"}}""",
            """{"streamingData":{"serverAbrStreamingUrl":"ftp://example.com/sabr"}}"""
        )

        for (body in responses) {
            mockHttpClient { respond(body) }.use { httpClient ->
                assertNull(createClient(httpClient).fetchSabrUrl("testVideoId", null), "Response: $body")
            }
        }
    }

    @Test
    fun throwsHttpExceptionBeforeParsingResponse() = runTest {
        val client = mockHttpClient { respond("Forbidden", HttpStatusCode.Forbidden) }

        client.use { httpClient ->
            val error = assertFailsWith<InnerTubeHttpException> {
                createClient(httpClient).fetchSabrUrl("testVideoId", null)
            }
            assertEquals(403, error.statusCode)
        }
    }

    @Test
    fun rejectsMalformedJsonInSuccessfulResponse() = runTest {
        val client = mockHttpClient { respond("{") }

        client.use { httpClient ->
            assertFailsWith<SerializationException> {
                createClient(httpClient).fetchSabrUrl("testVideoId", null)
            }
        }
    }

    private fun mockHttpClient(handler: MockRequestHandler) = HttpClient(MockEngine) {
        engine { addHandler(handler) }
    }

    private fun createClient(httpClient: HttpClient) = InnerTubeClient(
        httpClient = httpClient,
        clientVersion = "test-version",
        signatureTimestamp = 12345
    )
}
