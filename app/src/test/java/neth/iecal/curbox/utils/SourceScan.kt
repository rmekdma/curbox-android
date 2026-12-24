package neth.iecal.curbox.utils

/**
 * 소스 검사 test가 쓰는 최소한의 훑기 도구. Kotlin parser가 아니다.
 */

/**
 * [source]의 주석과 문자열, 문자 literal 안을 공백으로 바꾼다. 길이와 줄 번호는 그대로다.
 * 문자열 안의 괄호가 괄호 짝과 낱말 검사를 속이지 않게 한다.
 */
internal fun maskNonCode(source: String): String {
    val out = StringBuilder(source)
    fun blank(from: Int, to: Int) {
        for (i in from until minOf(to, out.length)) if (out[i] != '\n' && out[i] != '\r') out.setCharAt(i, ' ')
    }

    fun afterBlockComment(start: Int): Int {
        var depth = 0
        var i = start
        while (i < source.length) {
            when {
                source.startsWith("/*", i) -> { depth++; i += 2 }
                source.startsWith("*/", i) -> { depth--; i += 2; if (depth == 0) return i }
                else -> i++
            }
        }
        return i
    }

    /** literal을 닫는 따옴표 다음 위치. template의 `${ }` 안에 든 따옴표와 괄호는 건너뛴다. */
    fun afterLiteral(start: Int): Int {
        val quote = when {
            source.startsWith("\"\"\"", start) -> "\"\"\""
            else -> source[start].toString()
        }
        val raw = quote.length == 3
        var i = start + quote.length
        while (i < source.length) {
            if (!raw && source[i] == '\\') {
                i += 2
            } else if (source.startsWith("\${", i)) {
                var depth = 1
                i += 2
                while (i < source.length && depth > 0) {
                    when (source[i]) {
                        '"', '\'' -> i = afterLiteral(i)
                        '{' -> { depth++; i++ }
                        '}' -> { depth--; i++ }
                        else -> i++
                    }
                }
            } else if (source.startsWith(quote, i)) {
                return i + quote.length
            } else {
                i++
            }
        }
        return i
    }

    var i = 0
    while (i < source.length) {
        when {
            source.startsWith("//", i) -> {
                val end = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                blank(i, end)
                i = end
            }
            source.startsWith("/*", i) -> {
                val end = afterBlockComment(i)
                blank(i, end)
                i = end
            }
            source[i] == '"' || source[i] == '\'' -> {
                val end = afterLiteral(i)
                blank(i + 1, end - 1)
                i = end
            }
            else -> i++
        }
    }
    return out.toString()
}

/** [open] 위치의 `(`나 `{`와 짝인 닫는 괄호의 위치. 짝이 없으면 null. [masked]는 [maskNonCode]를 거친 소스다. */
internal fun closingIndex(masked: String, open: Int): Int? {
    val opening = masked[open]
    val closing = if (opening == '(') ')' else '}'
    var depth = 0
    for (i in open until masked.length) {
        if (masked[i] == opening) depth++
        if (masked[i] == closing && --depth == 0) return i
    }
    return null
}
