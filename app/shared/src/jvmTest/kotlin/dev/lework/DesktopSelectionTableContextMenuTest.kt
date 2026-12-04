package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ChatTimelineItem
import dev.lework.store.ConsoleUiState
import dev.lework.store.LinkedFilePreviewEntry
import dev.lework.store.SessionTranscript
import dev.lework.ui.ConversationCopyFormat
import dev.lework.ui.ConversationSelectionKeys
import dev.lework.ui.ConversationStreamView
import dev.lework.ui.DocTextPosition
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.EverforestMarkdownContent
import dev.lework.ui.FileLinkPreviewContent
import dev.lework.ui.WorkspaceFileTreeSheet
import dev.lework.ui.INLINE_CODE_THIN_SPACE
import dev.lework.ui.MdBlock
import dev.lework.ui.MdTableAlign
import dev.lework.ui.buildConversationSelectableDoc
import dev.lework.ui.desktop.ProvideEverforestContextMenu
import dev.lework.ui.formatConversationSelection
import dev.lework.ui.formatMarkdownTableAsCsv
import dev.lework.ui.formatMarkdownTableAsHtml
import dev.lework.ui.formatMarkdownTableAsMarkdown
import dev.lework.ui.formatMarkdownTableAsTsv
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopSelectionTableContextMenuTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @Test
    fun `table formatters produce universal TSV, semantic HTML, RFC4180 CSV, and aligned Markdown`() {
        val table = MdBlock.Table(
            headers = listOf("模块", "**状态**", "备注"),
            rows = listOf(
                listOf("`Hub`", "正常", "支持 `TSV` 与 HTML"),
                listOf("客户端", "已完成", "含逗号, \"引号\"\n第二行说明"),
            ),
            alignments = listOf(MdTableAlign.START, MdTableAlign.CENTER, MdTableAlign.END),
        )

        val tsv = formatMarkdownTableAsTsv(table)
        assertFalse(tsv.contains(INLINE_CODE_THIN_SPACE), "TSV must not leak thin-space padding")
        assertEquals(
            "模块\t状态\t备注\nHub\t正常\t支持 TSV 与 HTML\n客户端\t已完成\t\"含逗号, \"\"引号\"\"\n第二行说明\"",
            tsv,
        )

        val csv = formatMarkdownTableAsCsv(table)
        assertEquals(
            "模块,状态,备注\nHub,正常,支持 TSV 与 HTML\n客户端,已完成,\"含逗号, \"\"引号\"\"\n第二行说明\"",
            csv,
        )

        val md = formatMarkdownTableAsMarkdown(table)
        assertTrue(md.contains("| 模块 | **状态** | 备注 |"))
        assertTrue(md.contains("| --- | :---: | ---: |"))
        assertTrue(md.contains("含逗号, \"引号\"<br>第二行说明"))

        val html = formatMarkdownTableAsHtml(table)
        assertTrue(html.startsWith("<table><thead><tr>"))
        assertTrue(html.contains("<th style=\"text-align:center\">状态</th>"))
        assertTrue(html.contains("<th style=\"text-align:right\">备注</th>"))
        assertTrue(html.contains("<td>Hub</td>"))
        assertTrue(html.contains("&quot;引号&quot;<br>第二行说明"))
        assertTrue(html.endsWith("</tbody></table>"))
    }

    @Test
    fun `cross-message formatter handles single-message plain vs multi-message structured & markdown`() {
        val items = listOf(
            ChatTimelineItem.User(id = "u1", text = "帮我检查 `lework` 配置", ts = 1L, seq = 1),
            ChatTimelineItem.Assistant(
                id = "a1",
                text = "## 排查结论\n\n- [x] 检查锁文件\n- [ ] 更新 `hub`\n\n```kotlin\nval ok = true\n```",
                ts = 2L,
                seq = 2,
            ),
            ChatTimelineItem.User(id = "u2", text = "继续优化表格复制", ts = 3L, seq = 3),
        )
        val doc = buildConversationSelectableDoc(items)

        // Single-message slice: no role prefix, strips thin space
        val singleCopy = formatConversationSelection(
            doc = doc,
            startPos = DocTextPosition(ConversationSelectionKeys.mdHeading("a1", 0), 0),
            endPos = DocTextPosition(ConversationSelectionKeys.mdCode("a1", 2), "val ok = true".length),
            format = ConversationCopyFormat.SMART_TEXT,
        )
        assertFalse(singleCopy.contains("Agent："), "Single-message copy should omit role prefix: <$singleCopy>")
        assertFalse(singleCopy.contains(INLINE_CODE_THIN_SPACE), "Copy must strip inline-code thin space")
        assertTrue(singleCopy.contains("[x] 检查锁文件"))
        assertTrue(singleCopy.contains("[ ] 更新 hub"))
        assertTrue(singleCopy.contains("val ok = true"))

        // Multi-message slice: role-labeled structured format with full markdown blocks
        val multiSmart = formatConversationSelection(
            doc = doc,
            startPos = DocTextPosition(ConversationSelectionKeys.userText("u1"), 0),
            endPos = DocTextPosition(ConversationSelectionKeys.userText("u2"), "继续优化".length),
            format = ConversationCopyFormat.SMART_TEXT,
        )
        assertTrue(multiSmart.startsWith("我：\n帮我检查 `lework` 配置\n\nAgent：\n## 排查结论"))
        assertTrue(multiSmart.contains("```kotlin\nval ok = true\n```"))
        assertTrue(multiSmart.endsWith("\n\n我：\n继续优化"))

        val multiMd = formatConversationSelection(
            doc = doc,
            startPos = DocTextPosition(ConversationSelectionKeys.userText("u1"), 0),
            endPos = DocTextPosition(ConversationSelectionKeys.userText("u2"), "继续优化".length),
            format = ConversationCopyFormat.MARKDOWN,
        )
        assertTrue(multiMd.contains("**我**\n\n帮我检查 `lework` 配置\n\n---\n\n**Agent**\n\n## 排查结论"))
        assertTrue(multiMd.endsWith("\n\n---\n\n**我**\n\n继续优化"))
    }

    @Test
    fun `desktop drag selection spans across user and agent messages and copies structured text`() =
        runComposeUiTest {
            val sid = "host:claude:cross-drag"
            val session = SessionMeta(
                id = sid,
                engineId = "claude",
                cwd = "/workspace/demo",
                title = "Cross Drag",
                state = SessionState.IDLE,
                createdAt = 1_730_000_000_000L,
                updatedAt = 1_730_000_010_000L,
                lastSeq = 3,
            )
            val transcript = SessionTranscript(
                earliestSeq = 0,
                lastSeq = 3,
                items = listOf(
                    ChatTimelineItem.User(id = "u1", text = "UserFirstQuestionToken", ts = 1_730_000_001_000L, seq = 1),
                    ChatTimelineItem.Assistant(
                        id = "a1",
                        text = "## AgentMiddleHeading\n\nAgentMiddleBody with `cleanCode`.",
                        ts = 1_730_000_002_000L,
                        seq = 2,
                    ),
                    ChatTimelineItem.User(id = "u2", text = "UserSecondFollowupToken", ts = 1_730_000_003_000L, seq = 3),
                ),
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    ProvideEverforestContextMenu {
                        Box(modifier = Modifier.size(900.dp, 720.dp)) {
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
            }
            waitForIdle()

            val startBounds = onNodeWithText("UserFirstQuestionToken", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            val endBounds = onNodeWithText("UserSecondFollowupToken", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            val startPt = Offset(startBounds.left + 2f, startBounds.center.y)
            val endPt = Offset(endBounds.right - 2f, endBounds.center.y)
            onRoot().performMouseInput {
                moveTo(startPt)
                press()
                for (step in 1..12) {
                    val f = step.toFloat() / 12f
                    moveTo(
                        Offset(
                            startPt.x + (endPt.x - startPt.x) * f,
                            startPt.y + (endPt.y - startPt.y) * f,
                        ),
                        delayMillis = 12L,
                    )
                }
                release()
            }
            waitForIdle()

            // Floating action bar appears for multi-message selection
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("已选 3 条对话", substring = true, useUnmergedTree = true).assertIsDisplayed()

            onRoot().performKeyInput {
                withKeyDown(Key.MetaLeft) { pressKey(Key.C) }
            }
            waitForIdle()

            val copied = JvmPlatformTestHooks.clipboardText
            assertTrue(copied.contains("我：\nUserFirstQuestionToken"), "Expected user #1 section; got: <$copied>")
            assertTrue(copied.contains("Agent：\n## AgentMiddleHeading"), "Expected agent section; got: <$copied>")
            assertTrue(copied.contains("UserSecondFollowupToken"), "Expected user #2 section; got: <$copied>")
            assertFalse(copied.contains(INLINE_CODE_THIN_SPACE), "Must not leak thin spaces; got: <$copied>")
        }

    @Test
    fun `shift click after scrolling anchor message off screen copies entire range including unmounted messages`() =
        runComposeUiTest {
            val sid = "host:claude:shift-scroll-select"
            val items = mutableListOf<ChatTimelineItem>()
            for (turn in 1..10) {
                items.add(
                    ChatTimelineItem.User(
                        id = "u_$turn",
                        text = "Turn${turn}UserPrompt 提问内容用于制造多屏滚动历史记录",
                        ts = 1_730_000_000_000L + turn * 2_000L,
                        seq = turn * 2 - 1,
                    ),
                )
                items.add(
                    ChatTimelineItem.Assistant(
                        id = "a_$turn",
                        text = buildString {
                            appendLine("### 第 $turn 轮分析结论")
                            appendLine()
                            appendLine("这是第 $turn 轮的详细回复正文内容，用来撑开足够高度确保滚动后会触发 LazyColumn 回收。")
                            if (turn == 10) {
                                appendLine()
                                appendLine("结尾锚点段落 BottomAnchorSnippet 用于验证 Shift 向上扩展时不会丢失初始选段。")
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
                title = "Shift Scroll Select",
                state = SessionState.IDLE,
                createdAt = 1_730_000_000_000L,
                updatedAt = 1_730_000_050_000L,
                lastSeq = 20,
            )
            val transcript = SessionTranscript(earliestSeq = 0, lastSeq = 20, items = items)

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    ProvideEverforestContextMenu {
                        Box(modifier = Modifier.size(820.dp, 420.dp)) {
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
            }
            waitForIdle()

            // Step 1: Select a small snippet in the latest bottom message (#20)
            val anchorBounds = onNodeWithText("BottomAnchorSnippet", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            onRoot().performMouseInput {
                moveTo(Offset(anchorBounds.left + 8f, anchorBounds.center.y))
                press()
                moveTo(Offset(anchorBounds.right - 4f, anchorBounds.center.y), delayMillis = 16L)
                release()
            }
            waitForIdle()

            // Step 2: Scroll all the way UP so bottom message (#20) is recycled off-screen
            onNodeWithTag("conversation_lazy_list").performScrollToKey("u_1_User")
            waitForIdle()
            onNodeWithText("BottomAnchorSnippet", substring = true, useUnmergedTree = true).assertDoesNotExist()

            // Step 3: Hold Shift and click near the start of line 1 in the earliest User message (#1)
            val topBounds = onNodeWithText("Turn1UserPrompt", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            onRoot().performKeyInput { keyDown(Key.ShiftLeft) }
            onRoot().performMouseInput {
                moveTo(Offset(topBounds.left + 2f, topBounds.top + 6f))
                press()
                release()
            }
            onRoot().performKeyInput { keyUp(Key.ShiftLeft) }
            waitForIdle()

            // Step 4: Floating selection action bar must show all 20 messages and copy without clearing first!
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("已选 20 条对话", substring = true, useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("conversation_selection_copy_btn", useUnmergedTree = true).performClick()
            waitForIdle()

            val copied = JvmPlatformTestHooks.clipboardText
            assertTrue(copied.contains("我：\nTurn1UserPrompt"), "Expected top message #1; got prefix: <${copied.take(120)}>")
            assertTrue(copied.contains("Turn5UserPrompt"), "Expected off-screen intermediate message #5")
            assertTrue(copied.contains("第 6 轮分析结论"), "Expected off-screen intermediate assistant reply #6")
            assertTrue(
                copied.contains("BottomAnchorSnippet"),
                "Expected initially selected bottom snippet to be preserved when Shift-extending upward; tail=<${copied.takeLast(140)}>",
            )

            // Step 5: Pressing Esc clears the active selection and hides the floating bar
            onNodeWithTag("conversation_lazy_list").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()
        }

    @Test
    fun `markdown table header copy button and format dropdown copy universal TSV+HTML, Markdown, and CSV`() =
        runComposeUiTest {
            val md = """
                | 平台 | 构建产物 | 状态 |
                | --- | :---: | ---: |
                | **macOS** | `Lework.dmg` | 已就绪 |
                | Android | `app-release.apk` | 验证中, "RC1" |
            """.trimIndent()

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    ProvideEverforestContextMenu {
                        Box(modifier = Modifier.size(720.dp, 420.dp)) {
                            EverforestMarkdownContent(markdown = md)
                        }
                    }
                }
            }
            waitForIdle()

            onNodeWithTag("md_table_meta", useUnmergedTree = true).assertIsDisplayed()

            // 1. Default universal table copy (TSV + HTML)
            onNodeWithTag("md_table_copy_btn", useUnmergedTree = true).assertIsDisplayed().performClick()
            waitForIdle()
            val tsv = JvmPlatformTestHooks.clipboardText
            val html = JvmPlatformTestHooks.clipboardHtml
            assertTrue(tsv.contains("平台\t构建产物\t状态"), "Expected TSV headers; got: <$tsv>")
            assertTrue(tsv.contains("macOS\tLework.dmg\t已就绪"), "Expected clean TSV row; got: <$tsv>")
            assertNotNull(html, "Expected HTML table representation alongside TSV")
            assertTrue(html.contains("<table>") && html.contains("<th style=\"text-align:center\">构建产物</th>"))

            // 2. Copy as Markdown via format dropdown
            onNodeWithTag("md_table_copy_format_btn", useUnmergedTree = true).performClick()
            waitForIdle()
            onNodeWithTag("md_table_copy_opt_markdown", useUnmergedTree = true).assertIsDisplayed().performClick()
            waitForIdle()
            val copiedMd = JvmPlatformTestHooks.clipboardText
            assertTrue(copiedMd.contains("| 平台 | 构建产物 | 状态 |"), "Expected GFM header; got: <$copiedMd>")
            assertTrue(copiedMd.contains("| --- | :---: | ---: |"), "Expected GFM alignment row; got: <$copiedMd>")

            // 3. Copy as CSV via format dropdown
            onNodeWithTag("md_table_copy_format_btn", useUnmergedTree = true).performClick()
            waitForIdle()
            onNodeWithTag("md_table_copy_opt_csv", useUnmergedTree = true).assertIsDisplayed().performClick()
            waitForIdle()
            val copiedCsv = JvmPlatformTestHooks.clipboardText
            assertTrue(copiedCsv.contains("Android,app-release.apk,\"验证中, \"\"RC1\"\"\""), "Expected RFC4180 CSV; got: <$copiedCsv>")
        }

    @Test
    fun `right click on table cell in desktop conversation opens Everforest Dark context menu and executes copy actions`() =
        runComposeUiTest {
            val sid = "host:claude:context-menu"
            val session = SessionMeta(
                id = sid,
                engineId = "claude",
                cwd = "/workspace/demo",
                title = "Context Menu Test",
                state = SessionState.IDLE,
                createdAt = 1_730_000_000_000L,
                updatedAt = 1_730_000_010_000L,
                lastSeq = 1,
            )
            val transcript = SessionTranscript(
                earliestSeq = 0,
                lastSeq = 1,
                items = listOf(
                    ChatTimelineItem.Assistant(
                        id = "a_ctx",
                        text = "| 服务 | 端口 |\n| --- | --- |\n| HubService | 64450 |",
                        ts = 1_730_000_002_000L,
                        seq = 1,
                    ),
                ),
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    ProvideEverforestContextMenu {
                        Box(modifier = Modifier.size(820.dp, 520.dp)) {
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
            }
            waitForIdle()

            val cellBounds = onNodeWithTag("md_table_cell_1_0", useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            // Right-click directly on cell "HubService"
            onRoot().performMouseInput {
                moveTo(cellBounds.center)
                press(MouseButton.Secondary)
                release(MouseButton.Secondary)
            }
            waitForIdle()

            onNodeWithTag("everforest_context_menu", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("context_menu_item_copy_table_universal", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("context_menu_item_copy_table_markdown", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("context_menu_item_copy_table_row", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("context_menu_item_copy_table_cell", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("context_menu_item_copy_message", useUnmergedTree = true).assertIsDisplayed()

            // Click "复制单元格内容"
            onNodeWithTag("context_menu_item_copy_table_cell", useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals("HubService", JvmPlatformTestHooks.clipboardText)
            onNodeWithTag("everforest_context_menu", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag("copy_feedback_toast", useUnmergedTree = true).assertIsDisplayed()
        }

    @Test
    fun `file preview code drag selection excludes line numbers and files inspector exposes copy buttons`() =
        runComposeUiTest {
            var capturedSelection: String? = null
            val fakeClipboard = object : Clipboard {
                override suspend fun getClipEntry(): ClipEntry? = null
                override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                    val transferable = clipEntry?.nativeClipEntry as? Transferable
                    capturedSelection = runCatching {
                        transferable?.getTransferData(DataFlavor.stringFlavor) as? String
                    }.getOrNull()
                }
                override val nativeClipboard: Any get() = this
            }

            val entry = LinkedFilePreviewEntry(
                rawTarget = "Demo.kt",
                resolvedPath = "/workspace/Demo.kt",
                displayName = "Demo.kt",
                content = "val alphaLine = 10\nval betaLine = 20",
            )

            setContent {
                CompositionLocalProvider(LocalClipboard provides fakeClipboard) {
                    MaterialTheme(colorScheme = EverforestColorScheme) {
                        ProvideEverforestContextMenu {
                            Box(modifier = Modifier.size(720.dp, 540.dp)) {
                                FileLinkPreviewContent(
                                    entry = entry,
                                    canNavigateBack = false,
                                    showCloseButton = false,
                                    onNavigateBack = {},
                                    onOpenNestedLink = { _, _ -> },
                                    onClose = {},
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()

            val line1 = onNodeWithText("val alphaLine = 10", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            val line2 = onNodeWithText("val betaLine = 20", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            val startPt = Offset(line1.left + 2f, line1.center.y)
            val endPt = Offset(line2.right - 2f, line2.center.y)
            onRoot().performMouseInput {
                moveTo(startPt)
                press()
                for (step in 1..8) {
                    val f = step.toFloat() / 8f
                    moveTo(Offset(startPt.x + (endPt.x - startPt.x) * f, startPt.y + (endPt.y - startPt.y) * f), delayMillis = 12L)
                }
                release()
            }
            waitForIdle()
            onRoot().performKeyInput { withKeyDown(Key.MetaLeft) { pressKey(Key.C) } }
            waitForIdle()
            if (capturedSelection == null) {
                onRoot().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.C) } }
                waitForIdle()
            }

            assertEquals(
                listOf("val alphaLine = 10", "val betaLine = 20"),
                capturedSelection.orEmpty().lines().filter { it.isNotBlank() },
                "Code file preview copy must preserve newlines and exclude line numbers; got: <$capturedSelection>",
            )
        }

    @Test
    fun `files inspector opened file provides copy path and copy content actions`() =
        runComposeUiTest {
            val state = ConsoleUiState(
                currentBrowsePath = "/workspace/demo",
                openedFilePath = "/workspace/demo/README.md",
                openedFileContent = "# Demo\n\nHello Lework",
            )
            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    Box(modifier = Modifier.size(640.dp, 540.dp)) {
                        WorkspaceFileTreeSheet(
                            state = state,
                            onNavigateUp = {},
                            onOpenEntry = {},
                            onCloseFile = {},
                            onSelectActiveWorkspaceTab = {},
                            onSwitchWorkspace = {},
                        )
                    }
                }
            }
            waitForIdle()

            onNodeWithTag("files_inspector_copy_path_btn", useUnmergedTree = true).assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals("/workspace/demo/README.md", JvmPlatformTestHooks.clipboardText)

            onNodeWithTag("files_inspector_copy_content_btn", useUnmergedTree = true).assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals("# Demo\n\nHello Lework", JvmPlatformTestHooks.clipboardText)
        }

    @Test
    fun `right click on code block in desktop conversation offers raw and markdown code copy`() =
        runComposeUiTest {
            val sid = "host:claude:code-context-menu"
            val session = SessionMeta(
                id = sid,
                engineId = "claude",
                cwd = "/workspace/demo",
                title = "Code Context Menu",
                state = SessionState.IDLE,
                createdAt = 1_730_000_000_000L,
                updatedAt = 1_730_000_010_000L,
                lastSeq = 1,
            )
            val transcript = SessionTranscript(
                earliestSeq = 0,
                lastSeq = 1,
                items = listOf(
                    ChatTimelineItem.Assistant(
                        id = "a_code",
                        text = "```kotlin\nfun greet() = \"hello\"\n```",
                        ts = 1_730_000_002_000L,
                        seq = 1,
                    ),
                ),
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    ProvideEverforestContextMenu {
                        Box(modifier = Modifier.size(720.dp, 420.dp)) {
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
            }
            waitForIdle()

            val codeBounds = onNodeWithText("fun greet()", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            onRoot().performMouseInput {
                moveTo(codeBounds.center)
                press(MouseButton.Secondary)
                release(MouseButton.Secondary)
            }
            waitForIdle()

            onNodeWithTag("everforest_context_menu", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("context_menu_item_copy_code_raw", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("context_menu_item_copy_code_markdown", useUnmergedTree = true)
                .assertIsDisplayed()
                .performClick()
            waitForIdle()

            assertEquals("```kotlin\nfun greet() = \"hello\"\n```", JvmPlatformTestHooks.clipboardText)
        }
}
