package io.github.twelnina.sabr.innertube

import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonPrimitive

internal data class NParameterTransformScript(
    val source: String,
    val functionExpression: String
) {
    suspend fun evaluate(n: String): String = coroutineScope {
        val argument = JsonPrimitive(n).toString()
        val code = "$source\n;\n($functionExpression)($argument)"

        try {
            quickJs(Dispatchers.Default) {
                evaluationTimeoutMillis = 1_000
                evaluate<String>(code, filename = "n-transform.js")
            }
        } catch (e: QuickJsException) {
            throw NTransformException("Failed to evaluate the n transform", e)
        }
    }
}

internal expect fun extractNTransformScript(baseJs: String): NParameterTransformScript

internal class NTransformException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)
