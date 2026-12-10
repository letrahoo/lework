package dev.lework.ui

import androidx.compose.ui.graphics.Color
import dev.lework.platform.epochMillis
import dev.lework.platform.localDateTimeParts
import dev.lework.platform.localTimezoneId
import dev.lework.platform.timezoneOffsetMinutes
import dev.lework.protocol.*
import dev.lework.store.isSameTimezoneId

internal enum class AutomationSchedulePreset(val label: String) {
    DAILY("每天"),
    WEEKDAYS("工作日"),
    WEEKLY("每周"),
    HOURLY("每小时"),
    ONCE("单次"),
    CUSTOM("自定义"),
}

internal data class AutomationStarterTemplate(
    val id: String,
    val title: String,
    val subtitle: String,
    val prompt: String,
    val preset: AutomationSchedulePreset,
    val hour: Int = 9,
    val minute: Int = 30,
    val weekdays: Set<Int> = setOf(1),
    val mode: SessionMode = SessionMode.PLAN,
    val workspaceStrategy: AutomationWorkspaceStrategy = AutomationWorkspaceStrategy.WORKTREE,
    val smartTriage: Boolean = true,
)

internal val AUTOMATION_STARTER_TEMPLATES = listOf(
    AutomationStarterTemplate(
        id = "daily_summary",
        title = "每日代码与提交汇总",
        subtitle = "每天 09:30 · 只读汇报",
        prompt = "汇总过去 24 小时当前仓库的 Git 提交、活跃分支与未提交改动，按模块整理简明进展与待关注风险；若过去 24 小时完全无新提交且工作区干净，直接确认无异常即可。",
        preset = AutomationSchedulePreset.DAILY,
        hour = 9,
        minute = 30,
        mode = SessionMode.PLAN,
        workspaceStrategy = AutomationWorkspaceStrategy.DIRECT,
        smartTriage = true,
    ),
    AutomationStarterTemplate(
        id = "regression_check",
        title = "测试定时回归",
        subtitle = "工作日 08:30 · 独立分支",
        prompt = "在独立分支工作区运行本项目核心单元测试与构建检查；若全部通过且无新告警，说明通过即可；若发现失败用例或编译错误，请定位根因并给出修复建议或最小改动。",
        preset = AutomationSchedulePreset.WEEKDAYS,
        hour = 8,
        minute = 30,
        mode = SessionMode.AUTO,
        workspaceStrategy = AutomationWorkspaceStrategy.WORKTREE,
        smartTriage = true,
    ),
    AutomationStarterTemplate(
        id = "weekly_health",
        title = "每周代码健康巡检",
        subtitle = "每周一 10:00 · 风险扫描",
        prompt = "检查近期新增代码中的 TODO/FIXME、潜在边界 bug、未处理错误与过时依赖，按严重程度列出前 5 项高价值改进点。",
        preset = AutomationSchedulePreset.WEEKLY,
        hour = 10,
        minute = 0,
        weekdays = setOf(1),
        mode = SessionMode.PLAN,
        workspaceStrategy = AutomationWorkspaceStrategy.DIRECT,
        smartTriage = true,
    ),
    AutomationStarterTemplate(
        id = "oneshot_tonight",
        title = "单次定时执行",
        subtitle = "今晚 / 稍后跑一次",
        prompt = "请帮我完成以下定时任务，并在完成后总结关键结果与遗留项：\n",
        preset = AutomationSchedulePreset.ONCE,
        hour = 22,
        minute = 0,
        mode = SessionMode.AUTO,
        workspaceStrategy = AutomationWorkspaceStrategy.WORKTREE,
        smartTriage = false,
    ),
)

internal data class AutomationScheduleDraft(
    val preset: AutomationSchedulePreset = AutomationSchedulePreset.DAILY,
    val hour: Int = 9,
    val minute: Int = 30,
    val hourlyInterval: Int = 1,
    val weekdays: Set<Int> = setOf(1, 2, 3, 4, 5),
    val onceRunAtMs: Long = 0L,
    val customCron: String = "30 9 * * *",
)

internal fun padTwo(value: Int): String = value.coerceAtLeast(0).toString().padStart(2, '0')

internal fun buildScheduleFromDraft(
    draft: AutomationScheduleDraft,
    timezone: String,
    nowMs: Long = epochMillis(),
): AutomationSchedule {
    val cleanTz = timezone.trim().ifEmpty { null }
    return when (draft.preset) {
        AutomationSchedulePreset.ONCE -> {
            val targetMs = draft.onceRunAtMs.takeIf { it > nowMs } ?: (nowMs + 30 * 60_000L)
            AutomationSchedule(
                kind = AutomationScheduleKind.ONCE,
                runAt = targetMs,
                timezone = cleanTz,
            )
        }
        AutomationSchedulePreset.DAILY -> AutomationSchedule(
            kind = AutomationScheduleKind.RECURRING,
            cron = "${draft.minute.coerceIn(0, 59)} ${draft.hour.coerceIn(0, 23)} * * *",
            timezone = cleanTz,
        )
        AutomationSchedulePreset.WEEKDAYS -> AutomationSchedule(
            kind = AutomationScheduleKind.RECURRING,
            cron = "${draft.minute.coerceIn(0, 59)} ${draft.hour.coerceIn(0, 23)} * * 1-5",
            timezone = cleanTz,
        )
        AutomationSchedulePreset.WEEKLY -> {
            val days = draft.weekdays.ifEmpty { setOf(1) }.sorted().joinToString(",")
            AutomationSchedule(
                kind = AutomationScheduleKind.RECURRING,
                cron = "${draft.minute.coerceIn(0, 59)} ${draft.hour.coerceIn(0, 23)} * * $days",
                timezone = cleanTz,
            )
        }
        AutomationSchedulePreset.HOURLY -> {
            val step = draft.hourlyInterval.coerceIn(1, 12)
            val hourExpr = if (step == 1) "*" else "*/$step"
            AutomationSchedule(
                kind = AutomationScheduleKind.RECURRING,
                cron = "${draft.minute.coerceIn(0, 59)} $hourExpr * * *",
                timezone = cleanTz,
            )
        }
        AutomationSchedulePreset.CUSTOM -> AutomationSchedule(
            kind = AutomationScheduleKind.RECURRING,
            cron = draft.customCron.trim(),
            timezone = cleanTz,
        )
    }
}

internal fun parseScheduleToDraft(
    schedule: AutomationSchedule,
    nowMs: Long = epochMillis(),
): AutomationScheduleDraft {
    if (schedule.kind == AutomationScheduleKind.ONCE) {
        return AutomationScheduleDraft(
            preset = AutomationSchedulePreset.ONCE,
            onceRunAtMs = schedule.runAt ?: (nowMs + 60 * 60_000L),
        )
    }
    val cron = schedule.cron?.trim().orEmpty()
    val parts = cron.split(Regex("\\s+"))
    if (parts.size != 5) {
        return AutomationScheduleDraft(
            preset = AutomationSchedulePreset.CUSTOM,
            customCron = cron.ifEmpty { "30 9 * * *" },
        )
    }
    val (minStr, hourStr, domStr, monStr, dowStr) = parts
    val min = minStr.toIntOrNull()
    val hour = hourStr.toIntOrNull()

    if (min != null && domStr == "*" && monStr == "*" && dowStr == "*") {
        if (hourStr == "*") {
            return AutomationScheduleDraft(
                preset = AutomationSchedulePreset.HOURLY,
                minute = min.coerceIn(0, 59),
                hourlyInterval = 1,
                customCron = cron,
            )
        }
        if (hourStr.startsWith("*/")) {
            val step = hourStr.removePrefix("*/").toIntOrNull()
            if (step != null && step in 1..12) {
                return AutomationScheduleDraft(
                    preset = AutomationSchedulePreset.HOURLY,
                    minute = min.coerceIn(0, 59),
                    hourlyInterval = step,
                    customCron = cron,
                )
            }
        }
        if (hour != null) {
            return AutomationScheduleDraft(
                preset = AutomationSchedulePreset.DAILY,
                hour = hour.coerceIn(0, 23),
                minute = min.coerceIn(0, 59),
                customCron = cron,
            )
        }
    }

    if (min != null && hour != null && domStr == "*" && monStr == "*") {
        if (dowStr == "1-5") {
            return AutomationScheduleDraft(
                preset = AutomationSchedulePreset.WEEKDAYS,
                hour = hour.coerceIn(0, 23),
                minute = min.coerceIn(0, 59),
                weekdays = setOf(1, 2, 3, 4, 5),
                customCron = cron,
            )
        }
        val parsedDays = dowStr.split(',').mapNotNull { token ->
            token.toIntOrNull()?.let { if (it == 7) 0 else it }?.takeIf { it in 0..6 }
        }.toSet()
        if (parsedDays.isNotEmpty() && dowStr.split(',').size == parsedDays.size) {
            return AutomationScheduleDraft(
                preset = AutomationSchedulePreset.WEEKLY,
                hour = hour.coerceIn(0, 23),
                minute = min.coerceIn(0, 59),
                weekdays = parsedDays,
                customCron = cron,
            )
        }
    }

    return AutomationScheduleDraft(
        preset = AutomationSchedulePreset.CUSTOM,
        customCron = cron,
    )
}

private val WEEKDAY_LABELS = mapOf(
    1 to "周一",
    2 to "周二",
    3 to "周三",
    4 to "周四",
    5 to "周五",
    6 to "周六",
    0 to "周日",
)

internal fun weekdayShortLabel(dow: Int): String = WEEKDAY_LABELS[dow] ?: "周$dow"

internal fun describeAutomationScheduleZh(schedule: AutomationSchedule): String {
    if (schedule.kind == AutomationScheduleKind.ONCE) {
        val runAt = schedule.runAt ?: return "单次执行"
        val p = localDateTimeParts(runAt)
        return "单次 · ${padTwo(p.month)}-${padTwo(p.day)} ${padTwo(p.hour)}:${padTwo(p.minute)}"
    }
    val cron = schedule.cron?.trim().orEmpty()
    val parts = cron.split(Regex("\\s+"))
    if (parts.size != 5) return cron.ifEmpty { "定时周期" }
    val (minStr, hourStr, domStr, monStr, dowStr) = parts
    val min = minStr.toIntOrNull()
    val hour = hourStr.toIntOrNull()

    if (domStr == "*" && monStr == "*" && dowStr == "*") {
        if (minStr.startsWith("*/") && hourStr == "*") {
            return "每 ${minStr.removePrefix("*/")} 分钟"
        }
        if (min != null && hourStr == "*") {
            return "每小时第 ${padTwo(min)} 分"
        }
        if (min != null && hourStr.startsWith("*/")) {
            return "每 ${hourStr.removePrefix("*/")} 小时"
        }
        if (min != null && hour != null) {
            return "每天 ${padTwo(hour)}:${padTwo(min)}"
        }
    }
    if (min != null && hour != null && domStr == "*" && monStr == "*") {
        val hhmm = "${padTwo(hour)}:${padTwo(min)}"
        if (dowStr == "1-5") return "每个工作日 $hhmm"
        if (dowStr == "0,6" || dowStr == "6,0") return "每周末 $hhmm"
        val parsedDays = dowStr.split(',').mapNotNull {
            it.toIntOrNull()?.let { d -> if (d == 7) 0 else d }?.takeIf { d -> d in 0..6 }
        }.distinct()
        if (parsedDays.isNotEmpty() && parsedDays.size == dowStr.split(',').size) {
            val label = parsedDays.joinToString("、") { weekdayShortLabel(it) }
            return "每$label $hhmm"
        }
    }
    if (min != null && hour != null && domStr.toIntOrNull() != null && monStr == "*" && dowStr == "*") {
        return "每月 ${domStr.toInt()} 日 ${padTwo(hour)}:${padTwo(min)}"
    }
    return "定时 · $cron"
}

internal fun formatNextRunHintZh(nextRunAt: Long?, nowMs: Long = epochMillis()): String? {
    if (nextRunAt == null || nextRunAt <= 0L) return null
    val diffMs = nextRunAt - nowMs
    if (diffMs <= 0L) return "即将执行"
    val totalMinutes = (diffMs + 30_000L) / 60_000L
    if (totalMinutes < 1L) return "1 分钟内"
    if (totalMinutes < 60L) return "${totalMinutes} 分钟后"
    val hours = totalMinutes / 60L
    val remMin = totalMinutes % 60L
    if (hours < 24L) {
        return if (remMin > 0L) "${hours} 小时 ${remMin} 分后" else "${hours} 小时后"
    }
    val target = localDateTimeParts(nextRunAt)
    val now = localDateTimeParts(nowMs)
    val hhmm = "${padTwo(target.hour)}:${padTwo(target.minute)}"
    return if (target.year == now.year) {
        "${padTwo(target.month)}-${padTwo(target.day)} $hhmm"
    } else {
        "${target.year}-${padTwo(target.month)}-${padTwo(target.day)} $hhmm"
    }
}

internal fun formatRunDurationZh(durationMs: Long?): String {
    if (durationMs == null || durationMs <= 0L) return ""
    val sec = (durationMs / 1_000L).coerceAtLeast(1L)
    if (sec < 60L) return "${sec}s"
    val min = sec / 60L
    val remSec = sec % 60L
    return if (remSec > 0L) "${min}m${remSec}s" else "${min}m"
}

internal fun automationRunStatusLabel(status: AutomationRunStatus): String = when (status) {
    AutomationRunStatus.QUEUED -> "排队中"
    AutomationRunStatus.RUNNING -> "运行中"
    AutomationRunStatus.WAITING_PERMISSION -> "等待确认"
    AutomationRunStatus.NEEDS_ATTENTION -> "待查看"
    AutomationRunStatus.NO_ACTION -> "无异常"
    AutomationRunStatus.SUCCEEDED -> "已完成"
    AutomationRunStatus.FAILED -> "已失败"
    AutomationRunStatus.TIMED_OUT -> "已超时"
    AutomationRunStatus.SKIPPED -> "已跳过"
    AutomationRunStatus.CANCELLED -> "已停止"
}

internal fun automationRunStatusColor(status: AutomationRunStatus): Color = when (status) {
    AutomationRunStatus.RUNNING, AutomationRunStatus.QUEUED -> Everforest.Green
    AutomationRunStatus.WAITING_PERMISSION -> Everforest.BoldGold
    AutomationRunStatus.NEEDS_ATTENTION -> Everforest.BoldGold
    AutomationRunStatus.NO_ACTION -> Everforest.CommentGrey
    AutomationRunStatus.SUCCEEDED -> Everforest.CodeGreen
    AutomationRunStatus.FAILED, AutomationRunStatus.TIMED_OUT -> Everforest.Red
    AutomationRunStatus.SKIPPED, AutomationRunStatus.CANCELLED -> Everforest.Grey1
}

internal fun automationRunStatusBg(status: AutomationRunStatus): Color = when (status) {
    AutomationRunStatus.RUNNING, AutomationRunStatus.QUEUED -> Everforest.BgGreen
    AutomationRunStatus.WAITING_PERMISSION, AutomationRunStatus.NEEDS_ATTENTION -> Everforest.BgYellow
    AutomationRunStatus.FAILED, AutomationRunStatus.TIMED_OUT -> Everforest.BgRed
    AutomationRunStatus.SUCCEEDED -> Everforest.BgGreen.copy(alpha = 0.65f)
    AutomationRunStatus.NO_ACTION, AutomationRunStatus.SKIPPED, AutomationRunStatus.CANCELLED -> Everforest.Bg2
}

internal fun automationTriggerLabel(trigger: AutomationTriggerSource): String = when (trigger) {
    AutomationTriggerSource.SCHEDULE -> "定时触发"
    AutomationTriggerSource.MANUAL -> "手动运行"
    AutomationTriggerSource.CATCH_UP -> "唤醒补跑"
}

internal fun isAutomationRunActive(status: AutomationRunStatus): Boolean =
    status == AutomationRunStatus.RUNNING ||
        status == AutomationRunStatus.WAITING_PERMISSION ||
        status == AutomationRunStatus.QUEUED

internal fun computeOnceQuickTimestamp(option: String, nowMs: Long = epochMillis()): Long {
    val parts = localDateTimeParts(nowMs)
    val currentMinuteOfDay = parts.hour * 60 + parts.minute
    return when (option) {
        "30m" -> nowMs + 30L * 60_000L
        "1h" -> nowMs + 60L * 60_000L
        "tonight22" -> {
            val targetMinute = 22 * 60
            val deltaMin = if (targetMinute > currentMinuteOfDay + 5) {
                targetMinute - currentMinuteOfDay
            } else {
                24 * 60 - currentMinuteOfDay + targetMinute
            }
            nowMs + deltaMin.toLong() * 60_000L
        }
        "tomorrow09" -> {
            val targetMinute = 9 * 60
            val deltaMin = 24 * 60 - currentMinuteOfDay + targetMinute
            nowMs + deltaMin.toLong() * 60_000L
        }
        else -> nowMs + 30L * 60_000L
    }
}

internal data class ConvertedWallTime(
    val hour: Int,
    val minute: Int,
    /** -1 = previous day, 0 = same day, +1 = next day */
    val dayDelta: Int,
    val weekdays: Set<Int>?,
)

/**
 * Converts a recurring wall-clock hour/minute (and optional day-of-week set) from [fromTimezone]
 * into [toTimezone] using their current UTC offsets at [nowMs].
 */
internal fun convertTimeAcrossTimezones(
    hour: Int,
    minute: Int,
    weekdays: Set<Int>?,
    fromTimezone: String,
    toTimezone: String,
    nowMs: Long = epochMillis(),
): ConvertedWallTime? {
    val fromOff = timezoneOffsetMinutes(fromTimezone, nowMs) ?: return null
    val toOff = timezoneOffsetMinutes(toTimezone, nowMs) ?: return null
    val deltaMin = toOff - fromOff
    var rem = hour.coerceIn(0, 23) * 60 + minute.coerceIn(0, 59) + deltaMin
    var dayDelta = 0
    while (rem < 0) {
        rem += 1440
        dayDelta -= 1
    }
    while (rem >= 1440) {
        rem -= 1440
        dayDelta += 1
    }
    val shiftedWeekdays = weekdays?.map { dow -> ((dow + dayDelta) % 7 + 7) % 7 }?.toSet()
    return ConvertedWallTime(
        hour = rem / 60,
        minute = rem % 60,
        dayDelta = dayDelta,
        weekdays = shiftedWeekdays,
    )
}

/**
 * Formats an automation schedule anchored to the user's current local timezone.
 * When a recurring schedule was defined in another timezone with a different UTC offset,
 * converts simple wall-clock schedules to the user's current local time and notes the source timezone.
 */
internal fun describeAutomationScheduleForClientZh(
    schedule: AutomationSchedule,
    fallbackHostTimezone: String,
    clientTimezone: String = localTimezoneId(),
    nowMs: Long = epochMillis(),
): String {
    if (schedule.kind == AutomationScheduleKind.ONCE) {
        return describeAutomationScheduleZh(schedule)
    }
    val sourceTz = schedule.timezone?.trim()?.takeIf { it.isNotEmpty() }
        ?: fallbackHostTimezone.trim().takeIf { it.isNotEmpty() }
        ?: clientTimezone
    if (isSameTimezoneId(sourceTz, clientTimezone)) {
        return describeAutomationScheduleZh(schedule)
    }
    val sourceOff = timezoneOffsetMinutes(sourceTz, nowMs)
    val clientOff = timezoneOffsetMinutes(clientTimezone, nowMs)
    if (sourceOff != null && clientOff != null && sourceOff == clientOff) {
        return describeAutomationScheduleZh(schedule)
    }

    val draft = parseScheduleToDraft(schedule, nowMs)
    if (draft.preset == AutomationSchedulePreset.DAILY ||
        draft.preset == AutomationSchedulePreset.WEEKDAYS ||
        draft.preset == AutomationSchedulePreset.WEEKLY
    ) {
        val sourceDays = when (draft.preset) {
            AutomationSchedulePreset.WEEKDAYS -> setOf(1, 2, 3, 4, 5)
            AutomationSchedulePreset.WEEKLY -> draft.weekdays
            else -> null
        }
        val converted = convertTimeAcrossTimezones(
            hour = draft.hour,
            minute = draft.minute,
            weekdays = sourceDays,
            fromTimezone = sourceTz,
            toTimezone = clientTimezone,
            nowMs = nowMs,
        )
        if (converted != null) {
            val localHhmm = "${padTwo(converted.hour)}:${padTwo(converted.minute)}"
            val origHhmm = "${padTwo(draft.hour)}:${padTwo(draft.minute)}"
            val convertedLabel = when {
                sourceDays == null -> "每天 $localHhmm"
                converted.weekdays == setOf(1, 2, 3, 4, 5) -> "每个工作日 $localHhmm"
                converted.weekdays == setOf(0, 6) -> "每周末 $localHhmm"
                !converted.weekdays.isNullOrEmpty() -> {
                    val orderedDays = listOf(1, 2, 3, 4, 5, 6, 0).filter { it in converted.weekdays }
                    "每${orderedDays.joinToString("、") { weekdayShortLabel(it) }} $localHhmm"
                }
                else -> "每天 $localHhmm"
            }
            return "$convertedLabel（原设 $sourceTz $origHhmm）"
        }
    }
    return "${describeAutomationScheduleZh(schedule)}（$sourceTz）"
}

/**
 * Prepares an editable [AutomationScheduleDraft] anchored to the user's current local timezone
 * when possible (preserving the exact trigger instant), returning `(draft, effectiveTimezone)`.
 */
internal fun parseScheduleToClientDraft(
    schedule: AutomationSchedule,
    fallbackHostTimezone: String,
    clientTimezone: String = localTimezoneId(),
    nowMs: Long = epochMillis(),
): Pair<AutomationScheduleDraft, String> {
    val cleanClientTz = clientTimezone.trim().ifEmpty { "UTC" }
    val rawDraft = parseScheduleToDraft(schedule, nowMs)
    if (schedule.kind == AutomationScheduleKind.ONCE) {
        return rawDraft to cleanClientTz
    }
    val sourceTz = schedule.timezone?.trim()?.takeIf { it.isNotEmpty() }
        ?: fallbackHostTimezone.trim().takeIf { it.isNotEmpty() }
        ?: cleanClientTz
    if (isSameTimezoneId(sourceTz, cleanClientTz)) {
        return rawDraft to cleanClientTz
    }
    val sourceOff = timezoneOffsetMinutes(sourceTz, nowMs)
    val clientOff = timezoneOffsetMinutes(cleanClientTz, nowMs)
    if (sourceOff != null && clientOff != null && sourceOff == clientOff) {
        return rawDraft to cleanClientTz
    }

    if (rawDraft.preset == AutomationSchedulePreset.DAILY ||
        rawDraft.preset == AutomationSchedulePreset.WEEKDAYS ||
        rawDraft.preset == AutomationSchedulePreset.WEEKLY
    ) {
        val sourceDays = when (rawDraft.preset) {
            AutomationSchedulePreset.WEEKDAYS -> setOf(1, 2, 3, 4, 5)
            AutomationSchedulePreset.WEEKLY -> rawDraft.weekdays
            else -> null
        }
        val converted = convertTimeAcrossTimezones(
            hour = rawDraft.hour,
            minute = rawDraft.minute,
            weekdays = sourceDays,
            fromTimezone = sourceTz,
            toTimezone = cleanClientTz,
            nowMs = nowMs,
        )
        if (converted != null) {
            val nextPreset = when {
                rawDraft.preset == AutomationSchedulePreset.DAILY -> AutomationSchedulePreset.DAILY
                converted.weekdays == setOf(1, 2, 3, 4, 5) -> AutomationSchedulePreset.WEEKDAYS
                else -> AutomationSchedulePreset.WEEKLY
            }
            val nextDays = converted.weekdays ?: rawDraft.weekdays
            return rawDraft.copy(
                preset = nextPreset,
                hour = converted.hour,
                minute = converted.minute,
                weekdays = nextDays,
            ) to cleanClientTz
        }
    }
    // Keep original timezone for complex/custom crons so editing prompt never shifts execution silently.
    return rawDraft to sourceTz
}

/**
 * Generates a concise target-host timezone conversion preview for the Automation Editor when the
 * target Lework Hub host runs in a different timezone offset than [scheduleTimezone].
 */
internal fun formatHostTimezoneConversionHintZh(
    draft: AutomationScheduleDraft,
    scheduleTimezone: String,
    hostDisplayName: String,
    hostTimezone: String,
    nowMs: Long = epochMillis(),
): String? {
    val cleanSchedTz = scheduleTimezone.trim()
    val cleanHostTz = hostTimezone.trim()
    if (cleanSchedTz.isEmpty() || cleanHostTz.isEmpty()) return null
    if (isSameTimezoneId(cleanSchedTz, cleanHostTz)) return null

    val sampleMs = if (draft.preset == AutomationSchedulePreset.ONCE && draft.onceRunAtMs > 0L) {
        draft.onceRunAtMs
    } else {
        nowMs
    }
    val schedOff = timezoneOffsetMinutes(cleanSchedTz, sampleMs)
    val hostOff = timezoneOffsetMinutes(cleanHostTz, sampleMs)
    if (schedOff != null && hostOff != null && schedOff == hostOff) return null

    return when (draft.preset) {
        AutomationSchedulePreset.DAILY,
        AutomationSchedulePreset.WEEKDAYS,
        AutomationSchedulePreset.WEEKLY,
        -> {
            val converted = convertTimeAcrossTimezones(
                hour = draft.hour,
                minute = draft.minute,
                weekdays = null,
                fromTimezone = cleanSchedTz,
                toTimezone = cleanHostTz,
                nowMs = nowMs,
            )
            if (converted != null) {
                val dayPrefix = when {
                    converted.dayDelta < 0 -> "前一日 "
                    converted.dayDelta > 0 -> "次日 "
                    else -> ""
                }
                val hhmm = "${padTwo(converted.hour)}:${padTwo(converted.minute)}"
                "主机「$hostDisplayName」时区为 $cleanHostTz，将自动换算为该机 ${dayPrefix}$hhmm 执行"
            } else {
                "主机「$hostDisplayName」时区为 $cleanHostTz，将按 $cleanSchedTz 自动换算触发时间"
            }
        }
        AutomationSchedulePreset.ONCE -> {
            val targetMs = draft.onceRunAtMs.takeIf { it > 0L } ?: (nowMs + 30 * 60_000L)
            val clientOff = timezoneOffsetMinutes(localTimezoneId(), targetMs)
            if (clientOff != null && hostOff != null) {
                val shifted = localDateTimeParts(targetMs + (hostOff - clientOff).toLong() * 60_000L)
                val formatted = "${padTwo(shifted.month)}-${padTwo(shifted.day)} ${padTwo(shifted.hour)}:${padTwo(shifted.minute)}"
                "主机「$hostDisplayName」时区为 $cleanHostTz，将自动换算为该机 $formatted 执行"
            } else {
                "主机「$hostDisplayName」时区为 $cleanHostTz，将按该时间点自动换算执行"
            }
        }
        AutomationSchedulePreset.HOURLY,
        AutomationSchedulePreset.CUSTOM,
        -> "主机「$hostDisplayName」时区为 $cleanHostTz，将按 $cleanSchedTz 自动换算触发时间"
    }
}
