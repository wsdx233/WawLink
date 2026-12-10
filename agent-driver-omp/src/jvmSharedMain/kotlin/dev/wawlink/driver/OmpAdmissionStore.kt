package dev.wawlink.driver

import dev.wawlink.runtime.replaceHostFileDurably
import dev.wawlink.runtime.syncHostDirectory
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal enum class OmpAdmissionStage { PENDING, ACCEPTED, DELETED }

internal data class OmpAdmission(
    val id: String,
    val containerId: String,
    val workspace: String,
    val title: String,
    val updatedAt: Long,
    val stage: OmpAdmissionStage,
    val promptId: String? = null,
)

/** Host-only checkpoints, independent of session controllers and conversation files. */
internal class OmpAdmissionStore(dataDir: File) {
    private val directory = dataDir.toPath().resolve("omp-admissions")

    fun read(id: String): OmpAdmission? = synchronized(lock) {
        access { if (directoryExists()) readRow(directory.resolve(fileName(id)), id) else null }
    }

    fun scan(): List<Result<OmpAdmission>> = synchronized(lock) {
        val rows = mutableListOf<Result<OmpAdmission>>()
        try {
            access {
                if (directoryExists()) {
                    Files.newDirectoryStream(directory, "*.json").use { files ->
                        for (path in files) rows += scanRow(path)
                    }
                }
            }
        } catch (failure: IOException) {
            rows += Result.failure(failure)
        } catch (_: DirectoryIteratorException) {
            rows += Result.failure(accessFailure())
        }
        rows
    }

    fun write(record: OmpAdmission): OmpAdmission = synchronized(lock) {
        validate(record)
        access {
            val path = directory.resolve(fileName(record.id))
            val current = if (directoryExists()) readRow(path, record.id) else null
            when {
                current?.stage == OmpAdmissionStage.DELETED -> current
                current?.stage == OmpAdmissionStage.ACCEPTED && record.stage == OmpAdmissionStage.PENDING -> current
                else -> {
                    val json = buildJsonObject {
                        put("id", record.id)
                        put("containerId", record.containerId)
                        put("workspace", record.workspace)
                        put("title", record.title)
                        put("updatedAt", record.updatedAt)
                        put("stage", record.stage.name)
                        record.promptId?.let { put("promptId", it) }
                    }
                    replaceHostFileDurably(path.toFile()) { it.writeText(json.toString()) }
                    record
                }
            }
        }
    }

    fun clearPending(id: String, promptId: String): Boolean = synchronized(lock) {
        access {
            if (!directoryExists()) return@access false
            val path = directory.resolve(fileName(id))
            val current = readRow(path, id)
            if (current?.stage != OmpAdmissionStage.PENDING || current.promptId != promptId) return@access false
            if (!Files.deleteIfExists(path)) return@access false
            syncHostDirectory(directory.toFile())
            true
        }
    }

    private fun directoryExists(): Boolean {
        val attributes = attributes(directory) ?: return false
        if (!attributes.isDirectory) throw accessFailure()
        return true
    }

    private fun scanRow(path: Path): Result<OmpAdmission> = try {
        if (!hashedFileName.matches(path.fileName.toString())) invalidRow()
        Result.success(access { readRow(path) ?: invalidRow() })
    } catch (failure: IllegalArgumentException) {
        Result.failure(failure)
    } catch (failure: IOException) {
        Result.failure(failure)
    }

    private fun readRow(path: Path, expectedId: String? = null): OmpAdmission? {
        val attributes = attributes(path) ?: return null
        if (!attributes.isRegularFile) invalidRow()
        val json = try {
            Json.parseToJsonElement(Files.newBufferedReader(path).use { it.readText() }) as? JsonObject ?: invalidRow()
        } catch (_: SerializationException) {
            // A parser exception can contain the input, including titles or unrelated file contents.
            invalidRow()
        }
        if (json.keys.any { it !in fields }) invalidRow()
        val id = json.string("id")
        if (expectedId != null) {
            if (id != expectedId) invalidRow()
        } else if (path.fileName.toString() != fileName(id)) {
            invalidRow()
        }
        val stageName = json.string("stage")
        val stage = OmpAdmissionStage.entries.firstOrNull { it.name == stageName } ?: invalidRow()
        val updatedAt = (json["updatedAt"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: invalidRow()
        val promptId = when (val value = json["promptId"]) {
            null, JsonNull -> null
            is JsonPrimitive -> if (value.isString) value.content else invalidRow()
            else -> invalidRow()
        }
        return OmpAdmission(id, json.string("containerId"), json.string("workspace"), json.string("title"), updatedAt, stage, promptId)
            .also(::validate)
    }

    private companion object {
        // A reopened pool in the same process must use the same transition lock.
        val lock = Any()
        val hashedFileName = Regex("[0-9a-f]{64}\\.json")
        val fields = setOf("id", "containerId", "workspace", "title", "updatedAt", "stage", "promptId")

        fun fileName(id: String) = "${safeId(id)}.json"

        fun attributes(path: Path): BasicFileAttributes? = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }

        fun JsonObject.string(name: String): String =
            (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalidRow()

        fun validate(record: OmpAdmission) {
            if (record.id.isBlank() || (record.stage == OmpAdmissionStage.PENDING && record.promptId.isNullOrBlank())) invalidRow()
        }

        fun invalidRow(): Nothing = throw IllegalArgumentException("OMP 会话入册记录无效")
        fun accessFailure() = IOException("无法访问 OMP 会话入册存储")

        inline fun <T> access(block: () -> T): T = try {
            block()
        } catch (_: IOException) {
            throw accessFailure()
        } catch (_: SecurityException) {
            throw accessFailure()
        }
    }
}
