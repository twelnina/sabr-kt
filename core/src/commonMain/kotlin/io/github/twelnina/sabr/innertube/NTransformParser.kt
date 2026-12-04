package io.github.twelnina.sabr.innertube

internal data class NParameterTransformScript(
    val source: String,
    val functionExpression: String
)

internal expect fun extractNTransformScript(baseJs: String): NParameterTransformScript