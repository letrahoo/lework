package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.isDesktopPlatform
import dev.lework.store.MarkdownImageThumbnailState
import dev.lework.store.isPreviewImagePath
import dev.lework.store.parseLocalFileLink
import kotlinx.coroutines.delay

internal const val MAX_AUTO_INLINE_IMAGES_PER_MESSAGE = 6
private const val INLINE_IMAGE_DEBOUNCE_MS = 100L

internal data class MarkdownInlineImageSpec(
    val alt: String,
    val rawUrl: String,
    val fallbackLabel: String,
)

internal data class MarkdownImageThumbnailHost(
    val hostKey: String,
    val baseDirectory: String? = null,
    val getCached: (rawUrl: String, baseDirectory: String?) -> MarkdownImageThumbnailState?,
    val loadThumbnail: suspend (rawUrl: String, baseDirectory: String?) -> MarkdownImageThumbnailState,
)

internal val LocalMarkdownImageThumbnailHost = compositionLocalOf<MarkdownImageThumbnailHost?> { null }

private data class LocalImageSpanMatch(
    val startInclusive: Int,
    val endExclusive: Int,
    val spec: MarkdownInlineImageSpec,
)

private fun scanInlineLocalImageMatches(text: String): List<LocalImageSpanMatch> {
    if (!text.contains("![")) return emptyList()
    val out = mutableListOf<LocalImageSpanMatch>()
    var i = 0
    val n = text.length
    while (i < n) {
        val ch = text[i]
        // Skip escaped characters (e.g. `\![alt](img.png)`)
        if (ch == '\\' && i + 1 < n) {
            i += 2
            continue
        }
        // Skip inline code spans (`...` or ``...``)
        if (ch == '`') {
            var ticks = 0
            while (i + ticks < n && text[i + ticks] == '`') ticks++
            val end = findMatchingBacktickRun(text, i + ticks, ticks)
            i = if (end != -1) end + ticks else i + ticks
            continue
        }
        if (ch == '!' && text.getOrNull(i + 1) == '[') {
            val labelStart = i + 2
            val closeBracket = text.indexOf(']', labelStart)
            if (
                closeBracket >= labelStart &&
                closeBracket + 1 < n &&
                text[closeBracket + 1] == '(' &&
                !text.substring(labelStart, closeBracket).contains('\n')
            ) {
                val closeParen = findMatchingLinkCloseParen(text, closeBracket + 1)
                if (closeParen > closeBracket + 2) {
                    val alt = text.substring(labelStart, closeBracket).trim()
                    val rawUrl = text.substring(closeBracket + 2, closeParen).trim()
                    val parsed = parseLocalFileLink(rawUrl)
                    if (parsed != null && isPreviewImagePath(parsed.path)) {
                        val fileName = parsed.path
                            .trimEnd('/', '\\')
                            .substringAfterLast('/')
                            .substringAfterLast('\\')
                            .ifBlank { "查看图片" }
                        out.add(
                            LocalImageSpanMatch(
                                startInclusive = i,
                                endExclusive = closeParen + 1,
                                spec = MarkdownInlineImageSpec(
                                    alt = alt,
                                    rawUrl = rawUrl,
                                    fallbackLabel = alt.ifBlank { fileName },
                                ),
                            ),
                        )
                    }
                    i = closeParen + 1
                    continue
                }
            }
        }
        i++
    }
    return out
}

/**
 * Extracts complete local previewable Markdown image references (`![alt](local-image)`) from inline text.
 * External URLs (`http(s)://`), regular `[text](image)` file links, non-image local files, and code spans are ignored.
 */
internal fun extractInlineLocalImages(text: String): List<MarkdownInlineImageSpec> {
    val matches = scanInlineLocalImageMatches(text)
    if (matches.isEmpty()) return emptyList()
    val seenUrls = LinkedHashSet<String>(matches.size)
    val unique = ArrayList<MarkdownInlineImageSpec>(matches.size)
    for (m in matches) {
        if (seenUrls.add(m.spec.rawUrl)) {
            unique.add(m.spec)
        }
    }
    return unique
}

/**
 * Returns `true` when [text] consists exclusively of one or more local previewable `![alt](url)`
 * image references separated only by whitespace.
 */
internal fun isStandaloneLocalImageText(text: String): Boolean {
    val matches = scanInlineLocalImageMatches(text)
    if (matches.isEmpty()) return false
    var cursor = 0
    for (m in matches) {
        for (idx in cursor until m.startInclusive) {
            if (!text[idx].isWhitespace()) return false
        }
        cursor = m.endExclusive
    }
    for (idx in cursor until text.length) {
        if (!text[idx].isWhitespace()) return false
    }
    return true
}

internal fun countBlockInlineLocalImages(block: MdBlock): Int = when (block) {
    is MdBlock.Paragraph -> extractInlineLocalImages(block.text).size
    is MdBlock.ListGroup -> block.items.sumOf { extractInlineLocalImages(it.text).size }
    is MdBlock.Quote -> extractInlineLocalImages(block.lines.joinToString("\n")).size
    else -> 0
}

@Composable
internal fun InlineMarkdownImageGallery(
    images: List<MarkdownInlineImageSpec>,
    imageIndexOffset: Int,
    standalone: Boolean,
    modifier: Modifier = Modifier,
) {
    val thumbnailHost = LocalMarkdownImageThumbnailHost.current ?: return
    if (images.isEmpty()) return
    val onFileLinkClick = LocalFileLinkClickHandler.current
    val isDesktop = isDesktopPlatform()

    if (images.size == 1) {
        val spec = images.first()
        val messageImageIndex = imageIndexOffset
        val autoLoadAllowed = messageImageIndex < MAX_AUTO_INLINE_IMAGES_PER_MESSAGE
        val state = rememberInlineImageThumbnailState(
            host = thumbnailHost,
            rawUrl = spec.rawUrl,
            autoLoadAllowed = autoLoadAllowed,
        )
        DisableSelection {
            Box(modifier = modifier) {
                InlineMarkdownImageCard(
                    spec = spec,
                    state = state,
                    messageImageIndex = messageImageIndex,
                    standalone = standalone,
                    compactStrip = false,
                    isDesktop = isDesktop,
                    onClick = { onFileLinkClick?.invoke(spec.rawUrl) },
                )
            }
        }
        return
    }

    val states = images.mapIndexed { localIdx, spec ->
        val messageImageIndex = imageIndexOffset + localIdx
        val autoLoadAllowed = messageImageIndex < MAX_AUTO_INLINE_IMAGES_PER_MESSAGE
        Triple(
            spec,
            messageImageIndex,
            rememberInlineImageThumbnailState(
                host = thumbnailHost,
                rawUrl = spec.rawUrl,
                autoLoadAllowed = autoLoadAllowed,
            ),
        )
    }

    val anyVisible = standalone || states.any { (_, _, st) -> st !is MarkdownImageThumbnailState.FallbackLink }
    if (!anyVisible) return

    DisableSelection {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            for ((spec, messageImageIndex, state) in states) {
                InlineMarkdownImageCard(
                    spec = spec,
                    state = state,
                    messageImageIndex = messageImageIndex,
                    standalone = standalone,
                    compactStrip = true,
                    isDesktop = isDesktop,
                    onClick = { onFileLinkClick?.invoke(spec.rawUrl) },
                )
            }
        }
    }
}

@Composable
private fun rememberInlineImageThumbnailState(
    host: MarkdownImageThumbnailHost,
    rawUrl: String,
    autoLoadAllowed: Boolean,
): MarkdownImageThumbnailState {
    val initial = remember(host.hostKey, host.baseDirectory, rawUrl, autoLoadAllowed) {
        if (!autoLoadAllowed) {
            MarkdownImageThumbnailState.FallbackLink
        } else {
            host.getCached(rawUrl, host.baseDirectory) ?: MarkdownImageThumbnailState.Loading
        }
    }
    var state by remember(host.hostKey, host.baseDirectory, rawUrl, autoLoadAllowed) {
        mutableStateOf(initial)
    }
    LaunchedEffect(host.hostKey, host.baseDirectory, rawUrl, autoLoadAllowed) {
        if (!autoLoadAllowed) {
            state = MarkdownImageThumbnailState.FallbackLink
            return@LaunchedEffect
        }
        val cached = host.getCached(rawUrl, host.baseDirectory)
        if (cached != null) {
            state = cached
            return@LaunchedEffect
        }
        state = MarkdownImageThumbnailState.Loading
        delay(INLINE_IMAGE_DEBOUNCE_MS)
        state = host.loadThumbnail(rawUrl, host.baseDirectory)
    }
    return state
}

@Composable
private fun InlineMarkdownImageCard(
    spec: MarkdownInlineImageSpec,
    state: MarkdownImageThumbnailState,
    messageImageIndex: Int,
    standalone: Boolean,
    compactStrip: Boolean,
    isDesktop: Boolean,
    onClick: () -> Unit,
) {
    when (state) {
        is MarkdownImageThumbnailState.Loading -> {
            val widthDp = when {
                compactStrip && isDesktop -> 212.dp
                compactStrip -> 176.dp
                isDesktop -> 240.dp
                else -> 196.dp
            }
            val heightDp = when {
                compactStrip && isDesktop -> 136.dp
                compactStrip -> 112.dp
                isDesktop -> 136.dp
                else -> 116.dp
            }
            val shape = RoundedCornerShape(12.dp)
            Surface(
                shape = shape,
                color = Everforest.Bg1,
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier
                    .width(widthDp)
                    .clip(shape)
                    .clickable(onClickLabel = "查看原图", onClick = onClick)
                    .testTag("markdown_inline_image_loading_$messageImageIndex"),
            ) {
                Column {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(heightDp)
                            .background(Everforest.BgDim.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Everforest.Green,
                            )
                            Text(
                                text = "正在加载缩略图…",
                                fontSize = 11.5.sp,
                                color = Everforest.Grey1,
                            )
                        }
                    }
                    HorizontalDivider(color = Everforest.Bg2, thickness = 1.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Image,
                            contentDescription = null,
                            tint = Everforest.Grey1,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = spec.fallbackLabel,
                            fontSize = 12.sp,
                            color = Everforest.Grey2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        is MarkdownImageThumbnailState.Loaded -> {
            val bitmap = rememberBase64ImageBitmap(state.imageBase64)
            if (bitmap == null) {
                if (standalone) {
                    InlineMarkdownImageFallbackChip(
                        label = spec.fallbackLabel,
                        messageImageIndex = messageImageIndex,
                        onClick = onClick,
                    )
                }
                return
            }

            val interactionSource = remember { MutableInteractionSource() }
            val hovered by interactionSource.collectIsHoveredAsState()
            val (cardWidthDp, imageHeightDp) = if (compactStrip) {
                if (isDesktop) 212.dp to 136.dp else 176.dp to 112.dp
            } else {
                computeSingleThumbnailSize(
                    bitmapWidth = bitmap.width,
                    bitmapHeight = bitmap.height,
                    isDesktop = isDesktop,
                )
            }
            val shape = RoundedCornerShape(12.dp)
            val borderColor = if (hovered) Everforest.CodeGreen.copy(alpha = 0.65f) else Everforest.Bg3

            Surface(
                shape = shape,
                color = Everforest.Bg1,
                border = BorderStroke(1.dp, borderColor),
                modifier = Modifier
                    .width(cardWidthDp)
                    .clip(shape)
                    .hoverable(interactionSource)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClickLabel = "查看大图",
                        onClick = onClick,
                    )
                    .testTag("markdown_inline_image_$messageImageIndex"),
            ) {
                Column {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(imageHeightDp)
                            .background(Everforest.BgDim.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = spec.fallbackLabel,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("markdown_inline_image_bitmap_$messageImageIndex"),
                        )
                    }
                    HorizontalDivider(color = Everforest.Bg2, thickness = 1.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = spec.fallbackLabel,
                            fontSize = 12.sp,
                            color = Everforest.Grey2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (compactStrip) "大图" else "查看大图",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (hovered) Everforest.CodeGreen else Everforest.Grey1,
                        )
                    }
                }
            }
        }

        is MarkdownImageThumbnailState.FallbackLink -> {
            if (!standalone) return
            InlineMarkdownImageFallbackChip(
                label = spec.fallbackLabel,
                messageImageIndex = messageImageIndex,
                onClick = onClick,
            )
        }
    }
}

@Composable
private fun InlineMarkdownImageFallbackChip(
    label: String,
    messageImageIndex: Int,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shape = RoundedCornerShape(10.dp)
    Surface(
        shape = shape,
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, if (hovered) Everforest.CodeGreen.copy(alpha = 0.6f) else Everforest.Bg3),
        modifier = Modifier
            .clip(shape)
            .hoverable(interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClickLabel = "查看图片",
                onClick = onClick,
            )
            .testTag("markdown_inline_image_fallback_$messageImageIndex"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Image,
                contentDescription = null,
                tint = Everforest.Green,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = label,
                fontSize = 13.sp,
                color = if (hovered) Everforest.CodeGreen else Everforest.InlineCode,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 260.dp),
            )
            Text(
                text = "点击查看图片",
                fontSize = 11.sp,
                color = Everforest.Grey1,
            )
        }
    }
}

private fun computeSingleThumbnailSize(
    bitmapWidth: Int,
    bitmapHeight: Int,
    isDesktop: Boolean,
): Pair<androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp> {
    val maxW = if (isDesktop) 380f else 280f
    val maxH = if (isDesktop) 240f else 200f
    val minW = if (isDesktop) 168f else 152f
    val minH = if (isDesktop) 96f else 88f
    val aspect = (bitmapWidth.toFloat() / bitmapHeight.toFloat().coerceAtLeast(1f))
        .coerceIn(0.65f, 2.4f)
    val fittedW: Float
    val fittedH: Float
    if (maxW / aspect <= maxH) {
        fittedW = maxW
        fittedH = (maxW / aspect).coerceAtLeast(minH)
    } else {
        fittedH = maxH
        fittedW = (maxH * aspect).coerceAtLeast(minW)
    }
    return fittedW.dp to fittedH.dp
}
