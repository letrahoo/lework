package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.InteractionKind
import dev.lework.protocol.PermissionOption
import dev.lework.protocol.PermissionOptionKind
import dev.lework.protocol.ToolKind
import dev.lework.protocol.ToolStatus
import dev.lework.store.ChatTimelineItem
import dev.lework.store.ConsoleStore
import dev.lework.ui.ClaudeCliToolCallRow
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.InlineApprovalBanner
import dev.lework.ui.computeInlineApprovalMaxHeight
import dev.lework.ui.formatAskQuestionOutput
import dev.lework.ui.isQuestionInteraction
import dev.lework.ui.parseCliTool
import dev.lework.ui.stripRecommendedLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class AskQuestionUiTest {

    @Test
    fun `parseCliTool parses ask_question and Ask question into structured questions instead of raw JSON`() {
        val rawJson = """
            {
              "questions": [
                {
                  "is_multi_select": false,
                  "question": "手机端「服务与快捷入口」的呈现位置希望怎么优化？",
                  "options": [
                    "(Recommended) 顶栏右上角快捷图标弹出独立底部面板",
                    "保留抽屉内分组卡片"
                  ]
                },
                {
                  "is_multi_select": true,
                  "question": "需要同步哪些能力？",
                  "options": ["快捷键", "多选支持"]
                }
              ]
            }
        """.trimIndent()

        val tool = ChatTimelineItem.Tool(
            id = "tc_q1",
            title = "Ask question",
            kind = ToolKind.OTHER,
            status = ToolStatus.IN_PROGRESS,
            input = rawJson,
            output = null,
            seq = 10,
        )

        val parsed = parseCliTool(tool)
        assertEquals("提问", parsed.badge)
        assertEquals(2, parsed.askQuestions.size)
        assertFalse(parsed.askQuestions[0].isMultiSelect)
        assertTrue(parsed.askQuestions[1].isMultiSelect)
        assertTrue(parsed.conciseLabel.contains("(+1题)"))
        assertFalse(parsed.fullCommandOrDetail.orEmpty().contains("\"is_multi_select\""))
        assertTrue(parsed.fullCommandOrDetail.orEmpty().contains("顶栏右上角快捷图标弹出独立底部面板"))

        val formattedOut = formatAskQuestionOutput(
            """{"answers":[{"question":"需要同步哪些能力？","selected_options":["快捷键","多选支持"],"write_in_response":"补齐单测"}]}""",
        )
        assertEquals("快捷键、多选支持；补充：补齐单测", formattedOut)

        assertEquals(
            "iOS、Desktop；补充：快捷键",
            formatAskQuestionOutput(
                """{"action":"accept","content":{"q0":["iOS","Desktop"],"q0_other":"快捷键"}}""",
            ),
        )
        assertEquals(
            "1. 自定义说明\n2. 仅移动端",
            formatAskQuestionOutput(
                """{"action":"accept","content":{"q1":"仅移动端","q0_other":"自定义说明"}}""",
            ),
        )
        assertEquals("已暂不回答", formatAskQuestionOutput("""{"action":"decline"}"""))
        assertEquals("已取消", formatAskQuestionOutput("""{"action":"cancel"}"""))
    }

    @Test
    fun `native Claude question replays object choices multiSelect and scoped notes`() {
        val tool = ChatTimelineItem.Tool(
            id = "q", title = "AskUserQuestion", kind = ToolKind.OTHER, status = ToolStatus.COMPLETED,
            input = """{"questions":[{"question":"要验证哪些端？","multiSelect":true,"options":[{"label":"桌面","description":"键盘操作"},{"label":"手机"}]}]}""",
        )
        val question = parseCliTool(tool).askQuestions.single()
        assertTrue(question.isMultiSelect)
        assertEquals(listOf("桌面 · 键盘操作", "手机"), question.options)
        assertEquals("1. 桌面、手机；补充：检查草稿\n2. 稍后再定", formatAskQuestionOutput(
            """{"action":"accept","content":{"question_10_custom":"稍后再定","question_2":["桌面","手机"],"question_2_custom":"检查草稿"}}""",
        ))
    }

    @Test
    fun `expanded ClaudeCliToolCallRow renders structured question options and recommended badge without raw JSON`() = runComposeUiTest {
        val rawJson = """
            {"questions":[{"is_multi_select":false,"question":"手机端「服务与快捷入口」的呈现位置希望怎么优化？","options":["(Recommended) 顶栏右上角快捷图标弹出独立底部面板","保留抽屉内分组卡片"]}]}
        """.trimIndent()
        val tool = ChatTimelineItem.Tool(
            id = "tc_render_q1",
            title = "Question",
            kind = ToolKind.OTHER,
            status = ToolStatus.IN_PROGRESS,
            input = rawJson,
            output = null,
            seq = 20,
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(640.dp, 420.dp)) {
                    ClaudeCliToolCallRow(item = tool, isSessionRunning = true)
                }
            }
        }
        waitForIdle()

        // Tap the collapsed row to expand structured question detail
        onNodeWithText("提问(手机端「服务与快捷入口」的呈现位置希望怎么优化？)", substring = true)
            .assertIsDisplayed()
            .performClick()
        waitForIdle()

        onNodeWithTag("ask_question_tool_detail").assertIsDisplayed()
        onNodeWithText("顶栏右上角快捷图标弹出独立底部面板", substring = true).assertIsDisplayed()
        onNodeWithText("保留抽屉内分组卡片", substring = true).assertIsDisplayed()
        onNodeWithText("推荐").assertIsDisplayed()
    }

    @Test
    fun `InlineApprovalBanner supports multi-select checkboxes, recommended badge, and combined custom write-in`() = runComposeUiTest {
        var submitted: Triple<String, List<String>, String?>? = null
        val perm = AgentEvent.PermissionRequested(
            seq = 30,
            sessionId = "host:agy:conv_multi",
            ts = 1_760_000_000_000L,
            requestId = "tty_perm_askq_multi001",
            title = "需要同步优化哪些端？",
            options = listOf(
                PermissionOption("tty_askq_opt:0", "1. (Recommended) 移动端面板", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption("tty_askq_opt:1", "2. 桌面端工具栏", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption("tty_askq_opt:2", "3. 终端镜像适配", PermissionOptionKind.ALLOW_ONCE),
            ),
            interactionKind = InteractionKind.QUESTION,
            allowCustomInput = true,
            multiSelect = true,
        )

        assertTrue(isQuestionInteraction(perm))
        assertEquals("1. 移动端面板" to true, stripRecommendedLabel("1. (Recommended) 移动端面板"))

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(640.dp, 520.dp)) {
                    InlineApprovalBanner(
                        permission = perm,
                        onDecision = { _, _, _ -> error("multi-select must not fire single-tap onDecision") },
                        onMultiSelectSubmit = { reqId, optIds, custom, _ ->
                            submitted = Triple(reqId, optIds, custom)
                        },
                    )
                }
            }
        }
        waitForIdle()

        onNodeWithTag("inline_question_banner").assertIsDisplayed()
        onNodeWithText("可多选").assertIsDisplayed()
        onNodeWithText("推荐").assertIsDisplayed()

        // Ticking two options does NOT immediately submit
        onNodeWithTag("approval_option_tty_askq_opt:0").performClick()
        onNodeWithTag("approval_option_tty_askq_opt:2").performClick()
        waitForIdle()
        assertEquals(null, submitted)

        onNodeWithText("确认提交（已选 2 项）").assertIsDisplayed()

        // Optional write-in combined with checked options
        onNodeWithTag("approval_custom_input").performTextInput("保留键盘直达")
        waitForIdle()
        onNodeWithTag("approval_multiselect_submit_btn").performClick()
        waitForIdle()

        assertEquals(
            Triple("tty_perm_askq_multi001", listOf("tty_askq_opt:0", "tty_askq_opt:2"), "保留键盘直达"),
            submitted,
        )
    }

    @Test
    fun `InlineApprovalBanner pins multi-select submit button on narrow short viewport and deduplicates single-select numbering`() = runComposeUiTest {
        var submittedIds: List<String>? = null
        val manyOptions = (1..8).map { idx ->
            PermissionOption(
                id = "tty_askq_opt:${idx - 1}",
                name = "$idx. ${if (idx == 1) "(Recommended) " else ""}很长的选项说明内容用于测试窄屏小高度下滚动区域与底部固定提交按钮布局 $idx",
                kind = PermissionOptionKind.ALLOW_ONCE,
            )
        }
        val multiPerm = AgentEvent.PermissionRequested(
            seq = 31,
            sessionId = "host:agy:conv_short",
            ts = 1_760_000_000_001L,
            requestId = "tty_perm_askq_short001",
            title = "选择要启用的端到端能力",
            options = manyOptions,
            interactionKind = InteractionKind.QUESTION,
            allowCustomInput = true,
            multiSelect = true,
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(360.dp, 320.dp)) {
                    InlineApprovalBanner(
                        permission = multiPerm,
                        onDecision = { _, _, _ -> error("unexpected single decision") },
                        onMultiSelectSubmit = { _, optIds, _, _ -> submittedIds = optIds },
                        maxHeight = computeInlineApprovalMaxHeight(320.dp),
                    )
                }
            }
        }
        waitForIdle()

        // Even with 8 long wrapped options on a 320.dp tall viewport, the pinned submit CTA must stay visible & clickable
        onNodeWithTag("approval_multiselect_submit_btn").assertIsDisplayed()
        onNodeWithTag("approval_option_tty_askq_opt:0").performClick()
        waitForIdle()
        onNodeWithTag("approval_multiselect_submit_btn").assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals(listOf("tty_askq_opt:0"), submittedIds)
    }

    @Test
    fun `InlineApprovalBanner strips redundant index prefix on single-select question options while keeping recommended badge`() = runComposeUiTest {
        var chosen: String? = null
        val singlePerm = AgentEvent.PermissionRequested(
            seq = 32,
            sessionId = "host:agy:conv_single",
            ts = 1_760_000_000_002L,
            requestId = "tty_perm_askq_single001",
            title = "请选择默认入口样式",
            options = listOf(
                PermissionOption("tty_askq_opt:0", "1. (Recommended) 顶栏弹出面板", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption("tty_askq_opt:1", "2. 抽屉分组卡片", PermissionOptionKind.ALLOW_ONCE),
            ),
            interactionKind = InteractionKind.QUESTION,
            allowCustomInput = true,
            multiSelect = false,
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(480.dp, 360.dp)) {
                    InlineApprovalBanner(
                        permission = singlePerm,
                        onDecision = { _, optId, _ -> chosen = optId },
                    )
                }
            }
        }
        waitForIdle()

        onNodeWithText("顶栏弹出面板").assertIsDisplayed()
        onNodeWithText("抽屉分组卡片").assertIsDisplayed()
        onNodeWithText("推荐").assertIsDisplayed()
        onNodeWithTag("approval_option_tty_askq_opt:1").performClick()
        waitForIdle()
        assertEquals("tty_askq_opt:1", chosen)
    }

    @Test
    fun `ConsoleStore respondApproval forwards multi-select optionIds and customInput to transport`() = runBlocking {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.savedToken = "test-token"
        JvmPlatformTestHooks.savedUserName = "Owner"
        val scopeJob = SupervisorJob()
        val storeScope = CoroutineScope(Dispatchers.Default + scopeJob)
        try {
            val transport = FakeHubTransport()
            val store = ConsoleStore(
                rpc = transport,
                scope = storeScope,
            )

            store.respondApproval(
                requestId = "elicit_multi_99",
                optionId = "opt_0_ios",
                sessionId = "sess_agy_99",
                customInput = "补充说明",
                optionIds = listOf("opt_0_ios", "opt_2_desktop"),
            )

            var waited = 0L
            while (transport.respondedOptionIds["elicit_multi_99"] == null && waited < 2_000L) {
                delay(15L)
                waited += 15L
            }

            assertEquals(listOf("opt_0_ios", "opt_2_desktop"), transport.respondedOptionIds["elicit_multi_99"])
            assertEquals("补充说明", transport.respondedCustomInputs["elicit_multi_99"])
        } finally {
            scopeJob.cancelAndJoin()
            JvmPlatformTestHooks.reset()
        }
    }
}
