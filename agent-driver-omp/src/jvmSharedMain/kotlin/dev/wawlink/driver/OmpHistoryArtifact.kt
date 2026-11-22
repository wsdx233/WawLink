package dev.wawlink.driver

import dev.wawlink.protocol.ArchivedRecordItem
import java.io.File
import java.io.RandomAccessFile
import kotlinx.serialization.json.*

internal enum class OmpHistoryArtifactKind { BRANCH, COMPACTION, DETAIL }

private const val HISTORY_METADATA_BYTES = 96 * 1024
private val nativeEntryFields = setOf("id", "parentId", "type", "messageId", "firstKeptEntryId")
private val nativeMessageFields = setOf("role", "timestamp", "responseId", "toolCallId", "toolName", "isError", "stopReason")

internal fun File.ompNativeEntryMetadata(range: OmpByteRange): JsonObject {
    val head = ompEnvelope(range, nativeEntryFields)
    val message = ompMembers(range, setOf("message"))["message"] ?: return head
    return JsonObject(head + ompEnvelope(message, nativeMessageFields))
}

internal fun File.projectNativeEntry(range: OmpByteRange, metadata: JsonObject): JsonObject {
    val message = ompMembers(range, setOf("message"))["message"] ?: return metadata
    return JsonObject(metadata + ("projection" to projectOmpMessage(message)))
}

private fun JsonObject.identity(key: String): String? {
    val value = getValue(key)
    if (value == JsonNull) return null
    return (value as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() && it.content.length <= 4096 }?.content
        ?: error("原生历史身份字段无效")
}

/** Each payload has at most one bounded parse at a time. Oversized payloads remain byte ranges. */
internal fun readOmpHistoryArtifact(
    file: File, range: OmpByteRange, descriptor: JsonObject, kind: OmpHistoryArtifactKind,
    checkCurrent: () -> Unit = {}, validatePayload: Boolean = true, consume: (JsonObject, OmpByteRange?) -> Unit,
) {
    val count = descriptor["entryCount"]?.jsonPrimitive?.intOrNull ?: error("原生历史未返回条目数")
    val sessionId = requireNotNull(descriptor.identity("sessionId"))
    val leafId = descriptor.identity("leafId")
    val instance = requireNotNull(descriptor.identity("instance"))
    val target = if (kind == OmpHistoryArtifactKind.DETAIL) requireNotNull(descriptor.identity("entryId")) else null
    require(count >= 0 && count.toLong() <= range.length && (target == null || count == 1)) { "原生历史条目数无效" }
    RandomAccessFile(file, "r").use { source ->
        val reader = OmpRecordReader(source.span(range.offset, range.length), inlineLimit = HISTORY_METADATA_BYTES)
        fun line(): OmpRecordReader.Record = checkNotNull(reader.next()?.takeIf { it.terminated && it.byteLength > 0 }) { "原生历史记录不完整" }
        fun metadata(): JsonObject = line().let { check(it.bytes != null) { "原生历史索引行超过上限" }; it.parse() }
        val header = metadata()
        check(header.identity("sessionId") == sessionId && header.identity("leafId") == leafId &&
            header.identity("instance") == instance && header["entryCount"]?.jsonPrimitive?.intOrNull == count) { "原生历史快照身份不匹配" }
        var previous: String? = null
        val ids = hashSetOf<String>()
        repeat(count) {
            checkCurrent()
            val entry = metadata()
            val id = requireNotNull(entry.identity("id"))
            val parent = entry.identity("parentId")
            check(ids.add(id) && requireNotNull(entry.identity("type")).isNotEmpty() &&
                (if (target == null) parent == previous else id == target)) { "原生历史祖先或条目身份不匹配" }
            val payload = if (kind == OmpHistoryArtifactKind.COMPACTION) null else line().let {
                val span = OmpByteRange(range.offset + it.offset, it.byteLength)
                if (validatePayload) {
                    val head = file.ompEnvelope(span, nativeEntryFields)
                    check(head.identity("id") == id && head.identity("parentId") == parent && head.identity("type") == entry.identity("type")) {
                        "原生历史正文身份不匹配"
                    }
                }
                span
            }
            consume(entry, payload)
            previous = id
        }
        check(target != null || previous == leafId) { "原生历史快照叶节点不匹配" }
        check(reader.next() == null) { "原生历史快照包含额外记录" }
    }
}

internal class OmpChildSnapshot private constructor(
    val control: JsonObject,
    private val file: File?,
    private val parts: Map<String, OmpByteRange>,
    private val checkCurrent: () -> Unit,
    private val archive: (OmpByteRange, String) -> ArchivedRecordItem,
) {
    constructor(control: JsonObject) : this(control, null, emptyMap(), {}, { _, _ -> error("快照未归档") })
    val onDisk: Boolean get() = file != null

    fun each(key: String, consume: (JsonObject, ArchivedRecordItem?) -> Unit) {
        if (file == null) {
            (control[key] as? JsonArray).orEmpty().forEach { consume(it.jsonObject, null) }
            return
        }
        parts[key]?.let { records -> file.ompElements(records) { span ->
            checkCurrent()
            val record = file.ompValue(span) as? JsonObject
            if (record != null) consume(record, null)
            else when (key) {
                "entries" -> consume(file.projectNativeEntry(span, file.ompNativeEntryMetadata(span)), archive(span, "子代理历史原始记录"))
                "events" -> consume(file.projectOmpFrame(span), archive(span, "子代理原始事件"))
                else -> error("子代理操作数据超过可用上限：$key")
            }
        } }
    }

    fun objects(key: String): List<JsonObject> = buildList { each(key) { record, _ -> add(record) } }

    companion object {
        fun open(file: File, descriptor: JsonObject, checkCurrent: () -> Unit,
                 archive: (OmpByteRange, String) -> ArchivedRecordItem): OmpChildSnapshot {
            val fields = setOf("instance", "instanceKey", "sessionId", "cursor", "reset", "leafId", "isRunning",
                "workspace", "providerId", "modelId", "thinking", "availableThinkingLevels", "error")
            val parts = file.ompMembers(OmpByteRange(0, file.length()), fields + setOf("entries", "events", "requests", "queue", "availableModels"))
            val control = buildJsonObject {
                for (key in fields) parts[key]?.let { part ->
                    put(key, checkNotNull(file.ompValue(part, 64 * 1024)) { "子代理快照字段过大：$key" })
                }
            }
            check(listOf("instance", "instanceKey", "sessionId", "cursor").all { control.getValue(it) == descriptor.getValue(it) }) {
                "子代理快照身份不匹配"
            }
            return OmpChildSnapshot(control, file, parts, checkCurrent, archive)
        }
    }
}
