package nl.digitalpals.link.gateway.whombat

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * The strict JSON every message goes through. One object of UTF-8 without a BOM, no duplicate key,
 * nothing after it, at most [MAX_DEPTH] levels. Null, a list, and a number that isn't a whole one
 * that fits a Long parse (so a message in another version still shows its `v`), but fit no field
 * of version 1. A [Invalid] never carries a value it read.
 */
internal object StrictJson {
    private const val MAX_DEPTH = 8

    fun parse(bytes: ByteArray): JObject {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw Invalid("not UTF-8")
        }
        val reader = Reader(text)
        reader.space()
        if (reader.peek() != '{') throw Invalid("not an object")
        val value = reader.value(1) as JObject
        reader.space()
        if (!reader.end()) throw Invalid("data after the message")
        return value
    }

    private class Reader(private val text: String) {
        private var at = 0

        fun end() = at == text.length
        fun peek(): Char = if (at < text.length) text[at] else throw Invalid("cut short")
        private fun next(): Char = peek().also { at++ }

        fun space() {
            while (at < text.length && text[at].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) at++
        }

        fun value(depth: Int): JValue = when (peek()) {
            '{' -> obj(depth)
            '"' -> JString(string())
            't' -> literal("true", JBool.TRUE)
            'f' -> literal("false", JBool.FALSE)
            'n' -> literal("null", JNull)
            '[' -> list(depth)
            else -> number()
        }

        private fun list(depth: Int): JValue {
            if (depth > MAX_DEPTH) throw Invalid("nested too deep")
            next()
            space()
            if (peek() == ']') {
                next()
                return JList
            }
            while (true) {
                space()
                value(depth + 1)
                space()
                when (next()) {
                    ',' -> continue
                    ']' -> return JList
                    else -> throw Invalid("not a list")
                }
            }
        }

        private fun obj(depth: Int): JObject {
            if (depth > MAX_DEPTH) throw Invalid("nested too deep")
            next()
            val fields = LinkedHashMap<String, JValue>()
            space()
            if (peek() == '}') {
                next()
                return JObject(fields)
            }
            while (true) {
                space()
                if (peek() != '"') throw Invalid("not a key")
                val key = string()
                space()
                if (next() != ':') throw Invalid("no colon")
                space()
                if (fields.containsKey(key)) throw Invalid("a key appears twice")
                fields[key] = value(depth + 1)
                space()
                when (next()) {
                    ',' -> continue
                    '}' -> return JObject(fields)
                    else -> throw Invalid("not an object")
                }
            }
        }

        private fun literal(word: String, value: JValue): JValue {
            if (!text.startsWith(word, at)) throw Invalid("not a value")
            at += word.length
            return value
        }

        private fun string(): String {
            next()
            val out = StringBuilder()
            while (true) {
                val c = next()
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> when (next()) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            val unit = unit()
                            if (unit.isHighSurrogate()) {
                                if (next() != '\\' || next() != 'u') throw Invalid("a lone surrogate")
                                val low = unit()
                                if (!low.isLowSurrogate()) throw Invalid("a lone surrogate")
                                out.append(unit).append(low)
                            } else if (unit.isLowSurrogate()) {
                                throw Invalid("a lone surrogate")
                            } else {
                                out.append(unit)
                            }
                        }
                        else -> throw Invalid("a bad escape")
                    }
                    c < ' ' -> throw Invalid("a control character in a string")
                    else -> out.append(c)
                }
            }
        }

        private fun unit(): Char {
            if (at + 4 > text.length) throw Invalid("cut short")
            var v = 0
            repeat(4) {
                // ASCII hex only: Character.digit would also take other scripts' digits.
                val d = when (val c = text[at++]) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> throw Invalid("a bad escape")
                }
                v = v * 16 + d
            }
            return v.toChar()
        }

        private fun number(): JValue {
            val start = at
            if (at < text.length && text[at] == '-') at++
            val intStart = at
            if (at >= text.length || text[at] !in '0'..'9') throw Invalid("not a value")
            if (text[at] == '0') at++ else while (at < text.length && text[at] in '0'..'9') at++
            val intEnd = at
            var whole = true
            if (at < text.length && text[at] == '.') {
                whole = false
                at++
                digits()
            }
            if (at < text.length && (text[at] == 'e' || text[at] == 'E')) {
                whole = false
                at++
                if (at < text.length && (text[at] == '+' || text[at] == '-')) at++
                digits()
            }
            // Over 18 digits may not fit a Long, and no field takes such a number.
            if (!whole || intEnd - intStart > 18) return JNumber
            return JInt(text.substring(start, intEnd).toLong())
        }

        private fun digits() {
            val from = at
            while (at < text.length && text[at] in '0'..'9') at++
            if (at == from) throw Invalid("not a number")
        }
    }
}

/** A message that isn't valid. The reason names a field or a rule, never a value. */
internal open class Invalid(reason: String) : Exception(reason) {
    // No stack trace: these are expected, and cheap to make.
    override fun fillInStackTrace(): Throwable = this
}

/** A message in a version this Pixel doesn't speak. */
internal class UnsupportedVersion : Invalid("not version 1")

internal sealed interface JValue
internal class JObject(val fields: Map<String, JValue>) : JValue
internal class JString(val value: String) : JValue
internal class JInt(val value: Long) : JValue
internal class JBool private constructor(val value: Boolean) : JValue {
    companion object {
        val TRUE = JBool(true)
        val FALSE = JBool(false)
    }
}
/** A number with a fraction or an exponent, or too long: it fits no field. */
internal object JNumber : JValue
/** Null: it fits no field. */
internal object JNull : JValue
/** A list, not kept: no field of version 1 is one. */
internal object JList : JValue

/**
 * Reads one object's fields by name: each read marks the field known, and [done] refuses any field
 * that wasn't read (unknown, or differently cased). [path] names fields in errors.
 */
internal class Fields(private val obj: JObject, val path: String = "") {
    private val read = HashSet<String>()

    fun at(name: String) = if (path.isEmpty()) name else "$path.$name"

    private fun get(name: String): JValue? {
        read += name
        return obj.fields[name]
    }

    fun has(name: String) = obj.fields.containsKey(name)

    fun stringOrNull(name: String): String? = when (val v = get(name)) {
        null -> null
        is JString -> v.value
        else -> throw Invalid("${at(name)} isn't text")
    }

    fun string(name: String): String = stringOrNull(name) ?: throw Invalid("${at(name)} is missing")

    fun longOrNull(name: String, range: LongRange): Long? = when (val v = get(name)) {
        null -> null
        is JInt -> v.value.takeIf { it in range } ?: throw Invalid("${at(name)} is out of range")
        else -> throw Invalid("${at(name)} isn't a whole number")
    }

    fun long(name: String, range: LongRange): Long = longOrNull(name, range) ?: throw Invalid("${at(name)} is missing")

    fun intOrNull(name: String, range: IntRange): Int? =
        longOrNull(name, range.first.toLong()..range.last.toLong())?.toInt()

    fun int(name: String, range: IntRange): Int = intOrNull(name, range) ?: throw Invalid("${at(name)} is missing")

    fun boolOrNull(name: String): Boolean? = when (val v = get(name)) {
        null -> null
        is JBool -> v.value
        else -> throw Invalid("${at(name)} isn't true or false")
    }

    fun bool(name: String): Boolean = boolOrNull(name) ?: throw Invalid("${at(name)} is missing")

    fun objOrNull(name: String): Fields? = when (val v = get(name)) {
        null -> null
        is JObject -> Fields(v, at(name))
        else -> throw Invalid("${at(name)} isn't an object")
    }

    fun obj(name: String): Fields = objOrNull(name) ?: throw Invalid("${at(name)} is missing")

    inline fun <reified E> wire(name: String): E where E : Enum<E>, E : WireValue =
        wireOf<E>(string(name)) ?: throw Invalid("${at(name)} isn't a value of its list")

    inline fun <reified E> wireOrNull(name: String): E? where E : Enum<E>, E : WireValue =
        stringOrNull(name)?.let { wireOf<E>(it) ?: throw Invalid("${at(name)} isn't a value of its list") }

    /** Refuses a field nobody read. */
    fun done() {
        for (key in obj.fields.keys) if (key !in read) throw Invalid("${at(key)} isn't a field")
    }

    /** Reads with [block], then [done]. A broken rule of a model becomes [Invalid]. */
    inline fun <T> read(block: Fields.() -> T): T {
        val value = try {
            block()
        } catch (e: IllegalArgumentException) {
            throw Invalid(path.ifEmpty { "the message" } + " breaks a rule")
        }
        done()
        return value
    }
}

/** Compact JSON as Go's encoding/json writes it, field order as given. */
internal class JsonWriter {
    private val out = StringBuilder()
    private var first = true

    fun obj(block: JsonWriter.() -> Unit): JsonWriter {
        out.append('{')
        first = true
        block()
        out.append('}')
        first = false
        return this
    }

    private fun key(name: String) {
        if (!first) out.append(',')
        first = false
        quote(name)
        out.append(':')
    }

    fun field(name: String, value: String?) {
        if (value == null) return
        key(name)
        quote(value)
    }

    fun field(name: String, value: Long?) {
        if (value == null) return
        key(name)
        out.append(value)
    }

    fun field(name: String, value: Int?) = field(name, value?.toLong())

    fun field(name: String, value: Boolean?) {
        if (value == null) return
        key(name)
        out.append(value)
    }

    fun field(name: String, value: WireValue?) = field(name, value?.wire)

    fun field(name: String, block: (JsonWriter.() -> Unit)?) {
        if (block == null) return
        key(name)
        obj(block)
    }

    private fun quote(s: String) {
        out.append('"')
        for (c in s) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000c' -> out.append("\\f")
                // As Go writes them, so the bytes are the same on both sides.
                '<', '>', '&', ' ', ' ' -> unicode(c)
                else -> if (c < ' ') unicode(c) else out.append(c)
            }
        }
        out.append('"')
    }

    private fun unicode(c: Char) {
        out.append("\\u")
        val v = c.code
        for (shift in intArrayOf(12, 8, 4, 0)) out.append("0123456789abcdef"[(v shr shift) and 0xf])
    }

    fun bytes(): ByteArray = out.toString().encodeToByteArray()

    override fun toString() = out.toString()
}

internal fun json(block: JsonWriter.() -> Unit): ByteArray = JsonWriter().obj(block).bytes()
