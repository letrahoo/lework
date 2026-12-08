@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ChatTimelineItem
import dev.lework.store.SessionTranscript
import dev.lework.ui.ConversationStreamView
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.desktop.ProvideEverforestContextMenu
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QueuedPromptEditorSelectionTest {

    private val isMacOs: Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("mac")

    private val primaryShortcutKey: Key
        get() = if (isMacOs) Key.MetaLeft else Key.CtrlLeft

    private val alternateShortcutKey: Key
        get() = if (isMacOs) Key.CtrlLeft else Key.MetaLeft

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    private fun sampleSession(
        id: String,
        queuedPrompts: List<String>,
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = "claude",
        cwd = "/workspace/demo",
        title = "Queued Editor Test",
        state = SessionState.RUNNING,
        createdAt = 1_730_000_000_000L,
        updatedAt = 1_730_000_010_000L,
        lastSeq = 3,
        queuedPrompts = queuedPrompts,
        queuedPromptsEditable = true,
    )

    private fun sampleTranscript(): SessionTranscript = SessionTranscript(
        earliestSeq = 0,
        lastSeq = 3,
        items = listOf(
            ChatTimelineItem.User(
                id = "u1",
                text = "ConversationTopMessage",
                ts = 1_730_000_001_000L,
                seq = 1,
            ),
            ChatTimelineItem.Assistant(
                id = "a1",
                text = "ConversationMiddleReply body text",
                ts = 1_730_000_002_000L,
                seq = 2,
            ),
            ChatTimelineItem.User(
                id = "u2",
                text = "ConversationBottomFollowup",
                ts = 1_730_000_003_000L,
                seq = 3,
            ),
        ),
    )

    @Test
    fun `select all shortcut inside queued prompt editor selects only editor text and never conversation`() =
        runComposeUiTest {
            val sid = "host:claude:queued-select-all"
            val initialPrompt = "OriginalQueuedDraft"
            val savedEdits = mutableListOf<Pair<Int, String>>()

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    ProvideEverforestContextMenu {
                        Box(modifier = Modifier.size(900.dp, 720.dp)) {
                            ConversationStreamView(
                                sessionKey = sid,
                                activeSession = sampleSession(sid, listOf(initialPrompt)),
                                transcript = sampleTranscript(),
                                isSessionRunning = true,
                                onLoadOlder = {},
                                onEditQueuedPrompt = { idx, text -> savedEdits.add(idx to text) },
                            )
                        }
                    }
                }
            }
            waitForIdle()

            onNodeWithTag("queued_prompt_edit_0", useUnmergedTree = true).assertIsDisplayed().performClick()
            waitForIdle()

            val editor = onNodeWithTag("queued_prompt_edit_input_0", useUnmergedTree = true)
            editor.assertIsDisplayed().assertIsFocused()

            // Non-platform modifier + A (e.g. Ctrl+A on macOS) must never leak to conversation select-all
            editor.performKeyInput {
                withKeyDown(alternateShortcutKey) { pressKey(Key.A) }
            }
            waitForIdle()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()

            // Platform Cmd+A / Ctrl+A must select all text inside the inline editor, not the conversation above
            editor.performKeyInput {
                withKeyDown(primaryShortcutKey) { pressKey(Key.A) }
            }
            waitForIdle()

            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()
            val selectedRange = editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
            assertEquals(
                TextRange(0, initialPrompt.length),
                selectedRange,
                "Expected Cmd/Ctrl+A to select the entire queued prompt editor text",
            )

            // Backspace deletes all selected text; pressing Cmd/Ctrl+A again on empty input still must not select conversation
            editor.performKeyInput { pressKey(Key.Backspace) }
            waitForIdle()
            editor.performKeyInput {
                withKeyDown(primaryShortcutKey) { pressKey(Key.A) }
            }
            waitForIdle()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()

            // Typing replacement text and saving updates the queued item cleanly
            editor.performTextInput("ReplacedQueuedDraft")
            waitForIdle()
            onNodeWithTag("queued_prompt_edit_save_0", useUnmergedTree = true).performClick()
            waitForIdle()

            assertEquals(listOf(0 to "ReplacedQueuedDraft"), savedEdits)
            onNodeWithTag("queued_prompt_edit_input_0", useUnmergedTree = true).assertDoesNotExist()
        }

    @Test
    fun `starting queued prompt edit clears prior conversation selection and copies editor text instead of conversation`() =
        runComposeUiTest {
            val sid = "host:claude:queued-copy-isolation"
            val queuedText = "EditableQueuePayload"
            var capturedTextFieldCopy: String? = null
            val fakeClipboard = object : Clipboard {
                override suspend fun getClipEntry(): ClipEntry? = null
                override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                    val transferable = clipEntry?.nativeClipEntry as? Transferable
                    capturedTextFieldCopy = runCatching {
                        transferable?.getTransferData(DataFlavor.stringFlavor) as? String
                    }.getOrNull()
                }
                override val nativeClipboard: Any get() = this
            }

            setContent {
                CompositionLocalProvider(LocalClipboard provides fakeClipboard) {
                    MaterialTheme(colorScheme = EverforestColorScheme) {
                        ProvideEverforestContextMenu {
                            Box(modifier = Modifier.size(900.dp, 720.dp)) {
                                ConversationStreamView(
                                    sessionKey = sid,
                                    activeSession = sampleSession(sid, listOf(queuedText)),
                                    transcript = sampleTranscript(),
                                    isSessionRunning = true,
                                    onLoadOlder = {},
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()

            // First create a multi-message conversation selection above
            val startBounds = onNodeWithText("ConversationTopMessage", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            val endBounds = onNodeWithText("ConversationBottomFollowup", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            onRoot().performMouseInput {
                moveTo(Offset(startBounds.left + 2f, startBounds.center.y))
                press()
                moveTo(Offset(endBounds.right - 2f, endBounds.center.y), delayMillis = 16L)
                release()
            }
            waitForIdle()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()

            // Entering queued prompt edit mode clears the stale conversation selection so nothing overlaps the editor
            onNodeWithTag("queued_prompt_edit_0", useUnmergedTree = true).performClick()
            waitForIdle()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()

            val editor = onNodeWithTag("queued_prompt_edit_input_0", useUnmergedTree = true)
            editor.assertIsDisplayed().assertIsFocused()

            // Select all + Copy inside editor must copy only the editor payload, never the conversation above
            editor.performKeyInput {
                withKeyDown(primaryShortcutKey) { pressKey(Key.A) }
                withKeyDown(primaryShortcutKey) { pressKey(Key.C) }
            }
            waitForIdle()

            assertEquals(queuedText, capturedTextFieldCopy)
            assertEquals("", JvmPlatformTestHooks.clipboardText)
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()

            // Esc closes the inline editor cleanly
            editor.performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithTag("queued_prompt_edit_input_0", useUnmergedTree = true).assertDoesNotExist()
        }

    @Test
    fun `pointer drag and shift click inside queued prompt editor stay isolated while conversation selection still works`() =
        runComposeUiTest {
            val sid = "host:claude:queued-pointer-isolation"
            val queuedText = "DragSelectInsideQueuedEditor"

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    ProvideEverforestContextMenu {
                        Box(modifier = Modifier.size(900.dp, 720.dp)) {
                            ConversationStreamView(
                                sessionKey = sid,
                                activeSession = sampleSession(sid, listOf(queuedText)),
                                transcript = sampleTranscript(),
                                isSessionRunning = true,
                                onLoadOlder = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()

            onNodeWithTag("queued_prompt_edit_0", useUnmergedTree = true).performClick()
            waitForIdle()

            val editor = onNodeWithTag("queued_prompt_edit_input_0", useUnmergedTree = true)
            val editorBounds = editor.assertIsDisplayed().assertIsFocused().fetchSemanticsNode().boundsInRoot

            // Dragging inside the inline editor must not trigger conversation selection or steal focus
            onRoot().performMouseInput {
                moveTo(Offset(editorBounds.left + 4f, editorBounds.center.y))
                press()
                moveTo(Offset(editorBounds.left + 80f, editorBounds.center.y), delayMillis = 16L)
                release()
            }
            waitForIdle()
            editor.assertIsFocused()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()

            // Shift+click inside the inline editor must not extend conversation selection or steal focus
            onRoot().performKeyInput { keyDown(Key.ShiftLeft) }
            onRoot().performMouseInput {
                moveTo(Offset(editorBounds.left + 120f, editorBounds.center.y))
                press()
                release()
            }
            onRoot().performKeyInput { keyUp(Key.ShiftLeft) }
            waitForIdle()
            editor.assertIsFocused()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()

            // Dragging over the conversation messages above still selects & copies conversation text normally
            val startBounds = onNodeWithText("ConversationTopMessage", substring = true, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            val endBounds = onNodeWithText("ConversationBottomFollowup", substring = true, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            onRoot().performMouseInput {
                moveTo(Offset(startBounds.left + 2f, startBounds.center.y))
                press()
                moveTo(Offset(endBounds.right - 2f, endBounds.center.y), delayMillis = 16L)
                release()
            }
            waitForIdle()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()
            onRoot().performKeyInput {
                withKeyDown(primaryShortcutKey) { pressKey(Key.C) }
            }
            waitForIdle()
            assertTrue(
                JvmPlatformTestHooks.clipboardText.contains("ConversationTopMessage") &&
                    JvmPlatformTestHooks.clipboardText.contains("ConversationBottomFollowup"),
                "Expected conversation copy to still work when dragging messages above editor; got: <${JvmPlatformTestHooks.clipboardText}>",
            )

            // Clicking back into the editor clears conversation selection and restores editor-only Cmd/Ctrl+A
            onRoot().performMouseInput {
                moveTo(Offset(editorBounds.left + 12f, editorBounds.center.y))
                press()
                release()
            }
            waitForIdle()
            editor.assertIsFocused()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()
            editor.performKeyInput {
                withKeyDown(primaryShortcutKey) { pressKey(Key.A) }
            }
            waitForIdle()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(
                TextRange(0, queuedText.length),
                editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )

            // After closing the editor, conversation-level Cmd/Ctrl+A still selects all conversation messages
            editor.performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithTag("queued_prompt_edit_input_0", useUnmergedTree = true).assertDoesNotExist()

            val afterCloseStartBounds = onNodeWithText("ConversationTopMessage", substring = true, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            onRoot().performMouseInput {
                moveTo(Offset(afterCloseStartBounds.left + 2f, afterCloseStartBounds.center.y))
                press()
                moveTo(Offset(afterCloseStartBounds.left + 40f, afterCloseStartBounds.center.y), delayMillis = 16L)
                release()
            }
            waitForIdle()
            onRoot().performKeyInput {
                withKeyDown(primaryShortcutKey) { pressKey(Key.A) }
            }
            waitForIdle()
            onNodeWithTag("conversation_selection_action_bar", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("已选 3 条对话", substring = true, useUnmergedTree = true).assertIsDisplayed()
            assertFalse(JvmPlatformTestHooks.clipboardText.isBlank())
        }
}
