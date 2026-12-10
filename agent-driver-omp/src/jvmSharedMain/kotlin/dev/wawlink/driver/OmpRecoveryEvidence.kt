package dev.wawlink.driver

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.FilterReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal suspend fun hasRecoveredUserMessage(events: File, payloads: File): Boolean = withContext(Dispatchers.IO) {
    val context = currentCoroutineContext()
    val checkActive = { context.ensureActive() }
    if (!Files.isRegularFile(events.toPath(), NOFOLLOW_LINKS)) return@withContext false
    events.inputStream().use { input ->
        val reader = OmpRecordReader(input.checking(checkActive), inlineLimit = 64 * 1024)
        while (true) {
            checkActive()
            val record = reader.next() ?: break
            if (record.isBlank()) continue
            val evidence = readableFrame {
                val bytes = record.bytes
                if (bytes != null) ByteArrayInputStream(bytes, 0, record.byteLength.toInt()).decode { journalFrame() }
                else events.decode(OmpByteRange(record.offset, record.byteLength), checkActive) { journalFrame() }
            }
            when (evidence) {
                JournalEvidence.User -> return@withContext true
                is JournalEvidence.Payload -> {
                    if (!Files.isRegularFile(payloads.toPath(), NOFOLLOW_LINKS)) continue
                    val found = readableFrame {
                        val artifact = evidence.artifact
                        if (artifact == null) {
                            payloads.decode(evidence.range, checkActive) { journalFrame(local = false) } == JournalEvidence.User
                        } else {
                            var user = false
                            readOmpHistoryArtifact(payloads, evidence.range, artifact.descriptor, artifact.kind, checkActive) { metadata, part ->
                                if (!user) user = if (part != null) payloads.decode(part, checkActive) { nativeRecord() } == NativeRecord.USER
                                else metadata.string("type") == "message" && metadata.string("role") == "user"
                            }
                            user
                        }
                    }
                    if (found == true) return@withContext true
                }
                null -> Unit
            }
        }
        false
    }
}

private val managedSessionKey = Regex("[0-9a-f]{64}")
private fun nativeFileName(name: String) = name.length > ".jsonl".length && name.endsWith(".jsonl") && '/' !in name && '\u0000' !in name

internal suspend fun OmpFileSession.hasNativeRecoveryEvidence(directory: String, boundPath: String?): Boolean {
    val prefix = "$agentDirectory/wawlink/sessions/"
    if (!directory.startsWith(prefix) || !managedSessionKey.matches(directory.substring(prefix.length))) return false
    val boundName = if (boundPath != null) {
        val parent = "$directory/"
        if (!boundPath.startsWith(parent)) return false
        boundPath.substring(parent.length).takeIf(::nativeFileName) ?: return false
    } else null
    return try {
        val name = boundName ?: run {
            if (stat(directory)?.directory != true) return false
            list(directory).asSequence().filter { it.regular && nativeFileName(it.name) }.maxByOrNull { it.modified }?.name ?: return false
        }
        hasNativeUserInFile("$directory/$name")
    } catch (failure: OmpGuestFileException) {
        when (failure.code) {
            "ENOENT", "ENOTDIR", "EISDIR", "ELOOP", "EINVAL", "EPERM" -> false
            else -> throw failure
        }
    }
}

// Keep the file worker's captured identity and let the bounded pipe apply backpressure.
// The parser has its own IO view so a blocked reader never takes a slot from the worker.
private val recoveryReaders = Dispatchers.IO.limitedParallelism(16)

private suspend fun OmpFileSession.hasNativeUserInFile(path: String): Boolean = coroutineScope {
    val context = currentCoroutineContext()
    val pipe = Pipe.open()
    pipe.sink().use { sink ->
        pipe.source().use { source ->
            val producer = launch(Dispatchers.IO) {
                try {
                    copyTo(path, Channels.newOutputStream(sink), singleLink = true)
                    sink.close()
                } catch (failure: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw failure
                }
            }
            try {
                runInterruptible(recoveryReaders) {
                    val records = RecoveryLines(Channels.newInputStream(source).checking { context.ensureActive() })
                    if (!records.next() || readableFrame { records.decode { nativeRecord() } } != NativeRecord.HEADER) false
                    else {
                        var user = false
                        while (!user && records.next()) user = readableFrame { records.decode { nativeRecord() } } == NativeRecord.USER
                        user
                    }
                }
            } finally {
                producer.cancel()
            }
        }
    }
}

private fun InputStream.checking(checkActive: () -> Unit) = object : FilterInputStream(this) {
    override fun read(): Int { checkActive(); return super.read() }
    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        checkActive()
        return super.read(bytes, offset, count)
    }
}

/** A JSON reader sees EOF at each newline, including after an unterminated final record. */
private class RecoveryLines(private val input: InputStream) : InputStream() {
    private val buffer = ByteArray(OMP_FILE_BUFFER_BYTES)
    private var cursor = 0
    private var end = 0
    private var batch = 0
    private var lineEnded = true

    fun next(): Boolean {
        while (hasBytes()) cursor = end
        while (batch >= 0) {
            lineEnded = false
            locateEnd()
            while (hasBytes()) {
                while (cursor < end && when (buffer[cursor].toInt()) { 9, 13, 32 -> true; else -> false }) cursor++
                if (cursor < end) return true
            }
        }
        return false
    }

    private fun locateEnd() {
        end = cursor
        while (end < batch && buffer[end] != '\n'.code.toByte()) end++
    }

    private fun hasBytes(): Boolean {
        if (lineEnded) return false
        if (cursor == end && cursor == batch) {
            batch = input.read(buffer)
            cursor = 0
            locateEnd()
        }
        if (cursor < end) return true
        if (cursor < batch) cursor++
        lineEnded = true
        return false
    }

    override fun read(): Int = if (hasBytes()) buffer[cursor++].toInt() and 255 else -1
    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        if (!hasBytes()) return -1
        val length = minOf(count, end - cursor)
        buffer.copyInto(bytes, offset, cursor, cursor + length)
        cursor += length
        return length
    }
}

private inline fun <T> readableFrame(read: () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: IOException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: IllegalStateException) {
    null
} catch (_: NoSuchElementException) {
    null
}

private inline fun <T> File.decode(range: OmpByteRange, noinline checkActive: () -> Unit, read: ProofJson.() -> T): T =
    RandomAccessFile(this, "r").use { it.span(range.offset, range.length).checking(checkActive).decode(read) }

private inline fun <T> InputStream.decode(read: ProofJson.() -> T): T {
    val source = ProofTokens(this)
    return JsonReader(source).use { reader ->
        reader.strictness = Strictness.STRICT
        val evidence = ProofJson(reader, source).read()
        check(reader.peek() == JsonToken.END_DOCUMENT)
        evidence
    }
}

/** Only bounded field names and discriminator/identity strings are read into memory. */
private class ProofTokens(input: InputStream) : FilterReader(InputStreamReader(input, ompUtf8())) {
    private var budget = -1
    fun <T> token(read: () -> T): T {
        budget = 4096
        return try { read() } finally { budget = -1 }
    }
    override fun read(chars: CharArray, offset: Int, length: Int): Int {
        if (budget < 0) return super.read(chars, offset, length)
        check(budget > 0)
        return super.read(chars, offset, minOf(length, budget)).also { if (it > 0) budget -= it }
    }
}

private enum class NativeRecord { HEADER, USER, OTHER }

private sealed interface JournalEvidence {
    data object User : JournalEvidence
    data class Payload(val range: OmpByteRange, val artifact: Artifact? = null) : JournalEvidence
    data class Artifact(val kind: OmpHistoryArtifactKind, val descriptor: JsonObject)
}

private class ProofJson(private val reader: JsonReader, private val source: ProofTokens) {
    private inline fun members(read: (String) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) { reader.skipValue(); return }
        reader.beginObject()
        while (reader.hasNext()) read(source.token { reader.nextName() })
        reader.endObject()
    }

    private fun string(): String? = if (reader.peek() == JsonToken.STRING) source.token { reader.nextString() }
        else { reader.skipValue(); null }

    private fun number(): Long? = if (reader.peek() == JsonToken.NUMBER) source.token { reader.nextString() }.toLongOrNull()
        else { reader.skipValue(); null }

    private inline fun any(read: () -> Boolean): Boolean {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) { reader.skipValue(); return false }
        reader.beginArray()
        var found = false
        while (reader.hasNext()) if (found) reader.skipValue() else found = read()
        reader.endArray()
        return found
    }

    private fun userMessage(): Boolean {
        var user = false
        var content = false
        members { name ->
            when (name) {
                "role" -> user = string() == "user"
                "content" -> {
                    val token = reader.peek()
                    content = token == JsonToken.STRING || token == JsonToken.BEGIN_ARRAY
                    reader.skipValue()
                }
                else -> reader.skipValue()
            }
        }
        return user && content
    }

    fun nativeRecord(): NativeRecord {
        var type: String? = null
        var identity = false
        var user = false
        members { name ->
            when (name) {
                "type" -> type = string()
                "id" -> identity = string()?.isNotBlank() == true
                "message" -> user = userMessage()
                else -> reader.skipValue()
            }
        }
        return when {
            identity && type == "session" -> NativeRecord.HEADER
            identity && type == "message" && user -> NativeRecord.USER
            else -> NativeRecord.OTHER
        }
    }

    fun journalFrame(local: Boolean = true): JournalEvidence? {
        var type: String? = null
        var action: String? = null
        var command: String? = null
        var failed = false
        var user = false
        var messages = false
        var entries = false
        var snapshotMessages = false
        var snapshotEntries = false
        var kind: String? = null
        var offset: Long? = null
        var length: Long? = null
        var descriptor: JsonObject? = null
        members { name ->
            when (name) {
                "type" -> type = string()
                "action" -> action = string()
                "command" -> command = string()
                "success" -> failed = if (reader.peek() == JsonToken.BOOLEAN) !reader.nextBoolean() else { reader.skipValue(); false }
                "message" -> user = userMessage()
                "messages" -> messages = any(::userMessage)
                "entries" -> entries = any { nativeRecord() == NativeRecord.USER }
                "data" -> {
                    snapshotMessages = false
                    snapshotEntries = false
                    members { key ->
                        when (key) {
                            "messages" -> snapshotMessages = any(::userMessage)
                            "entries" -> snapshotEntries = any { nativeRecord() == NativeRecord.USER }
                            else -> reader.skipValue()
                        }
                    }
                }
                "offset" -> offset = number()
                "byteLength" -> length = number()
                "kind" -> kind = string()
                "descriptor" -> descriptor = buildJsonObject {
                    members { key ->
                        when (key) {
                            "sessionId", "leafId", "instance" -> put(key, JsonPrimitive(string()))
                            "entryCount" -> put(key, JsonPrimitive(number()))
                            else -> reader.skipValue()
                        }
                    }
                }
                else -> reader.skipValue()
            }
        }
        val direct = when (type) {
            "message_start", "message_update", "message_end" -> user
            "agent_end" -> messages
            "response" -> !failed && when (command) {
                "get_messages", "get_messages_page", "get_branch_messages" -> snapshotMessages
                "get_entries" -> snapshotEntries
                else -> false
            }
            "wawlink_local" -> local && action == "native_branch" && entries
            else -> false
        }
        if (direct) return JournalEvidence.User
        if (!local || type != "wawlink_local") return null
        val range = OmpByteRange(offset?.takeIf { it >= 0 } ?: return null, length?.takeIf { it > 0 } ?: return null)
        return when (action) {
            "archived_frame" -> JournalEvidence.Payload(range)
            "native_artifact" -> {
                val artifactKind = when (kind) {
                    "BRANCH" -> OmpHistoryArtifactKind.BRANCH
                    "COMPACTION" -> OmpHistoryArtifactKind.COMPACTION
                    else -> return null
                }
                descriptor?.let { JournalEvidence.Payload(range, JournalEvidence.Artifact(artifactKind, it)) }
            }
            else -> null
        }
    }
}
