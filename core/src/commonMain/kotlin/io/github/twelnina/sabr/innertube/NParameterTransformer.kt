package io.github.twelnina.sabr.innertube

import io.ktor.http.decodeURLQueryComponent

private val nQueryParameter = Regex("""(?:^|&)(?:n|%6[eE])(?:=([^&]*))?(?=&|$)""")
private const val phoneAlphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ-_"
private const val phoneKey = "uYfqb"

internal fun transformSabrNParameter(sabrUrl: String): String {
    val fragmentStart = sabrUrl.indexOf('#').takeIf { it >= 0 } ?: sabrUrl.length
    val queryStart = sabrUrl.indexOf('?')
    if (queryStart !in 0..<fragmentStart) return sabrUrl

    val query = sabrUrl.substring(queryStart + 1, fragmentStart)
    val match = nQueryParameter.find(query) ?: return sabrUrl
    require(match.next() == null) { "SABR URL contains more than one n parameter" }
    val value = match.groups[1]?.takeIf { it.value.isNotEmpty() } ?: return sabrUrl
    val token = value.value.decodeURLQueryComponent(plusIsSpace = true)
    require(token.length >= 3) { "SABR n parameter is too short to transform" }

    val valueStart = queryStart + 1 + value.range.first
    return sabrUrl.replaceRange(valueStart, valueStart + value.value.length, transformPhoneN(token))
}

private fun transformPhoneN(token: String): String {
    val chars = token.toMutableList()
    chars.rotateRight(310827250)
    chars.reverse()
    chars.rotateRight(1868544764)
    chars.rotateRight(1340324166)
    chars.reverse()
    chars.removeAt((-20311112).mod(chars.size))
    chars.swapFirst(-643556801)
    chars.rotateRight(-110172583)
    chars.swapFirst(-617552787)
    chars.rotateRight(-789408717)
    chars.rotateRight(-1483603033)
    chars.swapFirst(1173996396)

    for (index in chars.indices) {
        val keyChar = if (index < phoneKey.length) phoneKey[index] else chars[index - phoneKey.length]
        val difference = phoneAlphabet.indexOf(chars[index]) - phoneAlphabet.indexOf(keyChar)
        chars[index] = phoneAlphabet[difference.mod(phoneAlphabet.length)]
    }

    chars.swapFirst(721927040)
    chars.reverse()
    chars.removeAt(419599515.mod(chars.size))
    chars.swapFirst(-1054345682)
    chars.swapFirst(462972388)
    chars.swapFirst(-646107763)
    return chars.joinToString("")
}

private fun MutableList<Char>.rotateRight(distance: Int) {
    val split = size - distance.mod(size)
    val tail = subList(split, size).toList()
    subList(split, size).clear()
    addAll(0, tail)
}

private fun MutableList<Char>.swapFirst(offset: Int) {
    val index = offset.mod(size)
    val first = this[0]
    this[0] = this[index]
    this[index] = first
}
