package dev.lework

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.FsReadResult
import dev.lework.store.ConsoleStore
import dev.lework.store.MarkdownImageThumbnailState
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.EverforestMarkdownContent
import dev.lework.ui.LocalFileLinkClickHandler
import dev.lework.ui.LocalMarkdownImageThumbnailHost
import dev.lework.ui.MAX_AUTO_INLINE_IMAGES_PER_MESSAGE
import dev.lework.ui.MarkdownImageThumbnailHost
import dev.lework.ui.extractInlineLocalImages
import dev.lework.ui.isStandaloneLocalImageText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MarkdownInlineImageThumbnailTest {
    private val tinyPng =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    @Test
    fun extractsOnlyLocalPreviewableMarkdownImagesAndIgnoresLinksCodeAndUrls() {
        val text = buildString {
            appendLine("![中文架构图](assets/arch.png)")
            appendLine("![](file:///tmp/%E6%88%AA%E5%9B%BE%201.PNG)")
            appendLine("![带括号](shots/img(1).webp)")
            appendLine("![重复](assets/arch.png)")
            appendLine("[普通图片链接](assets/plain-link.png)")
            appendLine("![外链图片](https://example.com/banner.png)")
            appendLine("![文档](README.md)")
            appendLine("`![代码里](assets/code.png)`")
            appendLine("\\![转义](assets/escaped.png)")
        }

        val extracted = extractInlineLocalImages(text)
        assertEquals(3, extracted.size)
        assertEquals("assets/arch.png", extracted[0].rawUrl)
        assertEquals("中文架构图", extracted[0].fallbackLabel)
        assertEquals("file:///tmp/%E6%88%AA%E5%9B%BE%201.PNG", extracted[1].rawUrl)
        assertEquals("截图 1.PNG", extracted[1].fallbackLabel)
        assertEquals("shots/img(1).webp", extracted[2].rawUrl)
        assertEquals("带括号", extracted[2].fallbackLabel)

        assertTrue(isStandaloneLocalImageText("![图](assets/a.png)"))
        assertTrue(isStandaloneLocalImageText("  ![图1](a.png)   ![图2](b.jpg)\n"))
        assertFalse(isStandaloneLocalImageText("说明文字：![图](assets/a.png)"))
        assertFalse(isStandaloneLocalImageText("[图](assets/a.png)"))
        assertFalse(isStandaloneLocalImageText("![外链](https://example.com/a.png)"))
        assertFalse(isStandaloneLocalImageText("![笔记](notes.md)"))
    }

    @Test
    fun storeLoadsCachesDeduplicatesAndDegradesGracefullyOnLegacyHubs() = runTest {
        val thumbCalls = mutableListOf<String>()
        val fullCalls = mutableListOf<String>()
        val transport = FakeHubTransport().apply {
            readFileHandler = { path ->
                fullCalls += path
                FsReadResult(path = path, content = "", truncated = false, imageBase64 = tinyPng)
            }
            readImageThumbnailHandler = { path ->
                thumbCalls += path
                FsReadResult(path = path, content = "", truncated = false, imageBase64 = tinyPng)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            val first = store.loadInlineImageThumbnail("assets/arch.png", baseDirectory = "/repo")
            assertEquals(MarkdownImageThumbnailState.Loaded(tinyPng), first)
            assertEquals(listOf("/repo/assets/arch.png"), thumbCalls)
            assertTrue(fullCalls.isEmpty())

            // Cache hit does not trigger another RPC
            assertEquals(
                MarkdownImageThumbnailState.Loaded(tinyPng),
                store.getCachedInlineImageThumbnail("assets/arch.png", baseDirectory = "/repo"),
            )
            val second = store.loadInlineImageThumbnail("assets/arch.png", baseDirectory = "/repo")
            assertEquals(MarkdownImageThumbnailState.Loaded(tinyPng), second)
            assertEquals(1, thumbCalls.size)

            // External URLs and non-images never trigger RPC
            assertEquals(
                MarkdownImageThumbnailState.FallbackLink,
                store.loadInlineImageThumbnail("https://example.com/a.png", baseDirectory = "/repo"),
            )
            assertEquals(
                MarkdownImageThumbnailState.FallbackLink,
                store.loadInlineImageThumbnail("README.md", baseDirectory = "/repo"),
            )
            assertEquals(1, thumbCalls.size)

            // Legacy Hub returning raw text bytes disables further auto thumbnail fetches on this host
            store.clearInlineImageThumbnailCache()
            transport.readImageThumbnailHandler = { path ->
                thumbCalls += path
                FsReadResult(path = path, content = "PNG-GARBLED", truncated = false, imageBase64 = null)
            }
            assertEquals(
                MarkdownImageThumbnailState.FallbackLink,
                store.loadInlineImageThumbnail("/tmp/legacy1.png"),
            )
            assertEquals(2, thumbCalls.size)
            assertEquals(
                MarkdownImageThumbnailState.FallbackLink,
                store.loadInlineImageThumbnail("/tmp/legacy2.png"),
            )
            assertEquals(2, thumbCalls.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rendersStandaloneAndListInlineThumbnailsCapsAutoLoadsAndOpensFullPreviewOnTap() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        val thumbCalls = mutableListOf<String>()
        val clickedLinks = mutableListOf<String>()
        val cache = mutableMapOf<String, MarkdownImageThumbnailState>()

        val host = MarkdownImageThumbnailHost(
            hostKey = "test-host",
            baseDirectory = "/repo",
            getCached = { rawUrl, _ -> cache[rawUrl] },
            loadThumbnail = { rawUrl, _ ->
                thumbCalls += rawUrl
                val result = if (rawUrl.contains("outside")) {
                    MarkdownImageThumbnailState.FallbackLink
                } else {
                    MarkdownImageThumbnailState.Loaded(tinyPng)
                }
                cache[rawUrl] = result
                result
            },
        )

        val markdown = buildString {
            appendLine("![架构图](assets/arch.png)")
            appendLine()
            appendLine("- 截图预览：![页面截图](assets/screen.png)")
            appendLine("- 普通文件链接：[原图链接](assets/not-auto.png)")
            appendLine("- 外链图片：![外链](https://example.com/logo.png)")
            appendLine()
            appendLine("![受限目录图](/var/outside/secret.png)")
            appendLine()
            for (idx in 4..8) {
                appendLine("![额外图 $idx](assets/extra-$idx.png)")
                appendLine()
            }
        }

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                CompositionLocalProvider(
                    LocalFileLinkClickHandler provides { clickedLinks += it },
                    LocalMarkdownImageThumbnailHost provides host,
                ) {
                    Column(
                        Modifier
                            .size(640.dp, 900.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        EverforestMarkdownContent(markdown = markdown)
                    }
                }
            }
        }

        mainClock.advanceTimeBy(300)
        waitForIdle()

        // Only the first MAX_AUTO_INLINE_IMAGES_PER_MESSAGE (6) local `![]()` images trigger auto thumbnail fetches.
        assertEquals(MAX_AUTO_INLINE_IMAGES_PER_MESSAGE, thumbCalls.size)
        assertTrue(thumbCalls.contains("assets/arch.png"))
        assertTrue(thumbCalls.contains("assets/screen.png"))
        assertTrue(thumbCalls.contains("/var/outside/secret.png"))
        assertFalse(thumbCalls.any { it.contains("not-auto.png") })
        assertFalse(thumbCalls.any { it.contains("example.com") })

        // Image 0 (standalone) & Image 1 (inside list item) render inline bitmaps
        onNodeWithTag("markdown_inline_image_bitmap_0", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        onNodeWithTag("markdown_inline_image_bitmap_1", useUnmergedTree = true).performScrollTo().assertIsDisplayed()

        // Image 2 (outside trusted root) degrades cleanly to a clickable fallback chip
        onNodeWithTag("markdown_inline_image_fallback_2", useUnmergedTree = true).performScrollTo().assertIsDisplayed()

        // Images beyond the per-message cap render as clickable fallback chips without auto-fetching
        onNodeWithTag("markdown_inline_image_fallback_6", useUnmergedTree = true).performScrollTo().assertIsDisplayed()

        // Clicking an inline thumbnail opens the full image preview link handler
        onNodeWithTag("markdown_inline_image_0").performScrollTo().performClick()
        // Clicking a fallback chip also opens the full image preview link handler
        onNodeWithTag("markdown_inline_image_fallback_2").performScrollTo().performClick()
        waitForIdle()

        assertEquals(listOf("assets/arch.png", "/var/outside/secret.png"), clickedLinks)
    }

    @Test
    fun mobileRendersMultiImageStripAndQuoteInlineThumbnails() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val clickedLinks = mutableListOf<String>()
        val host = MarkdownImageThumbnailHost(
            hostKey = "mobile-host",
            baseDirectory = "/repo",
            getCached = { _, _ -> MarkdownImageThumbnailState.Loaded(tinyPng) },
            loadThumbnail = { _, _ -> MarkdownImageThumbnailState.Loaded(tinyPng) },
        )

        val markdown = buildString {
            appendLine("![左图](assets/left.png) ![右图](assets/right.png)")
            appendLine()
            appendLine("> 关键截图：![引用图](assets/quote.png)")
        }

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                CompositionLocalProvider(
                    LocalFileLinkClickHandler provides { clickedLinks += it },
                    LocalMarkdownImageThumbnailHost provides host,
                ) {
                    Column(
                        Modifier
                            .size(360.dp, 640.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        EverforestMarkdownContent(markdown = markdown)
                    }
                }
            }
        }

        waitForIdle()
        onNodeWithTag("markdown_inline_image_bitmap_0", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("markdown_inline_image_bitmap_1", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("markdown_inline_image_bitmap_2", useUnmergedTree = true).performScrollTo().assertIsDisplayed()

        onNodeWithTag("markdown_inline_image_2").performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf("assets/quote.png"), clickedLinks)
    }
}
