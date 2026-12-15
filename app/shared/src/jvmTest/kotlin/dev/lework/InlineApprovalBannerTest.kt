package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.PermissionOption
import dev.lework.protocol.PermissionOptionKind
import dev.lework.ui.Everforest
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.InlineApprovalBanner
import dev.lework.ui.computeInlineApprovalMaxHeight
import dev.lework.ui.formatApprovalHeaderTitle
import dev.lework.ui.formatApprovalOptionLabel
import dev.lework.ui.parseApprovalContent
import dev.lework.ui.shouldUseVerticalApprovalOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class InlineApprovalBannerTest {

    @Test
    fun `shouldUseVerticalApprovalOptions selects compact row for short pairs and vertical stack for long options`() {
        val shortPair = listOf(
            PermissionOption("tty_key:1", "1. Yes", PermissionOptionKind.ALLOW_ONCE),
            PermissionOption("tty_key:2", "2. No", PermissionOptionKind.REJECT_ONCE),
        )
        assertFalse(shouldUseVerticalApprovalOptions(shortPair))

        val longAgyOptions = listOf(
            PermissionOption("tty_key:1", "1. Yes, run command", PermissionOptionKind.ALLOW_ONCE),
            PermissionOption(
                "tty_key:2",
                "2. Yes, and always allow in this conversation for commands that start with 'ssh devbox'",
                PermissionOptionKind.ALLOW_ALWAYS,
            ),
            PermissionOption("tty_key:3", "3. No, deny", PermissionOptionKind.REJECT_ONCE),
        )
        assertTrue(shouldUseVerticalApprovalOptions(longAgyOptions))
    }

    @Test
    fun `formatApprovalHeaderTitle and formatApprovalOptionLabel preserve full text while styling prefixes and snippets`() {
        val header = formatApprovalHeaderTitle("Reason: Overwrites systemd drop-in file on devbox.")
        assertEquals("Reason: Overwrites systemd drop-in file on devbox.", header.text)
        assertTrue(header.spanStyles.any { it.item.color == Everforest.BoldGold })

        val opt = formatApprovalOptionLabel(
            rawName = "2. Always allow 'ssh devbox' commands",
            indexAccentColor = Everforest.BoldGold,
            codeAccentColor = Everforest.InlineCode,
        )
        assertEquals("2. Always allow 'ssh devbox' commands", opt.text)
        assertTrue(opt.spanStyles.any { it.item.color == Everforest.BoldGold && it.start == 0 && it.end == 3 })
        assertTrue(opt.spanStyles.any { it.item.color == Everforest.InlineCode })
    }

    @Test
    fun `long multi-option approval renders vertical non-clipped menu and dispatches clicks accurately`() = runComposeUiTest {
        var picked: Triple<String, String?, String>? = null
        val perm = AgentEvent.PermissionRequested(
            seq = 12,
            sessionId = "host:agy:conv_approval",
            ts = 1_730_000_000_000L,
            requestId = "tty_perm_devbox_1",
            title = "Reason: Overwrites the pre-existing systemd drop-in file on devbox.\nssh devbox 'systemctl --user restart lework-hub-master.service'",
            options = listOf(
                PermissionOption("tty_key:1", "1. Yes, run command", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption(
                    "tty_key:2",
                    "2. Yes, and always allow in this conversation for commands that start with 'ssh devbox'",
                    PermissionOptionKind.ALLOW_ALWAYS,
                ),
                PermissionOption(
                    "tty_key:3",
                    "3. Yes, and always allow in all conversations for commands that start with 'ssh devbox'",
                    PermissionOptionKind.ALLOW_ALWAYS,
                ),
                PermissionOption("tty_key:4", "4. No, tell agent what to do instead", PermissionOptionKind.REJECT_ONCE),
            ),
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(640.dp, 420.dp)) {
                    InlineApprovalBanner(
                        permission = perm,
                        onDecision = { reqId, optId, sid -> picked = Triple(reqId, optId, sid) },
                    )
                }
            }
        }
        waitForIdle()

        onNodeWithTag("inline_approval_vertical_options").assertIsDisplayed()
        onNodeWithTag("approval_option_tty_key:1").assertIsDisplayed()
        onNodeWithTag("approval_option_tty_key:2").assertIsDisplayed()
        onNodeWithTag("approval_option_tty_key:3").assertIsDisplayed()
        onNodeWithTag("approval_option_tty_key:4").assertIsDisplayed()

        onNodeWithTag("approval_option_tty_key:3").performClick()
        waitForIdle()
        assertEquals(Triple("tty_perm_devbox_1", "tty_key:3", "host:agy:conv_approval"), picked)

        // Header cancel action remains clickable and sends null optionId
        onNodeWithText("取消").assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals(Triple("tty_perm_devbox_1", null, "host:agy:conv_approval"), picked)
    }

    @Test
    fun `short approval options render compact horizontal row and remain clickable by label text`() = runComposeUiTest {
        var pickedOption: String? = null
        val perm = AgentEvent.PermissionRequested(
            seq = 3,
            sessionId = "host:claude:short_perm",
            ts = 1_730_000_000_000L,
            requestId = "perm_short",
            title = "允许执行 git status？",
            options = listOf(
                PermissionOption("allow", "1. Yes", PermissionOptionKind.ALLOW_ONCE),
                PermissionOption("reject", "2. No", PermissionOptionKind.REJECT_ONCE),
            ),
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(560.dp, 240.dp)) {
                    InlineApprovalBanner(
                        permission = perm,
                        onDecision = { _, optId, _ -> pickedOption = optId },
                    )
                }
            }
        }
        waitForIdle()

        onNodeWithTag("inline_approval_compact_options").assertIsDisplayed()
        onNodeWithText("1. Yes").assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals("allow", pickedOption)
    }

    @Test
    fun `parseApprovalContent separates legacy single-line Codex commands and huge single-line titles into detail preview`() {
        val hugeCmd = "/bin/zsh -lc \"sqlite3 -readonly ~/.codex/logs_2.sqlite '.schema logs'; " +
            "rg -n -i 'approval|elicit' ~/Library/Logs/dev.lework.hub-slave*log | tail -20\""
        val legacyCodex = parseApprovalContent("Codex 请求执行: $hugeCmd", isQuestion = false)
        assertEquals("Codex 请求执行", legacyCodex.headerTitle)
        assertEquals(hugeCmd, legacyCodex.detailPreview)

        val multilineCodex = parseApprovalContent("Codex 请求执行命令\n$hugeCmd", isQuestion = false)
        assertEquals("Codex 请求执行命令", multilineCodex.headerTitle)
        assertEquals(hugeCmd, multilineCodex.detailPreview)

        val unprefixedHuge = "a".repeat(220)
        val fallbackParsed = parseApprovalContent(unprefixedHuge, isQuestion = false)
        assertEquals("需要执行审批", fallbackParsed.headerTitle)
        assertEquals(unprefixedHuge, fallbackParsed.detailPreview)

        val indented = parseApprovalContent("Execute Bash\n\n  echo first\n\n  echo second\n\n", isQuestion = false)
        assertEquals("Execute Bash", indented.headerTitle)
        assertEquals("  echo first\n\n  echo second", indented.detailPreview)

        assertEquals(372.dp, computeInlineApprovalMaxHeight(600.dp))
        assertEquals(210.dp, computeInlineApprovalMaxHeight(250.dp))
        assertEquals(440.dp, computeInlineApprovalMaxHeight(900.dp))
    }

    @Test
    fun `very long Codex single-line command on narrow mobile viewport keeps approval buttons pinned and clickable`() =
        runComposeUiTest {
            var picked: Triple<String, String?, String>? = null
            val hugeCommand = buildString {
                append("/bin/zsh -lc \"")
                repeat(14) { i ->
                    append("sqlite3 -readonly ~/.codex/logs_$i.sqlite '.schema logs'; ")
                    append("rg -n -i 'approval|elicit|timeout|unsupported' ~/Library/Logs/dev.lework.hub-slave*log | tail -20; ")
                }
                append("\"")
            }
            val perm = AgentEvent.PermissionRequested(
                seq = 42,
                sessionId = "host:codex:mobile",
                ts = 1_730_000_000_000L,
                requestId = "perm_codex_long",
                title = "Codex 请求执行: $hugeCommand",
                options = listOf(
                    PermissionOption("allow", "允许一次 (Approve)", PermissionOptionKind.ALLOW_ONCE),
                    PermissionOption("reject", "拒绝 (Deny)", PermissionOptionKind.REJECT_ONCE),
                ),
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    BoxWithConstraints(modifier = Modifier.size(360.dp, 540.dp)) {
                        val approvalMaxHeight = computeInlineApprovalMaxHeight(maxHeight)
                        Column(modifier = Modifier.fillMaxSize()) {
                            Box(modifier = Modifier.weight(1f).fillMaxWidth())
                            InlineApprovalBanner(
                                permission = perm,
                                onDecision = { reqId, optId, sid -> picked = Triple(reqId, optId, sid) },
                                maxHeight = approvalMaxHeight,
                            )
                        }
                    }
                }
            }
            waitForIdle()

            onNodeWithText("Codex 请求执行").assertIsDisplayed()
            onNodeWithTag("approval_command_preview").assertIsDisplayed()
            onNodeWithTag("approval_command_expand_toggle").assertIsDisplayed()
            onNodeWithTag("approval_option_allow").assertIsDisplayed()
            onNodeWithTag("approval_option_reject").assertIsDisplayed()

            // Expanding the command preview must still keep approval buttons visible and clickable
            onNodeWithTag("approval_command_expand_toggle").performClick()
            waitForIdle()
            onNodeWithText("收起").assertIsDisplayed()
            onNodeWithTag("approval_option_allow").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(Triple("perm_codex_long", "allow", "host:codex:mobile"), picked)
        }

    @Test
    fun `compact mobile viewport with keyboard open keeps approval buttons visible despite long command and error`() =
        runComposeUiTest {
            var pickedOption: String? = null
            val hugeCommand = (1..20).joinToString("\n") { "echo line_$it && ls -la ~/.lework/runtime/releases/" }
            val perm = AgentEvent.PermissionRequested(
                seq = 43,
                sessionId = "host:codex:compact",
                ts = 1_730_000_000_000L,
                requestId = "perm_codex_compact",
                title = "Codex 请求执行命令\n$hugeCommand",
                options = listOf(
                    PermissionOption("allow", "允许一次 (Approve)", PermissionOptionKind.ALLOW_ONCE),
                    PermissionOption("reject", "拒绝 (Deny)", PermissionOptionKind.REJECT_ONCE),
                ),
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    BoxWithConstraints(modifier = Modifier.size(360.dp, 240.dp)) {
                        val approvalMaxHeight = computeInlineApprovalMaxHeight(maxHeight)
                        Column(modifier = Modifier.fillMaxSize()) {
                            Box(modifier = Modifier.weight(1f).fillMaxWidth())
                            InlineApprovalBanner(
                                permission = perm,
                                errorText = "上次提交超时，请重试确认。",
                                onDecision = { _, optId, _ -> pickedOption = optId },
                                maxHeight = approvalMaxHeight,
                            )
                        }
                    }
                }
            }
            waitForIdle()

            onNodeWithTag("approval_option_allow").assertIsDisplayed()
            onNodeWithTag("approval_option_reject").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals("reject", pickedOption)
        }
}
