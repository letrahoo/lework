package dev.lework.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.decodeImageBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
@Composable
internal fun LinkedImagePreview(name: String, imageBase64: String) = key(imageBase64) {
    // Keep one full-resolution bitmap for the lifetime of this preview, outside the thumbnail cache.
    var loaded by remember { mutableStateOf(false) }
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var fullscreen by remember { mutableStateOf(false) }
    LaunchedEffect(imageBase64) {
        bitmap = withContext(Dispatchers.Default) {
            try {
                decodeImageBytes(Base64.decode(imageBase64))
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        loaded = true
    }
    val image = bitmap
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            !loaded -> CircularProgressIndicator(Modifier.size(22.dp), color = Everforest.Green)
            image == null -> Text("图片无法解码，请检查文件是否完整。", color = Everforest.Fg)
            else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Image(
                    bitmap = image,
                    contentDescription = name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                        .testTag("file_preview_image")
                        .clickable(onClickLabel = "全屏查看") { fullscreen = true }
                        .padding(10.dp),
                )
                Text(
                    "${image.width} × ${image.height}  ·  点击全屏查看",
                    color = Everforest.Grey2, fontSize = 12.sp, modifier = Modifier.padding(bottom = 10.dp),
                )
            }
        }
    }
    if (fullscreen && image != null) {
        ImageLightboxDialog(
            imagesBase64 = listOf(imageBase64),
            loadedImage = image,
            onDismiss = { fullscreen = false },
        )
    }
}

@Composable
internal fun ZoomablePreviewImage(bitmap: ImageBitmap, onDismiss: () -> Unit) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    var zoom by remember(bitmap, size) { mutableStateOf(1f) }
    var offset by remember(bitmap, size) { mutableStateOf(Offset.Zero) }
    val dismiss by rememberUpdatedState(onDismiss)
    fun transform(center: Offset, pan: Offset, factor: Float) {
        val next = (zoom * factor).coerceIn(1f, 6f)
        val fit = minOf(size.width.toFloat() / bitmap.width, size.height.toFloat() / bitmap.height)
        val maxX = ((bitmap.width * fit * next - size.width) / 2f).coerceAtLeast(0f)
        val maxY = ((bitmap.height * fit * next - size.height) / 2f).coerceAtLeast(0f)
        val anchor = center - Offset(size.width / 2f, size.height / 2f)
        val moved = anchor + (offset - anchor) * (next / zoom) + pan
        offset = Offset(moved.x.coerceIn(-maxX, maxX), moved.y.coerceIn(-maxY, maxY))
        zoom = next
    }
    Box(
        Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 56.dp).clipToBounds()
            .testTag("image_lightbox_view")
            .semantics { stateDescription = "缩放 ${(zoom * 100).toInt()}%" }
            .onSizeChanged { size = it }
            .pointerInput(bitmap, size) {
                detectTapGestures(
                    onTap = { dismiss() },
                    onDoubleTap = { transform(it, Offset.Zero, if (zoom > 1f) 1f / zoom else 2.5f) },
                )
            }
            .pointerInput(bitmap, size) {
                detectTransformGestures { center, pan, scale, _ -> transform(center, pan, scale) }
            },
    ) {
        Image(
            bitmap = bitmap, contentDescription = "图片预览", contentScale = ContentScale.Fit,
            filterQuality = FilterQuality.Medium,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = zoom
                scaleY = zoom
                translationX = offset.x
                translationY = offset.y
            },
        )
    }
}
