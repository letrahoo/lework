@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lework.platform.MobileTsnetStatus
import dev.lework.platform.decodeImageBytes
import dev.lework.platform.dismissNativeKeyboard
import dev.lework.platform.epochMillis
import dev.lework.platform.localDateTimeParts
import dev.lework.protocol.*
import dev.lework.store.*
import kotlin.io.encoding.Base64

private fun extractEndpointHost(baseUrl: String): String {
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return ""
    val authority = trimmed
        .substringAfter("://", trimmed)
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
        .substringAfterLast('@')
    val rawHost = when {
        authority.startsWith("[") -> {
            val closeIdx = authority.indexOf(']')
            if (closeIdx > 1) authority.substring(1, closeIdx) else authority.removePrefix("[")
        }
        authority.count { it == ':' } == 1 -> authority.substringBefore(':')
        else -> authority
    }
    return rawHost.substringBefore('%').trim().trimEnd('.').lowercase()
}

private fun parseIpv4Octets(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = IntArray(4)
    for (i in 0 until 4) {
        val value = parts[i].toIntOrNull() ?: return null
        if (value !in 0..255) return null
        octets[i] = value
    }
    return octets
}

internal fun isTailscaleEndpoint(baseUrl: String, tsnetStatus: MobileTsnetStatus? = null): Boolean {
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return false
    val normalizedBase = trimmed.trimEnd('/').lowercase()
    val matchesTsnetProxy = tsnetStatus?.peers?.any { peer ->
        val proxy = peer.localProxyUrl?.trim()?.trimEnd('/')?.lowercase().orEmpty()
        proxy.isNotEmpty() && (normalizedBase == proxy || normalizedBase.startsWith("$proxy/"))
    } == true
    if (matchesTsnetProxy) return true
    val host = extractEndpointHost(trimmed)
    if (host.endsWith(".ts.net") || host.startsWith("fd7a:115c:a1e0:")) return true
    val octets = parseIpv4Octets(host)
    return octets != null && octets[0] == 100 && octets[1] in 64..127
}

internal fun isLoopbackEndpoint(baseUrl: String, tsnetStatus: MobileTsnetStatus? = null): Boolean {
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return false
    if (isTailscaleEndpoint(trimmed, tsnetStatus)) return false
    val host = extractEndpointHost(trimmed)
    if (host == "localhost" || host == "::1") return true
    val octets = parseIpv4Octets(host)
    return octets != null && octets[0] == 127
}

internal fun isPrivateLanEndpoint(baseUrl: String): Boolean {
    val host = extractEndpointHost(baseUrl)
    if (host.isEmpty()) return false
    if (host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa")) return true
    val octets = parseIpv4Octets(host)
    if (octets != null) {
        return octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 169 && octets[1] == 254)
    }
    if (host.contains(':') && !host.startsWith("fd7a:115c:a1e0:")) {
        val firstHextet = host.substringBefore(':').toIntOrNull(16) ?: return false
        return (firstHextet and 0xFFC0) == 0xFE80 || (firstHextet and 0xFE00) == 0xFC00
    }
    return false
}

internal fun connectionChannelLabel(
    baseUrl: String,
    tsnetStatus: MobileTsnetStatus? = null,
): String = when {
    isTailscaleEndpoint(baseUrl, tsnetStatus) -> "Tailscale 内网"
    isLoopbackEndpoint(baseUrl, tsnetStatus) -> "本机直连"
    isPrivateLanEndpoint(baseUrl) -> "局域网直连"
    baseUrl.isNotBlank() -> "远程连接"
    else -> "已连接"
}

// ---------------------------------------------------------------------------
// Visual Helpers & Material Icon Mapping
// ---------------------------------------------------------------------------

internal fun shortEngineLabel(engineId: String): String = when (engineId) {
    "" -> "未选择引擎"
    "claude" -> "Claude"
    "codex" -> "Codex"
    "agy" -> "AGY"
    "pi" -> "Pi"
    "dsh" -> "DSH"
    else -> engineId.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}

internal fun resolveEngineFamilyKey(engineId: String?, engineFamily: String? = null): String {
    val explicit = engineFamily?.trim()?.lowercase().orEmpty()
    if (explicit.isNotEmpty()) return explicit
    val key = engineId?.trim()?.lowercase().orEmpty()
    return when {
        key == "codex" || key.endsWith("-codex") || key.endsWith("_codex") -> "codex"
        key == "agy" || key.endsWith("-agy") || key.endsWith("_agy") || key.contains("antigravity") -> "agy"
        key == "claude" || key.endsWith("-claude") || key.endsWith("_claude") -> "claude"
        else -> key
    }
}

internal fun engineAccentColor(engineId: String, engineFamily: String? = null): Color = when (resolveEngineFamilyKey(engineId, engineFamily)) {
    "claude" -> Everforest.Orange
    "codex" -> Everforest.Green
    "agy" -> Everforest.Blue
    "pi" -> Everforest.Aqua
    "dsh" -> Everforest.Purple
    else -> if (engineId.isBlank()) Everforest.Grey2 else Everforest.CodeGreen
}

internal fun modeDisplayLabel(
    mode: SessionMode,
    engineId: String? = null,
    engineFamily: String? = null,
): String {
    val family = resolveEngineFamilyKey(engineId, engineFamily)
    return when (mode) {
        SessionMode.AUTO -> if (family == "codex") "由我审批" else "自动模式"
        SessionMode.AUTO_REVIEW -> "由 Codex 审批"
        SessionMode.FULL_ACCESS -> "完全访问"
        SessionMode.ACCEPT_EDITS -> "自动改码"
        SessionMode.PLAN -> "仅规划"
        SessionMode.DEFAULT -> if (family == "agy") "请求确认" else "逐步确认"
        SessionMode.BYPASS_PERMISSIONS -> if (family == "agy") "Turbo 免审批" else "免审批"
    }
}

internal fun ConsoleUiState.composerModeLabel(): String {
    val label = modeDisplayLabel(selectedMode, selectedEngineId, selectedEngineFamily)
    return if (codexModeForNextMessage) "下条 · $label" else label
}

internal fun modeDescription(
    mode: SessionMode,
    engineId: String? = null,
    engineFamily: String? = null,
    isIsolated: Boolean = false,
): String = when (resolveEngineFamilyKey(engineId, engineFamily)) {
    "codex" -> when (mode) {
        SessionMode.AUTO -> if (isIsolated) "执行非可信命令或敏感修改前询问你" else "修改工作区外文件或联网前询问你"
        SessionMode.AUTO_REVIEW -> "仅在操作可能有风险时询问你"
        SessionMode.FULL_ACCESS -> if (isIsolated) "隔离工作区内无需审批，可直接执行命令与改文件" else "可自由联网、读写主机所有文件"
        SessionMode.ACCEPT_EDITS -> "可编辑工作区，非可信命令需确认"
        SessionMode.PLAN -> "只读分析并制定方案，可能会向你提问"
        SessionMode.DEFAULT -> "默认只读，申请更多权限时询问"
        SessionMode.BYPASS_PERMISSIONS -> "可读写工作区，直接拒绝额外权限请求"
    }
    "agy" -> when (mode) {
        SessionMode.AUTO -> "常规改动与沙箱命令自动执行，越界或高风险操作前询问你"
        SessionMode.DEFAULT -> "沙箱内命令自动运行，敏感修改或沙箱外操作前询问你"
        SessionMode.BYPASS_PERMISSIONS -> "跳过权限确认，全程自动连续执行（仍遵守显式禁止规则）"
        SessionMode.PLAN -> "先输出分析与规划方案，确认后再修改文件或执行命令"
        SessionMode.ACCEPT_EDITS -> "自动写入工作区代码编辑，执行终端命令前询问你"
        SessionMode.AUTO_REVIEW -> "由 Codex 评估额外权限请求"
        SessionMode.FULL_ACCESS -> if (isIsolated) "隔离工作区内无需审批，可直接执行命令与改文件" else "无需审批，可联网并读写主机上的所有文件"
    }
    else -> when (mode) {
        SessionMode.AUTO -> "自动执行常规命令与文件改动，高风险操作前确认"
        SessionMode.AUTO_REVIEW -> "由 Codex 评估额外权限请求"
        SessionMode.FULL_ACCESS -> if (isIsolated) "隔离工作区内无需审批，可直接执行命令与改文件" else "无需审批，可联网并读写主机上的所有文件"
        SessionMode.ACCEPT_EDITS -> "自动写入代码编辑，执行终端命令前需你确认"
        SessionMode.PLAN -> "仅输出分析与规划方案，不修改文件或执行命令"
        SessionMode.DEFAULT -> "每次文件修改与终端命令执行前均需手动确认"
        SessionMode.BYPASS_PERMISSIONS -> "跳过全部权限确认，全程自动连续执行"
    }
}

internal fun modeIcon(mode: SessionMode): ImageVector = when (mode) {
    SessionMode.AUTO -> Icons.Rounded.PlayCircle
    SessionMode.AUTO_REVIEW -> Icons.Rounded.VerifiedUser
    SessionMode.FULL_ACCESS -> Icons.Rounded.Shield
    SessionMode.ACCEPT_EDITS -> Icons.Rounded.Edit
    SessionMode.PLAN -> Icons.Rounded.Description
    SessionMode.DEFAULT -> Icons.Rounded.Shield
    SessionMode.BYPASS_PERMISSIONS -> Icons.Rounded.Bolt
}

internal fun modeAccentColor(mode: SessionMode): Color = when (mode) {
    SessionMode.PLAN -> Everforest.CodeGreen
    SessionMode.AUTO_REVIEW -> Everforest.Green
    SessionMode.FULL_ACCESS -> Everforest.Orange
    SessionMode.AUTO, SessionMode.ACCEPT_EDITS -> Everforest.BoldGold
    SessionMode.BYPASS_PERMISSIONS -> Everforest.Red
    SessionMode.DEFAULT -> Everforest.Fg
}

internal fun effortDisplayLabel(effort: ReasoningEffort): String = when (effort) {
    ReasoningEffort.OFF -> "关闭"
    ReasoningEffort.MINIMAL -> "极简"
    ReasoningEffort.LOW -> "轻量"
    ReasoningEffort.MEDIUM -> "标准"
    ReasoningEffort.HIGH -> "深度"
    ReasoningEffort.XHIGH -> "超高"
    ReasoningEffort.MAX -> "极限"
    ReasoningEffort.ULTRA -> "极限协作"
    ReasoningEffort.PERSISTENT -> "持续执行"
}

internal fun effortDescription(effort: ReasoningEffort): String = when (effort) {
    ReasoningEffort.OFF -> "关闭扩展思考，直接快速生成响应"
    ReasoningEffort.MINIMAL -> "极少思考预算，兼顾响应速度与基础推理"
    ReasoningEffort.LOW -> "快速响应，适合轻量问答与小范围调整"
    ReasoningEffort.MEDIUM -> "均衡响应速度与多步推理质量"
    ReasoningEffort.HIGH -> "投入更多思考预算，适合复杂设计与排查"
    ReasoningEffort.XHIGH -> "高强度推演边界条件与跨模块影响"
    ReasoningEffort.MAX -> "用最高推理强度解决复杂问题"
    ReasoningEffort.ULTRA -> "用最高推理强度思考，自动分派子任务"
    ReasoningEffort.PERSISTENT -> "持续推进需要长时间执行的任务"
}

internal fun fileMaterialIcon(entry: FsEntry): ImageVector {
    if (entry.isDirectory) return Icons.Rounded.Folder
    val ext = entry.name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "kt", "kts", "ts", "tsx", "js", "mjs", "swift", "py", "go", "rs", "java", "c", "cpp", "h" ->
            Icons.Rounded.Code
        "json", "yaml", "yml", "toml", "xml", "plist" ->
            Icons.Rounded.DataObject
        "md", "txt", "rst" ->
            Icons.Rounded.Description
        "sh", "zsh", "bash" ->
            Icons.Rounded.Terminal
        "png", "jpg", "jpeg", "webp", "svg", "gif" ->
            Icons.Rounded.Image
        else ->
            Icons.AutoMirrored.Rounded.InsertDriveFile
    }
}

internal fun fileMaterialIconTint(entry: FsEntry): Color {
    if (entry.isDirectory) return Everforest.Aqua
    val ext = entry.name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "kt", "kts", "swift" -> Everforest.Orange
        "ts", "tsx", "js", "mjs" -> Everforest.Blue
        "json", "yaml", "yml", "toml" -> Everforest.Yellow
        "md", "txt" -> Everforest.Green
        "sh", "zsh" -> Everforest.Purple
        else -> Everforest.Grey2
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "${bytes / (1024 * 1024)} MB"
}

private const val MIN_VALID_EPOCH_SECONDS = 946_684_800L // 2000-01-01T00:00:00Z
private const val MIN_VALID_EPOCH_MILLIS = 946_684_800_000L

private fun pad2(value: Int): String = if (value < 10) "0$value" else value.toString()

/**
 * Formats message send / reply timestamps in device local time:
 * - Same day: `HH:mm:ss`
 * - Same year (earlier day): `MM-dd HH:mm:ss`
 * - Earlier year: `yyyy-MM-dd HH:mm`
 * Returns empty string for missing or synthetic sentinel timestamps before 2000-01-01.
 */
internal fun formatMessageTimestamp(epochMs: Long, nowMs: Long = epochMillis()): String {
    val normalizedMs = when {
        epochMs in MIN_VALID_EPOCH_SECONDS..9_999_999_999L -> epochMs * 1000L
        epochMs >= MIN_VALID_EPOCH_MILLIS -> epochMs
        else -> return ""
    }
    val normalizedNow = if (nowMs >= MIN_VALID_EPOCH_MILLIS) nowMs else epochMillis()
    val msg = localDateTimeParts(normalizedMs)
    val now = localDateTimeParts(normalizedNow)
    val hhmmss = "${pad2(msg.hour)}:${pad2(msg.minute)}:${pad2(msg.second)}"
    return when {
        msg.year == now.year && msg.month == now.month && msg.day == now.day -> hhmmss
        msg.year == now.year -> "${pad2(msg.month)}-${pad2(msg.day)} $hhmmss"
        else -> "${msg.year}-${pad2(msg.month)}-${pad2(msg.day)} ${pad2(msg.hour)}:${pad2(msg.minute)}"
    }
}

/**
 * Unified keyboard & focus dismisser across Compose Multiplatform and iOS UIKit responder chain
 * (including active Chinese Pinyin IME uncommitted marked-text sessions).
 */
@Composable
internal fun rememberKeyboardDismisser(): () -> Unit {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    return remember(focusManager, keyboardController) {
        {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            dismissNativeKeyboard()
        }
    }
}

private val decodedBitmapCache = LinkedHashMap<String, ImageBitmap>(48)

internal fun decodeCachedBase64Bitmap(rawBase64: String?): ImageBitmap? {
    if (rawBase64.isNullOrBlank()) return null
    val clean = rawBase64.substringAfter("base64,", rawBase64).trim()
    if (clean.length < 8) return null
    val key = "${clean.length}_${clean.hashCode()}_${clean.take(20)}_${clean.takeLast(20)}"
    decodedBitmapCache[key]?.let { return it }
    val bmp = runCatching {
        val normalized = clean
            .replace("\n", "")
            .replace("\r", "")
            .replace(" ", "")
        val bytes = Base64.decode(normalized)
        decodeImageBytes(bytes)
    }.getOrNull() ?: return null
    if (decodedBitmapCache.size >= 48) {
        val eldestKey = decodedBitmapCache.keys.firstOrNull()
        if (eldestKey != null) decodedBitmapCache.remove(eldestKey)
    }
    decodedBitmapCache[key] = bmp
    return bmp
}

@Composable
internal fun rememberBase64ImageBitmap(rawBase64: String?): ImageBitmap? {
    val cacheKey = remember(rawBase64) {
        if (rawBase64.isNullOrBlank()) "" else "${rawBase64.length}_${rawBase64.hashCode()}_${rawBase64.take(24)}"
    }
    return remember(cacheKey) { decodeCachedBase64Bitmap(rawBase64) }
}

@Composable
internal fun ImageLightboxDialog(
    imagesBase64: List<String>,
    initialIndex: Int = 0,
    loadedImage: ImageBitmap? = null,
    onDismiss: () -> Unit,
) {
    if (imagesBase64.isEmpty()) return
    var currentIdx by remember(imagesBase64, initialIndex) {
        mutableStateOf(initialIndex.coerceIn(0, imagesBase64.lastIndex))
    }
    val currentBmp = loadedImage ?: rememberBase64ImageBitmap(imagesBase64.getOrNull(currentIdx))

    ModalEscapeEffect(onDismiss = onDismiss)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Everforest.BgDim.copy(alpha = 0.95f))
                .dialogEscapeDismiss(onDismiss = onDismiss)
                .clickable { onDismiss() }
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            if (currentBmp != null) {
                ZoomablePreviewImage(currentBmp, onDismiss)
            } else {
                Text(
                    text = "无法解析图片内容",
                    color = Everforest.Grey1,
                    fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Everforest.Bg1.copy(alpha = 0.85f),
                    border = BorderStroke(1.dp, Everforest.Bg3),
                ) {
                    Text(
                        text = "${currentIdx + 1} / ${imagesBase64.size}",
                        color = Everforest.Fg,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    )
                }

                Surface(
                    shape = CircleShape,
                    color = Everforest.Bg1.copy(alpha = 0.85f),
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .clickable { onDismiss() },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭预览",
                            tint = Everforest.Fg,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            if (imagesBase64.size > 1) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.Bg1.copy(alpha = 0.9f),
                        border = BorderStroke(1.dp, Everforest.Bg3),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(enabled = currentIdx > 0) {
                                if (currentIdx > 0) currentIdx--
                            },
                    ) {
                        Text(
                            text = "上一张",
                            fontSize = 12.5.sp,
                            color = if (currentIdx > 0) Everforest.Fg else Everforest.Grey0,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.Bg1.copy(alpha = 0.9f),
                        border = BorderStroke(1.dp, Everforest.Bg3),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(enabled = currentIdx < imagesBase64.lastIndex) {
                                if (currentIdx < imagesBase64.lastIndex) currentIdx++
                            },
                    ) {
                        Text(
                            text = "下一张",
                            fontSize = 12.5.sp,
                            color = if (currentIdx < imagesBase64.lastIndex) Everforest.Fg else Everforest.Grey0,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }
    }
}
