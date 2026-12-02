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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.SessionMode

@Composable
internal fun ExecutionModeDropdownMenu(
    expanded: Boolean,
    selectedMode: SessionMode,
    availableModes: List<SessionMode>,
    onSelectMode: (SessionMode) -> Unit,
    onDismiss: () -> Unit,
) {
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
        Text(
            text = "执行模式",
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = Everforest.CommentGrey,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
        )
        HorizontalDivider(color = Everforest.Bg2)
        for (mode in availableModes) {
            val selected = mode == selectedMode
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
                            text = modeDisplayLabel(mode),
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = titleColor,
                        )
                        Text(
                            text = modeDescription(mode),
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = Everforest.Grey1,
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
                            contentDescription = "当前模式",
                            tint = Everforest.Green,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                } else {
                    null
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                onClick = {
                    onDismiss()
                    onSelectMode(mode)
                },
                modifier = Modifier.testTag("composer_mode_option_${mode.name.lowercase()}"),
            )
        }
    }
}
