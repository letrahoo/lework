package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ChatTimelineItem
import dev.lework.store.SessionTranscript
import dev.lework.ui.ConversationCopyFormat
import dev.lework.ui.ConversationSelectionKeys
import dev.lework.ui.ConversationStreamView
import dev.lework.ui.DocTextPosition
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.INLINE_CODE_THIN_SPACE
import dev.lework.ui.MobileSelectionDragRole
import dev.lework.ui.SelectionHandleGeometry
import dev.lework.ui.buildConversationSelectableDoc
import dev.lework.ui.computeMobileEdgeAutoScrollDpPerSec
import dev.lework.ui.findTouchWordRangeAt
import dev.lework.ui.formatConversationSelection
import dev.lework.ui.hitTestMobileSelectionHandle
import dev.lework.ui.mobileTeardropBulbCenter
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MobileConversationSelectionTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = false
    }

    @Test
    fun `mobile edge auto-scroll velocity accelerates smoothly near top and bottom edges`() {
        val density = 3f
        val viewportH = 1800f // 600dp

        // Center of viewport: zero auto-scroll
        assertEquals(0f, computeMobileEdgeAutoScrollDpPerSec(900f, viewportH, density))

        // Entering top 76dp zone (reverseLayout = true -> positive scrolls UP toward older content)
        val gentleUp = computeMobileEdgeAutoScrollDpPerSec(200f, viewportH, density)
        val briskUp = computeMobileEdgeAutoScrollDpPerSec(30f, viewportH, density)
        val pastTopUp = computeMobileEdgeAutoScrollDpPerSec(-80f, viewportH, density)
        assertTrue(gentleUp > 0f, "Expected positive upward scroll near top edge, got $gentleUp")
        assertTrue(briskUp > gentleUp, "Expected faster scroll closer to top edge: $briskUp vs $gentleUp")
        assertTrue(pastTopUp >= briskUp && pastTopUp <= 1450f, "Expected clamped max upward speed, got $pastTopUp")

        // Entering bottom 76dp zone -> negative scrolls DOWN toward newer content
        val gentleDown = computeMobileEdgeAutoScrollDpPerSec(1600f, viewportH, density)
        val briskDown = computeMobileEdgeAutoScrollDpPerSec(1770f, viewportH, density)
        assertTrue(gentleDown < 0f, "Expected negative downward scroll near bottom edge, got $gentleDown")
        assertTrue(briskDown < gentleDown, "Expected faster downward scroll closer to bottom edge")
    }

    @Test
    fun `mobile handle hit testing distinguishes adjacent start and end teardrops`() {
        val radius = 30f
        val hitRadius = 84f
        val startGeo = SelectionHandleGeometry(
            topInRoot = Offset(200f, 400f),
            bottomInRoot = Offset(200f, 460f),
            lineHeightPx = 60f,
        )
        val endGeo = SelectionHandleGeometry(
            topInRoot = Offset(230f, 400f),
            bottomInRoot = Offset(230f, 460f),
            lineHeightPx = 60f,
        )
        val startBulb = mobileTeardropBulbCenter(startGeo, isEndHandle = false, radiusPx = radius)
        val endBulb = mobileTeardropBulbCenter(endGeo, isEndHandle = true, radiusPx = radius)

        assertEquals(
            MobileSelectionDragRole.START_HANDLE,
            hitTestMobileSelectionHandle(startBulb, startGeo, endGeo, radius, hitRadius),
        )
        assertEquals(
            MobileSelectionDragRole.END_HANDLE,
            hitTestMobileSelectionHandle(endBulb, startGeo, endGeo, radius, hitRadius),
        )
        assertNull(
            hitTestMobileSelectionHandle(Offset(600f, 600f), startGeo, endGeo, radius, hitRadius),
        )
    }

    @Test
    fun `touch word range nudges off punctuation and caps huge unpunctuated CJK runs`() {
        val mixed = "手机端，点击消息全选是单片段，继续优化。"
        val onComma = findTouchWordRangeAt(mixed, 3) // '，' -> nudges to next clause
        assertEquals("点击消息全选是单片段", mixed.substring(onComma))

        val hugeUnpunctuated = "一二三四五六七八九十甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未"
        val capped = findTouchWordRangeAt(hugeUnpunctuated, 14)
        assertEquals(12, capped.last - capped.first + 1, "Expected 12-char CJK touch window")
        assertTrue(14 in capped)
    }

    @Test
    fun `single folded code block full message copy preserves entire code rather than preview`() {
        val fullCode = (1..40).joinToString("\n") { "val line$it = $it" }
        val items = listOf(
            ChatTimelineItem.Assistant(
                id = "a_code",
                text = "```kotlin\n$fullCode\n```",
                ts = 1_730_000_001_000L,
                seq = 1,
            ),
        )
        val doc = buildConversationSelectableDoc(items)
        val codeKey = ConversationSelectionKeys.mdCode("a_code", 0)
        val foldedPreview = (1..20).joinToString("\n") { "val line$it = $it" }

        val copied = formatConversationSelection(
            doc = doc,
            startPos = DocTextPosition(codeKey, 0),
            endPos = DocTextPosition(codeKey, fullCode.length),
            format = ConversationCopyFormat.SMART_TEXT,
            mountedLiveTexts = mapOf(codeKey to foldedPreview),
        )
        assertEquals(fullCode, copied)
    }

    @Test
    fun `mobile long-press and Select Entire Message selects ALL blocks of a virtualized long reply`() =
        runComposeUiTest {
            val sid = "host:claude:mobile-virtualized-select-all"
            val hugeMarkdown = buildString {
                for (section in 1..14) {
                    appendLine("### 第 $section 节深度分析")
                    appendLine()
                    appendLine("这是第 $section 节的正文内容，包含 `TokenSection$section` 与详细说明，确保触发移动端分块虚拟化渲染。".repeat(5))
                    appendLine()
                }
                appendLine("TailVirtualAnchor 末尾总结段，用于触发长按后点击全选本条。")
            }.trim()
            assertTrue(hugeMarkdown.length > 3_200, "Fixture must exceed mobile virtualization threshold")

            val session = SessionMeta(
                id = sid,
                engineId = "claude",
                cwd = "/workspace/demo",
                title = "Mobile Virtualized Select All",
                state = SessionState.IDLE,
                createdAt = 1_730_000_000_000L,
                updatedAt = 1_730_000_010_000L,
                lastSeq = 2,
            )
            val transcript = SessionTranscript(
                earliestSeq = 0,
                lastSeq = 2,
                items = listOf(
                    ChatTimelineItem.User(id = "u_1", text = "请给出一份完整架构排查报告", ts = 1_730_000_001_000L, seq = 1),
                    ChatTimelineItem.Assistant(id = "a_huge", text = hugeMarkdown, ts = 1_730_000_002_000L, seq = 2),
                ),
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    Box(modifier = Modifier.size(390.dp, 844.dp)) {
                        ConversationStreamView(
                            sessionKey = sid,
                            activeSession = session,
                            transcript = transcript,
                            isSessionRunning = false,
                            onLoadOlder = {},
                        )
                    }
                }
            }
            waitForIdle()

            // First block is virtualized off-screen at the top; tail block is visible at bottom
            onNodeWithText("第 1 节深度分析", useUnmergedTree = true).assertDoesNotExist()
            val tailBounds = onNodeWithText("TailVirtualAnchor", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            // Long-press on the tail block to enter mobile selection mode
            val pressPoint = Offset(tailBounds.left + 24f, tailBounds.center.y)
            onRoot().performTouchInput {
                down(pressPoint)
                advanceEventTime(650L)
                up()
            }
            waitForIdle()

            // Mobile selection bar appears with "全选本条", "复制", "Markdown"
            onNodeWithTag("mobile_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("mobile_selection_select_msg_btn", useUnmergedTree = true).assertIsDisplayed().performClick()
            waitForIdle()

            // Summary confirms entire reply is selected (NOT just the single tail block!)
            onNodeWithTag("mobile_selection_summary", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("已选整条回复", substring = true, useUnmergedTree = true).assertIsDisplayed()
            // After entire message is selected, button smartly switches to "全选对话"
            onNodeWithTag("mobile_selection_select_all_btn", useUnmergedTree = true).assertIsDisplayed()

            // Copy as Markdown copies the COMPLETE virtualized message including off-screen section 1!
            onNodeWithTag("mobile_selection_copy_md_btn", useUnmergedTree = true).performClick()
            waitForIdle()

            val copied = JvmPlatformTestHooks.clipboardText
            assertTrue(copied.contains("### 第 1 节深度分析"), "Must include off-screen section 1; prefix=<${copied.take(120)}>")
            assertTrue(copied.contains("### 第 7 节深度分析"), "Must include off-screen middle section 7")
            assertTrue(copied.contains("TailVirtualAnchor"), "Must include tail section")
            assertFalse(copied.contains(INLINE_CODE_THIN_SPACE), "Must not leak inline-code thin space")
            // Selection clears cleanly after copying
            onNodeWithTag("mobile_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()
        }

    @Test
    fun `mobile long-press and upward drag auto-scrolls smoothly across virtualized blocks and earlier messages`() =
        runComposeUiTest {
            val sid = "host:claude:mobile-upward-drag"
            val items = mutableListOf<ChatTimelineItem>()
            for (turn in 1..6) {
                items.add(
                    ChatTimelineItem.User(
                        id = "u_$turn",
                        text = "MobileTurn${turn}UserQuestion 移动端向上拖拽选词测试提问",
                        ts = 1_730_000_000_000L + turn * 2_000L,
                        seq = turn * 2 - 1,
                    ),
                )
                items.add(
                    ChatTimelineItem.Assistant(
                        id = "a_$turn",
                        text = buildString {
                            appendLine("## 第 $turn 轮答复标题")
                            appendLine()
                            appendLine("这是第 $turn 轮较长的详细说明正文，用来占据多行高度以测试移动端向上拖拽自动滚动选词。")
                            if (turn == 6) {
                                appendLine()
                                appendLine("BottomDragStartToken 从这里长按后向上滑到顶部边缘。")
                            }
                        }.trim(),
                        ts = 1_730_000_000_000L + turn * 2_000L + 1_000L,
                        seq = turn * 2,
                    ),
                )
            }

            val session = SessionMeta(
                id = sid,
                engineId = "claude",
                cwd = "/workspace/demo",
                title = "Mobile Upward Drag",
                state = SessionState.IDLE,
                createdAt = 1_730_000_000_000L,
                updatedAt = 1_730_000_030_000L,
                lastSeq = 12,
            )
            val transcript = SessionTranscript(earliestSeq = 0, lastSeq = 12, items = items)

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    Box(modifier = Modifier.size(390.dp, 560.dp)) {
                        ConversationStreamView(
                            sessionKey = sid,
                            activeSession = session,
                            transcript = transcript,
                            isSessionRunning = false,
                            onLoadOlder = {},
                        )
                    }
                }
            }
            waitForIdle()

            // Turn 1 is initially scrolled off-screen above viewport
            onNodeWithText("MobileTurn1UserQuestion", substring = true, useUnmergedTree = true).assertDoesNotExist()

            val startBounds = onNodeWithText("BottomDragStartToken", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            val downPt = Offset(startBounds.left + 32f, startBounds.center.y)
            val topEdgePt = Offset(startBounds.left + 16f, 18f) // Inside top 76dp progressive auto-scroll zone!

            onRoot().performTouchInput {
                down(downPt)
                advanceEventTime(650L) // Trigger long-press selection
                // Smoothly drag upward into the top edge auto-scroll zone
                val dragSteps = 12
                for (step in 1..dragSteps) {
                    val f = step.toFloat() / dragSteps
                    moveTo(
                        Offset(
                            downPt.x + (topEdgePt.x - downPt.x) * f,
                            downPt.y + (topEdgePt.y - downPt.y) * f,
                        ),
                        delayMillis = 16L,
                    )
                }
                // Hold near top edge so frame-driven edge auto-scroll sweeps smoothly upward across turns
                repeat(45) {
                    advanceEventTime(16L)
                }
                up()
            }
            waitForIdle()

            // Action bar shows multi-message selection after smooth upward auto-scroll
            onNodeWithTag("mobile_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("mobile_selection_copy_btn", useUnmergedTree = true).performClick()
            waitForIdle()

            val copied = JvmPlatformTestHooks.clipboardText
            assertTrue(copied.contains("BottomDragStartToken"), "Must preserve initial bottom anchor; got: <$copied>")
            assertTrue(
                copied.contains("MobileTurn5UserQuestion") || copied.contains("第 4 轮答复标题") || copied.contains("MobileTurn3UserQuestion"),
                "Expected upward edge auto-scroll to sweep across earlier messages; got: <$copied>",
            )
            assertTrue(copied.contains("Agent：") && copied.contains("我："), "Cross-message copy should keep clean role headers; got: <$copied>")
        }

    @Test
    fun `mobile selection hides Markdown button for plain user message, dismisses on tap, and preserves link clicks`() =
        runComposeUiTest {
            val sid = "host:claude:mobile-ux-polish"
            var dismissKeyboardCalls = 0
            val session = SessionMeta(
                id = sid,
                engineId = "claude",
                cwd = "/workspace/demo",
                title = "Mobile UX Polish",
                state = SessionState.IDLE,
                createdAt = 1_730_000_000_000L,
                updatedAt = 1_730_000_010_000L,
                lastSeq = 2,
            )
            val transcript = SessionTranscript(
                earliestSeq = 0,
                lastSeq = 2,
                items = listOf(
                    ChatTimelineItem.User(
                        id = "u_plain",
                        text = "PlainUserMessageToken 这是纯文本提问",
                        ts = 1_730_000_001_000L,
                        seq = 1,
                    ),
                    ChatTimelineItem.Assistant(
                        id = "a_link",
                        text = "请查阅 [Lework 指南](https://example.com/mobile-guide)",
                        ts = 1_730_000_002_000L,
                        seq = 2,
                    ),
                ),
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    Box(modifier = Modifier.size(390.dp, 640.dp)) {
                        ConversationStreamView(
                            sessionKey = sid,
                            activeSession = session,
                            transcript = transcript,
                            isSessionRunning = false,
                            onLoadOlder = {},
                            onDismissKeyboard = { dismissKeyboardCalls++ },
                        )
                    }
                }
            }
            waitForIdle()

            // 1. Normal single tap on Markdown link opens URL natively
            val linkBounds = onNodeWithText("Lework 指南", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            onRoot().performTouchInput {
                val pt = Offset(linkBounds.right - 12f, linkBounds.center.y)
                down(pt)
                advanceEventTime(60L)
                up()
            }
            waitForIdle()
            assertEquals(listOf("https://example.com/mobile-guide"), JvmPlatformTestHooks.openedUrls)

            // 2. Long-press on plain User message -> shows Copy & 全选本条, hides redundant Markdown button
            val userBounds = onNodeWithText("PlainUserMessageToken", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            onRoot().performTouchInput {
                val pt = Offset(userBounds.left + 20f, userBounds.center.y)
                down(pt)
                advanceEventTime(650L)
                up()
            }
            waitForIdle()
            onNodeWithTag("mobile_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("mobile_selection_copy_btn", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("mobile_selection_select_msg_btn", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("mobile_selection_copy_md_btn", useUnmergedTree = true).assertDoesNotExist()

            // 3. Tapping empty stream area clears active selection & calls dismissKeyboard
            val beforeDismiss = dismissKeyboardCalls
            onRoot().performTouchInput {
                val emptyPt = Offset(24f, 40f)
                down(emptyPt)
                advanceEventTime(50L)
                up()
            }
            waitForIdle()
            onNodeWithTag("mobile_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()
            assertTrue(dismissKeyboardCalls > beforeDismiss, "Expected tap on empty space to dismiss keyboard")

            // 4. Long-pressing directly on a Markdown link selects text without accidentally opening the URL
            JvmPlatformTestHooks.openedUrls.clear()
            onRoot().performTouchInput {
                val pt = Offset(linkBounds.right - 12f, linkBounds.center.y)
                down(pt)
                advanceEventTime(650L)
                up()
            }
            waitForIdle()
            onNodeWithTag("mobile_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty(), "Long-press on link must not fire URL open")
        }

    @Test
    fun `mobile two-step start teardrop handle drag extends upward across blocks and preserves selection across manual scroll`() =
        runComposeUiTest {
            val sid = "host:claude:mobile-handle-drag"
            val items = (1..5).flatMap { turn ->
                listOf(
                    ChatTimelineItem.User(
                        id = "u_$turn",
                        text = "HandleTurn${turn}User 提问内容测试两步拖拽手柄",
                        ts = 1_730_000_000_000L + turn * 2_000L,
                        seq = turn * 2 - 1,
                    ),
                    ChatTimelineItem.Assistant(
                        id = "a_$turn",
                        text = buildString {
                            appendLine("## 第 $turn 段答复")
                            appendLine()
                            appendLine("第 $turn 段详细分析内容，用来填充视口高度验证两步抓起左上角水滴手柄向上拖动。")
                            if (turn == 5) {
                                appendLine()
                                appendLine("AlphaTailWord BetaTailWord 末尾双词锚点。")
                            }
                        }.trim(),
                        ts = 1_730_000_000_000L + turn * 2_000L + 1_000L,
                        seq = turn * 2,
                    ),
                )
            }
            val session = SessionMeta(
                id = sid,
                engineId = "claude",
                cwd = "/workspace/demo",
                title = "Two-Step Handle Drag",
                state = SessionState.IDLE,
                createdAt = 1_730_000_000_000L,
                updatedAt = 1_730_000_020_000L,
                lastSeq = 10,
            )
            val transcript = SessionTranscript(earliestSeq = 0, lastSeq = 10, items = items)

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    Box(modifier = Modifier.size(390.dp, 540.dp)) {
                        ConversationStreamView(
                            sessionKey = sid,
                            activeSession = session,
                            transcript = transcript,
                            isSessionRunning = false,
                            onLoadOlder = {},
                        )
                    }
                }
            }
            waitForIdle()

            // Step 1: Long-press on tail line and release -> handles + top-docked action bar appear (since tail is near bottom!)
            val tailBounds = onNodeWithText("AlphaTailWord", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            onRoot().performTouchInput {
                val pt = Offset(tailBounds.left + 20f, tailBounds.center.y)
                down(pt)
                advanceEventTime(650L)
                up()
            }
            waitForIdle()

            val actionBarBounds = onNodeWithTag("mobile_selection_action_bar", useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            // Because the selected tail line sits in the bottom dock zone, the action bar smartly docks at the TOP
            // so it never covers the bottom teardrop handles!
            assertTrue(
                actionBarBounds.top < 120f,
                "Expected mobile action bar to adaptively dock at top when handles sit near bottom; bounds=$actionBarBounds",
            )

            // Step 2: Grab the start teardrop handle (hanging slightly below-left of the start of AlphaTailWord)
            // and drag upward into the top auto-scroll zone!
            val startHandleTouch = Offset((tailBounds.left - 8f).coerceAtLeast(4f), tailBounds.bottom + 10f)
            val topAutoScrollPt = Offset(tailBounds.left + 12f, 16f)
            onRoot().performTouchInput {
                down(startHandleTouch)
                val steps = 10
                for (step in 1..steps) {
                    val f = step.toFloat() / steps
                    moveTo(
                        Offset(
                            startHandleTouch.x + (topAutoScrollPt.x - startHandleTouch.x) * f,
                            startHandleTouch.y + (topAutoScrollPt.y - startHandleTouch.y) * f,
                        ),
                        delayMillis = 16L,
                    )
                }
                repeat(30) {
                    advanceEventTime(16L)
                }
                up()
            }
            waitForIdle()

            // Step 3: Manually scroll even further up while selection is active -> selection must survive!
            onRoot().performTouchInput {
                down(Offset(200f, 160f))
                for (step in 1..8) {
                    moveTo(Offset(200f, 160f + step * 35f), delayMillis = 12L)
                }
                up()
            }
            waitForIdle()

            // Action bar still displayed & copies complete selection including the now-off-screen tail!
            onNodeWithTag("mobile_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("mobile_selection_copy_btn", useUnmergedTree = true).performClick()
            waitForIdle()

            val copied = JvmPlatformTestHooks.clipboardText
            assertTrue(copied.contains("AlphaTailWord"), "Must preserve bottom anchor even after manual scroll; got: <$copied>")
            assertTrue(
                copied.contains("第 4 段答复") || copied.contains("HandleTurn4User") || copied.contains("第 3 段答复"),
                "Expected two-step start teardrop drag upward to sweep across earlier turns; got: <$copied>",
            )
        }
}
