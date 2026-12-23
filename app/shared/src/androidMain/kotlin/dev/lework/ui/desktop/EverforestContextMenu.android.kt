package dev.lework.ui.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp

internal actual fun desktopPrimaryShortcutSymbol(): String = "Ctrl+"

@Composable
internal actual fun ProvideEverforestContextMenu(
    content: @Composable () -> Unit,
) {
    val copyFeedback = remember { CopyFeedbackController() }
    CompositionLocalProvider(
        LocalCopyFeedbackController provides copyFeedback,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            content()
            CopyFeedbackToastOverlay(
                controller = copyFeedback,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 60.dp),
            )
        }
    }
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
