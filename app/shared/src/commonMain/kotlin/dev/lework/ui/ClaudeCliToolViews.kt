package dev.lework.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.copyTextToClipboard
import dev.lework.protocol.ToolKind
import dev.lework.protocol.ToolStatus
import dev.lework.store.ChatTimelineItem
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

internal data class ParsedSubagentToolMeta(
    val kindLabel: String,
    val title: String,
    val roleBadge: String?,
    val brief: String?,
    val referencedId: String?,
    val targetCount: Int?,
    val historyId: String? = null,
)

private val SUBAGENT_DISPATCH_TOOL_NAMES = setOf(
    "task",
    "agent",
    "invoke_subagent",
    "swarm",
    "run_workflow",
    "workflow",
)

private val SUBAGENT_CONVERSATION_ID_RE = Regex(
    """(?:conversationId|conversation_id|agentId|agent_id)["']?\s*[:=]\s*["']?([A-Za-z0-9_-]{8,128})""",
    RegexOption.IGNORE_CASE,
)

internal fun isSubagentDispatchTool(item: ChatTimelineItem.Tool): Boolean {
    val rawTitle = item.title.trim().removePrefix("default_api:").lowercase()
    if (rawTitle !in SUBAGENT_DISPATCH_TOOL_NAMES) return false
    if (rawTitle == "swarm") {
        val action = parseInputJsonObject(item.input)?.str("action")?.lowercase()
        // Keep read-only swarm queries (`status`, `models`, `title`) quiet inside ProcessTrace.
        if (action in setOf("status", "models", "title")) return false
    }
    return true
}

internal fun parseSubagentToolMeta(item: ChatTimelineItem.Tool): ParsedSubagentToolMeta {
    val rawTitle = item.title.trim().removePrefix("default_api:")
    val lowerTitle = rawTitle.lowercase()
    val jsonObj = parseInputJsonObject(item.input)

    val kindLabel = when (lowerTitle) {
        "swarm" -> "多智能体"
        "run_workflow", "workflow" -> "工作流"
        else -> "子任务"
    }

    val swarmAction = jsonObj?.str("action")?.lowercase()
    val swarmName = jsonObj?.str("name")
    val roleField = jsonObj?.str("Role") ?: jsonObj?.str("role")
    val typeField = jsonObj?.str("TypeName") ?: jsonObj?.str("subagent_type")
    val descField = jsonObj?.str("Description") ?: jsonObj?.str("description")
    val tasksArr = jsonObj?.get("tasks") as? JsonArray
    val nCount = (jsonObj?.get("n") as? JsonPrimitive)?.content?.toIntOrNull()
    val targetCount = when {
        tasksArr != null && tasksArr.isNotEmpty() -> tasksArr.size
        nCount != null && nCount > 1 -> nCount
        else -> null
    }

    val swarmActionLabel = when (swarmAction?.lowercase()) {
        "add" -> "启动"
        "status" -> "状态"
        "kill" -> "终止"
        "model" -> "切换模型"
        "models" -> "模型列表"
        "title" -> "命名"
        "wait" -> "等待"
        "stop" -> "停止"
        "remove" -> "移除"
        else -> swarmAction
    }

    val primaryTitle = when (lowerTitle) {
        "swarm" -> {
            val workerLabel = swarmName?.let { if (targetCount != null) "$it ×$targetCount" else it }
            when {
                !workerLabel.isNullOrBlank() && !swarmActionLabel.isNullOrBlank() && swarmAction != "add" ->
                    "$swarmActionLabel · $workerLabel"
                !workerLabel.isNullOrBlank() -> workerLabel
                !swarmActionLabel.isNullOrBlank() -> "多智能体 · $swarmActionLabel"
                else -> "多智能体协作"
            }
        }
        "run_workflow", "workflow" -> descField ?: jsonObj?.str("ScriptPath")?.substringAfterLast('/') ?: "工作流编排"
        else -> roleField ?: descField ?: swarmName ?: typeField ?: "子任务"
    }

    val roleBadge = when (lowerTitle) {
        "swarm" -> swarmActionLabel?.takeIf { it.isNotBlank() && swarmAction != "add" }
        "run_workflow", "workflow" -> null
        else -> typeField?.takeIf { !it.equals(primaryTitle, ignoreCase = true) }
    }

    val brief = (
        jsonObj?.str("Prompt")
            ?: jsonObj?.str("prompt")
            ?: jsonObj?.str("brief")
            ?: descField?.takeIf { !it.equals(primaryTitle, ignoreCase = true) }
        )?.trim()?.takeIf { it.isNotBlank() }

    val referencedId = jsonObj?.str("subagentId") ?: item.output?.let { out ->
        SUBAGENT_CONVERSATION_ID_RE.find(out)?.groupValues?.getOrNull(1)?.trim()
    }

    return ParsedSubagentToolMeta(
        kindLabel = kindLabel,
        title = oneLine(primaryTitle, 52),
        roleBadge = roleBadge?.let { oneLine(it, 24) },
        brief = brief,
        referencedId = referencedId,
        targetCount = targetCount,
        historyId = jsonObj?.str("historySubagentId"),
    )
}

internal enum class CliToolCategory {
    BASH,
    SKILL,
    READ,
    EDIT,
    SEARCH,
    TASK,
    FETCH,
    OTHER,
}

internal data class ParsedAskQuestionEntry(
    val question: String,
    val options: List<String>,
    val isMultiSelect: Boolean,
)

internal data class ParsedCliTool(
    val category: CliToolCategory,
    val badge: String,
    val badgeColor: Color,
    /** Human-friendly concise label shown in collapsed trace & 1-line row */
    val conciseLabel: String,
    /** Short token used inside parenthetical summaries */
    val microTag: String,
    val description: String?,
    val fullCommandOrDetail: String?,
    val outputLineCount: Int,
    val askQuestions: List<ParsedAskQuestionEntry> = emptyList(),
)

internal sealed interface CondensedStep {
    val key: String

    data class Thought(
        override val key: String,
        val combinedText: String,
    ) : CondensedStep

    data class SingleTool(
        override val key: String,
        val tool: ChatTimelineItem.Tool,
        val parsed: ParsedCliTool,
    ) : CondensedStep

    data class ReadCluster(
        override val key: String,
        val entries: List<Pair<ChatTimelineItem.Tool, ParsedCliTool>>,
    ) : CondensedStep
}

private val lenientJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

/**
 * Unified Progressive-Disclosure Process Trace:
 * - Level 0 (Default): Folds consecutive Thinking + Skill + Bash + Read/Edit steps
 *   into ONE single quiet, high-signal line surfacing key facts (Skills used, files modified, Bash intents).
 * - Level 1 (Tap): Unfolds a compact 1-line-per-step trace.
 * - Level 2 (Tap a specific Bash/Skill row): Unfolds the Zsh-highlighted command & scrollable stdout.
 */
@Composable
internal fun ClaudeProcessTraceView(
    steps: List<ChatTimelineItem>,
    isSessionRunning: Boolean = false,
    highlightedSeq: Int? = null,
) {
    if (steps.isEmpty()) return

    var traceExpanded by remember { mutableStateOf(false) }
    var showAllExpandedSteps by remember { mutableStateOf(false) }
    LaunchedEffect(highlightedSeq) {
        if (highlightedSeq != null) {
            traceExpanded = true
            showAllExpandedSteps = true
        }
    }

    val toolsWithParsed = remember(steps) {
        steps.mapNotNull { item ->
            (item as? ChatTimelineItem.Tool)?.let { it to parseCliTool(it) }
        }
    }
    val activeTool = if (isSessionRunning) {
        toolsWithParsed.lastOrNull {
            it.first.status == ToolStatus.IN_PROGRESS || it.first.status == ToolStatus.PENDING
        }
    } else {
        null
    }
    val hasFailure = toolsWithParsed.any { it.first.status == ToolStatus.FAILED }
    val headline = remember(steps, isSessionRunning) {
        buildProcessHeadline(steps, toolsWithParsed, activeTool, hasFailure)
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Level 0: Single-Line High-Signal Summary Pill
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 26.dp)
                .clip(RoundedCornerShape(8.dp))
                .testTag("process_trace_toggle_${steps.first().id}")
                .clickable { traceExpanded = !traceExpanded }
                .padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (activeTool != null) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(Everforest.SoftSand),
                )
            } else {
                Icon(
                    imageVector = if (traceExpanded) {
                        Icons.Rounded.KeyboardArrowDown
                    } else {
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight
                    },
                    contentDescription = if (traceExpanded) "收起执行过程" else "展开执行过程",
                    tint = if (hasFailure) Everforest.Red else Everforest.CommentGrey,
                    modifier = Modifier.size(15.dp),
                )
            }

            Text(
                text = headline,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            if (activeTool != null) {
                Icon(
                    imageVector = if (traceExpanded) {
                        Icons.Rounded.KeyboardArrowDown
                    } else {
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight
                    },
                    contentDescription = null,
                    tint = Everforest.CommentGrey,
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        // Only build the detailed timeline when expanded.
        AnimatedVisibility(visible = traceExpanded) {
            val condensed = remember(steps) { condenseTraceSteps(steps) }
            val hiddenCount = if (!showAllExpandedSteps && condensed.size > 36) condensed.size - 30 else 0
            val visibleSteps = if (hiddenCount > 0) condensed.takeLast(30) else condensed

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 7.dp, top = 3.dp, bottom = 4.dp)
                    .height(IntrinsicSize.Min),
            ) {
                Box(
                    modifier = Modifier
                        .width(1.5.dp)
                        .fillMaxHeight()
                        .background(Everforest.Bg3),
                )
                Spacer(Modifier.width(10.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (hiddenCount > 0) {
                        Text(
                            text = "▴ 展开较早的 $hiddenCount 步执行记录",
                            fontSize = 11.5.sp,
                            color = Everforest.CommentGrey,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { showAllExpandedSteps = true }
                                .padding(vertical = 2.dp),
                        )
                    }
                    for (step in visibleSteps) {
                        key(step.key) {
                            when (step) {
                                is CondensedStep.Thought -> CompactThoughtStepRow(step.combinedText)
                                is CondensedStep.ReadCluster -> CompactReadClusterRow(step.entries)
                                is CondensedStep.SingleTool -> ClaudeCliToolCallRow(
                                    item = step.tool,
                                    parsed = step.parsed,
                                    isSessionRunning = isSessionRunning,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun condenseTraceSteps(steps: List<ChatTimelineItem>): List<CondensedStep> {
    val out = mutableListOf<CondensedStep>()
    val thoughtBuf = mutableListOf<ChatTimelineItem.Reasoning>()
    val readBuf = mutableListOf<Pair<ChatTimelineItem.Tool, ParsedCliTool>>()

    fun flushThoughts() {
        if (thoughtBuf.isNotEmpty()) {
            val joined = thoughtBuf.joinToString("\n\n") { it.text.trim() }.trim()
            if (joined.isNotEmpty()) {
                out.add(CondensedStep.Thought(key = "th_${thoughtBuf.first().id}", combinedText = joined))
            }
            thoughtBuf.clear()
        }
    }

    fun flushReads() {
        if (readBuf.isNotEmpty()) {
            if (readBuf.size == 1) {
                val (t, p) = readBuf.first()
                out.add(CondensedStep.SingleTool(key = t.id, tool = t, parsed = p))
            } else {
                out.add(CondensedStep.ReadCluster(key = "rc_${readBuf.first().first.id}", entries = readBuf.toList()))
            }
            readBuf.clear()
        }
    }

    for (s in steps) {
        when (s) {
            is ChatTimelineItem.Reasoning -> {
                flushReads()
                thoughtBuf.add(s)
            }
            is ChatTimelineItem.Tool -> {
                flushThoughts()
                val p = parseCliTool(s)
                val isQuietRead = (p.category == CliToolCategory.READ || p.category == CliToolCategory.SEARCH) &&
                    s.status == ToolStatus.COMPLETED
                if (isQuietRead) {
                    readBuf.add(s to p)
                } else {
                    flushReads()
                    out.add(CondensedStep.SingleTool(key = s.id, tool = s, parsed = p))
                }
            }
            else -> Unit
        }
    }
    flushThoughts()
    flushReads()
    return out
}

internal fun buildProcessHeadline(
    steps: List<ChatTimelineItem>,
    tools: List<Pair<ChatTimelineItem.Tool, ParsedCliTool>>,
    activeTool: Pair<ChatTimelineItem.Tool, ParsedCliTool>?,
    hasFailure: Boolean,
): AnnotatedString = buildAnnotatedString {
    // Active live state
    if (activeTool != null) {
        val p = activeTool.second
        withStyle(SpanStyle(color = Everforest.SoftSand, fontWeight = FontWeight.Medium)) {
            when (p.category) {
                CliToolCategory.SKILL -> append("正在加载技能 ${p.conciseLabel}")
                CliToolCategory.BASH -> append("正在执行 · ${p.conciseLabel}")
                CliToolCategory.EDIT -> append("正在修改 ${p.conciseLabel}")
                CliToolCategory.TASK -> append("正在调度子任务 · ${p.conciseLabel}")
                else -> if (p.badge == "提问") {
                    append("等待回答 · ${p.conciseLabel}")
                } else {
                    append("正在处理 · ${p.conciseLabel}")
                }
            }
        }
        if (tools.size > 1) {
            withStyle(SpanStyle(color = Everforest.FaintGrey)) {
                append(" · 第 ${tools.size} 步")
            }
        }
        return@buildAnnotatedString
    }

    // Thinking-only trace
    if (tools.isEmpty()) {
        val lastLine = steps
            .filterIsInstance<ChatTimelineItem.Reasoning>()
            .lastOrNull()
            ?.text
            ?.lineSequence()
            ?.map { it.trim() }
            ?.lastOrNull { it.isNotEmpty() }
            ?.let { oneLine(it, 42) }
        withStyle(SpanStyle(color = Everforest.CommentGrey, fontStyle = FontStyle.Italic)) {
            append("思考过程")
        }
        if (!lastLine.isNullOrBlank()) {
            withStyle(SpanStyle(color = Everforest.FaintGrey, fontStyle = FontStyle.Italic)) {
                append(" · $lastLine")
            }
        }
        return@buildAnnotatedString
    }

    val skills = tools.filter { it.second.category == CliToolCategory.SKILL }.map { it.second.microTag }.distinct()
    val edits = tools.filter { it.second.category == CliToolCategory.EDIT }.map { it.second.microTag }.distinct()
    val bashes = tools.filter { it.second.category == CliToolCategory.BASH }.map { it.second }
    val readsCount = tools.count { it.second.category == CliToolCategory.READ || it.second.category == CliToolCategory.SEARCH }
    val tasks = tools.filter { it.second.category == CliToolCategory.TASK }.map { it.second }

    var hasPart = false
    fun sep() {
        if (hasPart) {
            withStyle(SpanStyle(color = Everforest.Bg4)) { append(" · ") }
        }
        hasPart = true
    }

    // 1. Always surface Skill names cleanly without loud rainbow colors
    if (skills.isNotEmpty()) {
        sep()
        withStyle(SpanStyle(color = Everforest.CommentGrey)) {
            append("技能 ")
        }
        withStyle(SpanStyle(color = Everforest.Fg, fontWeight = FontWeight.Medium)) {
            append("${skills.take(2).joinToString(", ")}${if (skills.size > 2) "…" else ""}")
        }
    }

    // 2. Surface modified files
    if (edits.isNotEmpty()) {
        sep()
        withStyle(SpanStyle(color = Everforest.CommentGrey)) {
            if (edits.size == 1) {
                append("修改 ")
                withStyle(SpanStyle(color = Everforest.Fg)) { append(edits.first()) }
            } else {
                append("修改 ")
                withStyle(SpanStyle(color = Everforest.Fg)) { append(edits.first()) }
                append(" 等 ${edits.size} 处")
            }
        }
    }

    // 3. Surface Bash executions with concise semantic intent (restrained CLI tone)
    if (bashes.isNotEmpty()) {
        sep()
        withStyle(SpanStyle(color = Everforest.CommentGrey)) {
            append(if (bashes.size == 1) "终端" else "终端×${bashes.size}")
        }
        val intents = bashes.map { it.microTag }.distinct().take(2).joinToString(", ")
        if (intents.isNotEmpty()) {
            withStyle(SpanStyle(color = Everforest.FaintGrey)) {
                append(" ($intents${if (bashes.size > 2) "…" else ""})")
            }
        }
    }

    // 4. Subagent tasks or quiet file reads
    if (tasks.isNotEmpty()) {
        sep()
        withStyle(SpanStyle(color = Everforest.CommentGrey)) {
            append(if (tasks.size == 1) "子任务" else "子任务×${tasks.size}")
        }
        val roles = tasks
            .map { it.microTag }
            .filter { it.isNotBlank() && it != "子任务" }
            .distinct()
        if (roles.isNotEmpty()) {
            withStyle(SpanStyle(color = Everforest.FaintGrey)) {
                append(" (${roles.take(2).joinToString(", ")}${if (roles.size > 2) "…" else ""})")
            }
        }
    }
    if (readsCount > 0 && (skills.isEmpty() || edits.isEmpty())) {
        sep()
        withStyle(SpanStyle(color = Everforest.FaintGrey)) {
            append("查阅 $readsCount 处")
        }
    }

    if (!hasPart) {
        withStyle(SpanStyle(color = Everforest.FaintGrey)) {
            append("已完成 ${tools.size} 步操作")
        }
    }

    if (hasFailure) {
        sep()
        withStyle(SpanStyle(color = Everforest.Red, fontWeight = FontWeight.SemiBold)) {
            append("含报错")
        }
    }
}

@Composable
private fun CompactThoughtStepRow(text: String) {
    var expanded by remember { mutableStateOf(false) }
    val preview = remember(text) {
        text.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }.orEmpty().ifEmpty { "思考摘要" }
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(5.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(Everforest.CommentGrey),
            )
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = Everforest.CommentGrey, fontStyle = FontStyle.Italic, fontWeight = FontWeight.Medium)) {
                        append("思考过程")
                    }
                    if (!expanded) {
                        withStyle(SpanStyle(color = Everforest.FaintGrey, fontStyle = FontStyle.Italic)) {
                            append(" · ${oneLine(preview, 44)}")
                        }
                    }
                },
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        AnimatedVisibility(visible = expanded) {
            SelectionContainer {
                Text(
                    text = text,
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                    fontStyle = FontStyle.Italic,
                    color = Everforest.CommentGrey,
                    modifier = Modifier.padding(start = 11.dp, top = 3.dp, bottom = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun CompactReadClusterRow(entries: List<Pair<ChatTimelineItem.Tool, ParsedCliTool>>) {
    var expanded by remember { mutableStateOf(false) }
    val names = remember(entries) { entries.map { it.second.microTag }.filter { it.isNotEmpty() }.distinct() }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(5.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(Everforest.CommentGrey),
            )
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = Everforest.Fg, fontWeight = FontWeight.SemiBold)) {
                        append("查阅")
                    }
                    withStyle(SpanStyle(color = Everforest.FaintGrey)) {
                        val preview = names.take(2).joinToString(", ")
                        if (preview.isNotEmpty()) {
                            append("($preview${if (entries.size > 2) " +${entries.size - 2}" else ""})")
                        } else {
                            append("(${entries.size} 个文件)")
                        }
                    }
                },
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier.padding(start = 11.dp, top = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                for ((tool, parsed) in entries) {
                    ClaudeCliToolCallRow(item = tool, parsed = parsed)
                }
            }
        }
    }
}

/**
 * Single 1-Line Compact Tool Row (inside expanded trace):
 *   ● Bash · 编译并签名 iOS 应用                     24 行 ▸
 * Tap to unfold Zsh-highlighted `$ command` + scrollable output.
 */
@Composable
internal fun ClaudeCliToolCallRow(
    item: ChatTimelineItem.Tool,
    parsed: ParsedCliTool = remember(item) { parseCliTool(item) },
    isSessionRunning: Boolean = false,
) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    var copyCount by remember(item.id) { mutableIntStateOf(0) }
    val copied = copyCount > 0
    LaunchedEffect(item.id, copyCount) {
        if (copyCount > 0) {
            delay(1_600L)
            copyCount = 0
        }
    }

    val dotColor = when (item.status) {
        ToolStatus.COMPLETED -> Everforest.CommentGrey
        ToolStatus.FAILED -> Everforest.SoftRed
        ToolStatus.IN_PROGRESS, ToolStatus.PENDING ->
            if (isSessionRunning) Everforest.SoftSand else Everforest.CommentGrey
    }
    val hasDetail = !parsed.fullCommandOrDetail.isNullOrBlank() || !item.output.isNullOrBlank()

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(5.dp))
                .clickable(enabled = hasDetail) { expanded = !expanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )

            Text(
                text = buildAnnotatedString {
                    withStyle(
                        SpanStyle(
                            color = Everforest.Fg,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                        ),
                    ) {
                        append(parsed.badge)
                    }
                    if (parsed.conciseLabel.isNotEmpty()) {
                        withStyle(SpanStyle(color = Everforest.CommentGrey)) {
                            append("(${parsed.conciseLabel})")
                        }
                    }
                },
                fontSize = 12.sp,
                lineHeight = 17.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            if (parsed.outputLineCount > 1 && !expanded) {
                Text(
                    text = "${parsed.outputLineCount}行",
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.FaintGrey,
                )
            }

            if (hasDetail) {
                Icon(
                    imageVector = if (expanded) {
                        Icons.Rounded.KeyboardArrowDown
                    } else {
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight
                    },
                    contentDescription = null,
                    tint = Everforest.CommentGrey,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        // Level 2: Terminal Detail Panel (only when user taps this specific Bash / Skill / Question row)
        AnimatedVisibility(visible = expanded && hasDetail) {
            if (parsed.askQuestions.isNotEmpty()) {
                AskQuestionToolDetailPanel(
                    item = item,
                    parsed = parsed,
                    copied = copied,
                    onCopy = {
                        val formattedOut = formatAskQuestionOutput(item.output)
                        val payload = buildString {
                            append(parsed.fullCommandOrDetail.orEmpty())
                            if (formattedOut.isNotEmpty()) {
                                append("\n\n回答：\n")
                                append(formattedOut)
                            }
                        }
                        if (copyTextToClipboard(payload)) {
                            copyCount++
                        }
                    },
                )
            } else {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.BgDim,
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp, top = 4.dp, bottom = 4.dp),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        val headerText = parsed.fullCommandOrDetail
                        if (!headerText.isNullOrBlank()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Everforest.Bg1)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = when (parsed.category) {
                                            CliToolCategory.BASH -> parsed.description?.let { "# $it" } ?: "终端命令"
                                            CliToolCategory.SKILL -> "技能 · ${parsed.conciseLabel}"
                                            else -> parsed.badge
                                        },
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontStyle = FontStyle.Italic,
                                        color = Everforest.CommentGrey,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .clickable {
                                                val payload = buildString {
                                                    append(headerText)
                                                    if (!item.output.isNullOrBlank()) {
                                                        append("\n\n")
                                                        append(item.output)
                                                    }
                                                }
                                                if (copyTextToClipboard(payload)) {
                                                    copyCount++
                                                }
                                            }
                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                    ) {
                                        Icon(
                                            imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                            contentDescription = "复制",
                                            tint = if (copied) Everforest.Green else Everforest.CommentGrey,
                                            modifier = Modifier.size(11.5.dp),
                                        )
                                        Text(
                                            text = if (copied) "已复制" else "复制",
                                            fontSize = 10.sp,
                                            color = if (copied) Everforest.Green else Everforest.CommentGrey,
                                        )
                                    }
                                }

                                SelectionContainer {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                    ) {
                                        if (parsed.category == CliToolCategory.BASH) {
                                            val zshStyled = remember(headerText) {
                                                highlightShellZsh("$ $headerText")
                                            }
                                            Text(
                                                text = zshStyled,
                                                fontSize = 11.5.sp,
                                                lineHeight = 17.sp,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        } else if (
                                            parsed.category == CliToolCategory.EDIT &&
                                            (headerText.startsWith("--- ") || headerText.startsWith("*** ") || headerText.contains("\n@@ "))
                                        ) {
                                            val palette = Everforest.activePalette
                                            val diffStyled = remember(headerText, palette) {
                                                highlightEverforestCode(headerText, "diff")
                                            }
                                            Text(
                                                text = diffStyled,
                                                fontSize = 11.sp,
                                                lineHeight = 16.5.sp,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        } else {
                                            Text(
                                                text = headerText,
                                                fontSize = 11.5.sp,
                                                lineHeight = 17.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = Everforest.Fg,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        val out = cleanToolOutput(item.output)
                        if (out.isNotEmpty()) {
                            if (!headerText.isNullOrBlank()) {
                                HorizontalDivider(color = Everforest.Bg2, thickness = 1.dp)
                            }
                            SelectionContainer {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 220.dp)
                                        .verticalScroll(rememberScrollState())
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                ) {
                                    val palette = Everforest.activePalette
                                    val outputStyled = remember(out, item.status, palette) {
                                        if (item.status == ToolStatus.FAILED) {
                                            buildAnnotatedString {
                                                withStyle(SpanStyle(color = Everforest.Red)) { append(out) }
                                            }
                                        } else if (out.startsWith("diff ") || out.startsWith("--- ") || out.contains("\n@@ ")) {
                                            highlightEverforestCode(out, "diff")
                                        } else {
                                            buildAnnotatedString {
                                                withStyle(SpanStyle(color = Everforest.Fg)) { append(out) }
                                            }
                                        }
                                    }
                                    Text(
                                        text = outputStyled,
                                        fontSize = 11.sp,
                                        lineHeight = 16.5.sp,
                                        fontFamily = FontFamily.Monospace,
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

@Composable
private fun AskQuestionToolDetailPanel(
    item: ChatTimelineItem.Tool,
    parsed: ParsedCliTool,
    copied: Boolean,
    onCopy: () -> Unit,
) {
    val questions = parsed.askQuestions
    val headerLabel = when {
        questions.size > 1 -> "提问 · 共 ${questions.size} 题"
        questions.firstOrNull()?.isMultiSelect == true -> "提问 · 可多选"
        else -> "提问 · 单选"
    }
    val formattedOutput = remember(item.output) { formatAskQuestionOutput(item.output) }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.28f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 10.dp, top = 4.dp, bottom = 4.dp)
            .testTag("ask_question_tool_detail"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Everforest.Bg1)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = headerLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Aqua,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable(onClick = onCopy)
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = "复制",
                        tint = if (copied) Everforest.Green else Everforest.CommentGrey,
                        modifier = Modifier.size(11.5.dp),
                    )
                    Text(
                        text = if (copied) "已复制" else "复制",
                        fontSize = 10.sp,
                        color = if (copied) Everforest.Green else Everforest.CommentGrey,
                    )
                }
            }

            HorizontalDivider(color = Everforest.Bg2, thickness = 1.dp)

            SelectionContainer {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    questions.forEachIndexed { qIdx, q ->
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = if (questions.size > 1) "${qIdx + 1}. ${q.question}" else q.question,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Everforest.BoldFg,
                                    modifier = Modifier.weight(1f),
                                )
                                if (q.isMultiSelect) {
                                    Surface(
                                        shape = RoundedCornerShape(4.dp),
                                        color = Everforest.Aqua.copy(alpha = 0.14f),
                                    ) {
                                        Text(
                                            text = "多选",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = Everforest.Aqua,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp),
                                        )
                                    }
                                }
                            }

                            if (q.options.isNotEmpty()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 2.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    q.options.forEachIndexed { optIdx, rawOpt ->
                                        val (cleanOpt, isRecommended) = stripRecommendedLabel(rawOpt)
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(
                                                    if (isRecommended) {
                                                        Everforest.Aqua.copy(alpha = 0.08f)
                                                    } else {
                                                        Everforest.Bg1.copy(alpha = 0.7f)
                                                    },
                                                )
                                                .padding(horizontal = 8.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.Top,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = "${optIdx + 1}.",
                                                fontSize = 11.5.sp,
                                                lineHeight = 17.sp,
                                                fontFamily = FontFamily.Monospace,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (isRecommended) Everforest.Aqua else Everforest.CommentGrey,
                                            )
                                            Text(
                                                text = cleanOpt,
                                                fontSize = 11.5.sp,
                                                lineHeight = 17.sp,
                                                color = if (isRecommended) Everforest.BoldFg else Everforest.Fg,
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (isRecommended) {
                                                Surface(
                                                    shape = RoundedCornerShape(4.dp),
                                                    color = Everforest.Green.copy(alpha = 0.16f),
                                                ) {
                                                    Text(
                                                        text = "推荐",
                                                        fontSize = 9.5.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = Everforest.Green,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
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

            if (formattedOutput.isNotEmpty()) {
                HorizontalDivider(color = Everforest.Bg2, thickness = 1.dp)
                SelectionContainer {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Everforest.Bg1.copy(alpha = 0.55f))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = if (item.status == ToolStatus.FAILED) "状态" else "已提交回答",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (item.status == ToolStatus.FAILED) Everforest.SoftRed else Everforest.Green,
                        )
                        Text(
                            text = formattedOutput,
                            fontSize = 11.5.sp,
                            lineHeight = 17.sp,
                            color = if (item.status == ToolStatus.FAILED) Everforest.SoftRed else Everforest.Fg,
                        )
                    }
                }
            } else if (item.status == ToolStatus.PENDING || item.status == ToolStatus.IN_PROGRESS) {
                HorizontalDivider(color = Everforest.Bg2, thickness = 1.dp)
                Text(
                    text = "等待你的选择，可在下方选项卡片直接作答",
                    fontSize = 11.sp,
                    color = Everforest.CommentGrey,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Semantic Tool Call Parser (Memoized O(1) Lookup + Human Intent over Raw CLI Noise)
// ---------------------------------------------------------------------------

private const val TOOL_CACHE_MASK = 1023
private val toolParseCache = arrayOfNulls<CachedToolParse>(TOOL_CACHE_MASK + 1)

private data class CachedToolParse(
    val id: String,
    val status: ToolStatus,
    val title: String,
    val inputHash: Int,
    val outputLen: Int,
    val parsed: ParsedCliTool,
)

internal fun parseCliTool(item: ChatTimelineItem.Tool): ParsedCliTool {
    val inHash = item.input?.hashCode() ?: 0
    val outLen = item.output?.length ?: 0
    val slot = ((item.id.hashCode() * 31 + item.status.ordinal) xor inHash xor outLen) and TOOL_CACHE_MASK
    val hit = toolParseCache[slot]
    if (
        hit != null &&
        hit.id == item.id &&
        hit.status == item.status &&
        hit.title == item.title &&
        hit.inputHash == inHash &&
        hit.outputLen == outLen
    ) {
        return hit.parsed
    }
    val computed = parseCliToolUncached(item)
    toolParseCache[slot] = CachedToolParse(
        id = item.id,
        status = item.status,
        title = item.title,
        inputHash = inHash,
        outputLen = outLen,
        parsed = computed,
    )
    return computed
}

private fun parseCliToolUncached(item: ChatTimelineItem.Tool): ParsedCliTool {
    val rawTitle = item.title.trim().removePrefix("default_api:")
    val lowerTitle = rawTitle.lowercase()
    val jsonObj = parseInputJsonObject(item.input)
    val cleanedOut = cleanToolOutput(item.output)
    val outLines = if (cleanedOut.isEmpty()) 0 else cleanedOut.lineSequence().count { it.isNotBlank() }

    // 1. Skill
    val explicitSkill = jsonObj?.str("skill") ?: jsonObj?.str("skill_name")
    val pathField = jsonObj?.str("file_path") ?: jsonObj?.str("path") ?: jsonObj?.str("Path")
    val skillFromPath = extractSkillNameFromPath(pathField ?: item.input.orEmpty())

    if (
        lowerTitle == "skill" ||
        lowerTitle.startsWith("skill:") ||
        lowerTitle.startsWith("use skill") ||
        explicitSkill != null ||
        skillFromPath != null
    ) {
        val skillName = (explicitSkill ?: skillFromPath ?: rawTitle.removePrefix("Skill:").trim())
            .ifEmpty { "skill" }
        val shortSkill = skillName.substringAfter(':')
        val skillArgs = jsonObj?.str("args") ?: jsonObj?.str("prompt")
        val detail = buildString {
            append("skill: $skillName")
            if (!skillArgs.isNullOrBlank()) append("\nargs: $skillArgs")
            if (!pathField.isNullOrBlank()) append("\npath: $pathField")
        }
        return ParsedCliTool(
            category = CliToolCategory.SKILL,
            badge = "技能",
            badgeColor = Everforest.Purple,
            conciseLabel = skillName,
            microTag = shortSkill,
            description = skillArgs,
            fullCommandOrDetail = detail,
            outputLineCount = outLines,
        )
    }

    // 2. Bash / Terminal Execution — prefer human `description`/`toolSummary` over raw CLI flags!
    val cmdFromJson = jsonObj?.extractCommandString()
    val isBash = item.kind == ToolKind.EXECUTE ||
        lowerTitle in setOf("bash", "run_command", "exec_command", "shell", "shell_command", "terminal", "codex command") ||
        rawTitle.startsWith("`") ||
        cmdFromJson != null

    if (isBash) {
        val rawCmd = cmdFromJson
            ?: rawTitle.removeSurrounding("`").takeIf {
                it.isNotBlank() && it.lowercase() !in setOf("bash", "terminal", "codex command", "run_command")
            }
            ?: item.input?.trim().orEmpty()
        val cleanCmd = unwrapShellCommand(rawCmd)
        val desc = (jsonObj?.str("description") ?: jsonObj?.str("toolSummary"))
            ?.trim()
            ?.removeSurrounding("\"")
            ?.takeIf { it.isNotBlank() }

        val concise = desc ?: summarizeCommandExecutable(cleanCmd)
        val micro = desc?.let { oneLine(it, 18) } ?: summarizeCommandExecutable(cleanCmd, maxChars = 16)

        return ParsedCliTool(
            category = CliToolCategory.BASH,
            badge = "终端",
            badgeColor = Everforest.Green,
            conciseLabel = oneLine(concise, 46),
            microTag = micro,
            description = desc,
            fullCommandOrDetail = cleanCmd.ifEmpty { item.input },
            outputLineCount = outLines,
        )
    }

    // 3. Read file
    if (item.kind == ToolKind.READ || lowerTitle == "read" || lowerTitle == "read_file" || lowerTitle.startsWith("read ")) {
        val p = pathField ?: rawTitle.removePrefix("Read ").removePrefix("read ").trim()
        val base = fileNameOnly(p)
        return ParsedCliTool(
            category = CliToolCategory.READ,
            badge = "读取",
            badgeColor = Everforest.Blue,
            conciseLabel = compactPath(p),
            microTag = base,
            description = null,
            fullCommandOrDetail = p.ifBlank { item.input },
            outputLineCount = outLines,
        )
    }

    // 4. Edit / Write file — synthesize a readable unified diff from (old_string/new_string, Target/Replacement, Content, or patch)
    if (
        item.kind == ToolKind.EDIT ||
        lowerTitle in setOf("update", "edit", "multiedit", "write", "edit_file", "write_file", "apply_patch", "codex file patch")
    ) {
        val badge = if (lowerTitle.contains("write")) "写入" else "修改"
        val p = pathField ?: extractPatchPath(item.input) ?: rawTitle
        val synthesized = synthesizeEditToolDiff(p, jsonObj, item.input)
        val statDesc = synthesized?.second
        val detailBody = synthesized?.first ?: p.ifBlank { item.input }
        val concise = if (statDesc != null) "${compactPath(p)} ($statDesc)" else compactPath(p)
        return ParsedCliTool(
            category = CliToolCategory.EDIT,
            badge = badge,
            badgeColor = Everforest.BoldGold,
            conciseLabel = concise,
            microTag = fileNameOnly(p),
            description = statDesc,
            fullCommandOrDetail = detailBody,
            outputLineCount = outLines,
        )
    }

    // 5. Search / Grep / Glob / Pi find & ls
    if (
        item.kind == ToolKind.SEARCH ||
        lowerTitle in setOf("grep", "glob", "search", "find_by_name", "grep_search", "find", "ls")
    ) {
        val q = jsonObj?.str("pattern") ?: jsonObj?.str("Query") ?: jsonObj?.str("Pattern") ?: pathField.orEmpty()
        return ParsedCliTool(
            category = CliToolCategory.SEARCH,
            badge = "搜索",
            badgeColor = Everforest.Aqua,
            conciseLabel = oneLine(q.ifEmpty { rawTitle }, 42),
            microTag = oneLine(q.ifEmpty { "检索" }, 14),
            description = null,
            fullCommandOrDetail = item.input,
            outputLineCount = outLines,
        )
    }

    // 6. Task / Subagent / Swarm / Workflow
    if (
        lowerTitle in setOf(
            "task",
            "agent",
            "invoke_subagent",
            "swarm",
            "run_workflow",
            "workflow",
            "define_subagent",
            "manage_subagents",
        )
    ) {
        val meta = parseSubagentToolMeta(item)
        val badge = when (lowerTitle) {
            "swarm" -> "多智能体"
            "run_workflow", "workflow" -> "工作流"
            else -> "子任务"
        }
        val role = meta.title
        return ParsedCliTool(
            category = CliToolCategory.TASK,
            badge = badge,
            badgeColor = if (badge == "工作流") Everforest.Aqua else Everforest.Orange,
            conciseLabel = oneLine(role, 42),
            microTag = oneLine(role, 22),
            description = role,
            fullCommandOrDetail = meta.brief ?: item.input,
            outputLineCount = outLines,
        )
    }

    // 6b. Interactive question, scheduled tasks, agent messaging & MCP tools
    val askQuestions = parseAskQuestionEntries(jsonObj)
    if (
        lowerTitle in setOf("ask_question", "question", "ask question", "askquestion") ||
        askQuestions.isNotEmpty()
    ) {
        val firstQuestion = askQuestions.firstOrNull()?.question
        val statusLabel = when (item.status) {
            ToolStatus.COMPLETED -> "已确认"
            ToolStatus.FAILED -> "已取消"
            ToolStatus.PENDING, ToolStatus.IN_PROGRESS -> "等待你的确认"
        }
        val concise = when {
            firstQuestion != null && askQuestions.size > 1 ->
                "${oneLine(firstQuestion, 34)} (+${askQuestions.size - 1}题)"
            firstQuestion != null -> oneLine(firstQuestion, 42)
            else -> statusLabel
        }
        return ParsedCliTool(
            category = CliToolCategory.OTHER,
            badge = "提问",
            badgeColor = Everforest.Aqua,
            conciseLabel = concise,
            microTag = "提问",
            description = null,
            fullCommandOrDetail = if (askQuestions.isNotEmpty()) {
                formatAskQuestionPlainText(askQuestions)
            } else {
                item.input
            },
            outputLineCount = outLines,
            askQuestions = askQuestions,
        )
    }
    if (lowerTitle == "schedule") {
        val hint = jsonObj?.str("CronExpression")
            ?: jsonObj?.str("Prompt")?.let { oneLine(it, 36) }
            ?: "定时任务"
        return ParsedCliTool(
            category = CliToolCategory.OTHER,
            badge = "定时",
            badgeColor = Everforest.BoldGold,
            conciseLabel = oneLine(hint, 40),
            microTag = "定时",
            description = null,
            fullCommandOrDetail = item.input,
            outputLineCount = outLines,
        )
    }
    if (lowerTitle == "send_message" || lowerTitle == "message") {
        val msg = jsonObj?.str("Message")?.let { oneLine(it, 36) } ?: "智能体通信"
        return ParsedCliTool(
            category = CliToolCategory.TASK,
            badge = "协作消息",
            badgeColor = Everforest.Orange,
            conciseLabel = msg,
            microTag = "协作",
            description = null,
            fullCommandOrDetail = item.input,
            outputLineCount = outLines,
        )
    }
    if (lowerTitle in setOf("call_mcp_tool", "read_resource", "list_resources", "mcp")) {
        val server = jsonObj?.str("ServerName")
        val toolName = jsonObj?.str("ToolName") ?: jsonObj?.str("Uri")
        val label = listOfNotNull(server, toolName).joinToString(" · ").ifEmpty { rawTitle }
        return ParsedCliTool(
            category = CliToolCategory.OTHER,
            badge = "外部工具",
            badgeColor = Everforest.Aqua,
            conciseLabel = oneLine(label, 42),
            microTag = server ?: "外部工具",
            description = null,
            fullCommandOrDetail = item.input,
            outputLineCount = outLines,
        )
    }

    // 7. Generic Tool
    return ParsedCliTool(
        category = CliToolCategory.OTHER,
        badge = rawTitle.ifEmpty { "工具" },
        badgeColor = Everforest.Aqua,
        conciseLabel = pathField?.let { compactPath(it) }.orEmpty(),
        microTag = rawTitle.take(14),
        description = null,
        fullCommandOrDetail = item.input,
        outputLineCount = outLines,
    )
}

private fun summarizeCommandExecutable(cmd: String, maxChars: Int = 34): String {
    val firstSegment = cmd.trim().substringBefore('\n').substringBefore(';').substringBefore("&&").trim()
    if (firstSegment.isEmpty()) return "命令"
    val tokens = firstSegment.split(Regex("\\s+")).filter {
        it.isNotEmpty() && !it.contains('=') && it !in setOf("sudo", "env", "nohup", "time")
    }
    if (tokens.isEmpty()) return oneLine(firstSegment, maxChars)
    val bin = tokens[0].substringAfterLast('/')
    val sub = tokens.getOrNull(1)?.takeIf { !it.startsWith("-") && !it.startsWith("/") }
    val short = if (sub != null) "$bin $sub" else bin
    return oneLine(short, maxChars)
}

private fun cleanToolOutput(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    return raw
        .lineSequence()
        .filterNot {
            val t = it.trim()
            t.startsWith("Created At:") ||
                t.startsWith("Completed At:") ||
                t == "Command output:" ||
                t == "Command exited with code 0."
        }
        .joinToString("\n")
        .trim()
}

internal fun parseAskQuestionEntries(jsonObj: JsonObject?): List<ParsedAskQuestionEntry> {
    val arr = jsonObj?.get("questions") as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val question = obj.str("question")?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val options = (obj["options"] as? JsonArray).orEmpty().mapNotNull { choice ->
            when (choice) {
                is JsonPrimitive -> choice.content.trim().takeIf { choice.isString && it.isNotEmpty() }
                is JsonObject -> choice.str("label")?.trim()?.takeIf { it.isNotEmpty() }?.let { label ->
                    val description = choice.str("description")?.trim()
                    if (description.isNullOrEmpty() || description == label) label else "$label · $description"
                }
                else -> null
            }
        }
        val isMultiSelect = listOf("multiSelect", "isMultiSelect", "is_multi_select").any { key ->
            (obj[key] as? JsonPrimitive)?.content?.equals("true", ignoreCase = true) == true
        }
        ParsedAskQuestionEntry(
            question = question,
            options = options,
            isMultiSelect = isMultiSelect,
        )
    }
}

internal fun formatAskQuestionPlainText(questions: List<ParsedAskQuestionEntry>): String = buildString {
    questions.forEachIndexed { idx, q ->
        if (idx > 0) append("\n\n")
        val modeSuffix = if (q.isMultiSelect) "（多选）" else ""
        if (questions.size > 1) {
            append("${idx + 1}. ${q.question}$modeSuffix")
        } else {
            append("${q.question}$modeSuffix")
        }
        q.options.forEachIndexed { optIdx, opt ->
            append("\n  ${optIdx + 1}. $opt")
        }
    }
}

internal fun formatAskQuestionOutput(rawOutput: String?): String {
    val cleaned = cleanToolOutput(rawOutput)
    if (cleaned.isEmpty()) return ""
    val obj = parseInputJsonObject(cleaned) ?: return cleaned
    val answersArr = (obj["answers"] as? JsonArray) ?: (obj["responses"] as? JsonArray)
    if (answersArr != null && answersArr.isNotEmpty()) {
        val lines = answersArr.mapIndexedNotNull { idx, item ->
            val aObj = item as? JsonObject ?: return@mapIndexedNotNull null
            val qText = aObj.str("question")
            val selected = (aObj["selected_options"] as? JsonArray ?: aObj["selectedOptions"] as? JsonArray ?: aObj["selected_option_ids"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .orEmpty()
            val writeIn = aObj.str("write_in_response") ?: aObj.str("writeInResponse") ?: aObj.str("answer")
            val skipped = (aObj["skipped"] as? JsonPrimitive)?.content?.equals("true", ignoreCase = true) == true
            val body = when {
                skipped -> "已跳过"
                selected.isNotEmpty() && !writeIn.isNullOrBlank() -> "${selected.joinToString("、")}；补充：$writeIn"
                selected.isNotEmpty() -> selected.joinToString("、")
                !writeIn.isNullOrBlank() -> writeIn
                else -> null
            } ?: return@mapIndexedNotNull null
            if (!qText.isNullOrBlank() && answersArr.size > 1) {
                "${idx + 1}. $qText：$body"
            } else {
                body
            }
        }
        if (lines.isNotEmpty()) return lines.joinToString("\n")
    }
    val action = obj.str("action")?.lowercase()
    if (action == "decline" || action == "cancel") {
        return if (action == "decline") "已暂不回答" else "已取消"
    }
    val contentObj = obj["content"] as? JsonObject
    if (action == "accept" && contentObj != null && contentObj.isNotEmpty()) {
        val questionKey = Regex("^(?:q|question_)(\\d+)$", RegexOption.IGNORE_CASE)
        val orderedBases = contentObj.keys.map { key ->
            val base = key.removeSuffix("_other").removeSuffix("_custom")
            if (base in contentObj || questionKey.matches(base)) base else key
        }.distinct().sortedWith(compareBy<String>(
            { questionKey.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE }, { it },
        ))
        val formatted = orderedBases.mapNotNull { key ->
            val baseVal = formatElicitationContentValue(contentObj[key])
            val otherVal = formatElicitationContentValue(contentObj["${key}_custom"])
                ?: formatElicitationContentValue(contentObj["${key}_other"])
            when {
                baseVal != null && otherVal != null -> "$baseVal；补充：$otherVal"
                baseVal != null -> baseVal
                otherVal != null -> otherVal
                else -> null
            }
        }
        if (formatted.isNotEmpty()) {
            return if (formatted.size == 1) {
                formatted.first()
            } else {
                formatted.mapIndexed { idx, line -> "${idx + 1}. $line" }.joinToString("\n")
            }
        }
    }
    return cleaned
}

private fun formatElicitationContentValue(el: kotlinx.serialization.json.JsonElement?): String? = when (el) {
    is JsonPrimitive -> el.content.trim().takeIf { it.isNotEmpty() }
    is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf { s -> s.isNotEmpty() } }
        .takeIf { it.isNotEmpty() }
        ?.joinToString("、")
    else -> null
}

private fun parseInputJsonObject(raw: String?): JsonObject? {
    if (raw.isNullOrBlank() || !raw.trimStart().startsWith("{")) return null
    return runCatching { lenientJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

private fun JsonObject.extractCommandString(): String? {
    str("command")?.let { return it.removeSurrounding("\"") }
    str("CommandLine")?.let { return it.removeSurrounding("\"") }
    str("cmd")?.let { return it.removeSurrounding("\"") }
    val arr = this["command"] as? JsonArray ?: this["cmd"] as? JsonArray
    if (arr != null && arr.isNotEmpty()) {
        val parts = arr.mapNotNull { (it as? JsonPrimitive)?.jsonPrimitive?.content }
        if (parts.size >= 3 && (parts[0].endsWith("zsh") || parts[0].endsWith("bash") || parts[0].endsWith("sh")) && parts[1].startsWith("-")) {
            return parts.drop(2).joinToString(" ")
        }
        return parts.joinToString(" ")
    }
    return null
}

private fun unwrapShellCommand(cmd: String): String {
    val trimmed = cmd.trim().removeSurrounding("\"")
    for (prefix in listOf("/bin/zsh -lc ", "zsh -lc ", "/bin/bash -lc ", "bash -lc ", "/bin/sh -c ", "sh -c ")) {
        if (trimmed.startsWith(prefix)) {
            return trimmed.removePrefix(prefix).trim().removeSurrounding("\"").removeSurrounding("'")
        }
    }
    return trimmed
}

private fun extractSkillNameFromPath(raw: String): String? {
    val idx = raw.indexOf("/skills/")
    if (idx < 0) return null
    val after = raw.substring(idx + "/skills/".length)
    if (!after.contains("SKILL.md", ignoreCase = true)) return null
    return after.substringBefore('/').trim().takeIf { it.isNotEmpty() }
}

private fun fileNameOnly(raw: String): String {
    val clean = raw.trim().removeSurrounding("\"").trimEnd('/')
    return clean.substringAfterLast('/').ifEmpty { clean }
}

private fun compactPath(raw: String): String {
    val clean = raw.trim().removeSurrounding("\"")
    if (clean.isEmpty()) return ""
    val parts = clean.trimEnd('/').split('/').filter { it.isNotEmpty() }
    return when {
        parts.size >= 2 -> "${parts[parts.size - 2]}/${parts.last()}"
        parts.size == 1 -> parts.first()
        else -> clean
    }
}

private fun oneLine(text: String, maxChars: Int): String {
    val single = text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
    return if (single.length <= maxChars) single else single.take(maxChars - 1) + "…"
}

private fun extractPatchPath(rawInput: String?): String? {
    if (rawInput.isNullOrBlank()) return null
    val m = Regex("""\*\*\* (?:Update|Add|Delete) File:\s*([^\r\n]+)""").find(rawInput)
        ?: Regex("""^\+\+\+ b/([^\r\n]+)""", RegexOption.MULTILINE).find(rawInput)
    return m?.groupValues?.getOrNull(1)?.trim()
}

private fun synthesizeEditToolDiff(
    filePath: String,
    jsonObj: kotlinx.serialization.json.JsonObject?,
    rawInput: String?,
): Pair<String, String>? {
    val shortPath = compactPath(filePath).ifEmpty { "file" }

    // Case 1: Claude `Edit` (`old_string`/`new_string`), AGY `edit_file` (`Target`/`Replacement`), or Pi `edit` (`oldText`/`newText`)
    val oldText = jsonObj?.str("old_string") ?: jsonObj?.str("Target") ?: jsonObj?.str("oldText")
    val newText = jsonObj?.str("new_string") ?: jsonObj?.str("Replacement") ?: jsonObj?.str("newText")
    if (oldText != null || newText != null) {
        val oldLines = (oldText ?: "").lines()
        val newLines = (newText ?: "").lines()
        var prefix = 0
        while (prefix < oldLines.size && prefix < newLines.size && oldLines[prefix] == newLines[prefix]) {
            prefix++
        }
        var suffix = 0
        while (
            suffix < (oldLines.size - prefix) &&
            suffix < (newLines.size - prefix) &&
            oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
        ) {
            suffix++
        }
        val removed = oldLines.subList(prefix, oldLines.size - suffix)
        val added = newLines.subList(prefix, newLines.size - suffix)
        val ctxBefore = oldLines.subList((prefix - 2).coerceAtLeast(0), prefix)
        val ctxAfter = oldLines.subList(oldLines.size - suffix, (oldLines.size - suffix + 2).coerceAtMost(oldLines.size))

        val diffText = buildString {
            appendLine("--- a/$shortPath")
            appendLine("+++ b/$shortPath")
            appendLine("@@ -${prefix + 1},${removed.size} +${prefix + 1},${added.size} @@")
            ctxBefore.forEach { appendLine(" $it") }
            removed.take(60).forEach { appendLine("-$it") }
            if (removed.size > 60) appendLine("-… (省略 ${removed.size - 60} 行)")
            added.take(60).forEach { appendLine("+$it") }
            if (added.size > 60) appendLine("+… (省略 ${added.size - 60} 行)")
            ctxAfter.forEach { appendLine(" $it") }
        }.trimEnd()
        return diffText to "+${added.size} / -${removed.size}"
    }

    // Case 2: `Write` / `write_file` (`content` / `Content`)
    val createdContent = jsonObj?.str("content") ?: jsonObj?.str("Content")
    if (!createdContent.isNullOrEmpty()) {
        val lines = createdContent.lines()
        val preview = buildString {
            appendLine("--- /dev/null")
            appendLine("+++ b/$shortPath")
            appendLine("@@ -0,0 +1,${lines.size} @@")
            lines.take(50).forEach { appendLine("+$it") }
            if (lines.size > 50) appendLine("+… (共 ${lines.size} 行)")
        }.trimEnd()
        return preview to "+${lines.size}"
    }

    // Case 3: Codex `apply_patch` raw unified/patch text
    val patch = jsonObj?.str("patch") ?: jsonObj?.str("input") ?: rawInput
    if (!patch.isNullOrBlank() && (patch.contains("*** ") || patch.contains("\n@@ ") || patch.startsWith("--- "))) {
        val lines = patch.lines()
        val addCount = lines.count { it.startsWith("+") && !it.startsWith("+++") }
        val delCount = lines.count { it.startsWith("-") && !it.startsWith("---") }
        return patch.trim() to "+$addCount / -$delCount"
    }

    return null
}
