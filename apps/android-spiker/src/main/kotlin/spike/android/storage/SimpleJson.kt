package spike.android.storage

/**
 * Lightweight, zero-dependency, pure Kotlin JSON model and parser.
 * Provides deterministic serialization and deserialization without reflection or framework stubs.
 */
sealed class JVal {
    data class JObj(val fields: Map<String, JVal>) : JVal() {
        operator fun get(key: String): JVal = fields[key] ?: JNull
    }
    data class JArr(val items: List<JVal>) : JVal()
    data class JStr(val str: String) : JVal()
    data class JNum(val num: Long) : JVal()
    data class JBool(val bool: Boolean) : JVal()
    object JNull : JVal()

    fun asStr(): String = (this as? JStr)?.str ?: error("Expected JStr but got $this")
    fun asStrOrNull(): String? = (this as? JStr)?.str
    fun asLong(): Long = (this as? JNum)?.num ?: error("Expected JNum but got $this")
    fun asLongOrNull(): Long? = (this as? JNum)?.num
    fun asBool(): Boolean = (this as? JBool)?.bool ?: error("Expected JBool but got $this")
    fun asBoolOrNull(): Boolean? = (this as? JBool)?.bool
    fun asObj(): JObj = (this as? JObj) ?: error("Expected JObj but got $this")
    fun asObjOrNull(): JObj? = (this as? JObj)
    fun asArr(): List<JVal> = (this as? JArr)?.items ?: error("Expected JArr but got $this")
    fun asArrOrNull(): List<JVal>? = (this as? JArr)?.items

    fun toJsonString(): String = buildString { appendJson(this@JVal) }

    private fun StringBuilder.appendJson(v: JVal) {
        when (v) {
            is JStr -> {
                append('"')
                for (c in v.str) {
                    when (c) {
                        '"' -> append("\\\"")
                        '\\' -> append("\\\\")
                        '\b' -> append("\\b")
                        '\u000c' -> append("\\f")
                        '\n' -> append("\\n")
                        '\r' -> append("\\r")
                        '\t' -> append("\\t")
                        else -> {
                            if (c.code in 0..0x1F) {
                                append(String.format("\\u%04x", c.code))
                            } else {
                                append(c)
                            }
                        }
                    }
                }
                append('"')
            }
            is JNum -> append(v.num.toString())
            is JBool -> append(v.bool.toString())
            is JNull -> append("null")
            is JArr -> {
                append('[')
                v.items.forEachIndexed { i, itm ->
                    if (i > 0) append(',')
                    appendJson(itm)
                }
                append(']')
            }
            is JObj -> {
                append('{')
                var first = true
                for ((k, fv) in v.fields) {
                    if (!first) append(',')
                    first = false
                    appendJson(JStr(k))
                    append(':')
                    appendJson(fv)
                }
                append('}')
            }
        }
    }

    companion object {
        fun parse(json: String): JVal {
            val r = Reader(json)
            r.skipWhitespace()
            val result = r.parseValue()
            r.skipWhitespace()
            return result
        }

        private class Reader(val src: String) {
            var pos = 0

            fun skipWhitespace() {
                while (pos < src.length && src[pos].isWhitespace()) pos++
            }

            fun peek(): Char? = if (pos < src.length) src[pos] else null

            fun next(): Char {
                if (pos >= src.length) error("Unexpected EOF in JSON")
                return src[pos++]
            }

            fun parseValue(): JVal {
                skipWhitespace()
                return when (val c = peek()) {
                    '{' -> parseObj()
                    '[' -> parseArr()
                    '"' -> parseStr()
                    't', 'f' -> parseBool()
                    'n' -> parseNull()
                    '-', in '0'..'9' -> parseNum()
                    else -> error("Unexpected character in JSON: '$c' at position $pos")
                }
            }

            fun parseObj(): JObj {
                next() // consume '{'
                skipWhitespace()
                val fields = mutableMapOf<String, JVal>()
                if (peek() == '}') {
                    next()
                    return JObj(fields)
                }
                while (true) {
                    skipWhitespace()
                    if (peek() != '"') error("Expected string key in object at position $pos")
                    val key = parseStr().str
                    skipWhitespace()
                    if (next() != ':') error("Expected ':' after key '$key' at position $pos")
                    val value = parseValue()
                    fields[key] = value
                    skipWhitespace()
                    when (val c = next()) {
                        '}' -> return JObj(fields)
                        ',' -> continue
                        else -> error("Expected ',' or '}' in object, got '$c' at position $pos")
                    }
                }
            }

            fun parseArr(): JArr {
                next() // consume '['
                skipWhitespace()
                val items = mutableListOf<JVal>()
                if (peek() == ']') {
                    next()
                    return JArr(items)
                }
                while (true) {
                    items.add(parseValue())
                    skipWhitespace()
                    when (val c = next()) {
                        ']' -> return JArr(items)
                        ',' -> continue
                        else -> error("Expected ',' or ']' in array, got '$c' at position $pos")
                    }
                }
            }

            fun parseStr(): JStr {
                next() // consume '"'
                val sb = StringBuilder()
                while (true) {
                    when (val c = next()) {
                        '"' -> return JStr(sb.toString())
                        '\\' -> {
                            when (val esc = next()) {
                                '"' -> sb.append('"')
                                '\\' -> sb.append('\\')
                                '/' -> sb.append('/')
                                'b' -> sb.append('\b')
                                'f' -> sb.append('\u000c')
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                'u' -> {
                                    val hex = (0..3).map { next() }.joinToString("")
                                    sb.append(hex.toInt(16).toChar())
                                }
                                else -> sb.append(esc)
                            }
                        }
                        else -> sb.append(c)
                    }
                }
            }

            fun parseNum(): JNum {
                val start = pos
                if (peek() == '-') next()
                while (peek()?.isDigit() == true) next()
                val str = src.substring(start, pos)
                return JNum(str.toLong())
            }

            fun parseBool(): JBool {
                return if (src.startsWith("true", pos)) {
                    pos += 4
                    JBool(true)
                } else if (src.startsWith("false", pos)) {
                    pos += 5
                    JBool(false)
                } else {
                    error("Invalid boolean at position $pos")
                }
            }

            fun parseNull(): JNull {
                if (src.startsWith("null", pos)) {
                    pos += 4
                    return JNull
                }
                error("Invalid null at position $pos")
            }
        }
    }
}
