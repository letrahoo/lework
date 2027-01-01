package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.PlanEntry
import dev.lework.store.ChatTimelineItem
import dev.lework.ui.desktop.LeworkTooltip
import dev.lework.ui.desktop.desktopPrimaryShortcutSymbol
import kotlin.math.abs
import kotlinx.coroutines.delay

internal object ConversationSelectionKeys {
    private const val USER_PREFIX = "user:"
    fun userMessageId(itemId: String): String = USER_PREFIX + itemId
    fun isUserMessage(key: String): Boolean = key.startsWith(USER_PREFIX)
    fun assistantMessageId(itemId: String): String = "assistant:$itemId"
    fun noticeMessageId(itemId: String): String = "notice:$itemId"
    const val PLAN_MESSAGE_ID: String = "plan:steps"
    const val QUEUED_MESSAGE_ID: String = "queued:prompts"

    fun userText(itemId: String): String = "u:$itemId:text"
    fun noticeText(itemId: String): String = "n:$itemId:text"
    fun planStep(index: Int): String = "plan:$index"
    fun queuedPrompt(index: Int): String = "queued:$index"

    fun mdHeading(msgId: String, blockIdx: Int): String = "a:$msgId:b$blockIdx:h"
    fun mdParagraph(msgId: String, blockIdx: Int): String = "a:$msgId:b$blockIdx:p"
    fun mdListItem(msgId: String, blockIdx: Int, itemIdx: Int): String = "a:$msgId:b$blockIdx:li$itemIdx"
    fun mdQuoteAlert(msgId: String, blockIdx: Int): String = "a:$msgId:b$blockIdx:qa"
    fun mdQuoteBody(msgId: String, blockIdx: Int): String = "a:$msgId:b$blockIdx:qb"
    fun mdCode(msgId: String, blockIdx: Int): String = "a:$msgId:b$blockIdx:code"
    fun mdMath(msgId: String, blockIdx: Int): String = "a:$msgId:b$blockIdx:math"
    fun mdTableCell(msgId: String, blockIdx: Int, rowIdx: Int, colIdx: Int): String =
        "a:$msgId:b$blockIdx:t_${rowIdx}_$colIdx"
}

internal enum class ConversationMessageRole(
    val plainHeader: String,
    val markdownHeader: String,
) {
    USER(plainHeader = "我：", markdownHeader = "**我**"),
    ASSISTANT(plainHeader = "Agent：", markdownHeader = "**Agent**"),
    NOTICE(plainHeader = "系统提示：", markdownHeader = "**系统提示**"),
    EXECUTION_STEPS(plainHeader = "执行计划：", markdownHeader = "**执行计划**"),
    QUEUED_PROMPTS(plainHeader = "排队消息：", markdownHeader = "**排队消息**"),
}

internal enum class ConversationCopyFormat {
    SMART_TEXT,
    MARKDOWN,
}

internal data class ConversationDocNode(
    val nodeKey: String,
    val messageIndex: Int,
    val messageKey: String,
    val blockIndex: Int,
    /** Exact string rendered in the Compose `Text` node (indices match `TextLayoutResult`). */
    val renderedText: String,
    /** Complete text used when selection spans past a folded block (defaults to [renderedText]). */
    val fullText: String = renderedText,
    /** Separator emitted before this node when joined with the previous node in the same message. */
    val joinBefore: String = "\n\n",
    /** Optional prefix (e.g. `"1. "`, `"· "`, `"[x] "`) emitted when the item starts from offset 0 in multi-item copy. */
    val listPrefix: String = "",
    /** Markdown prefix for list items in Markdown export. */
    val markdownListPrefix: String = listPrefix,
    /** True for non-Text visual blocks like stacked Math or Mermaid diagrams. */
    val isAtomicBlock: Boolean = false,
)

internal data class ConversationDocMessage(
    val messageIndex: Int,
    val messageKey: String,
    val role: ConversationMessageRole,
    val rawMarkdown: String,
    val parsedBlocks: List<MdBlock> = emptyList(),
    val nodes: List<ConversationDocNode>,
    val includeInCrossMessageRange: Boolean = true,
)

internal data class ConversationSelectableDoc(
    val messages: List<ConversationDocMessage>,
    val allNodes: List<ConversationDocNode>,
    val nodeIndexByKey: Map<String, Int>,
) {
    fun indexOfNode(nodeKey: String): Int = nodeIndexByKey[nodeKey] ?: -1

    fun nodeByKey(nodeKey: String): ConversationDocNode? {
        val idx = nodeIndexByKey[nodeKey] ?: return null
        return allNodes.getOrNull(idx)
    }

    fun comparePositions(a: DocTextPosition, b: DocTextPosition): Int {
        val ia = indexOfNode(a.nodeKey)
        val ib = indexOfNode(b.nodeKey)
        if (ia != ib) return ia.compareTo(ib)
        return a.charOffset.compareTo(b.charOffset)
    }

    companion object {
        val EMPTY = ConversationSelectableDoc(
            messages = emptyList(),
            allNodes = emptyList(),
            nodeIndexByKey = emptyMap(),
        )
    }
}

internal data class DocTextPosition(
    val nodeKey: String,
    val charOffset: Int,
)

internal data class DocTextSelection(
    val anchor: DocTextPosition,
    val focus: DocTextPosition,
) {
    val isCollapsed: Boolean
        get() = anchor == focus
}

internal data class SelectionSummaryStats(
    val messageCount: Int,
    val charCount: Int,
    val spansMultipleMessages: Boolean,
    val hasOffScreenEndpoint: Boolean,
)

internal data class SelectionHandleGeometry(
    val topInRoot: Offset,
    val bottomInRoot: Offset,
    val lineHeightPx: Float,
)

internal data class MarkdownBlockParseCacheEntry(
    val textLength: Int,
    val textHash: Int,
    val rawText: String,
    val blocks: List<MdBlock>,
    val nodes: List<ConversationDocNode>,
)

private val AUTO_PLACEHOLDER_REGEX_SELECTION =
    Regex("^（已发送\\s*(?:\\d+\\s*张图片(?:、\\d+\\s*个文件)?|\\d+\\s*个文件)）$")

internal fun buildConversationSelectableDoc(
    items: List<ChatTimelineItem>,
    planEntries: List<PlanEntry> = emptyList(),
    queuedPrompts: List<String> = emptyList(),
    parseCache: MutableMap<String, MarkdownBlockParseCacheEntry>? = null,
): ConversationSelectableDoc {
    val messages = mutableListOf<ConversationDocMessage>()
    val allNodes = mutableListOf<ConversationDocNode>()

    fun addMessage(
        messageKey: String,
        role: ConversationMessageRole,
        rawMarkdown: String,
        parsedBlocks: List<MdBlock> = emptyList(),
        nodes: List<ConversationDocNode>,
        includeInCrossMessageRange: Boolean = true,
    ) {
        if (nodes.isEmpty()) return
        val msgIdx = messages.size
        val indexedNodes = nodes.map { it.copy(messageIndex = msgIdx, messageKey = messageKey) }
        messages.add(
            ConversationDocMessage(
                messageIndex = msgIdx,
                messageKey = messageKey,
                role = role,
                rawMarkdown = rawMarkdown,
                parsedBlocks = parsedBlocks,
                nodes = indexedNodes,
                includeInCrossMessageRange = includeInCrossMessageRange,
            ),
        )
        allNodes.addAll(indexedNodes)
    }

    for (item in items) {
        when (item) {
            is ChatTimelineItem.User -> {
                val hasAttachments = item.imagePreviews.isNotEmpty() || item.imageCount > 0 || item.files.isNotEmpty()
                val isAutoPlaceholderOnly = hasAttachments && AUTO_PLACEHOLDER_REGEX_SELECTION.matches(item.text.trim())
                if (!isAutoPlaceholderOnly && item.text.isNotBlank()) {
                    val msgKey = ConversationSelectionKeys.userMessageId(item.id)
                    addMessage(
                        messageKey = msgKey,
                        role = ConversationMessageRole.USER,
                        rawMarkdown = item.text,
                        nodes = listOf(
                            ConversationDocNode(
                                nodeKey = ConversationSelectionKeys.userText(item.id),
                                messageIndex = 0,
                                messageKey = msgKey,
                                blockIndex = 0,
                                renderedText = item.text,
                                joinBefore = "",
                            ),
                        ),
                    )
                }
            }
            is ChatTimelineItem.Assistant -> {
                if (item.text.isBlank()) continue
                val msgKey = ConversationSelectionKeys.assistantMessageId(item.id)
                val cached = parseCache?.get(item.id)
                val blocks: List<MdBlock>
                val nodes: List<ConversationDocNode>
                if (
                    cached != null &&
                    cached.textLength == item.text.length &&
                    cached.textHash == item.text.hashCode() &&
                    cached.rawText == item.text
                ) {
                    blocks = cached.blocks
                    nodes = cached.nodes
                } else {
                    blocks = parseMarkdownBlocks(item.text)
                    nodes = buildMarkdownDocNodes(msgId = item.id, messageKey = msgKey, blocks = blocks)
                    parseCache?.put(
                        item.id,
                        MarkdownBlockParseCacheEntry(
                            textLength = item.text.length,
                            textHash = item.text.hashCode(),
                            rawText = item.text,
                            blocks = blocks,
                            nodes = nodes,
                        ),
                    )
                }
                addMessage(
                    messageKey = msgKey,
                    role = ConversationMessageRole.ASSISTANT,
                    rawMarkdown = item.text,
                    parsedBlocks = blocks,
                    nodes = nodes,
                )
            }
            is ChatTimelineItem.Notice -> {
                if (item.text.isNotBlank()) {
                    val msgKey = ConversationSelectionKeys.noticeMessageId(item.id)
                    addMessage(
                        messageKey = msgKey,
                        role = ConversationMessageRole.NOTICE,
                        rawMarkdown = item.text,
                        nodes = listOf(
                            ConversationDocNode(
                                nodeKey = ConversationSelectionKeys.noticeText(item.id),
                                messageIndex = 0,
                                messageKey = msgKey,
                                blockIndex = 0,
                                renderedText = item.text,
                                joinBefore = "",
                            ),
                        ),
                    )
                }
            }
            is ChatTimelineItem.Tool,
            is ChatTimelineItem.Reasoning -> Unit
        }
    }

    if (planEntries.isNotEmpty()) {
        val msgKey = ConversationSelectionKeys.PLAN_MESSAGE_ID
        val nodes = planEntries.mapIndexed { idx, entry ->
            val checkedPrefix = when (entry.status) {
                "completed" -> "[x] "
                "skipped" -> "[-] "
                else -> "[ ] "
            }
            ConversationDocNode(
                nodeKey = ConversationSelectionKeys.planStep(idx),
                messageIndex = 0,
                messageKey = msgKey,
                blockIndex = idx,
                renderedText = entry.content,
                joinBefore = if (idx == 0) "" else "\n",
                listPrefix = "",
                markdownListPrefix = "- $checkedPrefix",
            )
        }
        val rawMd = planEntries.joinToString("\n") { entry ->
            val marker = if (entry.status == "completed") "- [x] " else "- [ ] "
            "$marker${entry.content}"
        }
        addMessage(
            messageKey = msgKey,
            role = ConversationMessageRole.EXECUTION_STEPS,
            rawMarkdown = rawMd,
            nodes = nodes,
            includeInCrossMessageRange = false,
        )
    }

    if (queuedPrompts.isNotEmpty()) {
        val msgKey = ConversationSelectionKeys.QUEUED_MESSAGE_ID
        val nodes = queuedPrompts.mapIndexed { idx, prompt ->
            val displayed = if (queuedPrompts.size > 1) "${idx + 1}. $prompt" else prompt
            ConversationDocNode(
                nodeKey = ConversationSelectionKeys.queuedPrompt(idx),
                messageIndex = 0,
                messageKey = msgKey,
                blockIndex = idx,
                renderedText = displayed,
                fullText = prompt,
                joinBefore = if (idx == 0) "" else "\n",
            )
        }
        addMessage(
            messageKey = msgKey,
            role = ConversationMessageRole.QUEUED_PROMPTS,
            rawMarkdown = queuedPrompts.joinToString("\n"),
            nodes = nodes,
            includeInCrossMessageRange = false,
        )
    }

    val indexMap = HashMap<String, Int>(allNodes.size * 2)
    allNodes.forEachIndexed { idx, node ->
        indexMap[node.nodeKey] = idx
    }
    return ConversationSelectableDoc(
        messages = messages,
        allNodes = allNodes,
        nodeIndexByKey = indexMap,
    )
}

private fun buildMarkdownDocNodes(
    msgId: String,
    messageKey: String,
    blocks: List<MdBlock>,
): List<ConversationDocNode> {
    val out = mutableListOf<ConversationDocNode>()
    blocks.forEachIndexed { blockIdx, block ->
        val blockJoin = if (out.isEmpty()) "" else "\n\n"
        when (block) {
            is MdBlock.Heading -> {
                val rendered = parseEverforestInline(block.text).text
                out.add(
                    ConversationDocNode(
                        nodeKey = ConversationSelectionKeys.mdHeading(msgId, blockIdx),
                        messageIndex = 0,
                        messageKey = messageKey,
                        blockIndex = blockIdx,
                        renderedText = rendered,
                        joinBefore = blockJoin,
                    ),
                )
            }
            is MdBlock.Paragraph -> {
                val rendered = parseEverforestInline(block.text).text
                out.add(
                    ConversationDocNode(
                        nodeKey = ConversationSelectionKeys.mdParagraph(msgId, blockIdx),
                        messageIndex = 0,
                        messageKey = messageKey,
                        blockIndex = blockIdx,
                        renderedText = rendered,
                        joinBefore = blockJoin,
                    ),
                )
            }
            is MdBlock.ListGroup -> {
                block.items.forEachIndexed { itemIdx, item ->
                    val rendered = parseEverforestInline(item.text).text
                    val indent = "  ".repeat(item.indent.coerceIn(0, 4))
                    val plainPrefix = when {
                        item.taskChecked == true -> "$indent[x] "
                        item.taskChecked == false -> "$indent[ ] "
                        item.orderedNumber != null -> "$indent${item.orderedNumber}. "
                        else -> "$indent· "
                    }
                    val mdPrefix = when {
                        item.taskChecked == true -> "$indent- [x] "
                        item.taskChecked == false -> "$indent- [ ] "
                        item.orderedNumber != null -> "$indent${item.orderedNumber}. "
                        else -> "$indent- "
                    }
                    out.add(
                        ConversationDocNode(
                            nodeKey = ConversationSelectionKeys.mdListItem(msgId, blockIdx, itemIdx),
                            messageIndex = 0,
                            messageKey = messageKey,
                            blockIndex = blockIdx,
                            renderedText = rendered,
                            joinBefore = if (itemIdx == 0) blockJoin else "\n",
                            listPrefix = plainPrefix,
                            markdownListPrefix = mdPrefix,
                        ),
                    )
                }
            }
            is MdBlock.Quote -> {
                var emittedAlert = false
                if (block.alertKind != null) {
                    emittedAlert = true
                    out.add(
                        ConversationDocNode(
                            nodeKey = ConversationSelectionKeys.mdQuoteAlert(msgId, blockIdx),
                            messageIndex = 0,
                            messageKey = messageKey,
                            blockIndex = blockIdx,
                            renderedText = block.alertKind,
                            joinBefore = blockJoin,
                        ),
                    )
                }
                val joined = block.lines.joinToString("\n")
                val rendered = parseEverforestInline(joined).text
                out.add(
                    ConversationDocNode(
                        nodeKey = ConversationSelectionKeys.mdQuoteBody(msgId, blockIdx),
                        messageIndex = 0,
                        messageKey = messageKey,
                        blockIndex = blockIdx,
                        renderedText = rendered,
                        joinBefore = if (emittedAlert) "\n" else blockJoin,
                    ),
                )
            }
            is MdBlock.CodeFence -> {
                val isMermaid = block.lang.trim().lowercase() == "mermaid"
                out.add(
                    ConversationDocNode(
                        nodeKey = ConversationSelectionKeys.mdCode(msgId, blockIdx),
                        messageIndex = 0,
                        messageKey = messageKey,
                        blockIndex = blockIdx,
                        renderedText = block.code,
                        fullText = block.code,
                        joinBefore = blockJoin,
                        isAtomicBlock = isMermaid,
                    ),
                )
            }
            is MdBlock.MathBlock -> {
                out.add(
                    ConversationDocNode(
                        nodeKey = ConversationSelectionKeys.mdMath(msgId, blockIdx),
                        messageIndex = 0,
                        messageKey = messageKey,
                        blockIndex = blockIdx,
                        renderedText = block.latex,
                        fullText = block.latex,
                        joinBefore = blockJoin,
                        isAtomicBlock = true,
                    ),
                )
            }
            is MdBlock.Table -> {
                val colCount = normalizedTableColumnCount(block)
                for (c in 0 until colCount) {
                    val raw = block.headers.getOrElse(c) { "" }
                    val rendered = parseEverforestInline(raw).text
                    out.add(
                        ConversationDocNode(
                            nodeKey = ConversationSelectionKeys.mdTableCell(msgId, blockIdx, 0, c),
                            messageIndex = 0,
                            messageKey = messageKey,
                            blockIndex = blockIdx,
                            renderedText = rendered,
                            joinBefore = if (c == 0) blockJoin else "\t",
                        ),
                    )
                }
                block.rows.forEachIndexed { rIdx, row ->
                    for (c in 0 until colCount) {
                        val raw = row.getOrElse(c) { "" }
                        val rendered = parseEverforestInline(raw).text
                        out.add(
                            ConversationDocNode(
                                nodeKey = ConversationSelectionKeys.mdTableCell(msgId, blockIdx, rIdx + 1, c),
                                messageIndex = 0,
                                messageKey = messageKey,
                                blockIndex = blockIdx,
                                renderedText = rendered,
                                joinBefore = if (c == 0) "\n" else "\t",
                            ),
                        )
                    }
                }
            }
            MdBlock.ThematicBreak -> Unit
        }
    }
    return out
}

// ---------------------------------------------------------------------------
// Mounted Text Node Registry & Document-Anchored Selection Controller
// ---------------------------------------------------------------------------

internal class MountedTextNode(
    val nodeKey: String,
    var coords: LayoutCoordinates? = null,
    var layoutResult: TextLayoutResult? = null,
    var liveTextLength: Int = 0,
    var liveText: String = "",
)

internal class ConversationSelectionController {
    var doc by mutableStateOf(ConversationSelectableDoc.EMPTY)
        private set

    var selection by mutableStateOf<DocTextSelection?>(null)
        private set

    /** Preserves the outer span of an initial selection so Shift+Click extends without dropping it. */
    private var anchorBaseSpan: Pair<DocTextPosition, DocTextPosition>? = null

    /** Records the last non-Shift click point so a subsequent Shift+Click can select from it. */
    private var pendingClickAnchor: DocTextPosition? = null

    /** Active message bounds registered by mounted message cards/blocks for right-click context menus. */
    private val mountedMessageCoords = LinkedHashMap<String, Pair<String, LayoutCoordinates>>()

    /** Mounted text nodes currently inside the LazyColumn viewport. */
    private val mountedNodes = LinkedHashMap<String, MountedTextNode>()

    /** Mounted atomic blocks (Math / Mermaid cards) used to anchor boundary handles. */
    private val mountedAtomicBlocks = LinkedHashMap<String, LayoutCoordinates>()

    /** Increments when mounted nodes attach/detach or change TextLayoutResult so overlays redraw cleanly. */
    var layoutRevision by mutableIntStateOf(0)
        private set

    /** Interactive/editable regions (e.g. inline queued prompt editor) excluded from conversation selection. */
    private val excludedRegions = LinkedHashMap<Any, LayoutCoordinates>()

    /** Active focused embedded text inputs inside the conversation stream. */
    private val focusedEmbeddedEditors = LinkedHashSet<Any>()

    val hasFocusedEmbeddedEditor: Boolean
        get() = focusedEmbeddedEditors.isNotEmpty()

    val hasSelection: Boolean
        get() {
            val sel = selection ?: return false
            return !sel.isCollapsed &&
                doc.indexOfNode(sel.anchor.nodeKey) >= 0 &&
                doc.indexOfNode(sel.focus.nodeKey) >= 0
        }

    fun updateDocument(newDoc: ConversationSelectableDoc) {
        doc = newDoc
        val cur = selection
        if (cur != null) {
            val aNode = newDoc.nodeByKey(cur.anchor.nodeKey)
            val fNode = newDoc.nodeByKey(cur.focus.nodeKey)
            if (aNode == null || fNode == null) {
                clearSelection()
            } else {
                val clampedAnchor = cur.anchor.copy(charOffset = cur.anchor.charOffset.coerceIn(0, aNode.renderedText.length))
                val clampedFocus = cur.focus.copy(charOffset = cur.focus.charOffset.coerceIn(0, fNode.renderedText.length))
                if (clampedAnchor != cur.anchor || clampedFocus != cur.focus) {
                    selection = DocTextSelection(anchor = clampedAnchor, focus = clampedFocus)
                }
            }
        }
    }

    fun updateMountedTextNode(
        nodeKey: String,
        coords: LayoutCoordinates?,
        layoutResult: TextLayoutResult?,
        liveText: String,
    ) {
        val existing = mountedNodes[nodeKey]
        if (existing != null) {
            val layoutChanged = layoutResult != null && existing.layoutResult !== layoutResult
            if (coords != null) existing.coords = coords
            if (layoutResult != null) existing.layoutResult = layoutResult
            existing.liveText = liveText
            existing.liveTextLength = liveText.length
            if (layoutChanged) layoutRevision++
        } else {
            mountedNodes[nodeKey] = MountedTextNode(
                nodeKey = nodeKey,
                coords = coords,
                layoutResult = layoutResult,
                liveTextLength = liveText.length,
                liveText = liveText,
            )
            layoutRevision++
        }
    }

    fun unregisterMountedTextNode(nodeKey: String) {
        if (mountedNodes.remove(nodeKey) != null) {
            layoutRevision++
        }
    }

    fun updateMountedAtomicBlock(nodeKey: String, coords: LayoutCoordinates) {
        val hadPrev = mountedAtomicBlocks.containsKey(nodeKey)
        mountedAtomicBlocks[nodeKey] = coords
        if (!hadPrev) layoutRevision++
    }

    fun unregisterMountedAtomicBlock(nodeKey: String) {
        if (mountedAtomicBlocks.remove(nodeKey) != null) {
            layoutRevision++
        }
    }

    fun updateMountedMessageBounds(
        instanceKey: String,
        messageKey: String,
        coords: LayoutCoordinates,
    ) {
        mountedMessageCoords[instanceKey] = messageKey to coords
    }

    fun unregisterMountedMessageBounds(instanceKey: String) {
        mountedMessageCoords.remove(instanceKey)
    }

    fun updateExcludedRegionBounds(token: Any, coords: LayoutCoordinates) {
        excludedRegions[token] = coords
    }

    fun unregisterExcludedRegionBounds(token: Any) {
        excludedRegions.remove(token)
    }

    fun isPointInExcludedRegion(rootOffset: Offset): Boolean {
        for (coords in excludedRegions.values) {
            if (!coords.isAttached) continue
            val bounds = runCatching { coords.boundsInRoot() }.getOrNull() ?: continue
            if (bounds.contains(rootOffset)) return true
        }
        return false
    }

    fun setEmbeddedEditorFocused(token: Any, focused: Boolean) {
        if (focused) {
            focusedEmbeddedEditors.add(token)
            if (hasSelection) {
                clearSelection()
            }
        } else {
            focusedEmbeddedEditors.remove(token)
        }
    }

    fun hitTestMessageKey(rootOffset: Offset): String? {
        for ((_, pair) in mountedMessageCoords) {
            val (messageKey, coords) = pair
            if (!coords.isAttached) continue
            val bounds = runCatching { coords.boundsInRoot() }.getOrNull() ?: continue
            if (bounds.contains(rootOffset)) return messageKey
        }
        return null
    }

    fun orderedBounds(): Pair<DocTextPosition, DocTextPosition>? {
        val sel = selection ?: return null
        if (sel.isCollapsed) return null
        val ia = doc.indexOfNode(sel.anchor.nodeKey)
        val ib = doc.indexOfNode(sel.focus.nodeKey)
        if (ia < 0 || ib < 0) return null
        return if (doc.comparePositions(sel.anchor, sel.focus) <= 0) {
            sel.anchor to sel.focus
        } else {
            sel.focus to sel.anchor
        }
    }

    /**
     * Returns the character range `(startInclusive, endExclusive)` selected inside [nodeKey],
     * or `null` when [nodeKey] is outside the active selection. Read inside `drawBehind` so
     * pointer drags invalidate only Draw without triggering composition!
     */
    fun selectedCharRangeForNode(nodeKey: String, liveTextLength: Int): IntRange? {
        val (startPos, endPos) = orderedBounds() ?: return null
        val curIdx = doc.indexOfNode(nodeKey)
        if (curIdx < 0) return null
        val startIdx = doc.indexOfNode(startPos.nodeKey)
        val endIdx = doc.indexOfNode(endPos.nodeKey)
        if (curIdx < startIdx || curIdx > endIdx) return null
        val safeLen = liveTextLength.coerceAtLeast(0)
        if (safeLen == 0) return null
        val startChar = if (curIdx == startIdx) startPos.charOffset.coerceIn(0, safeLen) else 0
        val endChar = if (curIdx == endIdx) endPos.charOffset.coerceIn(0, safeLen) else safeLen
        if (endChar <= startChar) return null
        return startChar until endChar
    }

    fun isAtomicBlockSelected(nodeKey: String): Boolean {
        val (startPos, endPos) = orderedBounds() ?: return false
        val curIdx = doc.indexOfNode(nodeKey)
        if (curIdx < 0) return false
        val startIdx = doc.indexOfNode(startPos.nodeKey)
        val endIdx = doc.indexOfNode(endPos.nodeKey)
        return curIdx in startIdx..endIdx
    }

    fun summaryStats(): SelectionSummaryStats? {
        val (startPos, endPos) = orderedBounds() ?: return null
        val startNode = doc.nodeByKey(startPos.nodeKey) ?: return null
        val endNode = doc.nodeByKey(endPos.nodeKey) ?: return null
        val startMsgIdx = startNode.messageIndex
        val endMsgIdx = endNode.messageIndex
        val includedMessages = (startMsgIdx..endMsgIdx).count { idx ->
            val msg = doc.messages.getOrNull(idx) ?: return@count false
            idx == startMsgIdx || idx == endMsgIdx || msg.includeInCrossMessageRange
        }
        val text = buildSelectedText(ConversationCopyFormat.SMART_TEXT)
        val startMounted = mountedNodes[startPos.nodeKey]?.coords?.isAttached == true ||
            mountedAtomicBlocks[startPos.nodeKey]?.isAttached == true
        val endMounted = mountedNodes[endPos.nodeKey]?.coords?.isAttached == true ||
            mountedAtomicBlocks[endPos.nodeKey]?.isAttached == true
        return SelectionSummaryStats(
            messageCount = includedMessages,
            charCount = text.length,
            spansMultipleMessages = startMsgIdx != endMsgIdx,
            hasOffScreenEndpoint = !startMounted || !endMounted,
        )
    }

    val selectableMessageCount: Int
        get() = doc.messages.count { it.includeInCrossMessageRange }.takeIf { it > 0 } ?: doc.messages.size

    fun primarySelectedMessage(): ConversationDocMessage? {
        val (startPos, endPos) = orderedBounds() ?: return null
        val startNode = doc.nodeByKey(startPos.nodeKey) ?: return null
        val endNode = doc.nodeByKey(endPos.nodeKey) ?: return null
        if (startNode.messageIndex != endNode.messageIndex) return null
        return doc.messages.getOrNull(startNode.messageIndex)
    }

    fun isEntireMessageSelected(messageKey: String): Boolean {
        val (startPos, endPos) = orderedBounds() ?: return false
        val msg = doc.messages.firstOrNull { it.messageKey == messageKey } ?: return false
        val first = msg.nodes.firstOrNull() ?: return false
        val last = msg.nodes.lastOrNull() ?: return false
        return startPos.nodeKey == first.nodeKey &&
            startPos.charOffset == 0 &&
            endPos.nodeKey == last.nodeKey &&
            endPos.charOffset >= last.renderedText.length
    }

    fun isEntireConversationSelected(): Boolean {
        val (startPos, endPos) = orderedBounds() ?: return false
        val firstMsg = doc.messages.firstOrNull { it.includeInCrossMessageRange } ?: doc.messages.firstOrNull() ?: return false
        val lastMsg = doc.messages.lastOrNull { it.includeInCrossMessageRange } ?: doc.messages.lastOrNull() ?: return false
        val first = firstMsg.nodes.firstOrNull() ?: return false
        val last = lastMsg.nodes.lastOrNull() ?: return false
        return startPos.nodeKey == first.nodeKey &&
            startPos.charOffset == 0 &&
            endPos.nodeKey == last.nodeKey &&
            endPos.charOffset >= last.renderedText.length
    }

    fun selectionContainsAssistantMarkdown(): Boolean {
        val (startPos, endPos) = orderedBounds() ?: return false
        val startMsgIdx = doc.nodeByKey(startPos.nodeKey)?.messageIndex ?: return false
        val endMsgIdx = doc.nodeByKey(endPos.nodeKey)?.messageIndex ?: return false
        return (startMsgIdx..endMsgIdx).any { idx ->
            doc.messages.getOrNull(idx)?.role == ConversationMessageRole.ASSISTANT
        }
    }

    /**
     * Resolves visual handle stem coordinates in Root space for [pos], respecting wrapped-line
     * end boundaries and clipping inside horizontally scrolled code blocks / tables.
     */
    fun resolveHandleGeometry(
        pos: DocTextPosition,
        isEndHandle: Boolean,
    ): SelectionHandleGeometry? {
        val mounted = mountedNodes[pos.nodeKey]
        if (mounted != null) {
            val coords = mounted.coords ?: return null
            val layout = mounted.layoutResult ?: return null
            if (!coords.isAttached) return null
            val visibleBounds = runCatching { coords.boundsInRoot() }.getOrNull() ?: return null
            if (visibleBounds.width <= 0f || visibleBounds.height <= 0f) return null
            val originInRoot = runCatching { coords.localToRoot(Offset.Zero) }.getOrNull() ?: return null
            val text = layout.layoutInput.text.text
            if (text.isEmpty()) return null
            val safeOffset = pos.charOffset.coerceIn(0, text.length)
            val x: Float
            val lineTop: Float
            val lineBottom: Float
            if (isEndHandle && safeOffset > 0) {
                val prev = safeOffset - 1
                if (text[prev] != '\n') {
                    val line = layout.getLineForOffset(prev)
                    val box = layout.getBoundingBox(prev)
                    val isRtl = layout.getBidiRunDirection(prev) == ResolvedTextDirection.Rtl
                    x = if (isRtl) box.left else box.right
                    lineTop = layout.getLineTop(line)
                    lineBottom = layout.getLineBottom(line)
                } else {
                    val rect = layout.getCursorRect(safeOffset)
                    val line = layout.getLineForOffset(safeOffset.coerceAtMost(text.lastIndex))
                    x = rect.left
                    lineTop = layout.getLineTop(line)
                    lineBottom = layout.getLineBottom(line)
                }
            } else if (safeOffset < text.length) {
                val line = layout.getLineForOffset(safeOffset)
                val box = layout.getBoundingBox(safeOffset)
                val isRtl = layout.getBidiRunDirection(safeOffset) == ResolvedTextDirection.Rtl
                x = if (isRtl) box.right else box.left
                lineTop = layout.getLineTop(line)
                lineBottom = layout.getLineBottom(line)
            } else {
                val rect = layout.getCursorRect(safeOffset)
                val line = layout.getLineForOffset(text.lastIndex)
                x = rect.left
                lineTop = layout.getLineTop(line)
                lineBottom = layout.getLineBottom(line)
            }
            val topInRoot = originInRoot + Offset(x, lineTop)
            val bottomInRoot = originInRoot + Offset(x, lineBottom)
            val midY = (topInRoot.y + bottomInRoot.y) * 0.5f
            if (
                topInRoot.x < visibleBounds.left - 3f ||
                topInRoot.x > visibleBounds.right + 3f ||
                midY < visibleBounds.top - 3f ||
                midY > visibleBounds.bottom + 3f
            ) {
                return null
            }
            return SelectionHandleGeometry(
                topInRoot = topInRoot,
                bottomInRoot = bottomInRoot,
                lineHeightPx = (lineBottom - lineTop).coerceAtLeast(1f),
            )
        }

        val atomicCoords = mountedAtomicBlocks[pos.nodeKey] ?: return null
        if (!atomicCoords.isAttached) return null
        val bounds = runCatching { atomicCoords.boundsInRoot() }.getOrNull() ?: return null
        if (bounds.width <= 0f || bounds.height <= 0f) return null
        val lineH = (bounds.height).coerceIn(18f, 36f)
        return if (isEndHandle) {
            SelectionHandleGeometry(
                topInRoot = Offset(bounds.right, bounds.bottom - lineH),
                bottomInRoot = Offset(bounds.right, bounds.bottom),
                lineHeightPx = lineH,
            )
        } else {
            SelectionHandleGeometry(
                topInRoot = Offset(bounds.left, bounds.top),
                bottomInRoot = Offset(bounds.left, bounds.top + lineH),
                lineHeightPx = lineH,
            )
        }
    }

    fun boundaryPreviewSnippet(
        pos: DocTextPosition,
        isStart: Boolean,
        maxChars: Int = 18,
    ): String {
        val node = doc.nodeByKey(pos.nodeKey) ?: return ""
        val live = mountedNodes[pos.nodeKey]?.liveText?.takeIf { it.isNotEmpty() } ?: node.renderedText
        if (live.isEmpty()) return ""
        val safeOffset = pos.charOffset.coerceIn(0, live.length)
        val rawSlice = if (isStart) {
            live.substring(safeOffset, (safeOffset + maxChars + 8).coerceAtMost(live.length))
        } else {
            live.substring((safeOffset - maxChars - 8).coerceAtLeast(0), safeOffset)
        }
        val compact = cleanInlineCopyText(rawSlice)
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        if (compact.isEmpty()) return ""
        return if (compact.length <= maxChars) {
            compact
        } else if (isStart) {
            compact.take(maxChars) + "…"
        } else {
            "…" + compact.takeLast(maxChars)
        }
    }

    fun clearSelection() {
        selection = null
        anchorBaseSpan = null
    }

    fun recordClickAnchor(pos: DocTextPosition?) {
        pendingClickAnchor = pos
    }

    fun startDragSelection(anchor: DocTextPosition, focus: DocTextPosition) {
        selection = DocTextSelection(anchor = anchor, focus = focus)
        val ordered = if (doc.comparePositions(anchor, focus) <= 0) anchor to focus else focus to anchor
        anchorBaseSpan = ordered
        pendingClickAnchor = anchor
    }

    fun updateDragFocus(focus: DocTextPosition) {
        val cur = selection ?: return
        selection = cur.copy(focus = focus)
        val ordered = if (doc.comparePositions(cur.anchor, focus) <= 0) cur.anchor to focus else focus to cur.anchor
        anchorBaseSpan = ordered
    }

    /**
     * Extends (or starts) selection when the user holds Shift and clicks or drags.
     * Preserves the full outer bound of the initially selected small span so nothing from
     * the starting snippet is accidentally lost when scrolling upward and Shift-clicking.
     */
    fun extendSelectionWithShift(target: DocTextPosition) {
        val base = anchorBaseSpan
            ?: orderedBounds()?.also { anchorBaseSpan = it }
            ?: pendingClickAnchor?.let { (it to it).also { span -> anchorBaseSpan = span } }

        if (base == null) {
            pendingClickAnchor = target
            anchorBaseSpan = target to target
            selection = DocTextSelection(anchor = target, focus = target)
            return
        }

        val (baseMin, baseMax) = base
        val newSel = when {
            doc.comparePositions(target, baseMin) < 0 -> DocTextSelection(anchor = baseMax, focus = target)
            doc.comparePositions(target, baseMax) > 0 -> DocTextSelection(anchor = baseMin, focus = target)
            else -> DocTextSelection(anchor = baseMin, focus = target)
        }
        selection = newSel
    }

    fun selectWordAt(pos: DocTextPosition) {
        val node = doc.nodeByKey(pos.nodeKey) ?: return
        val liveText = mountedNodes[pos.nodeKey]?.liveText?.takeIf { it.isNotEmpty() } ?: node.renderedText
        if (liveText.isEmpty()) return
        val range = findWordRangeAt(liveText, pos.charOffset)
        val start = DocTextPosition(pos.nodeKey, range.first)
        val end = DocTextPosition(pos.nodeKey, range.last + 1)
        selection = DocTextSelection(anchor = start, focus = end)
        anchorBaseSpan = start to end
        pendingClickAnchor = start
    }

    /**
     * Touch-optimized word/phrase selection for mobile long-press:
     * nudges off punctuation/whitespace onto adjacent text and caps ultra-long unpunctuated
     * CJK runs so both handles remain comfortably visible beside the user's thumb.
     */
    fun selectTouchWordAt(pos: DocTextPosition): Pair<DocTextPosition, DocTextPosition>? {
        val node = doc.nodeByKey(pos.nodeKey) ?: return null
        val liveText = mountedNodes[pos.nodeKey]?.liveText?.takeIf { it.isNotEmpty() } ?: node.renderedText
        if (liveText.isEmpty()) return null
        val range = findTouchWordRangeAt(liveText, pos.charOffset)
        if (range.isEmpty()) return null
        val start = DocTextPosition(pos.nodeKey, range.first)
        val end = DocTextPosition(pos.nodeKey, range.last + 1)
        selection = DocTextSelection(anchor = start, focus = end)
        anchorBaseSpan = start to end
        pendingClickAnchor = start
        return start to end
    }

    /**
     * Updates selection while dragging a mobile handle, allowing handles to cross seamlessly
     * without ever accidentally collapsing the active selection to zero characters mid-drag.
     */
    fun updateHandleDrag(
        fixedAnchor: DocTextPosition,
        movingFocus: DocTextPosition,
    ) {
        if (movingFocus == fixedAnchor) return
        selection = DocTextSelection(anchor = fixedAnchor, focus = movingFocus)
        val ordered = if (doc.comparePositions(fixedAnchor, movingFocus) <= 0) {
            fixedAnchor to movingFocus
        } else {
            movingFocus to fixedAnchor
        }
        anchorBaseSpan = ordered
    }

    /**
     * Extends selection during mobile long-press-and-drag while preserving the entire initially
     * selected word/phrase span regardless of drag direction.
     */
    fun extendSelectionFromBaseSpan(
        baseSpan: Pair<DocTextPosition, DocTextPosition>,
        target: DocTextPosition,
    ) {
        val (baseMin, baseMax) = baseSpan
        val newSel = when {
            doc.comparePositions(target, baseMin) < 0 -> DocTextSelection(anchor = baseMax, focus = target)
            doc.comparePositions(target, baseMax) > 0 -> DocTextSelection(anchor = baseMin, focus = target)
            else -> DocTextSelection(anchor = baseMin, focus = baseMax)
        }
        selection = newSel
        val ordered = if (doc.comparePositions(newSel.anchor, newSel.focus) <= 0) {
            newSel.anchor to newSel.focus
        } else {
            newSel.focus to newSel.anchor
        }
        anchorBaseSpan = ordered
    }

    fun selectBlockAt(pos: DocTextPosition) {
        val node = doc.nodeByKey(pos.nodeKey) ?: return
        val len = mountedNodes[pos.nodeKey]?.liveTextLength?.takeIf { it > 0 } ?: node.renderedText.length
        if (len <= 0) return
        val start = DocTextPosition(pos.nodeKey, 0)
        val end = DocTextPosition(pos.nodeKey, len)
        selection = DocTextSelection(anchor = start, focus = end)
        anchorBaseSpan = start to end
        pendingClickAnchor = start
    }

    fun selectEntireMessage(messageKey: String): Boolean {
        val msg = doc.messages.firstOrNull { it.messageKey == messageKey } ?: return false
        val first = msg.nodes.firstOrNull() ?: return false
        val last = msg.nodes.lastOrNull() ?: return false
        val start = DocTextPosition(first.nodeKey, 0)
        val end = DocTextPosition(last.nodeKey, last.renderedText.length)
        selection = DocTextSelection(anchor = start, focus = end)
        anchorBaseSpan = start to end
        pendingClickAnchor = start
        return true
    }

    fun selectAllConversation(): Boolean {
        val firstMsg = doc.messages.firstOrNull { it.includeInCrossMessageRange } ?: doc.messages.firstOrNull() ?: return false
        val lastMsg = doc.messages.lastOrNull { it.includeInCrossMessageRange } ?: doc.messages.lastOrNull() ?: return false
        val firstNode = firstMsg.nodes.firstOrNull() ?: return false
        val lastNode = lastMsg.nodes.lastOrNull() ?: return false
        val start = DocTextPosition(firstNode.nodeKey, 0)
        val end = DocTextPosition(lastNode.nodeKey, lastNode.renderedText.length)
        selection = DocTextSelection(anchor = start, focus = end)
        anchorBaseSpan = start to end
        pendingClickAnchor = start
        return true
    }

    private data class HitCandidate(
        val orderIdx: Int,
        val mounted: MountedTextNode,
        val visibleBounds: Rect,
        val originInRoot: Offset,
    )

    /**
     * Resolves a root pointer coordinate to the exact nearest [DocTextPosition] across all
     * currently mounted text nodes, seamlessly bridging vertical gaps and horizontal margins
     * between right-aligned user bubbles and left-aligned agent replies while staying accurate
     * on partially scrolled / clipped multi-line paragraphs and code blocks.
     */
    fun hitTestPosition(
        rootOffset: Offset,
        strictDirectHitOnly: Boolean = false,
    ): DocTextPosition? {
        val candidates = ArrayList<HitCandidate>(mountedNodes.size)
        for (mounted in mountedNodes.values) {
            val coords = mounted.coords ?: continue
            val layout = mounted.layoutResult ?: continue
            if (!coords.isAttached) continue
            val orderIdx = doc.indexOfNode(mounted.nodeKey)
            if (orderIdx < 0) continue
            val visibleBounds = runCatching { coords.boundsInRoot() }.getOrNull() ?: continue
            if (visibleBounds.width <= 0f || visibleBounds.height <= 0f) continue
            val originInRoot = runCatching { coords.localToRoot(Offset.Zero) }.getOrNull() ?: continue
            if (layout.layoutInput.text.isEmpty()) continue
            candidates.add(HitCandidate(orderIdx, mounted, visibleBounds, originInRoot))
        }
        if (candidates.isEmpty()) return null
        candidates.sortBy { it.orderIdx }

        // Pass 1: Direct hit inside visible text layout bounds (mapped via unclipped originInRoot!)
        for (cand in candidates) {
            if (cand.visibleBounds.contains(rootOffset)) {
                val layout = cand.mounted.layoutResult ?: continue
                val layoutW = layout.size.width.toFloat().coerceAtLeast(1f)
                val layoutH = layout.size.height.toFloat().coerceAtLeast(1f)
                val local = Offset(
                    x = (rootOffset.x - cand.originInRoot.x).coerceIn(0f, layoutW),
                    y = (rootOffset.y - cand.originInRoot.y).coerceIn(0f, layoutH),
                )
                val offset = layout.getOffsetForPosition(local).coerceIn(0, cand.mounted.liveTextLength)
                return DocTextPosition(cand.mounted.nodeKey, offset)
            }
        }
        if (strictDirectHitOnly) return null

        // Pass 2: Same vertical band (e.g. left of a right-aligned user bubble or right of a short line)
        var bestBand: HitCandidate? = null
        var bestHorizDist = Float.MAX_VALUE
        for (cand in candidates) {
            val bounds = cand.visibleBounds
            if (rootOffset.y >= bounds.top - 4f && rootOffset.y <= bounds.bottom + 4f) {
                val hDist = when {
                    rootOffset.x < bounds.left -> bounds.left - rootOffset.x
                    rootOffset.x > bounds.right -> rootOffset.x - bounds.right
                    else -> 0f
                }
                if (hDist < bestHorizDist) {
                    bestHorizDist = hDist
                    bestBand = cand
                }
            }
        }
        if (bestBand != null) {
            val layout = bestBand.mounted.layoutResult
            if (layout != null) {
                val layoutW = layout.size.width.toFloat().coerceAtLeast(1f)
                val layoutH = layout.size.height.toFloat().coerceAtLeast(1f)
                val bounds = bestBand.visibleBounds
                val clampedX = if (rootOffset.x <= bounds.left) {
                    (bounds.left - bestBand.originInRoot.x).coerceIn(0f, layoutW)
                } else {
                    (bounds.right - bestBand.originInRoot.x).coerceIn(0f, layoutW)
                }
                val localY = (rootOffset.y - bestBand.originInRoot.y).coerceIn(0f, layoutH)
                val offset = layout.getOffsetForPosition(Offset(clampedX, localY))
                    .coerceIn(0, bestBand.mounted.liveTextLength)
                return DocTextPosition(bestBand.mounted.nodeKey, offset)
            }
        }

        // Pass 3: Vertical gap between messages/blocks or outside viewport top/bottom
        var lastAbove: HitCandidate? = null
        var firstBelow: HitCandidate? = null
        for (cand in candidates) {
            if (cand.visibleBounds.bottom <= rootOffset.y) {
                lastAbove = cand
            } else if (cand.visibleBounds.top >= rootOffset.y && firstBelow == null) {
                firstBelow = cand
            }
        }
        return when {
            lastAbove == null && firstBelow != null -> {
                val layout = firstBelow.mounted.layoutResult
                if (layout != null && firstBelow.originInRoot.y < firstBelow.visibleBounds.top - 1f) {
                    val layoutH = layout.size.height.toFloat().coerceAtLeast(1f)
                    val localY = (rootOffset.y - firstBelow.originInRoot.y).coerceIn(0f, layoutH)
                    val offset = layout.getOffsetForPosition(Offset(0f, localY))
                        .coerceIn(0, firstBelow.mounted.liveTextLength)
                    DocTextPosition(firstBelow.mounted.nodeKey, offset)
                } else {
                    DocTextPosition(firstBelow.mounted.nodeKey, 0)
                }
            }
            lastAbove != null && firstBelow == null -> {
                val layout = lastAbove.mounted.layoutResult
                if (layout != null &&
                    lastAbove.originInRoot.y + layout.size.height > lastAbove.visibleBounds.bottom + 1f
                ) {
                    val layoutW = layout.size.width.toFloat().coerceAtLeast(1f)
                    val layoutH = layout.size.height.toFloat().coerceAtLeast(1f)
                    val localY = (rootOffset.y - lastAbove.originInRoot.y).coerceIn(0f, layoutH)
                    val offset = layout.getOffsetForPosition(Offset(layoutW, localY))
                        .coerceIn(0, lastAbove.mounted.liveTextLength)
                    DocTextPosition(lastAbove.mounted.nodeKey, offset)
                } else {
                    DocTextPosition(lastAbove.mounted.nodeKey, lastAbove.mounted.liveTextLength)
                }
            }
            lastAbove != null && firstBelow != null -> {
                val distAbove = abs(rootOffset.y - lastAbove.visibleBounds.bottom)
                val distBelow = abs(firstBelow.visibleBounds.top - rootOffset.y)
                if (distAbove <= distBelow) {
                    DocTextPosition(lastAbove.mounted.nodeKey, lastAbove.mounted.liveTextLength)
                } else {
                    DocTextPosition(firstBelow.mounted.nodeKey, 0)
                }
            }
            else -> null
        }
    }

    /**
     * Builds the structured copy text for the current selection across both mounted and
     * off-screen (recycled) conversation messages.
     */
    fun buildSelectedText(format: ConversationCopyFormat = ConversationCopyFormat.SMART_TEXT): String {
        val (startPos, endPos) = orderedBounds() ?: return ""
        return formatConversationSelection(
            doc = doc,
            startPos = startPos,
            endPos = endPos,
            format = format,
            mountedLiveTexts = mountedNodes.mapValues { it.value.liveText },
        )
    }
}

internal fun formatConversationSelection(
    doc: ConversationSelectableDoc,
    startPos: DocTextPosition,
    endPos: DocTextPosition,
    format: ConversationCopyFormat,
    mountedLiveTexts: Map<String, String> = emptyMap(),
): String {
    val startIdx = doc.indexOfNode(startPos.nodeKey)
    val endIdx = doc.indexOfNode(endPos.nodeKey)
    if (startIdx < 0 || endIdx < 0) return ""

    val (orderedStart, orderedEnd) = if (doc.comparePositions(startPos, endPos) <= 0) {
        startPos to endPos
    } else {
        endPos to startPos
    }
    val orderedStartIdx = doc.indexOfNode(orderedStart.nodeKey)
    val orderedEndIdx = doc.indexOfNode(orderedEnd.nodeKey)
    val startNode = doc.allNodes.getOrNull(orderedStartIdx) ?: return ""
    val endNode = doc.allNodes.getOrNull(orderedEndIdx) ?: return ""

    val startMsgIdx = startNode.messageIndex
    val endMsgIdx = endNode.messageIndex

    // Case 1: Selection strictly within a SINGLE message (no role header pollution)
    if (startMsgIdx == endMsgIdx) {
        val msg = doc.messages.getOrNull(startMsgIdx) ?: return ""
        return formatSingleMessageSlice(
            msg = msg,
            doc = doc,
            startPos = orderedStart,
            endPos = orderedEnd,
            format = format,
            mountedLiveTexts = mountedLiveTexts,
            isMultiMessageContext = false,
        )
    }

    // Case 2: Multi-message cross-conversation selection (clean role-structured output)
    val messageSections = mutableListOf<String>()
    for (msgIdx in startMsgIdx..endMsgIdx) {
        val msg = doc.messages.getOrNull(msgIdx) ?: continue
        val isBoundary = msgIdx == startMsgIdx || msgIdx == endMsgIdx
        if (!isBoundary && !msg.includeInCrossMessageRange) continue
        val firstNodeOfMsg = msg.nodes.firstOrNull() ?: continue
        val lastNodeOfMsg = msg.nodes.lastOrNull() ?: continue

        val msgStart = if (msgIdx == startMsgIdx) {
            orderedStart
        } else {
            DocTextPosition(firstNodeOfMsg.nodeKey, 0)
        }
        val msgEnd = if (msgIdx == endMsgIdx) {
            orderedEnd
        } else {
            DocTextPosition(lastNodeOfMsg.nodeKey, lastNodeOfMsg.renderedText.length)
        }

        val body = formatSingleMessageSlice(
            msg = msg,
            doc = doc,
            startPos = msgStart,
            endPos = msgEnd,
            format = format,
            mountedLiveTexts = mountedLiveTexts,
            isMultiMessageContext = true,
        ).trim()

        if (body.isNotEmpty()) {
            val section = when (format) {
                ConversationCopyFormat.SMART_TEXT -> "${msg.role.plainHeader}\n$body"
                ConversationCopyFormat.MARKDOWN -> "${msg.role.markdownHeader}\n\n$body"
            }
            messageSections.add(section)
        }
    }

    val messageDelimiter = when (format) {
        ConversationCopyFormat.SMART_TEXT -> "\n\n"
        ConversationCopyFormat.MARKDOWN -> "\n\n---\n\n"
    }
    return messageSections.joinToString(messageDelimiter)
}

private fun formatSingleMessageSlice(
    msg: ConversationDocMessage,
    doc: ConversationSelectableDoc,
    startPos: DocTextPosition,
    endPos: DocTextPosition,
    format: ConversationCopyFormat,
    mountedLiveTexts: Map<String, String>,
    isMultiMessageContext: Boolean,
): String {
    val firstNode = msg.nodes.firstOrNull() ?: return ""
    val lastNode = msg.nodes.lastOrNull() ?: return ""
    val coversEntireMessage = startPos.nodeKey == firstNode.nodeKey &&
        startPos.charOffset == 0 &&
        endPos.nodeKey == lastNode.nodeKey &&
        endPos.charOffset >= lastNode.renderedText.length

    // Complete Assistant message in Markdown or multi-message structured copy: preserve rich raw Markdown!
    if (coversEntireMessage && msg.role == ConversationMessageRole.ASSISTANT && (isMultiMessageContext || format == ConversationCopyFormat.MARKDOWN)) {
        return msg.rawMarkdown.trim()
    }
    if (coversEntireMessage && msg.role != ConversationMessageRole.ASSISTANT && (isMultiMessageContext || format == ConversationCopyFormat.MARKDOWN)) {
        return msg.rawMarkdown.trim()
    }

    // For multi-message structured copy or explicit Markdown format on a partial Assistant message,
    // reconstruct Markdown for complete blocks inside the slice while slicing partial boundary blocks cleanly.
    if (msg.role == ConversationMessageRole.ASSISTANT &&
        msg.parsedBlocks.isNotEmpty() &&
        (isMultiMessageContext || format == ConversationCopyFormat.MARKDOWN)
    ) {
        return formatPartialAssistantMarkdown(
            msg = msg,
            doc = doc,
            startPos = startPos,
            endPos = endPos,
            mountedLiveTexts = mountedLiveTexts,
        )
    }

    // Plain single-message selection (exact rendered text, preserving list markers / quotes / TSV tables,
    // excluding Mermaid canvas labels & code/table header chrome, stripping \u2009 thin spaces).
    val startIdx = doc.indexOfNode(startPos.nodeKey)
    val endIdx = doc.indexOfNode(endPos.nodeKey)
    val multiNode = startIdx != endIdx
    val sb = StringBuilder()
    var emittedAny = false

    for (node in msg.nodes) {
        val idx = doc.indexOfNode(node.nodeKey)
        if (idx < startIdx || idx > endIdx) continue
        if (node.isAtomicBlock) {
            // Skip Mermaid canvas labels in single-message plain drag; emit LaTeX math if spanned
            val block = msg.parsedBlocks.getOrNull(node.blockIndex)
            if (block is MdBlock.MathBlock) {
                if (emittedAny) sb.append(node.joinBefore)
                sb.append(block.latex)
                emittedAny = true
            }
            continue
        }
        val slice = extractNodeTextSlice(
            node = node,
            isStartNode = idx == startIdx,
            isEndNode = idx == endIdx,
            startOffset = startPos.charOffset,
            endOffset = endPos.charOffset,
            mountedLiveTexts = mountedLiveTexts,
        )
        if (emittedAny) {
            sb.append(node.joinBefore)
        }
        val includeListPrefix = node.listPrefix.isNotEmpty() &&
            (idx > startIdx || (startPos.charOffset == 0 && multiNode))
        if (includeListPrefix) {
            sb.append(node.listPrefix)
        }
        sb.append(cleanInlineCopyText(slice))
        emittedAny = true
    }
    return sb.toString()
}

private fun formatPartialAssistantMarkdown(
    msg: ConversationDocMessage,
    doc: ConversationSelectableDoc,
    startPos: DocTextPosition,
    endPos: DocTextPosition,
    mountedLiveTexts: Map<String, String>,
): String {
    val startIdx = doc.indexOfNode(startPos.nodeKey)
    val endIdx = doc.indexOfNode(endPos.nodeKey)
    val nodesByBlock = msg.nodes.groupBy { it.blockIndex }
    val parts = mutableListOf<String>()

    msg.parsedBlocks.forEachIndexed { blockIdx, block ->
        val blockNodes = nodesByBlock[blockIdx].orEmpty()
        if (blockNodes.isEmpty()) return@forEachIndexed
        val firstBlockIdx = doc.indexOfNode(blockNodes.first().nodeKey)
        val lastBlockIdx = doc.indexOfNode(blockNodes.last().nodeKey)
        if (lastBlockIdx < startIdx || firstBlockIdx > endIdx) return@forEachIndexed

        val startsBeforeOrAtBlockStart = startIdx < firstBlockIdx ||
            (startIdx == firstBlockIdx && startPos.charOffset == 0)
        val endsAfterOrAtBlockEnd = endIdx > lastBlockIdx ||
            (endIdx == lastBlockIdx && endPos.charOffset >= blockNodes.last().renderedText.length)

        if (startsBeforeOrAtBlockStart && endsAfterOrAtBlockEnd) {
            parts.add(formatMarkdownBlockAsMarkdown(block))
        } else {
            val blockSlice = buildPartialBlockMarkdown(
                block = block,
                blockNodes = blockNodes,
                doc = doc,
                startIdx = startIdx,
                endIdx = endIdx,
                startPos = startPos,
                endPos = endPos,
                mountedLiveTexts = mountedLiveTexts,
            )
            if (blockSlice.isNotEmpty()) {
                parts.add(blockSlice)
            }
        }
    }
    return parts.joinToString("\n\n")
}

private fun buildPartialBlockMarkdown(
    block: MdBlock,
    blockNodes: List<ConversationDocNode>,
    doc: ConversationSelectableDoc,
    startIdx: Int,
    endIdx: Int,
    startPos: DocTextPosition,
    endPos: DocTextPosition,
    mountedLiveTexts: Map<String, String>,
): String = when (block) {
    is MdBlock.Heading -> {
        val node = blockNodes.first()
        val idx = doc.indexOfNode(node.nodeKey)
        val slice = cleanInlineCopyText(
            extractNodeTextSlice(node, idx == startIdx, idx == endIdx, startPos.charOffset, endPos.charOffset, mountedLiveTexts),
        )
        if (idx > startIdx || startPos.charOffset == 0) {
            "${"#".repeat(block.level.coerceIn(1, 6))} $slice"
        } else {
            slice
        }
    }
    is MdBlock.CodeFence -> {
        val node = blockNodes.first()
        val idx = doc.indexOfNode(node.nodeKey)
        val slice = extractNodeTextSlice(node, idx == startIdx, idx == endIdx, startPos.charOffset, endPos.charOffset, mountedLiveTexts)
        if (slice.contains('\n') || idx < endIdx || idx > startIdx) {
            "```${block.lang}\n$slice\n```"
        } else {
            slice
        }
    }
    is MdBlock.ListGroup -> {
        val lines = mutableListOf<String>()
        for (node in blockNodes) {
            val idx = doc.indexOfNode(node.nodeKey)
            if (idx < startIdx || idx > endIdx) continue
            val slice = cleanInlineCopyText(
                extractNodeTextSlice(node, idx == startIdx, idx == endIdx, startPos.charOffset, endPos.charOffset, mountedLiveTexts),
            )
            val prefix = if (idx > startIdx || startPos.charOffset == 0) node.markdownListPrefix else ""
            lines.add("$prefix$slice")
        }
        lines.joinToString("\n")
    }
    is MdBlock.Quote -> {
        val sb = StringBuilder()
        var first = true
        for (node in blockNodes) {
            val idx = doc.indexOfNode(node.nodeKey)
            if (idx < startIdx || idx > endIdx) continue
            val slice = cleanInlineCopyText(
                extractNodeTextSlice(node, idx == startIdx, idx == endIdx, startPos.charOffset, endPos.charOffset, mountedLiveTexts),
            )
            if (!first) sb.append('\n')
            sb.append(slice.lines().joinToString("\n") { "> $it" })
            first = false
        }
        sb.toString()
    }
    else -> {
        val sb = StringBuilder()
        var emitted = false
        for (node in blockNodes) {
            val idx = doc.indexOfNode(node.nodeKey)
            if (idx < startIdx || idx > endIdx) continue
            val slice = cleanInlineCopyText(
                extractNodeTextSlice(node, idx == startIdx, idx == endIdx, startPos.charOffset, endPos.charOffset, mountedLiveTexts),
            )
            if (emitted) sb.append(node.joinBefore)
            sb.append(slice)
            emitted = true
        }
        sb.toString()
    }
}

private fun extractNodeTextSlice(
    node: ConversationDocNode,
    isStartNode: Boolean,
    isEndNode: Boolean,
    startOffset: Int,
    endOffset: Int,
    mountedLiveTexts: Map<String, String>,
): String {
    // If a code block is folded on screen, liveText is shorter than fullText.
    // When selection extends PAST the folded block (or covers the full node via "全选本条"), copy fullText!
    val live = mountedLiveTexts[node.nodeKey]
    val coversEntireFullText = isStartNode && isEndNode && startOffset == 0 && endOffset >= node.fullText.length
    val source = when {
        coversEntireFullText -> node.fullText
        !isEndNode && node.fullText.length > node.renderedText.length -> node.fullText
        isStartNode && isEndNode && live != null && live.isNotEmpty() -> live
        else -> node.fullText
    }
    val from = if (isStartNode) startOffset.coerceIn(0, source.length) else 0
    val to = if (isEndNode) endOffset.coerceIn(from, source.length) else source.length
    return source.substring(from, to)
}

internal fun findWordRangeAt(text: String, rawOffset: Int): IntRange {
    if (text.isEmpty()) return IntRange.EMPTY
    val idx = rawOffset.coerceIn(0, text.lastIndex)
    val cls = charWordClass(text[idx])
    var start = idx
    var end = idx
    while (start > 0 && charWordClass(text[start - 1]) == cls) start--
    while (end < text.lastIndex && charWordClass(text[end + 1]) == cls) end++
    return start..end
}

internal fun findTouchWordRangeAt(text: String, rawOffset: Int): IntRange {
    if (text.isEmpty()) return IntRange.EMPTY
    var idx = rawOffset.coerceIn(0, text.lastIndex)
    var cls = charWordClass(text[idx])
    if (cls == 0 || cls == 3) {
        val leftCls = if (idx > 0) charWordClass(text[idx - 1]) else -1
        val rightCls = if (idx < text.lastIndex) charWordClass(text[idx + 1]) else -1
        when {
            rightCls == 1 || rightCls == 2 -> {
                idx += 1
                cls = rightCls
            }
            leftCls == 1 || leftCls == 2 -> {
                idx -= 1
                cls = leftCls
            }
        }
    }
    var start = idx
    var end = idx
    while (start > 0 && charWordClass(text[start - 1]) == cls) start--
    while (end < text.lastIndex && charWordClass(text[end + 1]) == cls) end++
    // Cap very long unpunctuated CJK runs so handles remain right beside the user's thumb.
    if (cls == 1 && (end - start + 1) > 18) {
        val windowLen = 12
        var wStart = (idx - windowLen / 2).coerceAtLeast(start)
        var wEnd = (wStart + windowLen - 1).coerceAtMost(end)
        if (wEnd - wStart + 1 < windowLen) {
            wStart = (wEnd - windowLen + 1).coerceAtLeast(start)
        }
        return wStart..wEnd
    }
    return start..end
}

private fun charWordClass(ch: Char): Int = when {
    ch.isWhitespace() -> 0
    ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF -> 1 // CJK Han
    ch.isLetterOrDigit() || ch == '_' -> 2 // Latin / digits / identifier
    else -> 3 // punctuation / symbols
}

// ---------------------------------------------------------------------------
// CompositionLocals & Zero-Recomposition Draw-Phase Text Modifier
// ---------------------------------------------------------------------------

internal val LocalConversationSelectionController =
    compositionLocalOf<ConversationSelectionController?> { null }

internal val LocalMarkdownSelectionScope =
    compositionLocalOf<MarkdownSelectionScope?> { null }

internal data class MarkdownSelectionScope(
    val messageId: String,
    val blockIndexOffset: Int = 0,
)

/**
 * Registers a `Text` node with the active Desktop [ConversationSelectionController] and draws
 * character-level Everforest selection highlights purely in the Draw phase (zero recomposition
 * during mouse drag / Shift-selection).
 */
@Composable
internal fun Modifier.conversationSelectableText(
    nodeKey: String?,
    text: String,
    layoutResultState: State<TextLayoutResult?>,
): Modifier {
    val controller = LocalConversationSelectionController.current
    if (controller == null || nodeKey == null) return this

    val latestText by rememberUpdatedState(text)
    var latestCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    DisposableEffect(controller, nodeKey) {
        onDispose { controller.unregisterMountedTextNode(nodeKey) }
    }

    val currentLayout = layoutResultState.value
    SideEffect {
        controller.updateMountedTextNode(
            nodeKey = nodeKey,
            coords = latestCoords,
            layoutResult = currentLayout,
            liveText = latestText,
        )
    }

    val selectionColor = EverforestTextSelectionColors.backgroundColor
    return this
        .pointerHoverIcon(PointerIcon.Text)
        .onGloballyPositioned { coords ->
            latestCoords = coords
            controller.updateMountedTextNode(
                nodeKey = nodeKey,
                coords = coords,
                layoutResult = layoutResultState.value,
                liveText = latestText,
            )
        }
        .drawBehind {
            val layout = layoutResultState.value ?: return@drawBehind
            val textLen = layout.layoutInput.text.length
            val range = controller.selectedCharRangeForNode(nodeKey, textLen) ?: return@drawBehind
            val safeStart = range.first.coerceIn(0, textLen)
            val safeEnd = (range.last + 1).coerceIn(safeStart, textLen)
            if (safeEnd > safeStart) {
                val path = runCatching { layout.getPathForRange(safeStart, safeEnd) }.getOrNull()
                if (path != null) {
                    drawPath(path = path, color = selectionColor)
                }
            }
        }
}

/**
 * Registers an atomic visual block (such as a stacked Math formula or Mermaid diagram card)
 * with [ConversationSelectionController] so boundary selection handles anchor cleanly on mobile.
 */
@Composable
internal fun Modifier.conversationSelectableAtomicBlock(nodeKey: String?): Modifier {
    val controller = LocalConversationSelectionController.current
    if (controller == null || nodeKey == null) return this
    DisposableEffect(controller, nodeKey) {
        onDispose { controller.unregisterMountedAtomicBlock(nodeKey) }
    }
    return this.onGloballyPositioned { coords ->
        controller.updateMountedAtomicBlock(nodeKey, coords)
    }
}

/**
 * Excludes an interactive subtree (such as an inline queued-prompt editor) from the enclosing
 * conversation pointer selection and conversation-level context menu.
 */
@Composable
internal fun Modifier.conversationSelectionExcludedRegion(): Modifier {
    val controller = LocalConversationSelectionController.current ?: return this
    val token = remember { Any() }
    DisposableEffect(controller, token) {
        onDispose { controller.unregisterExcludedRegionBounds(token) }
    }
    return this.onGloballyPositioned { coords ->
        controller.updateExcludedRegionBounds(token, coords)
    }
}

/**
 * Tracks focus of an embedded text input inside the conversation stream so conversation-level
 * keyboard shortcuts (`⌘A` / `⌘C` / `Esc`) yield completely to native text-field editing.
 */
@Composable
internal fun Modifier.conversationEmbeddedTextInput(): Modifier {
    val controller = LocalConversationSelectionController.current ?: return this
    val token = remember { Any() }
    DisposableEffect(controller, token) {
        onDispose { controller.setEmbeddedEditorFocused(token, false) }
    }
    return this.onFocusChanged { focusState ->
        controller.setEmbeddedEditorFocused(token, focusState.hasFocus)
    }
}

// ---------------------------------------------------------------------------
// Compact Floating Selection Bar (Shown only for Multi-Message / Off-Screen Selection)
// ---------------------------------------------------------------------------

@Composable
internal fun ConversationSelectionActionBar(
    stats: SelectionSummaryStats,
    onCopySmart: () -> Boolean,
    onCopyMarkdown: () -> Boolean,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var copiedKind by remember { mutableStateOf<String?>(null) }
    var copiedNonce by remember { mutableIntStateOf(0) }
    LaunchedEffect(copiedNonce, copiedKind) {
        if (copiedKind != null) {
            delay(1_600L)
            copiedKind = null
        }
    }
    val modKey = remember { desktopPrimaryShortcutSymbol() }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Blue.copy(alpha = 0.55f)),
        shadowElevation = 10.dp,
        modifier = modifier.testTag("conversation_selection_action_bar"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val summaryText = if (stats.spansMultipleMessages) {
                "已选 ${stats.messageCount} 条对话 · ${stats.charCount} 字"
            } else {
                "已选 ${stats.charCount} 字"
            }
            Text(
                text = summaryText,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = Everforest.BoldFg,
                modifier = Modifier.testTag("conversation_selection_summary"),
            )

            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(14.dp)
                    .background(Everforest.Bg3),
            )

            SelectionBarChip(
                icon = if (copiedKind == "smart") Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                label = if (copiedKind == "smart") "已复制" else "复制",
                shortcut = if (copiedKind == "smart") null else "${modKey}C",
                accent = true,
                copied = copiedKind == "smart",
                tooltip = "复制选中内容（保留对话结构）",
                testTag = "conversation_selection_copy_btn",
                onClick = {
                    if (onCopySmart()) {
                        copiedKind = "smart"
                        copiedNonce++
                    }
                },
            )

            SelectionBarChip(
                icon = if (copiedKind == "md") Icons.Rounded.Check else Icons.Rounded.Code,
                label = if (copiedKind == "md") "已复制" else "Markdown",
                shortcut = null,
                accent = false,
                copied = copiedKind == "md",
                tooltip = "复制为 Markdown 格式",
                tooltipShortcut = "⇧${modKey}C",
                testTag = "conversation_selection_copy_md_btn",
                onClick = {
                    if (onCopyMarkdown()) {
                        copiedKind = "md"
                        copiedNonce++
                    }
                },
            )

            LeworkTooltip(label = "取消选择", shortcut = "Esc") {
                val closeHover = remember { MutableInteractionSource() }
                val isHovered by closeHover.collectIsHoveredAsState()
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (isHovered) Everforest.Bg2 else Color.Transparent)
                        .hoverable(closeHover)
                        .clickable(onClick = onClear)
                        .testTag("conversation_selection_clear_btn"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "取消选择",
                        tint = if (isHovered) Everforest.Fg else Everforest.CommentGrey,
                        modifier = Modifier.size(13.5.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectionBarChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    shortcut: String?,
    accent: Boolean,
    copied: Boolean,
    tooltip: String,
    tooltipShortcut: String? = shortcut,
    testTag: String,
    onClick: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val bg = when {
        copied -> Everforest.BgGreen
        accent && hovered -> Everforest.Green.copy(alpha = 0.28f)
        accent -> Everforest.Green.copy(alpha = 0.16f)
        hovered -> Everforest.Bg2
        else -> Color.Transparent
    }
    val fg = when {
        copied -> Everforest.SoftSage
        accent -> Everforest.Green
        hovered -> Everforest.BoldFg
        else -> Everforest.Grey2
    }

    LeworkTooltip(label = tooltip, shortcut = tooltipShortcut) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(bg)
                .hoverable(hoverSource)
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 3.dp)
                .testTag(testTag),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(12.5.dp),
            )
            Text(
                text = label,
                fontSize = 11.5.sp,
                fontWeight = if (accent || copied) FontWeight.Medium else FontWeight.Normal,
                color = fg,
            )
            if (!shortcut.isNullOrBlank()) {
                Text(
                    text = shortcut,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.CommentGrey,
                )
            }
        }
    }
}
