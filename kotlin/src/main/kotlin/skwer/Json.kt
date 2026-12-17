package skwer

// Just enough JSON for the protocol, without a library. Values that the server only passes on
// (entity values, event payloads) stay raw bytes, as received, and are only checked and compacted.
// The rules follow Go's encoding/json, which the first server used, so saved files and messages
// look the same: struct fields match case-insensitively, null leaves a field unset, a field of the
// wrong type makes the whole message invalid, map keys are written sorted, and < > & are escaped.

import java.io.ByteArrayOutputStream
import java.math.BigDecimal

class JsonError(msg: String) : Exception(msg)

object Json {
    private const val MAX_DEPTH = 10000
    val NULL = "null".toByteArray()

    private fun space(c: Byte) = c == ' '.code.toByte() || c == '\t'.code.toByte() || c == '\n'.code.toByte() || c == '\r'.code.toByte()

    fun skipSpace(b: ByteArray, from: Int, to: Int = b.size): Int {
        var i = from
        while (i < to && space(b[i])) i++
        return i
    }

    /** End of the string that starts with the quote at i, or -1 if it is not a valid JSON string. */
    private fun stringEnd(b: ByteArray, from: Int, to: Int): Int {
        var i = from + 1
        while (i < to) {
            val c = b[i].toInt() and 0xff
            when {
                c == '"'.code -> return i + 1
                c < 0x20 -> return -1
                c == '\\'.code -> {
                    if (i + 1 >= to) return -1
                    when (b[i + 1].toInt().toChar()) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> i += 2
                        'u' -> {
                            if (i + 6 > to) return -1
                            for (j in i + 2 until i + 6) if (Character.digit(b[j].toInt(), 16) < 0) return -1
                            i += 6
                        }
                        else -> return -1
                    }
                }
                else -> i++
            }
        }
        return -1
    }

    private fun digit(b: ByteArray, i: Int, to: Int) = i < to && b[i] >= '0'.code.toByte() && b[i] <= '9'.code.toByte()

    private fun numberEnd(b: ByteArray, from: Int, to: Int): Int {
        var i = from
        if (i < to && b[i] == '-'.code.toByte()) i++
        if (!digit(b, i, to)) return -1
        if (b[i] == '0'.code.toByte()) i++ else while (digit(b, i, to)) i++
        if (i < to && b[i] == '.'.code.toByte()) {
            i++
            if (!digit(b, i, to)) return -1
            while (digit(b, i, to)) i++
        }
        if (i < to && (b[i] == 'e'.code.toByte() || b[i] == 'E'.code.toByte())) {
            i++
            if (i < to && (b[i] == '+'.code.toByte() || b[i] == '-'.code.toByte())) i++
            if (!digit(b, i, to)) return -1
            while (digit(b, i, to)) i++
        }
        return i
    }

    private fun literalEnd(b: ByteArray, from: Int, to: Int, word: String): Int {
        if (from + word.length > to) return -1
        for (j in word.indices) if (b[from + j] != word[j].code.toByte()) return -1
        return from + word.length
    }

    /** End of the one value that starts at or after from, or -1 if there is no valid value. No recursion: depth is data. */
    fun valueEnd(b: ByteArray, from: Int, to: Int = b.size): Int {
        val isObject = java.util.BitSet()
        var depth = 0
        var i = skipSpace(b, from, to)
        while (true) {
            // a value starts at i
            if (i >= to) return -1
            var opened = false
            when (b[i].toInt().toChar()) {
                '{', '[' -> {
                    depth++
                    if (depth > MAX_DEPTH) return -1
                    val obj = b[i] == '{'.code.toByte()
                    isObject.set(depth, obj)
                    i = skipSpace(b, i + 1, to)
                    if (i < to && b[i] == (if (obj) '}' else ']').code.toByte()) {
                        i++
                        depth--
                    } else {
                        opened = true
                        if (obj) {
                            i = key(b, i, to)
                            if (i < 0) return -1
                        }
                    }
                }
                '"' -> i = stringEnd(b, i, to)
                't' -> i = literalEnd(b, i, to, "true")
                'f' -> i = literalEnd(b, i, to, "false")
                'n' -> i = literalEnd(b, i, to, "null")
                else -> i = numberEnd(b, i, to)
            }
            if (i < 0) return -1
            if (opened) continue
            // after a value: close containers until one wants another value
            while (true) {
                if (depth == 0) return i
                i = skipSpace(b, i, to)
                if (i >= to) return -1
                val obj = isObject[depth]
                if (b[i] == ','.code.toByte()) {
                    i = skipSpace(b, i + 1, to)
                    if (obj) {
                        i = key(b, i, to)
                        if (i < 0) return -1
                    }
                    break
                }
                if (b[i] != (if (obj) '}' else ']').code.toByte()) return -1
                i++
                depth--
            }
        }
    }

    /** Reads `"key" :` at i and returns where the value starts. */
    private fun key(b: ByteArray, from: Int, to: Int): Int {
        if (from >= to || b[from] != '"'.code.toByte()) return -1
        var i = stringEnd(b, from, to)
        if (i < 0) return -1
        i = skipSpace(b, i, to)
        if (i >= to || b[i] != ':'.code.toByte()) return -1
        return skipSpace(b, i + 1, to)
    }

    fun valid(b: ByteArray): Boolean {
        val end = valueEnd(b, 0)
        return end >= 0 && skipSpace(b, end) == b.size
    }

    fun decodeString(b: ByteArray, from: Int): String {
        val sb = StringBuilder()
        var i = from + 1
        var run = i
        fun flush(end: Int) { if (end > run) sb.append(String(b, run, end - run, Charsets.UTF_8)) }
        while (true) {
            val c = b[i]
            if (c == '"'.code.toByte()) {
                flush(i)
                return sb.toString()
            }
            if (c != '\\'.code.toByte()) {
                i++
                continue
            }
            flush(i)
            when (val e = b[i + 1].toInt().toChar()) {
                'b' -> sb.append('\b')
                'f' -> sb.append('\u000c')
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                'u' -> {
                    var u = String(b, i + 2, 4, Charsets.US_ASCII).toInt(16)
                    i += 4
                    if (Character.isHighSurrogate(u.toChar()) && i + 7 < b.size && b[i + 2] == '\\'.code.toByte() && b[i + 3] == 'u'.code.toByte()) {
                        val low = String(b, i + 4, 4, Charsets.US_ASCII).toInt(16)
                        if (Character.isLowSurrogate(low.toChar())) {
                            sb.append(u.toChar()).append(low.toChar())
                            i += 6
                            u = -1
                        }
                    }
                    if (u >= 0) sb.append(if (Character.isSurrogate(u.toChar())) '�' else u.toChar())
                }
                else -> sb.append(e)
            }
            i += 2
            run = i
        }
    }

    /** The members of a valid object, in order, values raw. */
    fun members(b: ByteArray): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        var i = skipSpace(b, 0)
        require(b[i] == '{'.code.toByte())
        i = skipSpace(b, i + 1)
        if (b[i] == '}'.code.toByte()) return out
        while (true) {
            val name = decodeString(b, i)
            val start = key(b, i, b.size)
            val end = valueEnd(b, start)
            out.add(name to b.copyOfRange(start, end))
            i = skipSpace(b, end)
            if (b[i] == '}'.code.toByte()) return out
            i = skipSpace(b, i + 1) // the comma
        }
    }

    /** The elements of a valid array, raw. */
    fun elements(b: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var i = skipSpace(b, 0)
        require(b[i] == '['.code.toByte())
        i = skipSpace(b, i + 1)
        if (b[i] == ']'.code.toByte()) return out
        while (true) {
            val end = valueEnd(b, i)
            out.add(b.copyOfRange(i, end))
            i = skipSpace(b, end)
            if (b[i] == ']'.code.toByte()) return out
            i = skipSpace(b, i + 1)
        }
    }

    fun kind(raw: ByteArray): Char = raw[skipSpace(raw, 0)].toInt().toChar()

    /**
     * Fields of a valid JSON value that should be an object, as Go fills a struct: names match
     * case-insensitively, the last one wins, null leaves a field unset, and anything but an object
     * or null is an error. Unknown names are ignored, or an error if strict.
     */
    fun fields(raw: ByteArray, names: Collection<String>, strict: Boolean = false, what: String = "object"): Map<String, ByteArray> {
        when (kind(raw)) {
            'n' -> return emptyMap()
            '{' -> {}
            else -> throw JsonError("json: cannot unmarshal ${kindName(raw)} into $what")
        }
        val out = HashMap<String, ByteArray>()
        for ((k, v) in members(raw)) {
            val name = names.firstOrNull { it == k } ?: names.firstOrNull { it.equals(k, ignoreCase = true) }
            if (name == null) {
                if (strict) throw JsonError("json: unknown field \"$k\"")
                continue
            }
            out[name] = v
        }
        return out
    }

    private fun kindName(raw: ByteArray) = when (kind(raw)) {
        '{' -> "object"; '[' -> "array"; '"' -> "string"; 't', 'f' -> "bool"; else -> "number"
    }

    private fun isNull(raw: ByteArray) = kind(raw) == 'n'

    fun str(raw: ByteArray?, field: String): String? {
        if (raw == null || isNull(raw)) return null
        if (kind(raw) != '"') throw JsonError("json: cannot unmarshal ${kindName(raw)} into field $field of type string")
        return decodeString(raw, skipSpace(raw, 0))
    }

    private fun number(raw: ByteArray, field: String, type: String): String {
        if (kind(raw) == '"' || kind(raw) == '{' || kind(raw) == '[' || kind(raw) == 't' || kind(raw) == 'f')
            throw JsonError("json: cannot unmarshal ${kindName(raw)} into field $field of type $type")
        return String(raw, Charsets.US_ASCII).trim()
    }

    fun ulong(raw: ByteArray?, field: String): ULong? {
        if (raw == null || isNull(raw)) return null
        val s = number(raw, field, "uint64")
        return (if (s.all { it in '0'..'9' }) s.toULongOrNull() else null)
            ?: throw JsonError("json: cannot unmarshal number $s into field $field of type uint64")
    }

    fun long(raw: ByteArray?, field: String): Long? {
        if (raw == null || isNull(raw)) return null
        val s = number(raw, field, "int64")
        return (if (s.removePrefix("-").all { it in '0'..'9' }) s.toLongOrNull() else null)
            ?: throw JsonError("json: cannot unmarshal number $s into field $field of type int64")
    }

    fun double(raw: ByteArray?, field: String): Double? {
        if (raw == null || isNull(raw)) return null
        val s = number(raw, field, "float64")
        return s.toDouble().takeIf { it.isFinite() } ?: throw JsonError("json: cannot unmarshal number $s into field $field of type float64")
    }

    // ---- writing ----

    private val HEX = "0123456789abcdef"

    fun writeString(o: ByteArrayOutputStream, s: String) {
        val sb = StringBuilder(s.length + 2).append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' || c == '<' || c == '>' || c == '&' || c == ' ' || c == ' ' ->
                    sb.append("\\u").append(HEX[c.code shr 12 and 15]).append(HEX[c.code shr 8 and 15]).append(HEX[c.code shr 4 and 15]).append(HEX[c.code and 15])
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> { sb.append(c).append(s[i + 1]); i++ }
                Character.isSurrogate(c) -> sb.append('�')
                else -> sb.append(c)
            }
            i++
        }
        o.write(sb.append('"').toString().toByteArray())
    }

    /** Writes a valid raw value without spaces, escaping < > & and line separators in strings. */
    fun writeCompact(o: ByteArrayOutputStream, raw: ByteArray) {
        var inString = false
        var i = 0
        while (i < raw.size) {
            val c = raw[i]
            if (!inString) {
                if (!space(c)) o.write(c.toInt())
                if (c == '"'.code.toByte()) inString = true
            } else when {
                c == '\\'.code.toByte() -> { o.write(c.toInt()); o.write(raw[i + 1].toInt()); i++ }
                c == '"'.code.toByte() -> { o.write(c.toInt()); inString = false }
                c == '<'.code.toByte() -> o.write("\\u003c".toByteArray())
                c == '>'.code.toByte() -> o.write("\\u003e".toByteArray())
                c == '&'.code.toByte() -> o.write("\\u0026".toByteArray())
                c == 0xe2.toByte() && i + 2 < raw.size && raw[i + 1] == 0x80.toByte() && (raw[i + 2] == 0xa8.toByte() || raw[i + 2] == 0xa9.toByte()) -> {
                    o.write((if (raw[i + 2] == 0xa8.toByte()) "\\u2028" else "\\u2029").toByteArray()); i += 2
                }
                else -> o.write(c.toInt())
            }
            i++
        }
    }

    fun compact(raw: ByteArray): ByteArray = ByteArrayOutputStream(raw.size).also { writeCompact(it, raw) }.toByteArray()

    /** A number as JavaScript and Go print it: the shortest form that reads back the same. */
    fun formatDouble(d: Double): String {
        if (d == 0.0) return if (1 / d < 0) "-0" else "0"
        val a = Math.abs(d)
        val bd = BigDecimal(d.toString()).stripTrailingZeros()
        if (a >= 1e-6 && a < 1e21) return bd.toPlainString()
        val digits = bd.unscaledValue().abs().toString()
        val exp = digits.length - 1 - bd.scale()
        val mant = if (digits.length > 1) digits[0] + "." + digits.substring(1) else digits
        return (if (d < 0) "-" else "") + mant + "e" + (if (exp >= 0) "+" else "-") + Math.abs(exp)
    }
}

/** Builds one JSON object, in the order the fields are added. */
class Obj {
    private val o = ByteArrayOutputStream(64).apply { write('{'.code) }
    private var n = 0

    private fun key(k: String) {
        if (n++ > 0) o.write(','.code)
        Json.writeString(o, k)
        o.write(':'.code)
    }

    fun s(k: String, v: String) = apply { key(k); Json.writeString(o, v) }
    fun n(k: String, v: Long) = apply { key(k); o.write(v.toString().toByteArray()) }
    fun u(k: String, v: ULong) = apply { key(k); o.write(v.toString().toByteArray()) }
    fun f(k: String, v: Double) = apply { key(k); o.write(Json.formatDouble(v).toByteArray()) }
    fun b(k: String, v: Boolean) = apply { key(k); o.write(v.toString().toByteArray()) }
    fun raw(k: String, v: ByteArray) = apply { key(k); Json.writeCompact(o, v) }
    fun list(k: String, items: Collection<ByteArray>) = apply { key(k); o.write(array(items)) }

    fun bytes(): ByteArray { o.write('}'.code); return o.toByteArray() }

    companion object {
        fun array(items: Collection<ByteArray>): ByteArray {
            val o = ByteArrayOutputStream()
            o.write('['.code)
            items.forEachIndexed { i, b -> if (i > 0) o.write(','.code); o.write(b) }
            o.write(']'.code)
            return o.toByteArray()
        }

        /** An object with raw values and keys in sorted order, as Go writes a map. */
        fun sorted(m: Map<String, ByteArray>): ByteArray {
            val x = Obj()
            for (k in m.keys.sorted()) x.raw(k, m.getValue(k))
            return x.bytes()
        }
    }
}
