package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.FsEntry
import dev.lework.protocol.FsReadResult
import dev.lework.protocol.ProtocolJson
import dev.lework.store.ConsoleStore
import dev.lework.store.LinkedFilePreviewEntry
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.FileLinkPreviewContent
import dev.lework.ui.parseEverforestInline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.util.Base64
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class LinkedImagePreviewTest {
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    @Test
    fun markdownImagesOpenOnlyOnTapAndDecodeFileUris() = runTest {
        val calls = mutableListOf<String>()
        val transport = FakeHubTransport().apply {
            readFileHandler = { path ->
                calls += path
                FsReadResult(path, "", false, png)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            val rendered = parseEverforestInline(
                "![](file:///tmp/手机%201.PNG) [原图](file:///tmp/shot.png)",
                onFileLinkClick = { store.openLinkedFilePreview(it) },
            )
            assertEquals("查看图片 原图", rendered.text)
            assertTrue(calls.isEmpty())
            val link = rendered.getLinkAnnotations(0, rendered.length).first().item as LinkAnnotation.Clickable
            link.linkInteractionListener!!.onClick(link)
            runCurrent()
            assertEquals(listOf("/tmp/手机 1.PNG"), calls)
            val preview = assertNotNull(store.state.value.activeFilePreview)
            assertEquals(png, preview.imageBase64)
            assertNull(preview.content)
            store.openLinkedFilePreview("nested.jpeg", baseDirectory = "/tmp", pushToStack = true)
            runCurrent()
            assertEquals("/tmp/nested.jpeg", store.state.value.activeFilePreview?.resolvedPath)
            store.navigateBackFilePreview()
            assertEquals(preview, store.state.value.activeFilePreview)
            store.closeFilePreview()
            assertNull(store.state.value.activeFilePreview)
            store.openEntry(FsEntry("a#1.png", "/tmp/a#1.png", false, 12))
            runCurrent()
            assertEquals("/tmp/a#1.png", calls.last())
            assertEquals(png, store.state.value.activeFilePreview?.imageBase64)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun oldHubsAndTruncatedImagesNeverRenderAsText() = runTest {
        val old = ProtocolJson.decodeFromString<FsReadResult>(
            """{"path":"/tmp/legacy.png","content":"garbled","truncated":false}""",
        )
        val transport = FakeHubTransport().apply { readFileHandler = { old } }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.openLinkedFilePreview(old.path)
            runCurrent()
            assertNull(store.state.value.activeFilePreview?.content)
            assertContains(store.state.value.activeFilePreview?.error.orEmpty(), "更新 Lework Hub 主机")
            transport.readFileHandler = { old.copy(imageBase64 = png, truncated = true) }
            store.openLinkedFilePreview(old.path)
            runCurrent()
            assertContains(store.state.value.activeFilePreview?.error.orEmpty(), "不完整")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun desktopCanOpenTheFullImageAndCloseIt() = exercisePreview(true)

    @Test
    fun phoneCanOpenTheFullImageAndCloseIt() = exercisePreview(false)

    private fun exercisePreview(desktop: Boolean) = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = desktop
        val input = System.getenv("LEWORK_TEST_PREVIEW_PNG")?.let { File(it) }
        val raw = input?.let { Base64.getEncoder().encodeToString(it.readBytes()) } ?: png
        val path = "/tmp/screens/completed.png"
        val entry = LinkedFilePreviewEntry(path, path, "completed.png", isBinary = true, imageBase64 = raw)
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(Modifier.size(if (desktop) 760.dp else 360.dp, 560.dp).testTag("preview_root")) {
                    FileLinkPreviewContent(entry, false, true, {}, { _, _ -> }, {})
                }
            }
        }
        waitUntil(timeoutMillis = 5_000L) { onAllNodesWithTag("file_preview_image").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("file_preview_image").assertIsDisplayed()
        onNodeWithTag("file_preview_copy_content_btn").assertDoesNotExist()
        val dir = System.getenv("LEWORK_CAPTURE_DIR")
        if (!dir.isNullOrBlank() && input != null) {
            val bitmap = onNodeWithTag("preview_root").captureToImage().asSkiaBitmap()
            val tag = if (desktop) "desktop" else "mobile"
            File(dir).mkdirs()
            File(dir, "linked_image_$tag.png").writeBytes(org.jetbrains.skia.Image.makeFromBitmap(bitmap).encodeToData()!!.bytes)
        }
        onNodeWithTag("file_preview_image").performClick()
        onNodeWithTag("image_lightbox_view", useUnmergedTree = true).assertIsDisplayed()
            .performTouchInput { doubleClick() }
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 250%"))
            .performTouchInput { doubleClick() }
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 100%"))
        onNodeWithContentDescription("关闭预览", useUnmergedTree = true).performClick()
        onNodeWithTag("image_lightbox_view", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag("file_preview_image").assertIsDisplayed()
    }
}
