package dev.wawlink.driver

import java.io.File
import java.io.Writer
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OmpRecoveryEvidenceTest {
    @Test fun journalIgnoresOptimisticSubmissionsAndOnlyReadsCompleteNativeProof() = runBlocking<Unit> {
        withJournal { events, payloads ->
            val nonProof = """{"type":"wawlink_local","action":"user","localId":"pending","text":"draft"}
{"type":"response","command":"get_messages","success":false,"data":{"messages":[{"role":"user","content":"ignored"}]}}
{"type":"message_end","message":{"role":"user"}}
{"type":"message_start","message":{"role":"user","content":"broken"}
"""
            events.writeText(nonProof)
            assertFalse(hasRecoveredUserMessage(events, payloads))

            val snapshot = """{"type":"response","command":"get_branch_messages","success":true,"data":{"messages":[{"role":"user","content":"admitted"}]}}"""
            events.appendText(snapshot) // A complete record need not have a final newline.
            assertTrue(hasRecoveredUserMessage(events, payloads))

            val damaged = "$nonProof$snapshot\n{\"type\":\"agent_end\""
            events.writeText(damaged)
            assertTrue(hasRecoveredUserMessage(events, payloads))
            assertEquals(damaged, events.readText())
        }
    }

    @Test fun oversizedNativeFramesCountInTheJournalAndBehindDurableRanges() = runBlocking<Unit> {
        withJournal { events, payloads ->
            events.bufferedWriter().use { output ->
                output.write("{\"type\":\"agent_end\",\"messages\":[{\"content\":\"")
                output.writeLargeContent()
                output.write("\",\"role\":\"user\"}]}")
            }
            assertTrue(hasRecoveredUserMessage(events, payloads))

            events.copyTo(payloads)
            val length = payloads.length()
            fun reference(byteLength: Long) = """{"type":"wawlink_local","action":"archived_frame","offset":0,"byteLength":$byteLength,"frame":{"type":"agent_end"}}"""
            events.writeText(reference(length + 1))
            assertFalse(hasRecoveredUserMessage(events, payloads))
            events.writeText(reference(length))
            assertTrue(hasRecoveredUserMessage(events, payloads))
        }
    }

    @Test fun nativeArtifactsCountOnlyWhenTheirIdentityAndRangeMatch() = runBlocking<Unit> {
        withJournal { events, payloads ->
            val descriptor = """{"sessionId":"session","leafId":"entry","instance":"process","entryCount":1}"""
            val oldBytes = "unused previous archive\n"
            val metadata = """{"type":"message","id":"entry","parentId":null,"role":"user"}"""
            val body = """{"type":"message","id":"entry","parentId":null,"message":{"role":"user","content":[{"type":"text","text":"admitted"}]}}"""
            val artifact = "$descriptor\n$metadata\n$body\n"
            payloads.writeText(oldBytes + artifact)
            fun reference(descriptor: String, kind: String, length: Int) = """{"type":"wawlink_local","action":"native_artifact","kind":"$kind","descriptor":$descriptor,"offset":${oldBytes.length},"byteLength":$length}"""
            events.writeText(reference(descriptor.replace("process", "another"), "BRANCH", artifact.length))
            assertFalse(hasRecoveredUserMessage(events, payloads))
            events.writeText(reference(descriptor, "BRANCH", artifact.length))
            assertTrue(hasRecoveredUserMessage(events, payloads))

            val compaction = "$descriptor\n$metadata\n"
            payloads.writeText(oldBytes + compaction)
            events.writeText(reference(descriptor, "COMPACTION", compaction.length))
            assertTrue(hasRecoveredUserMessage(events, payloads))
        }
    }

    @Test fun guestProofUsesOnlyTheBoundOrNewestOfficialFile() = runBlocking<Unit> {
        TestOmpGuestFiles().use { fixture ->
            val relative = "wawlink/sessions/${"0".repeat(64)}"
            val host = File(fixture.directory, relative).apply { mkdirs() }
            val guest = "${fixture.guestDirectory}/$relative"
            val session = fixture.files.session(runningOnly = true)
            val admitted = File(host, "admitted.jsonl").apply {
                bufferedWriter().use { output ->
                    output.write("$header\n")
                    output.write("{\"type\":\"message\",\"id\":\"entry\",\"parentId\":null,\"message\":{\"role\":\"user\",\"content\":\"")
                    output.writeLargeContent()
                    output.write("\"}}\n{\"type\":")
                }
            }
            val newest = File(host, "newer.jsonl").apply {
                writeText("$header\n" + """{"type":"message","id":"assistant","parentId":null,"message":{"role":"assistant","content":"not a user message"}}""")
            }
            Files.setLastModifiedTime(admitted.toPath(), FileTime.fromMillis(1_000))
            Files.setLastModifiedTime(newest.toPath(), FileTime.fromMillis(2_000))

            assertFalse(session.hasNativeRecoveryEvidence(guest, null))
            assertTrue(session.hasNativeRecoveryEvidence(guest, "$guest/${admitted.name}"))
            assertFalse(session.hasNativeRecoveryEvidence(guest, "$guest/../${admitted.name}"))
            val link = Files.createSymbolicLink(File(host, "linked.jsonl").toPath(), admitted.toPath().fileName)
            assertFalse(session.hasNativeRecoveryEvidence(guest, "$guest/${link.fileName}"))
            val alias = Files.createLink(File(host, "hardlinked.jsonl").toPath(), admitted.toPath())
            assertFalse(session.hasNativeRecoveryEvidence(guest, "$guest/${alias.fileName}"))
            Files.delete(alias)
            val orphan = File(host, "no-header.jsonl").apply {
                writeText("""{"type":"message","id":"entry","message":{"role":"user","content":"not a session"}}""")
            }
            assertFalse(session.hasNativeRecoveryEvidence(guest, "$guest/${orphan.name}"))
            orphan.delete()
            assertFalse(session.hasNativeRecoveryEvidence(fixture.guestDirectory, "$guest/${admitted.name}"))

            Files.setLastModifiedTime(admitted.toPath(), FileTime.fromMillis(3_000))
            assertTrue(session.hasNativeRecoveryEvidence(guest, null))
            fixture.stop()
            fixture.restart()
            assertFailsWith<OmpProcessStoppedException> { session.hasNativeRecoveryEvidence(guest, "$guest/${admitted.name}") }
            assertEquals(0, fixture.starts)
        }
    }

    private suspend fun withJournal(body: suspend (File, File) -> Unit) {
        val directory = Files.createTempDirectory("omp-recovery-evidence").toFile()
        try { body(File(directory, "events.jsonl"), File(directory, "payloads")) }
        finally { directory.deleteRecursively() }
    }

    private fun Writer.writeLargeContent() {
        val block = "x".repeat(16 * 1024)
        repeat(OMP_INLINE_RECORD_BYTES / block.length + 1) { write(block) }
    }

    private companion object {
        const val header = """{"type":"session","id":"native"}"""
    }
}
