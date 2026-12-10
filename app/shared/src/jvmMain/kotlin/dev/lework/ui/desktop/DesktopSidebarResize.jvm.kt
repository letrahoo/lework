package dev.lework.ui.desktop

import androidx.compose.ui.input.pointer.PointerIcon
import dev.lework.platform.JvmDesktopRuntime
import java.awt.Cursor

internal object DesktopSidebarResizeTestHooks {
    var savedSidebarWidthDp: Float? = null

    fun reset() {
        savedSidebarWidthDp = null
    }
}

private val HorizontalResizePointerIcon: PointerIcon by lazy {
    runCatching {
        PointerIcon(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR))
    }.getOrDefault(PointerIcon.Default)
}

private val VerticalResizePointerIcon: PointerIcon by lazy {
    runCatching {
        PointerIcon(Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR))
    }.getOrDefault(PointerIcon.Default)
}

internal actual fun desktopHorizontalResizePointerIcon(): PointerIcon = HorizontalResizePointerIcon
internal actual fun desktopVerticalResizePointerIcon(): PointerIcon = VerticalResizePointerIcon

internal actual fun loadDesktopSidebarWidthDp(): Float? =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.loadDesktopSidebarWidthDp()
    } else {
        DesktopSidebarResizeTestHooks.savedSidebarWidthDp
    }

internal actual fun saveDesktopSidebarWidthDp(widthDp: Float?) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.saveDesktopSidebarWidthDp(widthDp)
    } else {
        DesktopSidebarResizeTestHooks.savedSidebarWidthDp = widthDp
    }
}
