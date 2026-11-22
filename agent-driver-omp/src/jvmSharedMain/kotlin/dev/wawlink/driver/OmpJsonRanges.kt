package dev.wawlink.driver

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import kotlinx.serialization.json.*

internal data class OmpByteRange(val offset: Long, val length: Long)

/** Locate JSON values in a validated record without materializing their strings or contents. */
internal class OmpJsonRanges(private val source: InputStream, start: Long) {
    private val buffer = ByteArray(OMP_FILE_BUFFER_BYTES)
    private var cursor = 0
    private var available = 0
    private var position = start
    private var nextByte = readByte()

    private fun readByte(): Int {
        if (cursor == available) {
            available = source.read(buffer)
            cursor = 0
        }
        return if (available < 0) -1 else buffer[cursor++].toInt() and 255
    }

    private fun take(): Int {
        check(nextByte >= 0) { "JSON 记录不完整" }
        val value = nextByte
        nextByte = readByte()
        position++
        return value
    }

    private fun whitespace() { while (nextByte == 32 || nextByte == 9 || nextByte == 13 || nextByte == 10) take() }
    private fun expect(c: Char) { check(take() == c.code) { "JSON 结构不匹配" } }
    private fun string() {
        expect('"')
        while (true) when (take()) { '"'.code -> return; '\\'.code -> take() }
    }

    private fun value(): OmpByteRange {
        whitespace()
        val start = position
        when (nextByte) {
            '"'.code -> string()
            '{'.code, '['.code -> {
                var nesting = 0
                do {
                    when (nextByte) {
                        '"'.code -> string()
                        '{'.code, '['.code -> { take(); nesting++ }
                        '}'.code, ']'.code -> { take(); nesting-- }
                        else -> take()
                    }
                } while (nesting != 0)
            }
            else -> {
                while (nextByte >= 0 && nextByte > 32 && nextByte != ','.code && nextByte != '}'.code && nextByte != ']'.code) take()
                check(position != start) { "JSON 记录缺少字段值" }
            }
        }
        return OmpByteRange(start, position - start)
    }

    private inline fun entries(open: Char, close: Char, consume: () -> Unit) {
        whitespace(); expect(open); whitespace()
        if (nextByte == close.code) { take(); return }
        do {
            consume(); whitespace()
            if (nextByte == close.code) { take(); return }
            expect(','); whitespace()
        } while (true)
    }

    fun forEachMember(consume: (String, OmpByteRange) -> Unit) = entries('{', '}') {
        val bytes = java.io.ByteArrayOutputStream()
        check(nextByte == '"'.code)
        bytes.write(take())
        while (true) {
            check(bytes.size() < 4096) { "JSON 字段名过长" }
            val c = take()
            bytes.write(c)
            if (c == '"'.code) break
            if (c == '\\'.code) bytes.write(take())
        }
        val name = DriverJson.parseToJsonElement(bytes.toString("UTF-8")).jsonPrimitive.content
        whitespace(); expect(':')
        consume(name, value())
    }

    fun forEachElement(consume: (OmpByteRange) -> Unit) = entries('[', ']') { consume(value()) }
}

internal fun File.ompMembers(range: OmpByteRange, keys: Set<String>): Map<String, OmpByteRange> = RandomAccessFile(this, "r").use { input ->
    buildMap { OmpJsonRanges(input.span(range.offset, range.length), range.offset).forEachMember { key, part ->
        if (key in keys) put(key, part)
    } }
}

internal fun File.ompValue(range: OmpByteRange, max: Int = OMP_INLINE_RECORD_BYTES): JsonElement? {
    if (range.length > max) return null
    return RandomAccessFile(this, "r").use { input ->
        require(range.offset >= 0 && range.length >= 0 && range.offset <= input.length() - range.length)
        input.seek(range.offset)
        val bytes = ByteArray(range.length.toInt()).also(input::readFully)
        DriverJson.parseToJsonElement(ompUtf8().decode(java.nio.ByteBuffer.wrap(bytes)).toString())
    }
}

internal fun File.ompEnvelope(range: OmpByteRange, keys: Set<String>? = null): JsonObject = RandomAccessFile(this, "r").use { input ->
    val span = input.span(range.offset, range.length)
    if (keys == null) readOmpEnvelope(span) else readOmpEnvelope(span, keys)
}

internal fun File.ompElements(range: OmpByteRange, consume: (OmpByteRange) -> Unit) = RandomAccessFile(this, "r").use { input ->
    OmpJsonRanges(input.span(range.offset, range.length), range.offset).forEachElement(consume)
}

private fun File.boundedFields(range: OmpByteRange, keys: Set<String>, perField: Int = 64 * 1024) = buildJsonObject {
    ompMembers(range, keys).forEach { (key, part) -> ompValue(part, perField)?.let { put(key, it) } }
}

private val messageFields = setOf("role", "timestamp", "responseId", "toolCallId", "toolName", "provider", "model",
    "usage", "stopReason", "errorMessage", "content", "images", "details", "isError", "summary")

/** Keep independently small text/control fields even when an image or result body is huge. */
internal fun File.projectOmpMessage(range: OmpByteRange): JsonObject {
    val parts = ompMembers(range, messageFields)
    val values = parts.mapNotNull { (key, part) -> ompValue(part, 64 * 1024)?.let { key to it } }.toMap().toMutableMap()
    val content = parts["content"]
    if (content != null && "content" !in values && ompOpener(content) == '['.code) {
        var budget = 64 * 1024
        var skippedText = false
        val user = (values["role"] as? JsonPrimitive)?.contentOrNull == "user"
        val kept = ArrayList<JsonElement>()
        ompElements(content) { block ->
            if (kept.size < 1024) {
                val value = ompValue(block, budget) as? JsonObject
                if (value != null) budget -= block.length.toInt()
                if (user) {
                    // Don't turn a partial user message into a different admitted prompt.
                    if (value?.string("type") == "text") kept.add(value)
                    else if (value == null && ompOpener(block) == '{'.code &&
                        ompEnvelope(block, setOf("type")).string("type") == "text") skippedText = true
                } else kept.add(value ?: JsonNull)
            } else if (user) skippedText = true
        }
        if (kept.isNotEmpty() && !skippedText) values["content"] = JsonArray(kept)
    }
    return JsonObject(values)
}

private fun File.ompOpener(part: OmpByteRange): Int = RandomAccessFile(this, "r").use { it.seek(part.offset); it.read() }

private fun File.projectToolResult(part: OmpByteRange): JsonElement? = ompValue(part, 64 * 1024)
    ?: if (ompOpener(part) == '{'.code) boundedFields(part, setOf("content", "output", "text", "details", "diff", "isError", "durationMs")) else null

private val responseDataFields = mapOf(
    "get_state" to setOf("model", "thinkingLevel", "sessionName", "sessionFile", "queuedMessages", "todoPhases", "contextUsage", "isStreaming", "isCompacting", "isSettled"),
    "get_session_stats" to setOf("tokens", "cost", "contextUsage"),
    "prompt" to setOf("agentInvoked"),
    "remove_queued_message" to setOf("removed"),
    "abort_and_restore_queue" to setOf("queuedMessages", "restored", "steering", "followUp"),
    "get_available_commands" to setOf("commands"),
    "compact" to setOf("tokensAfter", "firstKeptEntryId"),
)

/** Exceptional frames keep their exact bytes separately; only bounded control fields enter the live reducer. */
internal fun File.projectOmpFrame(range: OmpByteRange): JsonObject {
    val head = ompEnvelope(range)
    val type = head.string("type")
    val rootFields = when (type) {
        "response" -> setOf("data", "error")
        "message_start", "message_update", "message_end" -> setOf("message", "assistantMessageEvent")
        "tool_execution_start", "tool_execution_update", "tool_stream_update", "tool_execution_end" ->
            setOf("args", "intent", "elapsedMs", "result", "partialResult", "update")
        "extension_ui_request" -> setOf("title", "message", "options", "questions", "timeout", "defaultValue", "placeholder")
        "extension_error" -> setOf("extensionPath")
        "prompt_result" -> setOf("error")
        "auto_compaction_end" -> setOf("result", "errorMessage")
        else -> emptySet()
    }
    if (rootFields.isEmpty()) return head
    val parts = ompMembers(range, rootFields)
    val control = buildJsonObject {
        for ((key, part) in parts) {
            val value = when (key) {
                "data" -> responseDataFields[head.string("command")]?.let { boundedFields(part, it, 160 * 1024) }
                "message" -> if (type.startsWith("message_") && ompOpener(part) == '{'.code) projectOmpMessage(part)
                    .takeUnless { it.string("role") == "user" && it["content"] == null }
                else ompValue(part, 64 * 1024)
                "result", "partialResult", "update" -> if (type == "auto_compaction_end")
                    boundedFields(part, setOf("tokensAfter", "firstKeptEntryId")) else projectToolResult(part)
                else -> ompValue(part, 64 * 1024)
            }
            value?.let { put(key, it) }
        }
    }
    return JsonObject(head + control)
}

internal fun InputStream.copyOmpRangeTo(output: java.io.OutputStream, length: Long, buffer: ByteArray = ByteArray(OMP_FILE_BUFFER_BYTES)) {
    var remaining = length
    while (remaining > 0) {
        val count = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (count < 0) throw java.io.EOFException("OMP 暂存记录不完整")
        output.write(buffer, 0, count)
        remaining -= count
    }
}
