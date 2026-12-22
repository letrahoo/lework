package dev.lework

import dev.lework.platform.FilePickOutcome
import dev.lework.platform.MAX_ATTACHED_FILE_BYTES
import dev.lework.platform.PickedFilePayload
import dev.lework.protocol.ProtocolJson
import dev.lework.store.ConsoleStore
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FilePickMimeAndOutcomeTest {

    @Test
    fun decodesSwiftEncodedOutcomeJsonAndInfersMimeWhenOctetStream() = runTest {
        // Exact JSON structure produced by iOS `PickedFileStaging.EncodedOutcome` (omitting nil thumbnailBase64).
        val swiftJson = """
            {
              "files": [
                {
                  "fileName": "architecture-notes.md",
                  "mimeType": "application/octet-stream",
                  "dataBase64": "IyBOb3Rlcw==",
                  "sizeBytes": 7,
                  "isImage": false
                },
                {
                  "fileName": "config.yaml",
                  "mimeType": "",
                  "dataBase64": "a2V5OiB2YWw=",
                  "sizeBytes": 8,
                  "isImage": false
                }
              ],
              "skippedOversizedCount": 0,
              "skippedUnreadableCount": 0
            }
        """.trimIndent()

        val decoded = ProtocolJson.decodeFromString(FilePickOutcome.serializer(), swiftJson)
        assertEquals(2, decoded.files.size)

        val store = ConsoleStore(backgroundScope, FakeHubTransport())
        store.applyPickedFileOutcome(decoded)

        val attached = store.state.value.composerAttachedFiles
        assertEquals(2, attached.size)
        assertEquals("architecture-notes.md", attached[0].fileName)
        assertEquals("text/markdown", attached[0].mimeType)
        assertEquals("config.yaml", attached[1].fileName)
        assertEquals("application/yaml", attached[1].mimeType)
        assertEquals(null, store.state.value.promptErrorText)
    }

    @Test
    fun surfacesNoticeWhenIosFilePickSkipsOversizedOrUnreadableItems() = runTest {
        val store = ConsoleStore(backgroundScope, FakeHubTransport())
        store.applyPickedFileOutcome(
            FilePickOutcome(
                files = emptyList(),
                skippedOversizedCount = 1,
                skippedUnreadableCount = 1,
            ),
        )
        val err = store.state.value.promptErrorText.orEmpty()
        assertTrue(err.contains("5 MB"), "Expected oversized notice, got: $err")
        assertTrue(err.contains("无法读取"), "Expected unreadable notice, got: $err")
        assertTrue(store.state.value.composerAttachedFiles.isEmpty())
    }

    @Test
    fun acceptsExactFiveMiBFileAttachmentSizeMetadata() = runTest {
        val store = ConsoleStore(backgroundScope, FakeHubTransport())
        store.applyPickedFileOutcome(
            FilePickOutcome(
                files = listOf(
                    PickedFilePayload(
                        fileName = "exact-5mb.pdf",
                        mimeType = "application/pdf",
                        dataBase64 = "JVBERi0=",
                        sizeBytes = MAX_ATTACHED_FILE_BYTES,
                        isImage = false,
                    ),
                ),
            ),
        )
        val attached = store.state.value.composerAttachedFiles
        assertEquals(1, attached.size)
        assertEquals(MAX_ATTACHED_FILE_BYTES.toInt(), attached.single().sizeBytes)
        assertEquals("application/pdf", attached.single().mimeType)
    }
}
