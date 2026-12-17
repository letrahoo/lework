package dev.lework.ui.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.text.input.DeleteSurroundingTextInCodePointsCommand
import androidx.compose.ui.text.input.EditCommand
import androidx.compose.ui.text.input.SetComposingTextCommand
import androidx.compose.ui.text.input.TextEditingScope

/**
 * Wraps a Compose Multiplatform desktop [PlatformTextInputMethodRequest] so that all operations
 * emitted inside a single `InputMethodEvent` (`editText { ... }`) are batched into ONE atomic
 * `onEditCommand(commands)` dispatch.
 *
 * Why this is critical on macOS with Compose Multiplatform 1.8.2 + WeType (微信输入法):
 * `InputMethodRequestsImpl.replaceInputMethodText` always invokes `commitText(committed, 1)`
 * followed by `setComposingText(composing, 1)` on every IME pre-edit change (including Backspace
 * shrinking an inline marked-text string). For `BasicTextField(value = TextFieldValue)`,
 * `LegacyPlatformTextInputServiceAdapter` runs each scope call as a SEPARATE `onEditCommand`,
 * emitting an intermediate `onValueChange` where the entire composition is transiently deleted and
 * `composition == null`, followed by a second `onValueChange` re-inserting the shorter marked text.
 *
 * Batching all scope operations into a single `EditProcessor.apply(commands)` call eliminates the
 * transient `composition = null` split, keeps composition updates atomic, and preserves code-point
 * deletion semantics for macOS press-and-hold diacritics and emoji surrogate pairs.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal class AtomicBatchingPlatformTextInputMethodRequest(
    private val delegate: PlatformTextInputMethodRequest,
) : PlatformTextInputMethodRequest by delegate {
    override val editText: (TextEditingScope.() -> Unit) -> Unit = { block ->
        val batched = ArrayList<EditCommand>(3)
        val scope = object : TextEditingScope {
            override fun deleteSurroundingTextInCodePoints(
                lengthBeforeCursor: Int,
                lengthAfterCursor: Int,
            ) {
                batched.add(
                    DeleteSurroundingTextInCodePointsCommand(
                        lengthBeforeCursor = lengthBeforeCursor,
                        lengthAfterCursor = lengthAfterCursor,
                    ),
                )
            }

            override fun commitText(text: CharSequence, newCursorPosition: Int) {
                batched.add(CommitTextCommand(text.toString(), newCursorPosition))
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int) {
                batched.add(SetComposingTextCommand(text.toString(), newCursorPosition))
            }
        }
        scope.block()
        if (batched.isNotEmpty()) {
            delegate.onEditCommand(batched)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ProvideDesktopImeBatching(
    content: @Composable () -> Unit,
) {
    val interceptor = remember {
        PlatformTextInputInterceptor { request, nextHandler ->
            nextHandler.startInputMethod(
                AtomicBatchingPlatformTextInputMethodRequest(request),
            )
        }
    }
    InterceptPlatformTextInput(
        interceptor = interceptor,
        content = content,
    )
}
