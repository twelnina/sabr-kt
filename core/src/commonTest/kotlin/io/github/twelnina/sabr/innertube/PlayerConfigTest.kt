package io.github.twelnina.sabr.innertube

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PlayerConfigTest {
    @Test
    fun extractsPlayerConfigFromWatchPageHtml() {
        val html = """
            <script>ytcfg.set({"CSI_SERVICE_NAME": 'youtube', "TIMING_INFO": {"event": 'two words'}});</script>
            <script>ytcfg.set({
                "EXPERIMENT_FLAGS": {"example": "brace } and quote \""},
                "INNERTUBE_CLIENT_VERSION": "test-version"
            });</script>
            <script>ytcfg.set({
                "STS": 12345,
                "PLAYER_JS_URL": "/s/player/test-player/player_ias.vflset/ja_JP/base.js"
            });</script>
        """.trimIndent()

        val ytcfg = extractYtcfg(html)
        assertEquals("test-version", extractClientVersion(ytcfg))
        assertEquals(12345, extractSignatureTimestamp(ytcfg))
        assertEquals(
            "https://www.youtube.com/s/player/test-player/player-plasma-es6-en_US.vflset/base.js",
            extractBaseJsUrl(ytcfg)
        )
    }

    @Test
    fun reportsMissingSignatureTimestamp() {
        val ytcfg = extractYtcfg(
            """<script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "test-version"});</script>"""
        )

        val error = assertFailsWith<PlayerConfigException> { extractSignatureTimestamp(ytcfg) }
        assertEquals("YouTube ytcfg is missing a valid STS", error.message)
    }

    @Test
    fun mergesConfigEntriesAndUsesTheLastValueForDuplicateKeys() {
        val html = """
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "old-version"});</script>
            <script>ytcfg
                . set (
                    {"INNERTUBE_CLIENT_VERSION": "new-version", "STS": 12345}
                );</script>
            <script>ytcfg.set({"STS": 23456});</script>
        """.trimIndent()

        assertEquals(
            Json.parseToJsonElement("""{"INNERTUBE_CLIENT_VERSION":"new-version","STS":23456}"""),
            extractYtcfg(html)
        )
    }

    @Test
    fun skipsUnterminatedObjectAndReadsTheNextConfig() {
        val html = """
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "incomplete", "STS": 1</script>
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "test-version", "STS": 12345});</script>
        """.trimIndent()

        assertEquals(
            Json.parseToJsonElement("""{"INNERTUBE_CLIENT_VERSION":"test-version","STS":12345}"""),
            extractYtcfg(html)
        )
    }

    @Test
    fun skipsInvalidJsonWithoutOverwritingValidValues() {
        val html = """
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "test-version", "STS": 12345});</script>
            <script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": "invalid", "STS": });</script>
        """.trimIndent()

        assertEquals(
            Json.parseToJsonElement("""{"INNERTUBE_CLIENT_VERSION":"test-version","STS":12345}"""),
            extractYtcfg(html)
        )
    }

    @Test
    fun reportsMissingClientVersionWhenNoConfigObjectIsPresent() {
        val html = """
            <script>someytcfg.set({"INNERTUBE_CLIENT_VERSION": "other", "STS": 1});</script>
            <script>ytcfg.set("INNERTUBE_CLIENT_VERSION", "test-version");</script>
        """.trimIndent()

        val error = assertFailsWith<PlayerConfigException> { extractClientVersion(extractYtcfg(html)) }
        assertEquals("YouTube ytcfg is missing a valid INNERTUBE_CLIENT_VERSION", error.message)
    }

    @Test
    fun rejectsInvalidClientVersions() {
        for (version in listOf("\"\"", "\"   \"", "123", "true", "null", "{}", "[]")) {
            val ytcfg = extractYtcfg("""<script>ytcfg.set({"INNERTUBE_CLIENT_VERSION": $version});</script>""")

            val error = assertFailsWith<PlayerConfigException>("INNERTUBE_CLIENT_VERSION = $version") {
                extractClientVersion(ytcfg)
            }
            assertEquals("YouTube ytcfg is missing a valid INNERTUBE_CLIENT_VERSION", error.message)
        }
    }

    @Test
    fun rejectsInvalidSignatureTimestamps() {
        for (timestamp in listOf("0", "-1", "1.5", "2147483648", "\"12345\"", "true", "null", "{}", "[]")) {
            val ytcfg = extractYtcfg("""<script>ytcfg.set({"STS": $timestamp});</script>""")

            val error = assertFailsWith<PlayerConfigException>("STS = $timestamp") {
                extractSignatureTimestamp(ytcfg)
            }
            assertEquals("YouTube ytcfg is missing a valid STS", error.message)
        }
    }

    @Test
    fun acceptsPositiveIntBoundariesForSignatureTimestamp() {
        for (timestamp in listOf(1, Int.MAX_VALUE)) {
            val ytcfg = extractYtcfg("""<script>ytcfg.set({"STS": $timestamp});</script>""")

            assertEquals(timestamp, extractSignatureTimestamp(ytcfg))
        }
    }

    @Test
    fun prefersPlayerJsUrlOverWebPlayerContextUrls() {
        val ytcfg = extractYtcfg(
            """
            <script>ytcfg.set({
                "PLAYER_JS_URL": "https://www.youtube.com/s/player/top-level/base.js",
                "WEB_PLAYER_CONTEXT_CONFIGS": {
                    "WEB": {"jsUrl": "/s/player/context-player/base.js"}
                }
            });</script>
            """.trimIndent()
        )

        assertEquals(
            "https://www.youtube.com/s/player/top-level/player-plasma-es6-en_US.vflset/base.js",
            extractBaseJsUrl(ytcfg)
        )
    }

    @Test
    fun fallsBackToFirstUsableWebPlayerContextUrl() {
        val ytcfg = extractYtcfg(
            """
            <script>ytcfg.set({
                "PLAYER_JS_URL": "/invalid/base.js",
                "WEB_PLAYER_CONTEXT_CONFIGS": {
                    "INVALID": {"jsUrl": 123},
                    "WEB": {"jsUrl": "//www.youtube.com/s/player/context-player/base.js"},
                    "OTHER": {"jsUrl": "/s/player/other-player/base.js"}
                }
            });</script>
            """.trimIndent()
        )

        assertEquals(
            "https://www.youtube.com/s/player/context-player/player-plasma-es6-en_US.vflset/base.js",
            extractBaseJsUrl(ytcfg)
        )
    }

    @Test
    fun fallsBackToWebPlayerContextWhenPlayerJsUrlIsAbsent() {
        val ytcfg = extractYtcfg(
            """
            <script>ytcfg.set({
                "WEB_PLAYER_CONTEXT_CONFIGS": {
                    "WEB": {"jsUrl": "/s/player/context-player/base.js"}
                }
            });</script>
            """.trimIndent()
        )

        assertEquals(
            "https://www.youtube.com/s/player/context-player/player-plasma-es6-en_US.vflset/base.js",
            extractBaseJsUrl(ytcfg)
        )
    }

    @Test
    fun reportsMissingValidPlayerId() {
        val ytcfg = extractYtcfg(
            """
            <script>ytcfg.set({
                "PLAYER_JS_URL": "/s/player/invalid.id/base.js",
                "WEB_PLAYER_CONTEXT_CONFIGS": {
                    "WEB": {"jsUrl": "/base.js"}
                }
            });</script>
            """.trimIndent()
        )

        val error = assertFailsWith<PlayerConfigException> { extractBaseJsUrl(ytcfg) }
        assertEquals("Youtube ytcfg is missing a valid player ID", error.message)
    }
}
