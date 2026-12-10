package dev.wawlink.runtime

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Sync directory entries on Android and Unix; Windows NIO does not expose a directory handle. */
fun syncHostDirectory(directory: File) {
    if (File.separatorChar != '\\') FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
}

private fun makeDurableDirectory(directory: File) {
    if (directory.isDirectory) return
    val parent = checkNotNull(directory.parentFile)
    makeDurableDirectory(parent)
    try { Files.createDirectory(directory.toPath()) }
    catch (failure: FileAlreadyExistsException) { if (!directory.isDirectory) throw failure }
    syncHostDirectory(parent)
}

/** Data reaches storage before publication; the parent is synced after the atomic replace. */
fun replaceHostFileDurably(target: File, commitIf: () -> Boolean = { true }, write: (File) -> Unit) {
    val parent = target.absoluteFile.parentFile
    makeDurableDirectory(parent)
    val temporary = Files.createTempFile(parent.toPath(), ".wawlink-", ".tmp")
    try {
        write(temporary.toFile())
        FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }
        if (!commitIf()) return
        Files.move(temporary, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncHostDirectory(parent)
    } finally {
        Files.deleteIfExists(temporary)
    }
}
