package io.github.twelnina.sabr.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PlayerConfigTest {
    @Test
    fun readsPlayerConfigFromWatchPage() = runTest {
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("https://www.youtube.com/watch?v=testVideoId", request.url.toString())
            respond(
                """
                <script>ytcfg.set({"CSI_SERVICE_NAME": 'youtube', "TIMING_INFO": {"event": 'two words'}});</script>
                <script>ytcfg.set({
                    "EXPERIMENT_FLAGS": {"example": "brace } and quote \""},
                    "INNERTUBE_CLIENT_VERSION": "test-version",
                    "STS": 12345
                });</script>
                """.trimIndent()
            )
        }

        HttpClient(engine).use { httpClient ->
            assertEquals(PlayerConfig("test-version", 12345), fetchPlayerConfig(httpClient, "testVideoId"))
        }
    }

    @Test
    fun reportsMissingSignatureTimestamp() = runTest {
        val engine = MockEngine {
            respond("""<script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "test-version"});</script>""")
        }

        HttpClient(engine).use { httpClient ->
            val error = assertFailsWith<IOException> { fetchPlayerConfig(httpClient, "testVideoId") }
            assertEquals("YouTube ytcfg is missing a valid STS", error.message)
        }
    }

    @Test
    fun mergesConfigEntriesAndUsesTheLastValueForDuplicateKeys() = runTest {
        val html = """
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "old-version"});</script>
            <script>ytcfg
                . set (
                    {"INNERTUBE_CLIENT_VERSION": "new-version", "STS": 12345}
                );</script>
            <script>ytcfg.set({"STS": 23456});</script>
        """.trimIndent()

        assertEquals(PlayerConfig("new-version", 23456), readConfig(html))
    }

    @Test
    fun skipsUnterminatedObjectAndReadsTheNextConfig() = runTest {
        val html = """
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "incomplete", "STS": 1</script>
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "test-version", "STS": 12345});</script>
        """.trimIndent()

        assertEquals(PlayerConfig("test-version", 12345), readConfig(html))
    }

    @Test
    fun skipsInvalidJsonWithoutOverwritingValidValues() = runTest {
        val html = """
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "test-version", "STS": 12345});</script>
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "invalid", "STS": });</script>
        """.trimIndent()

        assertEquals(PlayerConfig("test-version", 12345), readConfig(html))
    }

    @Test
    fun reportsMissingClientVersionWhenNoConfigObjectIsPresent() = runTest {
        val html = """
            <script>someytcfg.set({"INNERTUBE_CLIENT_VERSION": "other", "STS": 1});</script>
            <script>ytcfg.set("INNERTUBE_CLIENT_VERSION", "test-version");</script>
        """.trimIndent()

        val error = assertFailsWith<IOException> { readConfig(html) }
        assertEquals("YouTube ytcfg is missing a valid INNERTUBE_CLIENT_VERSION", error.message)
    }

    @Test
    fun rejectsInvalidClientVersions() = runTest {
        for (version in listOf("\"\"", "\"   \"", "123", "true", "null", "{}", "[]")) {
            val html = """<script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": $version, "STS": 12345});</script>"""

            val error = assertFailsWith<IOException>("INNERTUBE_CLIENT_VERSION = $version") {
                readConfig(html)
            }
            assertEquals("YouTube ytcfg is missing a valid INNERTUBE_CLIENT_VERSION", error.message)
        }
    }

    @Test
    fun rejectsInvalidSignatureTimestamps() = runTest {
        for (timestamp in listOf("0", "-1", "1.5", "2147483648", "\"12345\"", "true", "null", "{}", "[]")) {
            val html = """<script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "test-version", "STS": $timestamp});</script>"""

            val error = assertFailsWith<IOException>("STS = $timestamp") { readConfig(html) }
            assertEquals("YouTube ytcfg is missing a valid STS", error.message)
        }
    }

    @Test
    fun acceptsPositiveIntBoundariesForSignatureTimestamp() = runTest {
        for (timestamp in listOf(1, Int.MAX_VALUE)) {
            val html = """<script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "test-version", "STS": $timestamp});</script>"""

            assertEquals(PlayerConfig("test-version", timestamp), readConfig(html))
        }
    }

    @Test
    fun reportsHttpErrorEvenWhenBodyContainsValidConfig() = runTest {
        val html = """<script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "test-version", "STS": 12345});</script>"""

        val error = assertFailsWith<IOException> {
            readConfig(html, HttpStatusCode.ServiceUnavailable)
        }
        assertEquals("YouTube watch page returned HTTP 503", error.message)
    }

    private suspend fun readConfig(
        html: String,
        status: HttpStatusCode = HttpStatusCode.OK
    ): PlayerConfig = HttpClient(MockEngine) {
        engine {
            addHandler { respond(html, status) }
        }
    }.use { httpClient ->
        fetchPlayerConfig(httpClient, "testVideoId")
    }
}
