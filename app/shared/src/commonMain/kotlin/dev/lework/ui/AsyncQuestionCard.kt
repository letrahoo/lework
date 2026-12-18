package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lework.protocol.AsyncUserInputQuestion
import kotlinx.coroutines.CancellationException

// Held by the timeline so scrolling an item out of the lazy list doesn't clear its draft.
internal class QuestionAnswerState(val questions: List<AsyncUserInputQuestion>) {
    val choices = questions.map { if (it.options.isEmpty()) 0 else -1 }.toMutableStateList()
    val custom = questions.map { "" }.toMutableStateList()
    var sending by mutableStateOf(false)
        private set
    var sent by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private fun answer(index: Int): String {
        val options = questions[index].options
        return if (choices[index] == options.size) custom[index].trim() else options.getOrNull(choices[index]).orEmpty()
    }

    val ready: Boolean get() = !sending && !sent && questions.indices.all { answer(it).isNotBlank() }

    suspend fun submit(send: suspend (String) -> Unit) {
        if (!ready) return
        val text = if (questions.size == 1) answer(0) else questions.indices.joinToString("\n") {
            "${it + 1}. ${questions[it].title}\n${answer(it)}"
        }
        sending = true
        error = null
        try {
            send(text)
            sent = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message?.takeIf { it.isNotBlank() } ?: "回答未发出，请检查连接后重试。"
        } finally {
            sending = false
        }
    }
}

@Composable
internal fun AsyncQuestionCard(state: QuestionAnswerState, onSubmit: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val enabled = !state.sending && !state.sent
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("async_question"),
        color = colors.surfaceVariant,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, colors.outline),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.questions.forEachIndexed { index, question ->
                if (index > 0) HorizontalDivider()
                Text(question.title, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                val options = question.options
                if (options.isNotEmpty()) {
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        (options + "自行填写").forEachIndexed { choice, label ->
                            val selected = state.choices[index] == choice
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) colors.primary.copy(alpha = 0.14f) else colors.surface,
                                border = if (selected) BorderStroke(1.dp, colors.primary) else null,
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 46.dp)
                                        .testTag("async_option_${index}_$choice")
                                        .selectable(selected, enabled, Role.RadioButton) {
                                            state.choices[index] = if (selected) -1 else choice
                                        }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    RadioButton(selected = selected, onClick = null, enabled = enabled)
                                    Text(label, color = colors.onSurface, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
                if (state.choices[index] == options.size) {
                    val focus = remember { FocusRequester() }
                    if (options.isNotEmpty()) LaunchedEffect(Unit) { focus.requestFocus() }
                    OutlinedTextField(
                        value = state.custom[index],
                        onValueChange = { state.custom[index] = it },
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("async_custom_$index"),
                        enabled = enabled,
                        placeholder = { Text("输入你的回答") },
                        maxLines = 5,
                    )
                }
            }
            state.error?.let { Text(it, color = colors.error) }
            Button(
                onClick = onSubmit,
                modifier = Modifier.align(Alignment.End).testTag("async_submit"),
                enabled = state.ready,
            ) {
                val label = when {
                    state.sending -> "正在发送…"
                    state.sent -> "已发送"
                    state.error != null -> "重新发送"
                    else -> "发送回答"
                }
                Text(label, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
