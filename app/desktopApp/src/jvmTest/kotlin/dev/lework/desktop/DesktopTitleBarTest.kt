package dev.lework.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopTitleBarTest {
    @Test
    fun macReservesSpaceForWindowControlsExceptInFullscreen() {
        assertEquals(68.dp, windowChromeLeadingInset(true, WindowPlacement.Floating))
        assertEquals(68.dp, windowChromeLeadingInset(true, WindowPlacement.Maximized))
        assertEquals(0.dp, windowChromeLeadingInset(true, WindowPlacement.Fullscreen))
    }

    @Test
    fun otherPlatformsNeverReserveMacWindowControls() {
        for (placement in WindowPlacement.entries) {
            assertEquals(0.dp, windowChromeLeadingInset(false, placement))
        }
    }
}
