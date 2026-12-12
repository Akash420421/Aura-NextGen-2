package com.example.gemini.data.remote.core.hubws

import com.squareup.wire.ProtoAdapter
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import java.io.IOException

/**
 * proto3 JSON for the app's Wire messages, as the hub's WebSocket speaks it (Go protojson).
 *
 * JSON → message goes through protobuf bytes: the JSON is read once, without building a tree (a long chat is one 30 MB
 * frame), and written as the protobuf encoding the hub would have sent over gRPC; the message's generated ADAPTER then
 * decodes it. So messages are built by the same code as on the gRPC path, unknown enum numbers end up in unknownFields
 * the same way, and keys this proto doesn't know are skipped (the web UI reads with ignoreUnknownFields too).
 *
 * Message → JSON (requests) goes the other way: the message's protobuf encoding is read with the same schema.
 * Enums are sent as numbers (some of the app's constant names differ from the hub's, see HubProtoSchema), 64-bit
 * integers as strings, bytes as base64, Timestamp / Duration / Any / Empty in their own JSON forms.
 */
internal object HubProtoJson {

    class JsonException(message: String) : IOException(message)

    /** Decodes the JSON value in [json] from [start] to [end] ("null" or empty = the default message). */
    fun <M : Any> decode(adapter: ProtoAdapter<M>, json: CharSequence, start: Int = 0, end: Int = json.length): M {
        val cursor = JsonCursor(json, start, end)
        cursor.skipWs()
        if (cursor.atEnd() || cursor.peekLiteral("null")) return adapter.decode(ByteString.EMPTY)
        val out = Buffer()
        JsonToProto(cursor).message(HubProtoSchema.of(adapter), out)
        return adapter.decode(out)
    }

    /** The message as proto3 JSON. [enumNames]: the hub's enum names instead of numbers (readable output, diffs). */
    fun <M : Any> encode(adapter: ProtoAdapter<M>, message: M, enumNames: Boolean = false): String {
        val sb = StringBuilder()
        ProtoToJson(sb, enumNames).message(HubProtoSchema.of(adapter), adapter.encodeByteString(message))
        return sb.toString()
    }

    // ---------------------------------------------------------------------------------------------------------------
    // JSON reading
    // ---------------------------------------------------------------------------------------------------------------

    /** A forward-only reader over JSON text that never builds a tree. */
    class JsonCursor(private val s: CharSequence, start: Int, private val end: Int) {
        var pos = start

        fun atEnd() = pos >= end
        fun skipWs() {
            while (pos < end) {
                val c = s[pos]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++ else break
            }
        }
        fun peek(): Char { skipWs(); if (pos >= end) throw JsonException("unexpected end of JSON"); return s[pos] }
        fun expect(c: Char) { if (peek() != c) fail("expected '$c'"); pos++ }
        fun fail(what: String): Nothing = throw JsonException("$what at $pos (got '${if (pos < end) s[pos] else ' '}')")

        fun peekLiteral(lit: String): Boolean {
            skipWs()
            if (end - pos < lit.length) return false
            for (i in lit.indices) if (s[pos + i] != lit[i]) return false
            return true
        }
        /** Consumes `null` when it comes next. */
        fun consumeNull(): Boolean = if (peekLiteral("null")) { pos += 4; true } else false

        /** Object loop: call [beginObject], then [nextKey] until it returns null. */
        fun beginObject() = expect('{')
        fun nextKey(): String? {
            val c = peek()
            if (c == '}') { pos++; return null }
            if (c == ',') { pos++ } else if (!firstInContainer()) fail("expected ',' or '}'")
            val key = readString()
            expect(':')
            return key
        }
        fun beginArray() = expect('[')
        /** Array loop: true while another element follows (and steps over the comma). */
        fun nextElement(): Boolean {
            val c = peek()
            if (c == ']') { pos++; return false }
            if (c == ',') { pos++ } else if (!firstInContainer()) fail("expected ',' or ']'")
            return true
        }
        /** The previous non-space char opened the container: no comma is expected before this entry. */
        private fun firstInContainer(): Boolean {
            var i = pos - 1
            while (i >= 0) {
                val c = s[i]
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i-- else return c == '{' || c == '['
            }
            return false
        }

        fun readString(): String {
            if (peek() != '"') fail("expected a string")
            pos++
            val startPos = pos
            // fast path: no escapes
            while (pos < end) {
                val c = s[pos]
                if (c == '"') { val r = s.subSequence(startPos, pos).toString(); pos++; return r }
                if (c == '\\') break
                pos++
            }
            val sb = StringBuilder(pos - startPos + 16).append(s, startPos, pos)
            while (pos < end) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= end) break
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000c'); 'n' -> sb.append('\n')
                            'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> {
                                if (end - pos < 4) fail("bad \\u escape")
                                sb.append(s.subSequence(pos, pos + 4).toString().toInt(16).toChar())
                                pos += 4
                            }
                            else -> fail("bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw JsonException("unterminated string")
        }

        /** A number token as text ("12", "-1.5e3"). */
        fun readNumberText(): String {
            skipWs()
            val startPos = pos
            while (pos < end) {
                val c = s[pos]
                if (c in '0'..'9' || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') pos++ else break
            }
            if (pos == startPos) fail("expected a number")
            return s.subSequence(startPos, pos).toString()
        }

        /** A scalar as text: a string's content, a number token, or true / false. Null for objects / arrays / null. */
        fun readScalarText(): String? = when (peek()) {
            '"' -> readString()
            '{', '[' -> { skipValue(); null }
            't' -> { if (!peekLiteral("true")) fail("bad literal"); pos += 4; "true" }
            'f' -> { if (!peekLiteral("false")) fail("bad literal"); pos += 5; "false" }
            'n' -> { if (!consumeNull()) fail("bad literal"); null }
            else -> readNumberText()
        }

        /** Skips one value of any kind, without allocating. */
        fun skipValue() {
            when (peek()) {
                '"' -> {
                    pos++
                    while (pos < end) {
                        val c = s[pos++]
                        if (c == '\\') pos++ else if (c == '"') return
                    }
                    throw JsonException("unterminated string")
                }
                '{', '[' -> {
                    var depth = 0
                    while (pos < end) {
                        when (s[pos++]) {
                            '"' -> { while (pos < end) { val c = s[pos++]; if (c == '\\') pos++ else if (c == '"') break } }
                            '{', '[' -> depth++
                            '}', ']' -> { depth--; if (depth == 0) return }
                        }
                    }
                    throw JsonException("unterminated object")
                }
                't' -> pos += 4
                'f' -> pos += 5
                'n' -> pos += 4
                else -> readNumberText()
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // JSON → protobuf bytes
    // ---------------------------------------------------------------------------------------------------------------

    private class JsonToProto(private val r: JsonCursor) {

        fun message(schema: MessageSchema, out: Buffer) {
            when (schema.wellKnown) {
                WellKnown.TIMESTAMP, WellKnown.DURATION -> {
                    val text = r.readScalarText() ?: return
                    val (seconds, nanos) = if (schema.wellKnown == WellKnown.TIMESTAMP) parseTimestamp(text) else parseDuration(text)
                    if (seconds != 0L) { tag(out, 1, VARINT); varint(out, seconds) }
                    if (nanos != 0) { tag(out, 2, VARINT); varint(out, nanos.toLong()) }
                    return
                }
                WellKnown.EMPTY -> { r.skipValue(); return }
                WellKnown.ANY -> { any(out); return }
                WellKnown.NONE -> Unit
            }
            if (r.peek() != '{') { r.skipValue(); return } // not an object where a message belongs: left out
            r.beginObject()
            while (true) {
                val key = r.nextKey() ?: break
                val field = schema.byName[key]
                if (field == null) { r.skipValue(); continue }
                field(field, out)
            }
        }

        private fun field(f: FieldSchema, out: Buffer) {
            val c = r.peek()
            if (c == 'n') {
                r.consumeNull()
                // google.protobuf.NullValue fields are written as JSON null: a set field with value 0
                val k = f.value
                if (f.mapKey == null && !f.repeated && k is ValueKind.Enum && k.info.isNullValue) { tag(out, f.tag, VARINT); varint(out, 0) }
                return
            }
            when {
                f.mapKey != null -> {
                    if (c != '{') { r.skipValue(); return }
                    r.beginObject()
                    while (true) {
                        val key = r.nextKey() ?: break
                        val entry = Buffer()
                        if (!scalarFromText(entry, 1, f.mapKey, key)) { r.skipValue(); continue }
                        if (r.peek() == 'n') r.consumeNull() else value(entry, 2, f.value)
                        tag(out, f.tag, LENGTH_DELIMITED); varint(out, entry.size); out.write(entry, entry.size)
                    }
                }
                f.repeated -> {
                    if (c != '[') { value(out, f.tag, f.value); return } // lenient: a single value
                    r.beginArray()
                    while (r.nextElement()) {
                        if (r.peek() == 'n') r.consumeNull() else value(out, f.tag, f.value)
                    }
                }
                else -> value(out, f.tag, f.value)
            }
        }

        private fun value(out: Buffer, fieldTag: Int, kind: ValueKind) {
            when (kind) {
                is ValueKind.Scalar -> {
                    val text = r.readScalarText() ?: return
                    scalarFromText(out, fieldTag, kind.type, text)
                }
                is ValueKind.Enum -> {
                    val text = r.readScalarText() ?: return
                    val number = kind.info.byName[text] ?: text.toIntOrNull() ?: return // a name this app doesn't know: default
                    tag(out, fieldTag, VARINT); varint(out, number.toLong())
                }
                is ValueKind.Msg -> {
                    val child = Buffer()
                    message(kind.schema, child)
                    tag(out, fieldTag, LENGTH_DELIMITED); varint(out, child.size); out.write(child, child.size)
                }
            }
        }

        /** {"@type": "type.googleapis.com/x.y.Name", …fields} (or "value" for a well-known type inside). */
        private fun any(out: Buffer) {
            if (r.peek() != '{') { r.skipValue(); return }
            val start = r.pos
            var typeUrl: String? = null
            r.beginObject()
            while (true) {
                val key = r.nextKey() ?: break
                if (key == "@type") typeUrl = r.readScalarText() else r.skipValue()
            }
            val endPos = r.pos
            if (typeUrl == null) return
            tag(out, 1, LENGTH_DELIMITED); utf8(out, typeUrl)
            val inner = anyTypeOf(typeUrl) ?: return // a type this app doesn't have: only its name is kept
            r.pos = start
            val body = Buffer()
            if (inner.wellKnown != WellKnown.NONE) {
                r.beginObject()
                while (true) {
                    val key = r.nextKey() ?: break
                    if (key == "value") message(inner, body) else r.skipValue()
                }
            } else {
                // the same object again, as the inner message ("@type" is not one of its fields, so it is skipped)
                message(inner, body)
            }
            r.pos = endPos
            tag(out, 2, LENGTH_DELIMITED); varint(out, body.size); out.write(body, body.size)
        }

        /** Writes a scalar from its JSON text; false when the text doesn't fit the type (the field is left out). */
        fun scalarFromText(out: Buffer, fieldTag: Int, type: ScalarType, text: String): Boolean {
            when (type) {
                ScalarType.STRING -> { tag(out, fieldTag, LENGTH_DELIMITED); utf8(out, text) }
                ScalarType.BYTES -> {
                    val bytes = text.decodeBase64() ?: return false // standard or URL-safe, padded or not
                    tag(out, fieldTag, LENGTH_DELIMITED); varint(out, bytes.size.toLong()); out.write(bytes)
                }
                ScalarType.BOOL -> {
                    val b = when (text) { "true" -> true; "false" -> false; else -> return false }
                    tag(out, fieldTag, VARINT); varint(out, if (b) 1 else 0)
                }
                ScalarType.FLOAT -> { tag(out, fieldTag, FIXED32); out.writeIntLe(java.lang.Float.floatToIntBits(parseDouble(text)?.toFloat() ?: return false)) }
                ScalarType.DOUBLE -> { tag(out, fieldTag, FIXED64); out.writeLongLe(java.lang.Double.doubleToLongBits(parseDouble(text) ?: return false)) }
                else -> {
                    val unsigned = type == ScalarType.UINT32 || type == ScalarType.FIXED32 || type == ScalarType.UINT64 || type == ScalarType.FIXED64
                    val v = parseInteger(text, unsigned) ?: return false
                    when (type) {
                        ScalarType.INT32 -> { tag(out, fieldTag, VARINT); varint(out, v.toInt().toLong()) }
                        ScalarType.UINT32 -> { tag(out, fieldTag, VARINT); varint(out, v and 0xffffffffL) }
                        ScalarType.SINT32 -> { val i = v.toInt(); tag(out, fieldTag, VARINT); varint(out, ((i shl 1) xor (i shr 31)).toLong() and 0xffffffffL) }
                        ScalarType.FIXED32, ScalarType.SFIXED32 -> { tag(out, fieldTag, FIXED32); out.writeIntLe(v.toInt()) }
                        ScalarType.INT64, ScalarType.UINT64 -> { tag(out, fieldTag, VARINT); varint(out, v) }
                        ScalarType.SINT64 -> { tag(out, fieldTag, VARINT); varint(out, (v shl 1) xor (v shr 63)) }
                        ScalarType.FIXED64, ScalarType.SFIXED64 -> { tag(out, fieldTag, FIXED64); out.writeLongLe(v) }
                        else -> return false
                    }
                }
            }
            return true
        }
    }

    private fun parseDouble(text: String): Double? = when (text) {
        "NaN" -> Double.NaN
        "Infinity" -> Double.POSITIVE_INFINITY
        "-Infinity" -> Double.NEGATIVE_INFINITY
        else -> text.toDoubleOrNull()
    }

    /** An integer from "123", "-5", "18446744073709551615" (unsigned) or an exact number like "1e3" / "5.0". */
    private fun parseInteger(text: String, unsigned: Boolean): Long? {
        if (unsigned) runCatching { return java.lang.Long.parseUnsignedLong(text) }
        text.toLongOrNull()?.let { return it }
        return runCatching {
            val d = java.math.BigDecimal(text)
            if (unsigned) d.toBigIntegerExact().toLong() else d.longValueExact()
        }.getOrNull()
    }

    /** The app's class for an Any's type ("type.googleapis.com/exa.cortex_pb.Foo" → exa.language_server_pb.Foo). */
    private fun anyTypeOf(typeUrl: String): MessageSchema? {
        val fullName = typeUrl.substringAfterLast('/')
        val leaf = fullName.substringAfterLast('.')
        if (fullName.startsWith("google.protobuf.")) {
            when (leaf) { "Timestamp", "Duration", "Any", "Empty" -> Unit; else -> return null } // genai copies are not these
        }
        val cls = runCatching { Class.forName("exa.language_server_pb.$leaf", false, HubProtoJson::class.java.classLoader) }.getOrNull()
            ?: return null
        if (!com.squareup.wire.Message::class.java.isAssignableFrom(cls)) return null
        return HubProtoSchema.of(cls)
    }

    // ---------------------------------------------------------------------------------------------------------------
    // protobuf bytes → JSON
    // ---------------------------------------------------------------------------------------------------------------

    private class ProtoToJson(private val sb: StringBuilder, private val enumNames: Boolean) {

        fun message(schema: MessageSchema, bytes: ByteString) {
            when (schema.wellKnown) {
                WellKnown.TIMESTAMP, WellKnown.DURATION -> {
                    var seconds = 0L
                    var nanos = 0
                    WireReader(bytes).forEach { no, type, r ->
                        when { no == 1 && type == VARINT -> seconds = r.varint(); no == 2 && type == VARINT -> nanos = r.varint().toInt(); else -> r.skip(type) }
                    }
                    string(if (schema.wellKnown == WellKnown.TIMESTAMP) formatTimestamp(seconds, nanos) else formatDuration(seconds, nanos))
                    return
                }
                WellKnown.EMPTY -> { sb.append("{}"); return }
                WellKnown.ANY -> { any(bytes); return }
                WellKnown.NONE -> Unit
            }
            sb.append('{')
            fields(schema, bytes, first = true)
            sb.append('}')
        }

        /** Writes the fields as `"name":value` pairs; returns whether any was written. */
        private fun fields(schema: MessageSchema, bytes: ByteString, first: Boolean): Boolean {
            // values per field, in schema order
            val values = LinkedHashMap<FieldSchema, MutableList<Any>>()
            WireReader(bytes).forEach { no, type, r ->
                val f = schema.byTag[no]
                if (f == null) { r.skip(type); return@forEach }
                val list = values.getOrPut(f) { ArrayList(2) }
                val k = f.value
                if (type == LENGTH_DELIMITED && f.repeated && k !is ValueKind.Msg && !(k is ValueKind.Scalar && (k.type == ScalarType.STRING || k.type == ScalarType.BYTES))) {
                    // packed numbers
                    val packed = WireReader(r.bytes())
                    while (!packed.atEnd()) list += packed.read(wireTypeOf(k))
                } else list += r.read(type)
            }
            var firstOut = first
            for (f in schema.fields) {
                val list = values[f] ?: continue
                if (!firstOut) sb.append(',')
                firstOut = false
                string(f.jsonName)
                sb.append(':')
                when {
                    f.mapKey != null -> {
                        sb.append('{')
                        var firstEntry = true
                        for (entry in list) {
                            if (entry !is ByteString) continue
                            var key: Any? = null
                            var value: Any? = null
                            WireReader(entry).forEach { no, type, r ->
                                when (no) { 1 -> key = r.read(type); 2 -> value = r.read(type); else -> r.skip(type) }
                            }
                            if (!firstEntry) sb.append(',')
                            firstEntry = false
                            string(key?.let { mapKeyText(f.mapKey, it) } ?: defaultMapKey(f.mapKey))
                            sb.append(':')
                            if (value == null) defaultValue(f.value) else value(f.value, value!!)
                        }
                        sb.append('}')
                    }
                    f.repeated -> {
                        sb.append('[')
                        list.forEachIndexed { i, v -> if (i > 0) sb.append(','); value(f.value, v) }
                        sb.append(']')
                    }
                    f.value is ValueKind.Msg -> {
                        // a message seen more than once is merged: its encodings concatenated
                        val merged = if (list.size == 1) list[0] as ByteString else Buffer().apply { list.forEach { write(it as ByteString) } }.readByteString()
                        value(f.value, merged)
                    }
                    else -> value(f.value, list.last())
                }
            }
            return !firstOut
        }

        private fun value(kind: ValueKind, raw: Any) {
            when (kind) {
                is ValueKind.Scalar -> scalar(kind.type, raw)
                is ValueKind.Enum -> {
                    val n = (raw as? Long)?.toInt() ?: 0
                    when {
                        kind.info.isNullValue -> sb.append("null")
                        enumNames -> kind.info.hubName[n]?.let { string(it) } ?: sb.append(n)
                        else -> sb.append(n)
                    }
                }
                is ValueKind.Msg -> message(kind.schema, raw as? ByteString ?: ByteString.EMPTY)
            }
        }

        private fun defaultValue(kind: ValueKind) {
            when (kind) {
                is ValueKind.Scalar -> when (kind.type) {
                    ScalarType.STRING, ScalarType.BYTES -> sb.append("\"\"")
                    ScalarType.BOOL -> sb.append("false")
                    ScalarType.INT64, ScalarType.UINT64, ScalarType.SINT64, ScalarType.FIXED64, ScalarType.SFIXED64 -> sb.append("\"0\"")
                    else -> sb.append('0')
                }
                is ValueKind.Enum -> value(kind, 0L)
                is ValueKind.Msg -> message(kind.schema, ByteString.EMPTY)
            }
        }

        private fun scalar(type: ScalarType, raw: Any) {
            when (type) {
                ScalarType.STRING -> string((raw as ByteString).utf8())
                ScalarType.BYTES -> string((raw as ByteString).base64())
                ScalarType.BOOL -> sb.append((raw as Long) != 0L)
                ScalarType.INT32 -> sb.append((raw as Long).toInt())
                ScalarType.UINT32 -> sb.append((raw as Long) and 0xffffffffL)
                ScalarType.SINT32 -> { val v = (raw as Long).toInt(); sb.append((v ushr 1) xor -(v and 1)) }
                ScalarType.FIXED32 -> sb.append((raw as Int).toLong() and 0xffffffffL)
                ScalarType.SFIXED32 -> sb.append(raw as Int)
                ScalarType.INT64 -> string((raw as Long).toString())
                ScalarType.UINT64 -> string(java.lang.Long.toUnsignedString(raw as Long))
                ScalarType.SINT64 -> { val v = raw as Long; string(((v ushr 1) xor -(v and 1)).toString()) }
                ScalarType.FIXED64 -> string(java.lang.Long.toUnsignedString(raw as Long))
                ScalarType.SFIXED64 -> string((raw as Long).toString())
                ScalarType.FLOAT -> number(java.lang.Float.intBitsToFloat(raw as Int).toDouble(), isFloat = true)
                ScalarType.DOUBLE -> number(java.lang.Double.longBitsToDouble(raw as Long), isFloat = false)
            }
        }

        private fun number(d: Double, isFloat: Boolean) {
            when {
                d.isNaN() -> string("NaN")
                d == Double.POSITIVE_INFINITY -> string("Infinity")
                d == Double.NEGATIVE_INFINITY -> string("-Infinity")
                d == Math.rint(d) && Math.abs(d) < 1e15 -> sb.append(d.toLong())
                isFloat -> sb.append(d.toFloat().toString())
                else -> sb.append(d.toString())
            }
        }

        private fun mapKeyText(type: ScalarType, raw: Any): String = when (type) {
            ScalarType.STRING -> (raw as ByteString).utf8()
            ScalarType.BOOL -> ((raw as Long) != 0L).toString()
            ScalarType.INT32 -> (raw as Long).toInt().toString()
            ScalarType.UINT32 -> ((raw as Long) and 0xffffffffL).toString()
            ScalarType.SINT32 -> { val v = (raw as Long).toInt(); ((v ushr 1) xor -(v and 1)).toString() }
            ScalarType.FIXED32 -> ((raw as Int).toLong() and 0xffffffffL).toString()
            ScalarType.SFIXED32 -> (raw as Int).toString()
            ScalarType.UINT64, ScalarType.FIXED64 -> java.lang.Long.toUnsignedString(raw as Long)
            ScalarType.SINT64 -> { val v = raw as Long; ((v ushr 1) xor -(v and 1)).toString() }
            else -> (raw as Long).toString()
        }

        private fun defaultMapKey(type: ScalarType): String = when (type) {
            ScalarType.STRING -> ""
            ScalarType.BOOL -> "false"
            else -> "0"
        }

        private fun any(bytes: ByteString) {
            var typeUrl = ""
            var body = ByteString.EMPTY
            WireReader(bytes).forEach { no, type, r ->
                when { no == 1 && type == LENGTH_DELIMITED -> typeUrl = r.bytes().utf8(); no == 2 && type == LENGTH_DELIMITED -> body = r.bytes(); else -> r.skip(type) }
            }
            sb.append('{')
            string("@type"); sb.append(':'); string(typeUrl)
            val inner = if (typeUrl.isEmpty()) null else anyTypeOf(typeUrl)
            if (inner != null) {
                if (inner.wellKnown != WellKnown.NONE) {
                    sb.append(','); string("value"); sb.append(':'); message(inner, body)
                } else {
                    fields(inner, body, first = false)
                }
            }
            sb.append('}')
        }

        fun string(v: String) {
            sb.append('"')
            for (c in v) {
                when {
                    c == '"' -> sb.append("\\\"")
                    c == '\\' -> sb.append("\\\\")
                    c == '\n' -> sb.append("\\n")
                    c == '\r' -> sb.append("\\r")
                    c == '\t' -> sb.append("\\t")
                    c < ' ' || c == ' ' || c == ' ' -> sb.append(String.format("\\u%04x", c.code))
                    else -> sb.append(c)
                }
            }
            sb.append('"')
        }
    }

    private fun wireTypeOf(kind: ValueKind): Int = when (kind) {
        is ValueKind.Enum -> VARINT
        is ValueKind.Msg -> LENGTH_DELIMITED
        is ValueKind.Scalar -> when (kind.type) {
            ScalarType.FIXED32, ScalarType.SFIXED32, ScalarType.FLOAT -> FIXED32
            ScalarType.FIXED64, ScalarType.SFIXED64, ScalarType.DOUBLE -> FIXED64
            ScalarType.STRING, ScalarType.BYTES -> LENGTH_DELIMITED
            else -> VARINT
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // protobuf wire format
    // ---------------------------------------------------------------------------------------------------------------

    private const val VARINT = 0
    private const val FIXED64 = 1
    private const val LENGTH_DELIMITED = 2
    private const val FIXED32 = 5

    private fun tag(out: Buffer, field: Int, type: Int) = varint(out, ((field shl 3) or type).toLong())

    private fun varint(out: Buffer, value: Long) {
        var v = value
        while (v and 0x7fL.inv() != 0L) {
            out.writeByte(((v and 0x7f) or 0x80).toInt())
            v = v ushr 7
        }
        out.writeByte(v.toInt())
    }

    private fun utf8(out: Buffer, s: String) {
        val b = Buffer().writeUtf8(s)
        varint(out, b.size)
        out.write(b, b.size)
    }

    /** Reads one message's fields from its encoding. */
    private class WireReader(private val bytes: ByteString) {
        private var pos = 0
        fun atEnd() = pos >= bytes.size

        inline fun forEach(onField: (Int, Int, WireReader) -> Unit) {
            while (!atEnd()) {
                val key = varint()
                onField((key ushr 3).toInt(), (key and 7).toInt(), this)
            }
        }

        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (pos >= bytes.size) throw JsonException("truncated varint")
                val b = bytes[pos++].toInt()
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
            throw JsonException("bad varint")
        }
        fun fixed32(): Int {
            if (pos + 4 > bytes.size) throw JsonException("truncated fixed32")
            var v = 0
            for (i in 0 until 4) v = v or ((bytes[pos + i].toInt() and 0xff) shl (8 * i))
            pos += 4
            return v
        }
        fun fixed64(): Long {
            if (pos + 8 > bytes.size) throw JsonException("truncated fixed64")
            var v = 0L
            for (i in 0 until 8) v = v or ((bytes[pos + i].toLong() and 0xff) shl (8 * i))
            pos += 8
            return v
        }
        fun bytes(): ByteString {
            val len = varint().toInt()
            if (len < 0 || pos + len > bytes.size) throw JsonException("truncated field")
            val r = bytes.substring(pos, pos + len)
            pos += len
            return r
        }
        /** VARINT / FIXED64 → Long, FIXED32 → Int, LENGTH_DELIMITED → ByteString. */
        fun read(type: Int): Any = when (type) {
            VARINT -> varint()
            FIXED64 -> fixed64()
            FIXED32 -> fixed32()
            LENGTH_DELIMITED -> bytes()
            else -> throw JsonException("unsupported wire type $type")
        }
        fun skip(type: Int) { read(type) }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Timestamp / Duration text (as Go's protojson writes them: 0, 3, 6 or 9 fraction digits)
    // ---------------------------------------------------------------------------------------------------------------

    private fun fraction(nanos: Int): String = when {
        nanos == 0 -> ""
        nanos % 1_000_000 == 0 -> ".%03d".format(nanos / 1_000_000)
        nanos % 1_000 == 0 -> ".%06d".format(nanos / 1_000)
        else -> ".%09d".format(nanos)
    }

    fun formatTimestamp(seconds: Long, nanos: Int): String {
        val dt = java.time.LocalDateTime.ofEpochSecond(seconds, 0, java.time.ZoneOffset.UTC)
        return "%04d-%02d-%02dT%02d:%02d:%02d%sZ".format(dt.year, dt.monthValue, dt.dayOfMonth, dt.hour, dt.minute, dt.second, fraction(nanos))
    }

    fun formatDuration(seconds: Long, nanos: Int): String {
        val negative = seconds < 0 || nanos < 0
        return (if (negative) "-" else "") + Math.abs(seconds) + fraction(Math.abs(nanos)) + "s"
    }

    /** RFC 3339: "2026-11-29T12:52:37.696495136Z" or with an offset ("…+05:45"). */
    fun parseTimestamp(text: String): Pair<Long, Int> {
        val odt = java.time.OffsetDateTime.parse(text)
        return odt.toEpochSecond() to odt.nano
    }

    /** "1.5s", "-0.000001s", "3s". */
    fun parseDuration(text: String): Pair<Long, Int> {
        if (!text.endsWith("s")) throw JsonException("bad duration $text")
        val body = text.dropLast(1)
        val negative = body.startsWith("-")
        val unsigned = body.removePrefix("-")
        val secs = unsigned.substringBefore('.').ifEmpty { "0" }.toLong()
        val frac = unsigned.substringAfter('.', "").take(9).padEnd(9, '0').ifEmpty { "0" }.toInt()
        return if (negative) -secs to -frac else secs to frac
    }
}
