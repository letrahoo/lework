package dev.lework.ui.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.lework.ui.Everforest
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP: Float = 292f
internal const val DESKTOP_SIDEBAR_MIN_WIDTH_DP: Float = 220f
internal const val DESKTOP_SIDEBAR_MAX_WIDTH_DP: Float = 480f
internal const val DESKTOP_SIDEBAR_COLLAPSE_THRESHOLD_DP: Float = 160f
internal const val DESKTOP_SIDEBAR_REEXPAND_THRESHOLD_DP: Float = 172f
internal const val DESKTOP_SIDEBAR_MIN_CENTER_WIDTH_DP: Float = 320f
internal const val DESKTOP_SIDEBAR_INSPECTOR_DOCK_WIDTH_DP: Float = 420f
internal const val DESKTOP_SIDEBAR_RESIZE_HANDLE_HIT_WIDTH_DP: Float = 10f

internal expect fun desktopHorizontalResizePointerIcon(): PointerIcon
internal expect fun desktopVerticalResizePointerIcon(): PointerIcon
internal expect fun loadDesktopSidebarWidthDp(): Float?
internal expect fun saveDesktopSidebarWidthDp(widthDp: Float?)

internal data class SidebarResizeDragState(
    val startSavedWidthDp: Float,
    val rawTargetWidthDp: Float,
    val previewCollapsed: Boolean = false,
) {
    /**
     * 0f at or above [DESKTOP_SIDEBAR_MIN_WIDTH_DP]; smoothly ramps to 1f as the pointer
     * pulls past minimum width toward [DESKTOP_SIDEBAR_COLLAPSE_THRESHOLD_DP].
     */
    val collapseApproachProgress: Float
        get() = when {
            previewCollapsed -> 1f
            rawTargetWidthDp >= DESKTOP_SIDEBAR_MIN_WIDTH_DP -> 0f
            else -> (
                (DESKTOP_SIDEBAR_MIN_WIDTH_DP - rawTargetWidthDp) /
                    (DESKTOP_SIDEBAR_MIN_WIDTH_DP - DESKTOP_SIDEBAR_COLLAPSE_THRESHOLD_DP)
                ).coerceIn(0f, 1f)
        }

    fun renderedWidthDp(maxWidthDp: Float): Float {
        if (previewCollapsed) return 0f
        val safeMax = maxWidthDp.coerceAtLeast(DESKTOP_SIDEBAR_MIN_WIDTH_DP)
        return rawTargetWidthDp.coerceIn(DESKTOP_SIDEBAR_MIN_WIDTH_DP, safeMax)
    }
}

internal data class SidebarResizeCommitResult(
    val expanded: Boolean,
    val persistedWidthDp: Float,
)

internal fun sanitizeDesktopSidebarWidthDp(rawWidthDp: Float?): Float {
    if (rawWidthDp == null || !rawWidthDp.isFinite()) {
        return DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP
    }
    return rawWidthDp
        .roundToInt()
        .toFloat()
        .coerceIn(DESKTOP_SIDEBAR_MIN_WIDTH_DP, DESKTOP_SIDEBAR_MAX_WIDTH_DP)
}

internal fun computeEffectiveMaxSidebarWidthDp(
    containerWidthDp: Float,
    inspectorDocked: Boolean,
): Float {
    val reservedRight = if (inspectorDocked) DESKTOP_SIDEBAR_INSPECTOR_DOCK_WIDTH_DP else 0f
    val available = containerWidthDp - reservedRight - DESKTOP_SIDEBAR_MIN_CENTER_WIDTH_DP
    return available.coerceIn(DESKTOP_SIDEBAR_MIN_WIDTH_DP, DESKTOP_SIDEBAR_MAX_WIDTH_DP)
}

internal fun updateSidebarResizeDrag(
    current: SidebarResizeDragState,
    rawTargetWidthDp: Float,
): SidebarResizeDragState {
    val nextCollapsed = if (current.previewCollapsed) {
        rawTargetWidthDp < DESKTOP_SIDEBAR_REEXPAND_THRESHOLD_DP
    } else {
        rawTargetWidthDp < DESKTOP_SIDEBAR_COLLAPSE_THRESHOLD_DP
    }
    return current.copy(
        rawTargetWidthDp = rawTargetWidthDp,
        previewCollapsed = nextCollapsed,
    )
}

internal fun commitSidebarResizeDrag(
    drag: SidebarResizeDragState,
    maxWidthDp: Float,
): SidebarResizeCommitResult {
    val safeMax = maxWidthDp.coerceAtLeast(DESKTOP_SIDEBAR_MIN_WIDTH_DP)
    if (drag.previewCollapsed) {
        return SidebarResizeCommitResult(
            expanded = false,
            persistedWidthDp = sanitizeDesktopSidebarWidthDp(drag.startSavedWidthDp),
        )
    }
    val finalWidth = drag.rawTargetWidthDp
        .coerceIn(DESKTOP_SIDEBAR_MIN_WIDTH_DP, safeMax)
        .roundToInt()
        .toFloat()
    return SidebarResizeCommitResult(
        expanded = true,
        persistedWidthDp = finalWidth,
    )
}

@Composable
internal fun DesktopSidebarResizeHandle(
    sidebarVisible: Boolean,
    renderedSidebarWidthDp: Float,
    isDragging: Boolean,
    collapseApproachProgress: Float,
    rootLeftPx: Float,
    onDragStart: (startWidthDp: Float) -> Unit,
    onDragTargetWidth: (rawTargetWidthDp: Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    onDoubleClickReset: () -> Unit,
) {
    val density = LocalDensity.current
    val hoverSource = remember { MutableInteractionSource() }
    val isHovered by hoverSource.collectIsHoveredAsState()
    var handleCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    val currentDensity by rememberUpdatedState(density)
    val currentRenderedWidthDp by rememberUpdatedState(renderedSidebarWidthDp)
    val currentRootLeftPx by rememberUpdatedState(rootLeftPx)
    val currentOnDragStart by rememberUpdatedState(onDragStart)
    val currentOnDragTargetWidth by rememberUpdatedState(onDragTargetWidth)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)
    val currentOnDragCancel by rememberUpdatedState(onDragCancel)
    val currentOnDoubleClickReset by rememberUpdatedState(onDoubleClickReset)

    val handleOffsetXDp = if (sidebarVisible) {
        (renderedSidebarWidthDp - (DESKTOP_SIDEBAR_RESIZE_HANDLE_HIT_WIDTH_DP * 0.5f) + 0.5f).coerceAtLeast(0f)
    } else {
        0f
    }
    val approachingCollapse = isDragging && collapseApproachProgress > 0.01f
    val indicatorColor = when {
        approachingCollapse -> Everforest.BoldGold.copy(alpha = 0.90f)
        isDragging -> Everforest.Green.copy(alpha = 0.85f)
        isHovered -> Everforest.Green.copy(alpha = 0.55f)
        else -> Color.Transparent
    }
    val indicatorWidthDp = if (approachingCollapse) 2.5.dp else 2.dp

    Box(
        modifier = Modifier
            .offset(x = handleOffsetXDp.dp)
            .width(DESKTOP_SIDEBAR_RESIZE_HANDLE_HIT_WIDTH_DP.dp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> handleCoords = coords }
            .hoverable(hoverSource)
            .pointerHoverIcon(desktopHorizontalResizePointerIcon())
            .semantics {
                contentDescription = "拖动调整侧边栏宽度，拖过最小宽度将自动收起；双击恢复默认宽度"
            }
            .testTag("desktop_sidebar_resize_handle")
            .pointerInput(Unit) {
                var lastTapUptimeMs = -1L
                fun pointerContainerX(change: PointerInputChange): Float {
                    val coords = handleCoords
                    if (coords != null && coords.isAttached) {
                        return coords.localToRoot(change.position).x - currentRootLeftPx
                    }
                    return change.position.x
                }

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val densityValue = currentDensity.density.coerceAtLeast(0.5f)
                    val dragSlopPx = 3f * densityValue
                    val downContainerX = pointerContainerX(down)
                    val startWidthDp = currentRenderedWidthDp
                    val grabOffsetPx = downContainerX - (startWidthDp * densityValue)
                    val downUptimeMs = down.uptimeMillis
                    var dragStarted = false
                    var dragCompleted = false
                    var lastRawTargetWidthDp = startWidthDp

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break
                            if (change.changedToUpIgnoreConsumed()) {
                                change.consume()
                                if (dragStarted) {
                                    currentOnDragEnd()
                                } else {
                                    val elapsed = downUptimeMs - lastTapUptimeMs
                                    if (
                                        lastTapUptimeMs >= 0L &&
                                        elapsed in 0L..viewConfiguration.doubleTapTimeoutMillis
                                    ) {
                                        lastTapUptimeMs = -1L
                                        currentOnDoubleClickReset()
                                    } else {
                                        lastTapUptimeMs = change.uptimeMillis
                                    }
                                }
                                dragCompleted = true
                                break
                            }
                            if (!change.pressed) {
                                break
                            }
                            val currentContainerX = pointerContainerX(change)
                            val deltaFromDownPx = currentContainerX - downContainerX
                            if (!dragStarted && abs(deltaFromDownPx) >= dragSlopPx) {
                                dragStarted = true
                                lastTapUptimeMs = -1L
                                currentOnDragStart(startWidthDp)
                            }
                            if (dragStarted) {
                                change.consume()
                                val nextTargetDp = (currentContainerX - grabOffsetPx) / densityValue
                                if (nextTargetDp != lastRawTargetWidthDp) {
                                    lastRawTargetWidthDp = nextTargetDp
                                    currentOnDragTargetWidth(nextTargetDp)
                                }
                            }
                        }
                    } finally {
                        if (dragStarted && !dragCompleted) {
                            currentOnDragCancel()
                        }
                    }
                }
            },
        contentAlignment = if (sidebarVisible) Alignment.Center else Alignment.CenterStart,
    ) {
        if (indicatorColor != Color.Transparent) {
            Box(
                modifier = Modifier
                    .width(indicatorWidthDp)
                    .fillMaxHeight()
                    .background(indicatorColor),
            )
        }
    }
}
