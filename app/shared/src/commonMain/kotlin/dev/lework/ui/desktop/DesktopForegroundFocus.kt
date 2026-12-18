package dev.lework.ui.desktop

internal enum class DesktopNonComposerFocusRegion {
    SIDEBAR_SEARCH,
    TERMINAL,
    INSPECTOR,
    APPROVAL_BANNER,
}

internal data class DesktopComposerFocusContext(
    val hasEnteredWorkspace: Boolean,
    val hasBlockingModal: Boolean,
    val hasActiveEscapeOverlay: Boolean,
    val hasOtherFocusedInput: Boolean,
    val hadNonComposerFocusBeforeBackground: Boolean = false,
    val terminalOpenAndFocusedOrMaximized: Boolean = false,
    val isDraggingSidebar: Boolean = false,
)

internal fun resolveActiveNonComposerFocusRegion(
    sidebarSearchFocused: Boolean,
    terminalOpenAndFocused: Boolean,
    inspectorOpenAndFocused: Boolean,
    approvalBannerFocused: Boolean,
): DesktopNonComposerFocusRegion? = when {
    terminalOpenAndFocused -> DesktopNonComposerFocusRegion.TERMINAL
    sidebarSearchFocused -> DesktopNonComposerFocusRegion.SIDEBAR_SEARCH
    inspectorOpenAndFocused -> DesktopNonComposerFocusRegion.INSPECTOR
    approvalBannerFocused -> DesktopNonComposerFocusRegion.APPROVAL_BANNER
    else -> null
}

internal fun isNonComposerRegionStillEligible(
    region: DesktopNonComposerFocusRegion?,
    sidebarExpanded: Boolean,
    terminalOpen: Boolean,
    inspectorOpen: Boolean,
    approvalBannerVisible: Boolean,
): Boolean = when (region) {
    null -> false
    DesktopNonComposerFocusRegion.SIDEBAR_SEARCH -> sidebarExpanded
    DesktopNonComposerFocusRegion.TERMINAL -> terminalOpen
    DesktopNonComposerFocusRegion.INSPECTOR -> inspectorOpen
    DesktopNonComposerFocusRegion.APPROVAL_BANNER -> approvalBannerVisible
}

/**
 * Pure decision policy for whether returning Lework Desktop to the foreground should
 * automatically focus the main conversation composer input.
 *
 * Auto-focuses only when the user is in the main workspace with no open modal/overlay,
 * no active timeline selection or inline editor, and no other non-composer input/terminal
 * holding (or having held right before backgrounding) keyboard focus.
 */
internal fun shouldAutoFocusComposerOnForeground(ctx: DesktopComposerFocusContext): Boolean {
    if (!ctx.hasEnteredWorkspace) return false
    if (ctx.hasBlockingModal) return false
    if (ctx.hasActiveEscapeOverlay) return false
    if (ctx.hasOtherFocusedInput) return false
    if (ctx.hadNonComposerFocusBeforeBackground) return false
    if (ctx.terminalOpenAndFocusedOrMaximized) return false
    if (ctx.isDraggingSidebar) return false
    return true
}
