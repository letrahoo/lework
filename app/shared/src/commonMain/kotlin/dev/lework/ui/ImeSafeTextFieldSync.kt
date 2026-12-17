package dev.lework.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

internal enum class ExternalTextSelectionMode {
    CursorAtEnd,
    SelectAll,
}

/**
 * Echo-safe bridge between a Compose [BasicTextField] (`TextFieldValue`) and an asynchronously
 * updated external [String] (such as a `StateFlow` collected via `collectAsState()`).
 *
 * Why this exists:
 * When typing or rapidly backspacing with an IME that maintains inline marked text (e.g. macOS
 * WeType / 微信输入法), an asynchronous `StateFlow` emission can arrive 1 frame behind the latest
 * local `fieldValue`. A naive `if (externalText != lastSynced && fieldValue.text != externalText)`
 * check mistakes our own 1-frame-stale echo for an external edit and replaces `fieldValue` with
 * `TextFieldValue(text = staleText, composition = null)`. That strips Compose's `composition`
 * without notifying macOS `CInputMethod`, causing every subsequent Backspace `setMarkedText(...)`
 * update to append instead of replace — repeatedly duplicating previous text.
 *
 * By tracking our own in-flight local emissions in FIFO order, stale echoes are recognized and
 * ignored without disturbing `fieldValue.composition` or caret selection, while genuine external
 * mutations (clear on send, `@mention` insertion, `/` command selection, draft restore, clear
 * button) still synchronize cleanly.
 */
@Stable
internal class ImeSafeTextFieldSyncState(
    initialText: String,
    initialSelectionMode: ExternalTextSelectionMode = ExternalTextSelectionMode.CursorAtEnd,
    private val externalSelectionMode: ExternalTextSelectionMode = ExternalTextSelectionMode.CursorAtEnd,
) {
    var fieldValue: TextFieldValue by mutableStateOf(
        TextFieldValue(
            text = initialText,
            selection = selectionFor(initialText, initialSelectionMode),
            composition = null,
        ),
    )
        private set

    private var lastObservedExternalText: String = initialText
    private val pendingLocalEmissions = ArrayDeque<String>()
    private var forceSyncNextExternal: Boolean = false
    private var externalSyncTrigger by mutableIntStateOf(0)

    internal val pendingLocalEmissionCount: Int
        get() = pendingLocalEmissions.size

    /**
     * Handle a local edit emitted by `BasicTextField.onValueChange`.
     * Returns `true` when the text content changed and should be forwarded upstream.
     */
    fun onLocalValueChange(next: TextFieldValue): Boolean {
        val prevText = fieldValue.text
        fieldValue = next
        if (next.text != prevText) {
            forceSyncNextExternal = false
            enqueueLocalEmission(next.text)
            return true
        }
        return false
    }

    /**
     * Apply a programmatic edit initiated locally by the composable itself (e.g. Shift+Enter
     * newline insertion, `/` or `@` toolbar buttons, or an inline clear button).
     * Returns `true` when the text content changed and should be forwarded upstream.
     */
    fun applyProgrammaticEdit(next: TextFieldValue): Boolean {
        val prevText = fieldValue.text
        fieldValue = next
        if (next.text != prevText) {
            forceSyncNextExternal = false
            enqueueLocalEmission(next.text)
            return true
        }
        return false
    }

    /**
     * Update local selection (for example selecting all text when a find bar reopens) without
     * disrupting an active IME composition.
     */
    fun updateSelection(selection: TextRange) {
        if (fieldValue.composition == null && fieldValue.selection != selection) {
            fieldValue = fieldValue.copy(selection = selection)
        }
    }

    /**
     * Signal that the caller is about to invoke an upstream action (such as `onSend`,
     * `onSelectMentionFile`, or `onSelectSlashCommand`) that may mutate the external text — even
     * back to the same string as `lastObservedExternalText` within a single conflated `StateFlow`
     * frame (e.g. `"" -> "A" -> ""`).
     */
    fun expectExternalSync() {
        pendingLocalEmissions.clear()
        forceSyncNextExternal = true
        externalSyncTrigger++
    }

    /**
     * Reconcile the latest upstream [externalText] with local [fieldValue].
     */
    fun syncExternalText(externalText: String) {
        // Read trigger so composition observes `expectExternalSync()` even when `externalText`
        // conflated back to the exact value of `lastObservedExternalText`.
        @Suppress("UNUSED_VARIABLE")
        val trigger = externalSyncTrigger

        val forced = forceSyncNextExternal
        if (!forced && externalText == lastObservedExternalText) return
        lastObservedExternalText = externalText
        forceSyncNextExternal = false

        if (!forced) {
            val echoIndex = pendingLocalEmissions.indexOfLast { it == externalText }
            if (echoIndex >= 0) {
                repeat(echoIndex + 1) {
                    pendingLocalEmissions.removeFirst()
                }
                return
            }
        }

        pendingLocalEmissions.clear()
        if (fieldValue.text == externalText) {
            return
        }

        fieldValue = TextFieldValue(
            text = externalText,
            selection = selectionFor(externalText, externalSelectionMode),
            composition = null,
        )
    }

    private fun enqueueLocalEmission(text: String) {
        if (pendingLocalEmissions.size >= MAX_PENDING_LOCAL_EMISSIONS) {
            pendingLocalEmissions.removeFirst()
        }
        pendingLocalEmissions.addLast(text)
    }

    companion object {
        private const val MAX_PENDING_LOCAL_EMISSIONS = 64

        private fun selectionFor(text: String, mode: ExternalTextSelectionMode): TextRange =
            when (mode) {
                ExternalTextSelectionMode.CursorAtEnd -> TextRange(text.length)
                ExternalTextSelectionMode.SelectAll -> TextRange(0, text.length)
            }
    }
}

@Composable
internal fun rememberImeSafeTextFieldSync(
    externalText: String,
    key: Any? = Unit,
    initialSelectionMode: ExternalTextSelectionMode = ExternalTextSelectionMode.CursorAtEnd,
    externalSelectionMode: ExternalTextSelectionMode = ExternalTextSelectionMode.CursorAtEnd,
): ImeSafeTextFieldSyncState {
    val state = remember(key) {
        ImeSafeTextFieldSyncState(
            initialText = externalText,
            initialSelectionMode = initialSelectionMode,
            externalSelectionMode = externalSelectionMode,
        )
    }
    state.syncExternalText(externalText)
    return state
}
