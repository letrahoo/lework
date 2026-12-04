package dev.lework.ui.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset

internal actual fun desktopPrimaryShortcutSymbol(): String = "Ctrl+"

@Composable
internal actual fun ProvideEverforestContextMenu(
    content: @Composable () -> Unit,
) {
    content()
}

@Composable
internal actual fun LeworkDesktopContextMenuHost(
    modifier: Modifier,
    entriesProvider: (rootOffset: Offset) -> List<LeworkContextMenuEntry>,
    content: @Composable () -> Unit,
) {
    Box(modifier = modifier) {
        content()
    }
}
