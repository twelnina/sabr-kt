package io.github.twelnina.sabr.innertube

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NParameterTransformerTest {
    private val endpoint = "https://rr2.example.com/videoplayback"

    @Test
    fun matchesPhonePlayerJsE7620c75() {
        val vectors = listOf(
            "iRjUULet4RilTo7P" to "vZAoPGO6ldt6mw",
            "abcdefghijklmno" to "OTrTiwqXU3Ptf",
            "1234567890ABCDEFG" to "Kl3iOAgSmnxgOJy",
            "__--Zz01Ab" to "Kj9R29Sv",
            "abc" to "f"
        )

        for ((input, expected) in vectors) {
            assertEquals(
                "$endpoint?sabr=1&n=$expected",
                transformSabrNParameter("$endpoint?sabr=1&n=$input"),
                "n=$input"
            )
        }
    }

    @Test
    fun preservesAllBytesOutsideTheNValue() {
        assertEquals(
            "$endpoint?sig=x%2fy%3D%3D&&%6E=Kj9R29Sv&other=a+b#n=fragment",
            transformSabrNParameter("$endpoint?sig=x%2fy%3D%3D&&%6E=%5F_--Zz01Ab&other=a+b#n=fragment")
        )
    }

    @Test
    fun returnsUrlIntactWhenNIsAbsentOrEmpty() {
        for (suffix in listOf("", "#?n=ignored", "?sabr=1&nn=abc", "?n", "?n=&sabr=1")) {
            val url = endpoint + suffix
            assertEquals(url, transformSabrNParameter(url))
        }
    }

    @Test
    fun rejectsDuplicateOrTooShortNValues() {
        assertFailsWith<IllegalArgumentException> {
            transformSabrNParameter("$endpoint?n=abc&%6e=def")
        }
        assertFailsWith<IllegalArgumentException> {
            transformSabrNParameter("$endpoint?n=ab")
        }
    }
}
