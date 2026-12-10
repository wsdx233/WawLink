package dev.wawlink.driver

import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import kotlinx.serialization.json.JsonObject
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import dev.wawlink.runtime.syncHostDirectory

/** Adjacent private files: JSONL control history and immutable byte ranges referenced by it. */
internal class OmpSessionJournal(val events: File, val payloads: File) {
    private var prepared = false

    fun append(frame: JsonObject) {
        append(events, prepareJournal = true) { writeOmpJournalRecord(it, frame) }
    }

    fun sync() {
        if (payloads.isFile) FileChannel.open(payloads.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
        FileChannel.open(events.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
        syncHostDirectory(events.parentFile)
    }

    fun archive(source: File, range: OmpByteRange): OmpByteRange {
        val offset = append(payloads, prepareJournal = false) { output ->
            RandomAccessFile(source, "r").use { it.span(range.offset, range.length).copyOmpRangeTo(output, range.length) }
        }
        return OmpByteRange(offset, range.length)
    }

    fun temporary(): File {
        val directory = File(events.parentFile, "incoming")
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "无法创建 OMP 暂存目录" }
        return File.createTempFile("omp-", ".tmp", directory)
    }

    /** All writers are serialized by the owning session. Never append onto a partial old record. */
    private fun append(file: File, prepareJournal: Boolean, write: (OutputStream) -> Unit): Long {
        check(file.parentFile.isDirectory || file.parentFile.mkdirs() || file.parentFile.isDirectory) { "无法创建 OMP 日志目录" }
        return RandomAccessFile(file, "rw").use { output ->
            val end = output.length()
            if (prepareJournal && !prepared && end > 0) {
                output.seek(end - 1)
                if (output.read() != '\n'.code) output.write('\n'.code)
            }
            if (prepareJournal) prepared = true
            val start = output.length()
            output.seek(start)
            try {
                write(object : OutputStream() {
                    override fun write(byte: Int) = output.write(byte)
                    override fun write(bytes: ByteArray, offset: Int, length: Int) = output.write(bytes, offset, length)
                })
                start
            } catch (failure: Exception) {
                try { output.setLength(start) } catch (rollback: Exception) {
                    if (prepareJournal) prepared = false
                    failure.addSuppressed(rollback)
                }
                throw failure
            }
        }
    }
}
