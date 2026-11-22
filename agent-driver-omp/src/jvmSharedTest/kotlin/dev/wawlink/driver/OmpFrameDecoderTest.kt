package dev.wawlink.driver

import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.serialization.json.*

class OmpFrameDecoderTest {
    @Test
    fun ordinaryFramesAreNotTransformed() {
        val input = buildJsonObject { put("type", "agent_start") }
        val bytes = input.toString().toByteArray().size
        OmpFrameDecoder { error("ordinary RPC frame must not spool") }.use { decoder ->
            assertEquals(input, assertIs<OmpIncomingFrame.Inline>(decoder.push(input, bytes)).value)
        }
    }

    @Test
    fun protocolTwoPreservesOversizedUtf8AcrossByteBoundaries() {
        val text = "思考与文本".repeat(160_000)
        val expected = buildJsonObject { put("type", "command_output"); put("text", text) }
        val bytes = expected.toString().toByteArray(Charsets.UTF_8)
        val chunks = (bytes.indices step 262_144).map { start -> bytes.copyOfRange(start, minOf(start + 262_144, bytes.size)) }
        val directory = Files.createTempDirectory("wawlink-rpc-").toFile()
        try {
            OmpFrameDecoder { Files.createTempFile(directory.toPath(), "rpc-", ".tmp").toFile() }.use { decoder ->
                chunks.forEachIndexed { index, chunk ->
                    val actual = decoder.push(chunk("one", index, chunks.size, bytes.size, chunk), 0)
                    if (index == chunks.lastIndex) assertIs<OmpIncomingFrame.OnDisk>(actual).use { record ->
                        assertContentEquals(bytes, record.file.readBytes())
                    } else assertNull(actual)
                }
            }
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun outOfOrderOrInterruptedChunksFailClosed() {
        OmpFrameDecoder { error("small split RPC frame must not spool") }.use { decoder ->
            assertNull(decoder.push(chunk("one", 0, 4, 1_048_576, ByteArray(262_144)), 0))
            assertFailsWith<IllegalArgumentException> { decoder.push(chunk("one", 2, 4, 1_048_576, ByteArray(262_144)), 0) }
            assertFailsWith<IllegalStateException> { decoder.push(buildJsonObject { put("type", "agent_end") }, 0) }
        }
    }

    @Test
    fun declaredTransportCeilingAndBase64AreValidated() {
        assertFailsWith<IllegalArgumentException> {
            OmpFrameDecoder { error("oversized declaration must not open a file") }.use {
                it.push(chunk("too-large", 0, 257, 67_108_865, ByteArray(1)), 0)
            }
        }
        val invalid = buildJsonObject {
            put("type", "rpc_chunk"); put("chunkId", "invalid"); put("index", 0)
            put("count", 4); put("byteLength", 1_048_576); put("data", "not base64!")
        }
        assertFailsWith<IllegalArgumentException> {
            OmpFrameDecoder { error("invalid base64 must not open a file") }.use { it.push(invalid, 0) }
        }
    }

    private fun chunk(id: String, index: Int, count: Int, length: Int, payload: ByteArray) = buildJsonObject {
        put("type", "rpc_chunk"); put("chunkId", id); put("index", index)
        put("count", count); put("byteLength", length)
        put("data", Base64.getEncoder().encodeToString(payload))
    }
}
