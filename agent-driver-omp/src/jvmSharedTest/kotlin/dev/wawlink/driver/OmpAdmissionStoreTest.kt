package dev.wawlink.driver

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OmpAdmissionStoreTest {
    @Test fun restoresPendingAndAcceptedCheckpointsAfterReopen() = withDataDir { directory ->
        val pending = OmpAdmission("session/one", "fixture", "/workspace", "会话 😀", 42, OmpAdmissionStage.PENDING, "prompt-1")
        OmpAdmissionStore(directory).write(pending)

        val reopened = OmpAdmissionStore(directory)
        assertEquals(pending, reopened.scan().single().getOrThrow())
        val accepted = pending.copy(updatedAt = 43, stage = OmpAdmissionStage.ACCEPTED, promptId = null)
        reopened.write(accepted)
        assertEquals(accepted, OmpAdmissionStore(directory).read(pending.id))
    }

    @Test fun staleClearDoesNotRemoveNewPendingOrAcceptedCheckpoint() = withDataDir { directory ->
        val store = OmpAdmissionStore(directory)
        val pending = OmpAdmission("session", "fixture", "/workspace", "会话", 42, OmpAdmissionStage.PENDING, "prompt-1")
        store.write(pending)
        val newer = pending.copy(updatedAt = 43, promptId = "prompt-2")
        store.write(newer)
        assertFalse(OmpAdmissionStore(directory).clearPending(pending.id, "prompt-1"))
        assertEquals(newer, store.read(pending.id))
        assertTrue(store.clearPending(pending.id, "prompt-2"))
        assertNull(OmpAdmissionStore(directory).read(pending.id))

        store.write(newer)
        val accepted = newer.copy(updatedAt = 44, stage = OmpAdmissionStage.ACCEPTED)
        store.write(accepted)
        assertFalse(store.clearPending(pending.id, "prompt-2"))
        assertEquals(accepted, store.write(newer.copy(updatedAt = 45, promptId = "prompt-3")))
        assertEquals(accepted, OmpAdmissionStore(directory).read(pending.id))
    }

    @Test fun deletedCheckpointCannotBeReplacedAfterReopen() = withDataDir { directory ->
        val deleted = OmpAdmission("session", "fixture", "/workspace", "已删除", 42, OmpAdmissionStage.DELETED)
        OmpAdmissionStore(directory).write(deleted)
        val reopened = OmpAdmissionStore(directory)
        assertEquals(deleted, reopened.write(deleted.copy(updatedAt = 43)))
        assertEquals(deleted, reopened.write(deleted.copy(updatedAt = 44, stage = OmpAdmissionStage.ACCEPTED)))
        assertEquals(deleted, OmpAdmissionStore(directory).scan().single().getOrThrow())
    }

    @Test fun invalidRowsAreReportedWithoutDisclosureOrReplacement() = withDataDir { directory ->
        val store = OmpAdmissionStore(directory)
        val valid = OmpAdmission("valid", "fixture", "/workspace", "会话", 42, OmpAdmissionStage.ACCEPTED)
        store.write(valid)
        val corrupt = row(directory, "corrupt")
        val unrelated = row(directory, "unrelated")
        val secret = "private-response-credential"
        corrupt.writeText("{\"title\":\"$secret\"")
        row(directory, valid.id).copyTo(unrelated)
        val original = corrupt.readBytes()
        val misplaced = unrelated.readBytes()
        File(corrupt.parentFile, ".wawlink-interrupted.tmp").writeText(secret)

        val rows = store.scan()
        assertEquals(listOf(valid), rows.mapNotNull { it.getOrNull() })
        val failures = rows.mapNotNull { it.exceptionOrNull() }
        assertEquals(2, failures.size)
        assertFalse(failures.any { secret in it.stackTraceToString() })
        assertFailsWith<IllegalArgumentException> { store.write(valid.copy(id = "corrupt")) }
        assertFailsWith<IllegalArgumentException> { store.write(valid.copy(id = "unrelated")) }
        assertContentEquals(original, corrupt.readBytes())
        assertContentEquals(misplaced, unrelated.readBytes())
    }

    @Test fun missingOrBlankPendingPromptIdDoesNotPublishCheckpoint() = withDataDir { directory ->
        val store = OmpAdmissionStore(directory)
        val pending = OmpAdmission("session", "fixture", "/workspace", "会话", 42, OmpAdmissionStage.PENDING)
        assertFailsWith<IllegalArgumentException> { store.write(pending) }
        assertFailsWith<IllegalArgumentException> { store.write(pending.copy(promptId = "  ")) }
        assertNull(OmpAdmissionStore(directory).read(pending.id))
    }

    private fun row(directory: File, id: String) = File(directory, "omp-admissions/${safeId(id)}.json")

    private fun withDataDir(test: (File) -> Unit) {
        val directory = Files.createTempDirectory("omp-admission-test-").toFile()
        try {
            test(directory)
        } finally {
            directory.deleteRecursively()
        }
    }
}
