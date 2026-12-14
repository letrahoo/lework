package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selectableGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Semantic theme modes supported across Desktop and Mobile Lework clients.
 */
enum class ConsoleThemeMode(
    val wireId: String,
    val title: String,
    val subtitle: String,
) {
    EVERFOREST(
        wireId = "everforest",
        title = "Everforest 暗色",
        subtitle = "经典暖调低眩光终端色",
    ),
    HIGH_CONTRAST_DARK(
        wireId = "high_contrast_dark",
        title = "高对比度暗色",
        subtitle = "纯黑底色与亮白文字，边缘锐利醒目",
    ),
    HIGH_CONTRAST_LIGHT(
        wireId = "high_contrast_light",
        title = "高对比度亮色",
        subtitle = "纸白底色与深墨黑字，强光环境清晰可读",
    );

    val palette: ConsolePalette
        get() = when (this) {
            EVERFOREST -> EverforestPalette
            HIGH_CONTRAST_DARK -> HighContrastDarkPalette
            HIGH_CONTRAST_LIGHT -> HighContrastLightPalette
        }

    companion object {
        fun fromWire(raw: String?): ConsoleThemeMode {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireId == normalized } ?: EVERFOREST
        }
    }
}

/**
 * Complete semantic token palette backing all Lework console surfaces, typography, and ANSI accents.
 */
@Immutable
data class ConsolePalette(
    val isLight: Boolean,
    // Surfaces & Borders
    val bgDim: Color,
    val bg0: Color,
    val bg1: Color,
    val bg2: Color,
    val bg3: Color,
    val bg4: Color,
    val bgGreen: Color,
    val bgVisual: Color,
    val bgYellow: Color,
    val bgRed: Color,
    val bgBlue: Color,
    // Reading Hierarchy
    val fg: Color,
    val boldFg: Color,
    val headingWarm: Color,
    val inlineCode: Color,
    val softSand: Color,
    val softSage: Color,
    val softRed: Color,
    // UI Chrome Accents
    val boldGold: Color,
    val codeGreen: Color,
    val commentGrey: Color,
    val faintGrey: Color,
    // Neutral Greys
    val grey0: Color,
    val grey1: Color,
    val grey2: Color,
    // ANSI 1~6 & Badge Accents
    val red: Color,
    val green: Color,
    val yellow: Color,
    val blue: Color,
    val purple: Color,
    val aqua: Color,
    val orange: Color,
) {
    fun toMaterialColorScheme(): ColorScheme = if (isLight) {
        lightColorScheme(
            primary = green,
            onPrimary = bg0,
            secondary = codeGreen,
            onSecondary = bg0,
            tertiary = boldGold,
            onTertiary = bg0,
            background = bg0,
            onBackground = fg,
            surface = bg1,
            onSurface = fg,
            surfaceVariant = bg2,
            onSurfaceVariant = grey2,
            outline = bg3,
            error = red,
            onError = bg0,
        )
    } else {
        darkColorScheme(
            primary = green,
            onPrimary = bgDim,
            secondary = codeGreen,
            onSecondary = bgDim,
            tertiary = boldGold,
            onTertiary = bgDim,
            background = bg0,
            onBackground = fg,
            surface = bg1,
            onSurface = fg,
            surfaceVariant = bg2,
            onSurfaceVariant = grey2,
            outline = bg3,
            error = red,
            onError = bg0,
        )
    }

    fun toSelectionColors(): TextSelectionColors = TextSelectionColors(
        handleColor = boldGold,
        backgroundColor = blue.copy(alpha = if (isLight) 0.22f else 0.34f),
    )
}

/**
 * Everforest Dark (Custom Low-Glare Terminal Edition) — tuned for warm
 * terminal readability across Compose Multiplatform screens.
 */
internal val EverforestPalette = ConsolePalette(
    isLight = false,
    bgDim = Color(0xFF232A2E),
    bg0 = Color(0xFF2D353B),
    bg1 = Color(0xFF343F44),
    bg2 = Color(0xFF3D484D),
    bg3 = Color(0xFF475258),
    bg4 = Color(0xFF4F585E),
    bgGreen = Color(0xFF425047),
    bgVisual = Color(0xFF543A48),
    bgYellow = Color(0xFF4D4C43),
    bgRed = Color(0xFF514045),
    bgBlue = Color(0xFF3A515D),
    fg = Color(0xFFD8CAAC),
    boldFg = Color(0xFFE5DCC8),
    headingWarm = Color(0xFFE3D5B5),
    inlineCode = Color(0xFF9AB0C1),
    softSand = Color(0xFFD9C59E),
    softSage = Color(0xFF9EB89F),
    softRed = Color(0xFFD48A8C),
    boldGold = Color(0xFFE6C384),
    codeGreen = Color(0xFF83C995),
    commentGrey = Color(0xFF859289),
    faintGrey = Color(0xBF859289),
    grey0 = Color(0xFF7A8478),
    grey1 = Color(0xFF859289),
    grey2 = Color(0xFF9DA9A0),
    red = Color(0xFFE67E80),
    green = Color(0xFFA7C080),
    yellow = Color(0xFFDBBC7F),
    blue = Color(0xFF7FBBB3),
    purple = Color(0xFFD699B6),
    aqua = Color(0xFF83C092),
    orange = Color(0xFFE69875),
)

/**
 * High-Contrast Dark — WCAG AAA crisp near-black surfaces, bright white copy, and sharp borders.
 */
internal val HighContrastDarkPalette = ConsolePalette(
    isLight = false,
    bgDim = Color(0xFF0D0E10),
    bg0 = Color(0xFF151517),
    bg1 = Color(0xFF1E2024),
    bg2 = Color(0xFF282C32),
    bg3 = Color(0xFF3E444E),
    bg4 = Color(0xFF525A66),
    bgGreen = Color(0xFF123528),
    bgVisual = Color(0xFF3B1D36),
    bgYellow = Color(0xFF382E12),
    bgRed = Color(0xFF3D1A1E),
    bgBlue = Color(0xFF162C46),
    fg = Color(0xFFF9FAFB),
    boldFg = Color(0xFFFFFFFF),
    headingWarm = Color(0xFFFFFFFF),
    inlineCode = Color(0xFF93C5FD),
    softSand = Color(0xFFFDE68A),
    softSage = Color(0xFF86EFAC),
    softRed = Color(0xFFFCA5A5),
    boldGold = Color(0xFFFBBF24),
    codeGreen = Color(0xFF4ADE80),
    commentGrey = Color(0xFFB8C0CC),
    faintGrey = Color(0xD9B8C0CC),
    grey0 = Color(0xFFA3ACB9),
    grey1 = Color(0xFFB8C0CC),
    grey2 = Color(0xFFD1D7E0),
    red = Color(0xFFF87171),
    green = Color(0xFF34D399),
    yellow = Color(0xFFFACC15),
    blue = Color(0xFF60A5FA),
    purple = Color(0xFFE879F9),
    aqua = Color(0xFF2DD4BF),
    orange = Color(0xFFFB923C),
)

/**
 * High-Contrast Light — WCAG AAA paper-white surfaces with deep ink typography for bright daylight use.
 */
internal val HighContrastLightPalette = ConsolePalette(
    isLight = true,
    bgDim = Color(0xFFF1F5F9),
    bg0 = Color(0xFFFFFFFF),
    bg1 = Color(0xFFF8FAFC),
    bg2 = Color(0xFFE2E8F0),
    bg3 = Color(0xFF94A3B8),
    bg4 = Color(0xFF64748B),
    bgGreen = Color(0xFFDCFCE7),
    bgVisual = Color(0xFFFCE7F3),
    bgYellow = Color(0xFFFEF3C7),
    bgRed = Color(0xFFFEE2E2),
    bgBlue = Color(0xFFDBEAFE),
    fg = Color(0xFF0F1115),
    boldFg = Color(0xFF000000),
    headingWarm = Color(0xFF090D16),
    inlineCode = Color(0xFF1E40AF),
    softSand = Color(0xFF78350F),
    softSage = Color(0xFF166534),
    softRed = Color(0xFF991B1B),
    boldGold = Color(0xFF92400E),
    codeGreen = Color(0xFF0F766E),
    commentGrey = Color(0xFF334155),
    faintGrey = Color(0xD9334155),
    grey0 = Color(0xFF475569),
    grey1 = Color(0xFF334155),
    grey2 = Color(0xFF1E293B),
    red = Color(0xFFB91C1C),
    green = Color(0xFF1B4A3A),
    yellow = Color(0xFF854D0E),
    blue = Color(0xFF1D4ED8),
    purple = Color(0xFF7E22CE),
    aqua = Color(0xFF0E7490),
    orange = Color(0xFFC2410C),
)

val LocalConsolePalette = compositionLocalOf { EverforestPalette }

/**
 * Compose-snapshot-reactive semantic color facade so all existing `Everforest.*` UI sites
 * automatically recompose when [ProvideConsoleTheme] switches between theme modes.
 */
internal object Everforest {
    internal var activePalette: ConsolePalette by mutableStateOf(EverforestPalette)

    val isLight: Boolean get() = activePalette.isLight

    // Surfaces & Borders
    val BgDim: Color get() = activePalette.bgDim
    val Bg0: Color get() = activePalette.bg0
    val Bg1: Color get() = activePalette.bg1
    val Bg2: Color get() = activePalette.bg2
    val Bg3: Color get() = activePalette.bg3
    val Bg4: Color get() = activePalette.bg4
    val BgGreen: Color get() = activePalette.bgGreen
    val BgVisual: Color get() = activePalette.bgVisual
    val BgYellow: Color get() = activePalette.bgYellow
    val BgRed: Color get() = activePalette.bgRed
    val BgBlue: Color get() = activePalette.bgBlue

    // Reading Hierarchy
    val Fg: Color get() = activePalette.fg
    val BoldFg: Color get() = activePalette.boldFg
    val HeadingWarm: Color get() = activePalette.headingWarm
    val InlineCode: Color get() = activePalette.inlineCode
    val SoftSand: Color get() = activePalette.softSand
    val SoftSage: Color get() = activePalette.softSage
    val SoftRed: Color get() = activePalette.softRed

    // UI Chrome Accents (Buttons, Active Badges)
    val BoldGold: Color get() = activePalette.boldGold
    val CodeGreen: Color get() = activePalette.codeGreen
    val CommentGrey: Color get() = activePalette.commentGrey
    val FaintGrey: Color get() = activePalette.faintGrey

    // Neutral Greys
    val Grey0: Color get() = activePalette.grey0
    val Grey1: Color get() = activePalette.grey1
    val Grey2: Color get() = activePalette.grey2

    // ANSI 1~6 & Badge Accents
    val Red: Color get() = activePalette.red
    val Green: Color get() = activePalette.green
    val Yellow: Color get() = activePalette.yellow
    val Blue: Color get() = activePalette.blue
    val Purple: Color get() = activePalette.purple
    val Aqua: Color get() = activePalette.aqua
    val Orange: Color get() = activePalette.orange
}

internal val EverforestColorScheme: ColorScheme
    get() = Everforest.activePalette.toMaterialColorScheme()

internal val EverforestTextSelectionColors: TextSelectionColors
    get() = Everforest.activePalette.toSelectionColors()

/**
 * Root theme provider wiring [LocalConsolePalette], [Everforest.activePalette],
 * [MaterialTheme] (`lightColorScheme` / `darkColorScheme`), and [LocalTextSelectionColors].
 */
@Composable
fun ProvideConsoleTheme(
    mode: ConsoleThemeMode,
    content: @Composable () -> Unit,
) {
    val palette = mode.palette
    if (Everforest.activePalette != palette) {
        Everforest.activePalette = palette
    }
    val colorScheme = remember(palette) { palette.toMaterialColorScheme() }
    val selectionColors = remember(palette) { palette.toSelectionColors() }
    CompositionLocalProvider(
        LocalConsolePalette provides palette,
        LocalTextSelectionColors provides selectionColors,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content,
        )
    }
}

/**
 * WCAG 2.1 relative luminance (`0.0` darkest black .. `1.0` pure white).
 */
fun wcagRelativeLuminance(color: Color): Double {
    fun linearize(channel: Float): Double {
        val c = channel.toDouble().coerceIn(0.0, 1.0)
        return if (c <= 0.04045) {
            c / 12.92
        } else {
            ((c + 0.055) / 1.055).pow(2.4)
        }
    }
    val r = linearize(color.red)
    val g = linearize(color.green)
    val b = linearize(color.blue)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

/**
 * WCAG 2.1 contrast ratio (`1.0` .. `21.0`) between two opaque colors.
 */
fun wcagContrastRatio(foreground: Color, background: Color): Double {
    val l1 = wcagRelativeLuminance(foreground)
    val l2 = wcagRelativeLuminance(background)
    val lighter = max(l1, l2)
    val darker = min(l1, l2)
    return (lighter + 0.05) / (darker + 0.05)
}

/**
 * 3-chip theme switcher shared between Desktop settings (`compact = false`) and
 * Mobile navigation drawer footer (`compact = true`).
 */
@Composable
fun ThemeModeSelector(
    selectedMode: ConsoleThemeMode,
    onSelectMode: (ConsoleThemeMode) -> Unit,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (compact) {
        Surface(
            shape = RoundedCornerShape(9.dp),
            color = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg3),
            modifier = modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) { selectableGroup() }
                .testTag("theme_mode_selector"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (mode in ConsoleThemeMode.entries) {
                    val isSelected = mode == selectedMode
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = if (isSelected) Everforest.BgGreen else Color.Transparent,
                        border = if (isSelected) {
                            BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.45f))
                        } else {
                            null
                        },
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(7.dp))
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = { onSelectMode(mode) },
                            )
                            .testTag("theme_chip_${mode.wireId}"),
                    ) {
                        Box(
                            modifier = Modifier.heightIn(min = 44.dp).padding(horizontal = 3.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = mode.title,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isSelected) Everforest.Green else Everforest.Fg,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
    } else {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .semantics(mergeDescendants = true) { selectableGroup() }
                .testTag("theme_mode_selector"),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (mode in ConsoleThemeMode.entries) {
                val isSelected = mode == selectedMode
                val preview = mode.palette
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isSelected) Everforest.BgGreen else Everforest.Bg1,
                    border = BorderStroke(
                        width = if (isSelected) 1.5.dp else 1.dp,
                        color = if (isSelected) Everforest.Green else Everforest.Bg3,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(10.dp))
                        .selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = { onSelectMode(mode) },
                        )
                        .testTag("theme_chip_${mode.wireId}"),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(preview.bg0)
                                    .border(1.dp, preview.bg3, RoundedCornerShape(5.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "Aa",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = preview.fg,
                                )
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(preview.green),
                                )
                            }
                            if (isSelected) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(Everforest.Green),
                                )
                            }
                        }
                        Text(
                            text = mode.title,
                            fontSize = 12.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isSelected) Everforest.Green else Everforest.Fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = mode.subtitle,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp,
                            color = Everforest.CommentGrey,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
