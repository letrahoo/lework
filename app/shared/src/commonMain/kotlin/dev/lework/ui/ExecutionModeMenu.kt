package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.SessionMode
import dev.lework.store.ConsoleUiState

@Composable
internal fun ExecutionModeDropdownMenu(
    expanded: Boolean,
    state: ConsoleUiState,
    onRestartWithMode: ((SessionMode) -> Unit)?,
    onSelectMode: (SessionMode) -> Unit,
    onDismiss: () -> Unit,
) {
    var pendingMode by remember(expanded, state.activeDraftKey, state.canRestartCodexTurn) {
        mutableStateOf<SessionMode?>(null)
    }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = Everforest.Bg1,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, Everforest.Bg3),
        modifier = Modifier
            .widthIn(min = 264.dp, max = 320.dp)
            .testTag("composer_mode_menu"),
    ) {
        val target = pendingMode
        if (target != null && onRestartWithMode != null && state.canRestartCodexTurn) {
            Text(
                text = "切换到「${modeDisplayLabel(target, state.selectedEngineId)}」",
                color = Everforest.Fg,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            )
            DropdownMenuItem(
                text = { Text("从下一条消息开始，本轮保持原模式", color = Everforest.Fg, fontSize = 13.sp) },
                onClick = {
                    onDismiss()
                    onSelectMode(target)
                },
                modifier = Modifier.testTag("composer_mode_next"),
            )
            HorizontalDivider(color = Everforest.Bg2)
            DropdownMenuItem(
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("停止本轮并用新模式继续", color = Everforest.BoldGold, fontSize = 13.sp)
                        Text("取消待处理的审批，保留已完成的改动", color = Everforest.Grey2, fontSize = 12.sp)
                    }
                },
                onClick = {
                    onDismiss()
                    onRestartWithMode(target)
                },
                modifier = Modifier.testTag("composer_mode_restart"),
            )
            return@DropdownMenu
        }
        Text(
            text = when {
                !state.codexModeForNextMessage -> "执行模式"
                !state.activeSession?.queuedPrompts.isNullOrEmpty() -> "仅用于新消息，本轮和已排队的消息保持原模式"
                state.canRestartCodexTurn && onRestartWithMode != null -> "选择模式后可停止本轮并继续"
                else -> "下一条新消息生效，本轮保持原模式"
            },
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = Everforest.Grey2,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
        )
        HorizontalDivider(color = Everforest.Bg2)
        for (mode in state.availableModes) {
            val selected = mode == state.selectedMode
            val accent = modeAccentColor(mode)
            val titleColor = when {
                mode == SessionMode.BYPASS_PERMISSIONS -> Everforest.SoftRed
                selected -> Everforest.Fg
                else -> Everforest.Fg.copy(alpha = 0.92f)
            }
            DropdownMenuItem(
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = modeDisplayLabel(mode, state.selectedEngineId),
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = titleColor,
                        )
                        Text(
                            text = modeDescription(mode, state.selectedEngineId),
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = Everforest.Grey2,
                        )
                    }
                },
                leadingIcon = {
                    Icon(
                        imageVector = modeIcon(mode),
                        contentDescription = null,
                        tint = if (selected) accent else accent.copy(alpha = 0.78f),
                        modifier = Modifier.size(16.dp),
                    )
                },
                trailingIcon = if (selected) {
                    {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = if (state.codexModeForNextMessage) "下一条消息的模式" else "当前模式",
                            tint = Everforest.Green,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                } else {
                    null
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                onClick = {
                    if (state.canRestartCodexTurn && onRestartWithMode != null) {
                        pendingMode = mode
                    } else {
                        onDismiss()
                        onSelectMode(mode)
                    }
                },
                modifier = Modifier.testTag("composer_mode_option_${mode.name.lowercase()}"),
            )
        }
    }
}
