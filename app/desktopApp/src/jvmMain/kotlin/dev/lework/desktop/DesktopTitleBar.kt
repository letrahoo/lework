package dev.lework.desktop

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import java.awt.event.MouseEvent

// Maximized macOS windows still show the traffic lights. Fullscreen hides them.
internal fun windowChromeLeadingInset(isMacOs: Boolean, placement: WindowPlacement): Dp =
    if (isMacOs && placement != WindowPlacement.Fullscreen) 68.dp else 0.dp

// Observe unconsumed clicks after the title-bar buttons. WindowDraggableArea moves the
// window along with the cursor, so local pointer coordinates cannot distinguish a drag.
internal fun Modifier.titleBarDoubleClick(onDoubleClick: () -> Unit): Modifier = pointerInput(Unit) {
    var firstClick = false
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val press = currentEvent.nativeEvent as? MouseEvent
        val canComplete = firstClick
        firstClick = false
        if (down.isConsumed || press == null || !press.isTitleBarClick()) return@awaitEachGesture
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.singleOrNull() ?: break
            val mouse = event.nativeEvent as? MouseEvent ?: break
            if (change.isConsumed || !press.stillClickAt(mouse)) break
            if (change.changedToUp()) {
                if (canComplete && press.clickCount == 2) onDoubleClick()
                firstClick = press.clickCount == 1
                break
            }
        }
    }
}

internal fun MouseEvent.isTitleBarClick(): Boolean =
    button == MouseEvent.BUTTON1 && !isPopupTrigger && !isControlDown &&
        !isAltDown && !isShiftDown && !isMetaDown

internal fun MouseEvent.stillClickAt(other: MouseEvent): Boolean =
    locationOnScreen.distance(other.locationOnScreen) <= 4.0
