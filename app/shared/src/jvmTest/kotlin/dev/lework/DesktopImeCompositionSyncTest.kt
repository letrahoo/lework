@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.ui.test.ExperimentalTestApi::class,
)

package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextInCodePointsCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.EditProcessor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.TextEditingScope
import androidx.compose.ui.text.input.TextEditorState
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.lework.store.ConsoleUiState
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.ExternalTextSelectionMode
import dev.lework.ui.ImeSafeTextFieldSyncState
import dev.lework.ui.desktop.AtomicBatchingPlatformTextInputMethodRequest
import dev.lework.ui.desktop.DesktopComposer
import dev.lework.ui.desktop.ProvideEverforestContextMenu
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopImeCompositionSyncTest {

    @Test
    fun `stale StateFlow echoes during WeType composing backspaces never strip composition`() {
        val sync = ImeSafeTextFieldSyncState(initialText = "前缀")

        // WeType enters inline marked text ("我想删除这个")
        assertTrue(
            sync.onLocalValueChange(
                TextFieldValue(
                    text = "前缀我想删除这个",
                    selection = TextRange(8),
                    composition = TextRange(2, 8),
                ),
            ),
        )
        sync.syncExternalText("前缀我想删除这个")

        // User holds / rapidly taps Backspace twice before frame recomposition catches up
        assertTrue(
            sync.onLocalValueChange(
                TextFieldValue(
                    text = "前缀我想删除这",
                    selection = TextRange(7),
                    composition = TextRange(2, 7),
                ),
            ),
        )
        assertTrue(
            sync.onLocalValueChange(
                TextFieldValue(
                    text = "前缀我想删除",
                    selection = TextRange(6),
                    composition = TextRange(2, 6),
                ),
            ),
        )

        // 1-frame-stale echo from Backspace #1 arrives from StateFlow.collectAsState()
        sync.syncExternalText("前缀我想删除这")

        // Local fieldValue & composition must remain untouched!
        assertEquals("前缀我想删除", sync.fieldValue.text)
        assertEquals(TextRange(2, 6), sync.fieldValue.composition)
        assertEquals(TextRange(6), sync.fieldValue.selection)

        // Continue rapid backspacing down to empty marked text while lagged echoes arrive
        val remaining = listOf("前缀我想删", "前缀我想", "前缀我")
        val laggedEchoes = listOf("前缀我想删除", "前缀我想删", "前缀我想")
        for (i in remaining.indices) {
            val nextText = remaining[i]
            assertTrue(
                sync.onLocalValueChange(
                    TextFieldValue(
                        text = nextText,
                        selection = TextRange(nextText.length),
                        composition = TextRange(2, nextText.length),
                    ),
                ),
            )
            sync.syncExternalText(laggedEchoes[i])
            assertEquals(nextText, sync.fieldValue.text)
            assertEquals(TextRange(2, nextText.length), sync.fieldValue.composition)
        }

        // Final Backspace clears marked text completely
        assertTrue(
            sync.onLocalValueChange(
                TextFieldValue(
                    text = "前缀",
                    selection = TextRange(2),
                    composition = null,
                ),
            ),
        )
        sync.syncExternalText("前缀我")
        assertEquals("前缀", sync.fieldValue.text)
        assertNull(sync.fieldValue.composition)

        sync.syncExternalText("前缀")
        assertEquals("前缀", sync.fieldValue.text)
        assertEquals(0, sync.pendingLocalEmissionCount)
    }

    @Test
    fun `conflated round-trip local edits do not swallow subsequent genuine external updates`() {
        val sync = ImeSafeTextFieldSyncState(initialText = "")

        assertTrue(sync.onLocalValueChange(TextFieldValue("a", TextRange(1))))
        assertTrue(sync.onLocalValueChange(TextFieldValue("ab", TextRange(2))))
        assertTrue(sync.onLocalValueChange(TextFieldValue("a", TextRange(1))))

        // StateFlow conflates "a" -> "ab" -> "a" and delivers only the settled "a"
        sync.syncExternalText("a")
        assertEquals("a", sync.fieldValue.text)
        assertEquals(0, sync.pendingLocalEmissionCount)

        // Later, a genuine external action sets text to "ab" — must NOT be mistaken for an echo
        sync.syncExternalText("ab")
        assertEquals("ab", sync.fieldValue.text)
        assertEquals(TextRange(2), sync.fieldValue.selection)
        assertNull(sync.fieldValue.composition)
    }

    @Test
    fun `same-frame send conflation back to empty string clears local field via expectExternalSync`() {
        val sync = ImeSafeTextFieldSyncState(initialText = "")

        // User types text, then submits before StateFlow echoes "快发消息" back
        assertTrue(sync.onLocalValueChange(TextFieldValue("快发消息", TextRange(4))))
        sync.expectExternalSync()

        // StateFlow transitions "" -> "快发消息" -> "" in one frame, so externalText is still ""
        sync.syncExternalText("")
        assertEquals("", sync.fieldValue.text)
        assertEquals(TextRange(0), sync.fieldValue.selection)
        assertNull(sync.fieldValue.composition)
    }

    @Test
    fun `genuine external replacement during composition applies cleanly with configured selection mode`() {
        val composerSync = ImeSafeTextFieldSyncState(
            initialText = "请检查 @serv",
            externalSelectionMode = ExternalTextSelectionMode.CursorAtEnd,
        )
        assertTrue(
            composerSync.onLocalValueChange(
                TextFieldValue(
                    text = "请检查 @servi",
                    selection = TextRange(10),
                    composition = TextRange(4, 10),
                ),
            ),
        )
        // Clicking an @file suggestion mutates upstream text externally
        composerSync.syncExternalText("请检查 @hub/src/server.ts ")
        assertEquals("请检查 @hub/src/server.ts ", composerSync.fieldValue.text)
        assertEquals(TextRange("请检查 @hub/src/server.ts ".length), composerSync.fieldValue.selection)
        assertNull(composerSync.fieldValue.composition)

        // Find-bar SelectAll selection mode keeps select-all behavior for external resets
        val findSync = ImeSafeTextFieldSyncState(
            initialText = "foo",
            initialSelectionMode = ExternalTextSelectionMode.SelectAll,
            externalSelectionMode = ExternalTextSelectionMode.SelectAll,
        )
        assertEquals(TextRange(0, 3), findSync.fieldValue.selection)
        findSync.syncExternalText("barbaz")
        assertEquals("barbaz", findSync.fieldValue.text)
        assertEquals(TextRange(0, 6), findSync.fieldValue.selection)
    }

    @Test
    fun `AtomicBatchingPlatformTextInputMethodRequest batches WeType replaceInputMethodText atomically`() {
        val processor = EditProcessor()
        val sync = ImeSafeTextFieldSyncState(initialText = "前缀")
        processor.reset(sync.fieldValue, null)

        val dispatchedBatches = mutableListOf<List<EditCommand>>()
        val valueHistory = mutableListOf<TextFieldValue>()
        val rawRequest = fakePlatformTextInputRequest(
            currentValue = { sync.fieldValue },
            onEditCommand = { cmds ->
                dispatchedBatches.add(cmds)
                val next = processor.apply(cmds)
                valueHistory.add(next)
                sync.onLocalValueChange(next)
            },
        )
        val wrapped = AtomicBatchingPlatformTextInputMethodRequest(rawRequest)

        // Simulate Compose 1.8.2 InputMethodRequestsImpl.replaceInputMethodText:
        // commitText("", 1) followed by setComposingText(markedText, 1) on every keystroke/backspace.
        fun simulateWeTypeMarkedText(marked: String) {
            wrapped.editText {
                commitText("", 1)
                if (marked.isNotEmpty()) {
                    setComposingText(marked, 1)
                }
            }
        }

        simulateWeTypeMarkedText("我想删除这个")
        assertEquals(1, dispatchedBatches.size)
        assertEquals(
            listOf(CommitTextCommand("", 1), SetComposingTextCommand("我想删除这个", 1)),
            dispatchedBatches.last(),
        )
        assertEquals("前缀我想删除这个", sync.fieldValue.text)
        assertEquals(TextRange(2, 8), sync.fieldValue.composition)

        // Simulate 6 consecutive Backspaces in WeType with lagged StateFlow echoes interleaved
        val sequence = listOf("我想删除这", "我想删除", "我想删", "我想", "我", "")
        var laggedEcho = "前缀我想删除这个"
        for (marked in sequence) {
            val prevBatchCount = dispatchedBatches.size
            val beforeText = sync.fieldValue.text
            simulateWeTypeMarkedText(marked)
            // Must execute as ONE atomic onEditCommand per InputMethodEvent (zero split callbacks)
            assertEquals(prevBatchCount + 1, dispatchedBatches.size)
            // Inject stale 1-step-lagged echo from StateFlow
            sync.syncExternalText(laggedEcho)
            laggedEcho = beforeText

            val expectedText = "前缀$marked"
            assertEquals(expectedText, sync.fieldValue.text)
            if (marked.isNotEmpty()) {
                assertEquals(TextRange(2, expectedText.length), sync.fieldValue.composition)
            } else {
                assertNull(sync.fieldValue.composition)
            }
        }

        // Never observed an intermediate transient "前缀" (composition = null) while marked text was non-empty
        val nonFinalValues = valueHistory.dropLast(1)
        assertTrue(nonFinalValues.all { it.composition != null })
        assertEquals("前缀", sync.fieldValue.text)
    }

    @Test
    fun `AtomicBatchingPlatformTextInputMethodRequest uses code-point deletion for macOS press-and-hold`() {
        val processor = EditProcessor()
        var current = TextFieldValue(text = "😀e", selection = TextRange(3))
        processor.reset(current, null)

        val dispatched = mutableListOf<List<EditCommand>>()
        val wrapped = AtomicBatchingPlatformTextInputMethodRequest(
            fakePlatformTextInputRequest(
                currentValue = { current },
                onEditCommand = { cmds ->
                    dispatched.add(cmds)
                    current = processor.apply(cmds)
                },
            ),
        )

        wrapped.editText {
            deleteSurroundingTextInCodePoints(1, 0)
            commitText("é", 1)
        }

        assertEquals(1, dispatched.size)
        assertEquals(
            listOf(
                DeleteSurroundingTextInCodePointsCommand(1, 0),
                CommitTextCommand("é", 1),
            ),
            dispatched.single(),
        )
        assertEquals("😀é", current.text)
        assertEquals(TextRange(3), current.selection)
    }

    @Test
    fun `DesktopComposer under ProvideEverforestContextMenu prevents WeType backspace duplication under lagged external state`() =
        runComposeUiTest {
            var capturedRequest: PlatformTextInputMethodRequest? = null
            var externalText by mutableStateOf("前缀")
            val emittedFromComposer = mutableListOf<String>()

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    // Intercept AFTER ProvideEverforestContextMenu installs ProvideDesktopImeBatching
                    // by placing our capture interceptor inside the hierarchy below it? Actually
                    // InterceptPlatformTextInput chains outer -> inner, so wrapping outer lets us
                    // observe the exact wrapped PlatformTextInputMethodRequest that reaches Compose!
                    InterceptPlatformTextInput(
                        interceptor = PlatformTextInputInterceptor { request, nextHandler ->
                            capturedRequest = request
                            nextHandler.startInputMethod(request)
                        },
                    ) {
                        ProvideEverforestContextMenu {
                            Box(modifier = Modifier.size(680.dp, 260.dp)) {
                                DesktopComposer(
                                    state = ConsoleUiState(hasEnteredWorkspace = true),
                                    draftKey = "session:wetype_ime",
                                    text = externalText,
                                    onTextChange = { next ->
                                        // Intentionally DO NOT update externalText immediately here,
                                        // simulating asynchronous StateFlow.collectAsState() 1-frame lag!
                                        emittedFromComposer.add(next)
                                    },
                                    onOpenWorkspaceDialog = {},
                                    onOpenModelPicker = {},
                                    onSelectMode = {},
                                    onSend = { externalText = "" },
                                    onCancel = {},
                                    onPickImage = {},
                                    onRemoveImage = {},
                                    onSelectMentionFile = {},
                                    onDismissMention = {},
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()

            // Focus the composer so Compose starts the platform text input session
            onNodeWithTag("composer_input").performClick()
            waitForIdle()

            val activeRequest = capturedRequest
            assertNotNull(activeRequest, "Focusing DesktopComposer must start a PlatformTextInputMethodRequest")

            // Step 1: WeType starts inline composition "我想删除这个"
            runOnIdle {
                activeRequest.editText {
                    commitText("", 1)
                    setComposingText("我想删除这个", 1)
                }
            }
            waitForIdle()

            // Verify atomic emission: only ONE text emission ("前缀我想删除这个"), never a transient "前缀"
            assertEquals(listOf("前缀我想删除这个"), emittedFromComposer)
            externalText = "前缀我想删除这个"
            waitForIdle()

            // Step 2: Rapid Backspace #1 ("我想删除这") and Backspace #2 ("我想删除") BEFORE externalText catches up
            runOnIdle {
                activeRequest.editText {
                    commitText("", 1)
                    setComposingText("我想删除这", 1)
                }
                activeRequest.editText {
                    commitText("", 1)
                    setComposingText("我想删除", 1)
                }
            }
            // Deliver 1-step-stale StateFlow echo from Backspace #1!
            externalText = "前缀我想删除这"
            waitForIdle()

            // Step 3: Backspace #3 ("我想删") while stale echo from Backspace #2 arrives
            runOnIdle {
                activeRequest.editText {
                    commitText("", 1)
                    setComposingText("我想删", 1)
                }
            }
            externalText = "前缀我想删除"
            waitForIdle()

            // Step 4: Backspace #4 ("我想") and Backspace #5 ("我")
            runOnIdle {
                activeRequest.editText {
                    commitText("", 1)
                    setComposingText("我想", 1)
                }
                activeRequest.editText {
                    commitText("", 1)
                    setComposingText("我", 1)
                }
            }
            externalText = "前缀我想删"
            waitForIdle()

            // Before this fix, text exploded into "前缀我想删除这我想删我想我..."!
            // With our fix, the editor must cleanly show "前缀我" with zero duplication.
            val node = onNodeWithTag("composer_input").fetchSemanticsNode()
            val actualText = node.config[SemanticsProperties.EditableText].text
            assertEquals("前缀我", actualText)
            assertFalse(actualText.contains("我想删我想"), "Deleted IME marked text must never duplicate")

            // Step 5: Final Backspace deletes the last marked character
            runOnIdle {
                activeRequest.editText {
                    commitText("", 1)
                }
            }
            externalText = "前缀"
            waitForIdle()

            val finalNode = onNodeWithTag("composer_input").fetchSemanticsNode()
            assertEquals("前缀", finalNode.config[SemanticsProperties.EditableText].text)
        }

    private fun fakePlatformTextInputRequest(
        currentValue: () -> TextFieldValue,
        onEditCommand: (List<EditCommand>) -> Unit,
    ): PlatformTextInputMethodRequest {
        val editorState = object : TextEditorState {
            override val selection: TextRange get() = currentValue().selection
            override val composition: TextRange? get() = currentValue().composition
            override val length: Int get() = currentValue().text.length
            override fun get(index: Int): Char = currentValue().text[index]
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
                currentValue().text.subSequence(startIndex, endIndex)
        }
        return object : PlatformTextInputMethodRequest {
            override val value: () -> TextFieldValue = currentValue
            override val state: TextEditorState = editorState
            override val imeOptions: ImeOptions = ImeOptions.Default
            override val onEditCommand: (List<EditCommand>) -> Unit = onEditCommand
            override val onImeAction: (ImeAction) -> Unit = {}
            override val outputValue: Flow<TextFieldValue> = emptyFlow()
            override val textLayoutResult: Flow<TextLayoutResult> = emptyFlow()
            override val focusedRectInRoot: Flow<Rect> = emptyFlow()
            override val textFieldRectInRoot: Flow<Rect> = emptyFlow()
            override val textClippingRectInRoot: Flow<Rect> = emptyFlow()
            override val editText: (TextEditingScope.() -> Unit) -> Unit = { block ->
                // Simulate Compose 1.8.2 LegacyPlatformTextInputServiceAdapter's non-atomic behavior
                val nonAtomicScope = object : TextEditingScope {
                    override fun deleteSurroundingTextInCodePoints(
                        lengthBeforeCursor: Int,
                        lengthAfterCursor: Int,
                    ) {
                        onEditCommand(
                            listOf(
                                DeleteSurroundingTextInCodePointsCommand(
                                    lengthBeforeCursor,
                                    lengthAfterCursor,
                                ),
                            ),
                        )
                    }

                    override fun commitText(text: CharSequence, newCursorPosition: Int) {
                        onEditCommand(listOf(CommitTextCommand(text.toString(), newCursorPosition)))
                    }

                    override fun setComposingText(text: CharSequence, newCursorPosition: Int) {
                        onEditCommand(listOf(SetComposingTextCommand(text.toString(), newCursorPosition)))
                    }
                }
                nonAtomicScope.block()
            }
        }
    }
}
