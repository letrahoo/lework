package dev.lework.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.copyTextToClipboard
import dev.lework.store.ChatTimelineItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val FORK_MEMORY_TOOL_CALL_PREFIX = "fork_memory_"

internal fun isForkMemoryTool(item: ChatTimelineItem.Tool): Boolean =
    item.id.startsWith(FORK_MEMORY_TOOL_CALL_PREFIX)

internal data class ParsedForkMemoryMeta(
    val parentSessionId: String? = null,
    val parentTitle: String? = null,
    val parentEngineId: String? = null,
    val targetEngineId: String? = null,
    val focus: String? = null,
    val source: String? = null,
    val modelLabel: String? = null,
    val sourceMessageCount: Int = 0,
    val sourceCharCount: Int = 0,
    val compressedCharCount: Int = 0,
    val touchedFiles: List<String> = emptyList(),
)

private val forkMetaJson = Json { ignoreUnknownKeys = true; isLenient = true }

internal fun parseForkMemoryMeta(item: ChatTimelineItem.Tool): ParsedForkMemoryMeta {
    val raw = item.input?.trim().orEmpty()
    if (!raw.startsWith("{")) {
        return ParsedForkMemoryMeta(compressedCharCount = item.output?.length ?: 0)
    }
    return runCatching {
        val obj = forkMetaJson.parseToJsonElement(raw).jsonObject
        fun str(key: String): String? = obj[key]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        fun num(key: String): Int = obj[key]?.jsonPrimitive?.intOrNull ?: 0
        ParsedForkMemoryMeta(
            parentSessionId = str("parentSessionId"),
            parentTitle = str("parentTitle"),
            parentEngineId = str("parentEngineId"),
            targetEngineId = str("targetEngineId"),
            focus = str("focus"),
            source = str("source"),
            modelLabel = str("modelLabel"),
            sourceMessageCount = num("sourceMessageCount"),
            sourceCharCount = num("sourceCharCount"),
            compressedCharCount = num("compressedCharCount").takeIf { it > 0 } ?: (item.output?.length ?: 0),
            touchedFiles = obj["touchedFiles"]?.jsonArray?.mapNotNull {
                runCatching { it.jsonPrimitive.content.trim() }.getOrNull()?.takeIf { s -> s.isNotEmpty() }
            }.orEmpty(),
        )
    }.getOrElse {
        ParsedForkMemoryMeta(compressedCharCount = item.output?.length ?: 0)
    }
}

@Composable
internal fun ForkMemoryCard(
    item: ChatTimelineItem.Tool,
    defaultExpanded: Boolean,
    firstUserMessageText: String? = null,
    onOpenParentSession: ((String) -> Unit)? = null,
) {
    val meta = remember(item.id, item.input, item.output) { parseForkMemoryMeta(item) }
    val memoryText = item.output?.trim().orEmpty()
    var expanded by remember(item.id) { mutableStateOf(defaultExpanded) }
    var copied by remember(item.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val statsText = remember(meta, memoryText.length) {
        formatCompressionStats(
            sourceMessages = meta.sourceMessageCount,
            sourceChars = meta.sourceCharCount,
            compressedChars = memoryText.length,
        )
    }
    val crossEngineLabel = remember(meta.parentEngineId, meta.targetEngineId) {
        val from = meta.parentEngineId
        val to = meta.targetEngineId
        if (!from.isNullOrBlank() && !to.isNullOrBlank() && from != to) {
            "${shortEngineLabel(from)} → ${shortEngineLabel(to)}"
        } else {
            null
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("fork_memory_card_${item.id}"),
    ) {
        Column {
            // Header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag("fork_memory_card_toggle_${item.id}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.BgBlue.copy(alpha = 0.5f),
                ) {
                    Box(
                        modifier = Modifier.size(26.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AccountTree,
                            contentDescription = null,
                            tint = Everforest.Aqua,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "已继承压缩记忆",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.BoldFg,
                        )
                        if (crossEngineLabel != null) {
                            Surface(
                                shape = RoundedCornerShape(5.dp),
                                color = Everforest.BgGreen,
                            ) {
                                Text(
                                    text = crossEngineLabel,
                                    fontSize = 10.5.sp,
                                    color = Everforest.CodeGreen,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                        if (statsText != null) {
                            Text(
                                text = statsText,
                                fontSize = 11.sp,
                                color = Everforest.Grey2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    val parentTitle = meta.parentTitle
                    val parentId = meta.parentSessionId
                    if (!parentTitle.isNullOrBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "来自「$parentTitle」",
                                fontSize = 11.5.sp,
                                color = if (parentId != null && onOpenParentSession != null) {
                                    Everforest.Aqua
                                } else {
                                    Everforest.Grey2
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .then(
                                        if (parentId != null && onOpenParentSession != null) {
                                            Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .clickable { onOpenParentSession(parentId) }
                                                .testTag("fork_memory_parent_link_${item.id}")
                                        } else {
                                            Modifier
                                        },
                                    ),
                            )
                            if (parentId != null && onOpenParentSession != null) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                    contentDescription = "查看原会话",
                                    tint = Everforest.Aqua,
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                        }
                    }
                }

                if (memoryText.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable {
                                if (copyTextToClipboard(memoryText)) {
                                    copied = true
                                    scope.launch {
                                        delay(1600)
                                        copied = false
                                    }
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                            .testTag("fork_memory_copy_${item.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                            contentDescription = "复制压缩记忆",
                            tint = if (copied) Everforest.CodeGreen else Everforest.Grey1,
                            modifier = Modifier.size(12.5.dp),
                        )
                        Text(
                            text = if (copied) "已复制" else "复制",
                            fontSize = 11.sp,
                            color = if (copied) Everforest.CodeGreen else Everforest.Grey1,
                        )
                    }
                }

                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "收起压缩记忆" else "展开压缩记忆",
                    tint = Everforest.Grey1,
                    modifier = Modifier.size(18.dp),
                )
            }

            AnimatedVisibility(visible = expanded && memoryText.isNotEmpty()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    HorizontalDivider(color = Everforest.Bg2)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val distinctFocus = meta.focus?.trim()?.takeIf { f ->
                            f.isNotEmpty() && f != firstUserMessageText?.trim()
                        }
                        if (distinctFocus != null) {
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = Everforest.Bg2,
                            ) {
                                Text(
                                    text = "侧重方向：$distinctFocus",
                                    fontSize = 11.5.sp,
                                    color = Everforest.BoldGold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                        EverforestMarkdownContent(
                            markdown = memoryText,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (meta.touchedFiles.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                for (loc in meta.touchedFiles.take(8)) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = Everforest.Bg2,
                                    ) {
                                        Text(
                                            text = loc.substringAfterLast('/'),
                                            fontSize = 10.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = Everforest.Grey2,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
