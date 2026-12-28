package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleUiState
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay

private const val SPLASH_FRAME_MS = 32L
private const val SPLASH_SPINNER_DEG_PER_FRAME = 12.5f // ~920ms per revolution
private const val SPLASH_PULSE_STEP_RAD = 0.085f // ~2.35s calm breathing cycle
private const val SPLASH_SQUIRCLE_RADIUS_RATIO = 0.30f

/**
 * Determines whether the pre-workspace auth screen should present the clean borderless
 * launch splash experience rather than the interactive pairing/error card.
 */
internal fun isAuthSplashMode(
    state: ConsoleUiState,
    showManualForm: Boolean,
): Boolean = !state.canReturnToWorkspace &&
    !showManualForm &&
    !state.oauthEnabled &&
    state.discoveredTsnetHubs.isEmpty() &&
    (
        state.connectionStatus == ConnectionStatus.DISCOVERING ||
            state.connectionStatus == ConnectionStatus.CONNECTING ||
            state.connectionStatus == ConnectionStatus.RECONNECTING
        )

/**
 * Platform- and state-aware discovery channels displayed quietly under the status capsule
 * during automatic host discovery so users can see active probing paths at a glance without
 * repeating technical prose.
 */
internal fun splashDiscoveryChannels(
    state: ConsoleUiState,
    isDesktop: Boolean,
): List<String> {
    if (state.connectionStatus != ConnectionStatus.DISCOVERING) return emptyList()
    return buildList {
        if (isDesktop) {
            add("本机服务")
        }
        add("局域网")
        if (state.tsnetStatus.available) {
            add("Tailscale")
        }
        if (!isDesktop && state.pairedHosts.isNotEmpty()) {
            add("已配对主机")
        }
    }
}

@Stable
internal class SplashAnimationPhase(
    val spinnerAngleDeg: State<Float>,
    val pulseProgress: State<Float>,
)

/**
 * Coroutine-driven animation phase for the splash spinner and breathing halo ring.
 * Matches [ProvideSidebarAnimationPhase] by avoiding `rememberInfiniteTransition` so headless
 * Compose UI tests (`waitForIdle()`) complete deterministically while Canvas draw scopes stay
 * recomposition-free.
 */
@Composable
internal fun rememberSplashAnimationPhase(active: Boolean): SplashAnimationPhase {
    val spinnerAngle = remember { mutableFloatStateOf(0f) }
    val pulseProgress = remember { mutableFloatStateOf(0.5f) }

    LaunchedEffect(active) {
        if (!active) {
            pulseProgress.floatValue = 0f
            return@LaunchedEffect
        }
        var rad = 0f
        while (true) {
            delay(SPLASH_FRAME_MS)
            spinnerAngle.floatValue = (spinnerAngle.floatValue + SPLASH_SPINNER_DEG_PER_FRAME) % 360f
            rad = (rad + SPLASH_PULSE_STEP_RAD) % (2f * PI.toFloat())
            pulseProgress.floatValue = (sin(rad) + 1f) * 0.5f
        }
    }

    return remember {
        SplashAnimationPhase(
            spinnerAngleDeg = spinnerAngle,
            pulseProgress = pulseProgress,
        )
    }
}

/**
 * Subtle pine-mint radial aura blended seamlessly into [Everforest.Bg0] so all screen edges
 * remain identical to native OS launch backgrounds (zero flash on cold start).
 */
internal fun Modifier.splashAmbientBackdrop(
    centerYFraction: Float = 0.36f,
): Modifier = drawBehind {
    val isLight = Everforest.isLight
    val isHighContrastDark = !isLight && Everforest.Bg0 == HighContrastDarkPalette.bg0
    val center = Offset(size.width * 0.5f, size.height * centerYFraction)
    val radius = (minOf(size.width, size.height) * 0.72f).coerceAtLeast(160.dp.toPx())
    val primaryWash = if (isLight) {
        Brush.radialGradient(
            0f to Everforest.BgGreen.copy(alpha = 0.52f),
            0.35f to Everforest.BgGreen.copy(alpha = 0.24f),
            0.70f to Everforest.BgGreen.copy(alpha = 0.06f),
            1f to Color.Transparent,
            center = center,
            radius = radius,
        )
    } else {
        val coreAlpha = if (isHighContrastDark) 0.13f else 0.17f
        val midAlpha = if (isHighContrastDark) 0.06f else 0.085f
        val outerAlpha = if (isHighContrastDark) 0.02f else 0.025f
        Brush.radialGradient(
            0f to Everforest.CodeGreen.copy(alpha = coreAlpha),
            0.34f to Everforest.Aqua.copy(alpha = midAlpha),
            0.68f to Everforest.BgGreen.copy(alpha = outerAlpha),
            1f to Color.Transparent,
            center = center,
            radius = radius,
        )
    }
    drawRect(brush = primaryWash)
}

/**
 * Framed Lework brand badge with a refined squircle container and an optional calm breathing
 * concentric outline while auto-discovery or handshake is in flight.
 */
@Composable
internal fun SplashHeroBrandBadge(
    markSize: Dp,
    active: Boolean = false,
    pulseProgress: State<Float>? = null,
    modifier: Modifier = Modifier,
) {
    val rimSize = markSize + 2.dp
    val outerSize = markSize + 28.dp
    val cornerRadius = rimSize * SPLASH_SQUIRCLE_RADIUS_RATIO
    val isLight = Everforest.isLight
    val rimBorderColor = if (isLight) {
        Everforest.Green.copy(alpha = 0.20f)
    } else {
        Everforest.CodeGreen.copy(alpha = 0.32f)
    }
    val haloColor = if (isLight) Everforest.Green else Everforest.CodeGreen

    Box(
        modifier = modifier.size(if (active) outerSize else rimSize),
        contentAlignment = Alignment.Center,
    ) {
        if (active && pulseProgress != null) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val p = pulseProgress.value
                val baseSide = markSize.toPx() + 6.dp.toPx()
                val expand = 18.dp.toPx() * p
                val side = baseSide + expand
                val topLeft = Offset((size.width - side) * 0.5f, (size.height - side) * 0.5f)
                val radius = side * SPLASH_SQUIRCLE_RADIUS_RATIO
                val alpha = (if (isLight) 0.24f else 0.30f) * (1f - p * 0.82f)
                drawRoundRect(
                    color = haloColor.copy(alpha = alpha),
                    topLeft = topLeft,
                    size = Size(side, side),
                    cornerRadius = CornerRadius(radius, radius),
                    style = Stroke(width = 1.25.dp.toPx()),
                )
            }
        }
        Surface(
            shape = RoundedCornerShape(cornerRadius),
            color = Color.Transparent,
            border = BorderStroke(0.9.dp, rimBorderColor),
            modifier = Modifier.size(rimSize),
        ) {
            Box(contentAlignment = Alignment.Center) {
                LeworkBrandMark(size = markSize)
            }
        }
    }
}

/**
 * Crisp tracked arc spinner used inside the splash and auth status capsules.
 */
@Composable
internal fun SplashArcSpinner(
    angleDeg: State<Float>,
    size: Dp = 16.dp,
    strokeWidth: Dp = 2.dp,
    modifier: Modifier = Modifier,
) {
    val accent = if (Everforest.isLight) Everforest.Green else Everforest.CodeGreen
    val track = accent.copy(alpha = 0.22f)
    Canvas(modifier = modifier.size(size)) {
        val strokePx = strokeWidth.toPx()
        val inset = strokePx * 0.5f
        val diameter = (minOf(this.size.width, this.size.height) - strokePx).coerceAtLeast(1f)
        val topLeft = Offset(inset, inset)
        val arcSize = Size(diameter, diameter)
        val stroke = Stroke(width = strokePx, cap = StrokeCap.Round)
        drawArc(
            color = track,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke,
        )
        drawArc(
            color = accent,
            startAngle = angleDeg.value - 90f,
            sweepAngle = 114f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke,
        )
    }
}

/**
 * High-contrast status capsule showing the active connection or discovery phase.
 */
@Composable
internal fun SplashStatusPill(
    statusText: String,
    angleDeg: State<Float>,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg3),
        modifier = modifier.testTag("auth_splash_status_pill"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SplashArcSpinner(
                angleDeg = angleDeg,
                size = 16.dp,
                strokeWidth = 2.dp,
            )
            Text(
                text = statusText,
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.Medium,
                color = Everforest.Fg,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Quiet dot-led row indicating which discovery channels are currently being probed.
 */
@Composable
internal fun SplashDiscoveryChannelsRow(
    channels: List<String>,
    modifier: Modifier = Modifier,
) {
    if (channels.isEmpty()) return
    val dotColor = if (Everforest.isLight) Everforest.Green else Everforest.CodeGreen
    Row(
        modifier = modifier.testTag("auth_splash_channels"),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (channel in channels) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(dotColor.copy(alpha = 0.85f)),
                )
                Text(
                    text = channel,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Grey2,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Clearly interactive secondary action pill for switching into manual connection / pairing link entry.
 */
@Composable
internal fun SplashManualActionButton(
    label: String,
    isMobile: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(999.dp)
    val accent = if (Everforest.isLight) Everforest.Green else Everforest.CodeGreen
    Surface(
        shape = shape,
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg3),
        modifier = modifier
            .clip(shape)
            .clickable(onClick = onClick)
            .testTag("auth_btn_toggle_manual"),
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = if (isMobile) 44.dp else 38.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = label,
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.Medium,
                color = Everforest.Fg,
                maxLines = 1,
            )
        }
    }
}

/**
 * High-contrast error banner used inside the interactive auth card when discovery or handshake fails.
 */
@Composable
internal fun AuthErrorCallout(
    message: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgRed.copy(alpha = if (Everforest.isLight) 0.96f else 0.78f),
        border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.52f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("auth_error_callout"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = Everforest.Red,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(17.dp),
            )
            Text(
                text = message,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = Everforest.Fg,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * Borderless, full-bleed launch splash layout shared by Mobile and Desktop clients while
 * automatically discovering or connecting to a Lework Hub host.
 */
@Composable
internal fun AuthSplashLayout(
    title: String,
    subtitle: String,
    statusText: String,
    discoveryChannels: List<String>,
    manualActionLabel: String,
    versionLabel: String,
    isMobile: Boolean,
    onOpenManualForm: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val anim = rememberSplashAnimationPhase(active = true)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .testTag("auth_splash_container"),
    ) {
        val viewportHeight = maxHeight
        val opticalLift = (viewportHeight * 0.055f).coerceIn(0.dp, 48.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = viewportHeight)
                    .padding(
                        horizontal = if (isMobile) 24.dp else 32.dp,
                        vertical = if (isMobile) 16.dp else 20.dp,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Spacer(Modifier.height(4.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = opticalLift),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    SplashHeroBrandBadge(
                        markSize = if (isMobile) 76.dp else 70.dp,
                        active = true,
                        pulseProgress = anim.pulseProgress,
                    )

                    Spacer(Modifier.height(14.dp))

                    Text(
                        text = title,
                        fontSize = if (isMobile) 28.sp else 26.sp,
                        lineHeight = if (isMobile) 34.sp else 32.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.4).sp,
                        color = Everforest.BoldFg,
                        textAlign = TextAlign.Center,
                    )

                    Spacer(Modifier.height(6.dp))

                    Text(
                        text = subtitle,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Grey2,
                        textAlign = TextAlign.Center,
                    )

                    Spacer(Modifier.height(26.dp))

                    SplashStatusPill(
                        statusText = statusText,
                        angleDeg = anim.spinnerAngleDeg,
                        modifier = Modifier.widthIn(max = if (isMobile) 340.dp else 420.dp),
                    )

                    if (discoveryChannels.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        SplashDiscoveryChannelsRow(channels = discoveryChannels)
                    }
                }

                Column(
                    modifier = Modifier.padding(top = 24.dp, bottom = if (isMobile) 8.dp else 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    SplashManualActionButton(
                        label = manualActionLabel,
                        isMobile = isMobile,
                        onClick = onOpenManualForm,
                    )

                    Text(
                        text = versionLabel,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.25.sp,
                        color = Everforest.Grey2.copy(alpha = 0.85f),
                        modifier = Modifier.testTag("auth_version_label"),
                    )
                }
            }
        }
    }
}
