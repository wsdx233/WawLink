package dev.wawlink.driver

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.Closeable
import java.io.File
import java.io.FilterReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.io.Reader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import kotlinx.serialization.json.*

private const val OMP_CHUNK_BYTES = 256 * 1024
internal const val OMP_WIRE_LINE_BYTES = 1024 * 1024
internal const val OMP_INLINE_RECORD_BYTES = 2 * 1024 * 1024
private const val OMP_LOGICAL_BYTES = 64 * 1024 * 1024
internal const val OMP_FILE_BUFFER_BYTES = 16 * 1024

internal fun ompUtf8() = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)

/** The buffer belongs to the reader and is valid only until next(). Oversized disk records are ranges. */
internal class OmpRecordReader(private val input: InputStream, private val inlineLimit: Int = OMP_INLINE_RECORD_BYTES,
                               private val lineLimit: Long = Long.MAX_VALUE) {
    private val buffer = ByteArray(OMP_FILE_BUFFER_BYTES)
    private var inline = ByteArray(minOf(4096, inlineLimit))
    private var offset = 0L
    private var pos = 0
    private var end = 0
    private var eof = false

    data class Record(val offset: Long, val byteLength: Long, val bytes: ByteArray?, val terminated: Boolean) {
        fun parse(): JsonObject = parseOmpObject(checkNotNull(bytes), byteLength.toInt())
        fun isBlank() = bytes?.let { data -> (0 until byteLength.toInt()).all { data[it] == 0x20.toByte() || data[it] == 0x09.toByte() || data[it] == 0x0d.toByte() } } == true
    }

    fun next(): Record? {
        if (eof) return null
        val start = offset
        while (true) {
            if (pos == end) {
                if (!eof) { end = input.read(buffer); pos = 0; eof = end < 0 }
                if (eof) return if (offset == start) null else record(start, terminated = false)
            }
            var newline = pos
            while (newline < end && buffer[newline] != 10.toByte()) newline++
            val previous = offset - start
            val size = newline - pos
            require(size.toLong() <= lineLimit - previous) { "OMP 单条传输行超过上限" }
            val length = previous + size
            if (length <= inlineLimit) {
                val count = length.toInt()
                if (count > inline.size) inline = inline.copyOf(maxOf(count, inline.size * 2).coerceAtMost(inlineLimit))
                buffer.copyInto(inline, previous.toInt(), pos, newline)
            }
            pos = newline
            offset += size
            if (newline < end) {
                val record = record(start, terminated = true)
                pos++; offset++
                return record
            }
        }
    }

    private fun record(start: Long, terminated: Boolean): Record {
        val size = offset - start
        return Record(start, size, inline.takeIf { size <= inlineLimit }, terminated)
    }
}

private fun parseOmpObject(bytes: ByteArray, length: Int): JsonObject =
    DriverJson.parseToJsonElement(ompUtf8().decode(ByteBuffer.wrap(bytes, 0, length)).toString()).jsonObject

internal sealed interface OmpIncomingFrame {
    data class Inline(val value: JsonObject, val byteLength: Int) : OmpIncomingFrame
    data class OnDisk(val file: File, val byteLength: Int) : OmpIncomingFrame, Closeable {
        override fun close() { file.delete() }
    }
}

/** v2 slices cap wire memory, not just wire line length. Only small logical frames are parsed in full. */
internal class OmpFrameDecoder(private val spool: () -> File) : Closeable {
    private class Pending(val id: String, val count: Int, val length: Int, val bytes: ByteArray?, val disk: OmpIncomingFrame.OnDisk?, val output: OutputStream?) {
        var next = 0
        var received = 0
    }
    private var pending: Pending? = null
    val hasPending: Boolean get() = pending != null

    fun push(frame: JsonObject, physicalBytes: Int): OmpIncomingFrame? {
        if (frame.string("type") != "rpc_chunk") {
            check(pending == null) { "RPC 分块传输中断" }
            return OmpIncomingFrame.Inline(frame, physicalBytes)
        }
        val id = frame.string("chunkId")
        val index = (frame["index"] as? JsonPrimitive)?.intOrNull ?: error("无效分块索引")
        val count = (frame["count"] as? JsonPrimitive)?.intOrNull ?: error("无效分块数量")
        val length = (frame["byteLength"] as? JsonPrimitive)?.intOrNull ?: error("无效分块长度")
        require(id.isNotEmpty() && id.length <= 128 && count in 2..256 && index in 0 until count && length in OMP_WIRE_LINE_BYTES..OMP_LOGICAL_BYTES)
        val encoded = frame.string("data")
        require(encoded.length <= (OMP_CHUNK_BYTES + 2) / 3 * 4)
        val bytes = Base64.getDecoder().decode(encoded)
        require(bytes.isNotEmpty() && bytes.size <= OMP_CHUNK_BYTES && Base64.getEncoder().encodeToString(bytes) == encoded)
        val active = pending ?: open(id, count, length, index).also { pending = it }
        require(active.id == id && active.count == count && active.length == length && active.next == index)
        require(bytes.size <= length - active.received)
        if (active.bytes != null) bytes.copyInto(active.bytes, active.received) else active.output!!.write(bytes)
        active.received += bytes.size
        if (++active.next < count) return null
        require(active.received == length)
        val result = if (active.bytes != null) OmpIncomingFrame.Inline(parseOmpObject(active.bytes, length), length) else {
            active.output!!.close()
            checkNotNull(active.disk)
        }
        pending = null
        return result
    }

    private fun open(id: String, count: Int, length: Int, index: Int): Pending {
        require(index == 0)
        if (length <= OMP_INLINE_RECORD_BYTES) return Pending(id, count, length, ByteArray(length), null, null)
        val file = spool()
        return try { Pending(id, count, length, null, OmpIncomingFrame.OnDisk(file, length), file.outputStream()) }
        catch (failure: Exception) { file.delete(); throw failure }
    }

    override fun close() {
        val active = pending ?: return
        pending = null
        try { active.output?.close() } finally { active.disk?.close() }
    }
}

/** A bounded Writer is essential even when a single JSON string, not just an array, is large. */
internal fun writeOmpJournalRecord(output: OutputStream, frame: JsonObject) {
    val writer = output.writer(Charsets.UTF_8).buffered()
    val json = JsonWriter(writer).apply { strictness = Strictness.STRICT; serializeNulls = true }
    fun write(value: JsonElement) {
        when (value) {
            is JsonObject -> { json.beginObject(); for ((key, element) in value) { json.name(key); write(element) }; json.endObject() }
            is JsonArray -> { json.beginArray(); for (element in value) write(element); json.endArray() }
            JsonNull -> json.nullValue()
            is JsonPrimitive -> if (value.isString) json.value(value.content) else json.jsonValue(value.content)
        }
    }
    write(frame)
    writer.write('\n'.code)
    json.flush()
}

/** Positional reads stay inside the authorised immutable record even if the journal is appended. */
internal fun RandomAccessFile.span(offset: Long, length: Long): InputStream {
    require(offset >= 0 && length >= 0 && offset <= length() && length <= length() - offset)
    seek(offset)
    return object : InputStream() {
        private var remaining = length
        override fun read(): Int {
            if (remaining == 0L) return -1
            val value = this@span.read()
            if (value < 0) throw java.io.EOFException()
            remaining--
            return value
        }
        override fun read(bytes: ByteArray, start: Int, count: Int): Int {
            if (count == 0) return 0
            if (remaining == 0L) return -1
            val result = this@span.read(bytes, start, minOf(count.toLong(), remaining).toInt())
            if (result < 0) throw java.io.EOFException()
            remaining -= result
            return result
        }
    }
}

private val envelopeKeys = setOf("type", "id", "command", "messageId", "toolCallId", "toolName", "isError", "isTerminal",
    "agentInvoked", "status", "sessionSettled", "success", "_wawlinkAtMillis", "action", "leafId", "method", "targetId",
    "entryId", "willRetry", "aborted", "skipped")

/** Skip bodies/unknown keys without creating strings for nested values. Envelope tokens have their own cap. */
internal fun readOmpEnvelope(input: InputStream, keys: Set<String> = envelopeKeys): JsonObject {
    val source = EnvelopeReader(InputStreamReader(input, ompUtf8()))
    return JsonReader(source).use { reader ->
        reader.strictness = Strictness.STRICT
        reader.beginObject()
        val fields = linkedMapOf<String, JsonElement>()
        while (reader.hasNext()) {
            val key = source.token { reader.nextName() }
            if (key !in keys) { reader.skipValue(); continue }
            check(key !in fields)
            fields[key] = when (reader.peek()) {
                JsonToken.STRING -> JsonPrimitive(source.token { reader.nextString() })
                JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
                JsonToken.NUMBER -> source.token { reader.nextString() }.toLongOrNull()?.let(::JsonPrimitive) ?: JsonNull
                JsonToken.NULL -> { reader.nextNull(); JsonNull }
                else -> { reader.skipValue(); JsonNull }
            }
        }
        reader.endObject()
        check(reader.peek() == JsonToken.END_DOCUMENT)
        JsonObject(fields)
    }
}

private class EnvelopeReader(reader: Reader) : FilterReader(reader) {
    private var tokenBudget = -1
    fun <T> token(block: () -> T): T {
        tokenBudget = 4096
        return try { block() } finally { tokenBudget = -1 }
    }
    override fun read(chars: CharArray, offset: Int, length: Int): Int {
        if (tokenBudget < 0) return super.read(chars, offset, length)
        check(tokenBudget > 0) { "OMP 帧头字段过大" }
        return super.read(chars, offset, minOf(length, tokenBudget)).also { if (it > 0) tokenBudget -= it }
    }
}
