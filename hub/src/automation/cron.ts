import type { AutomationSchedule } from '@lework/protocol'

export interface ParsedCron {
  expression: string
  minutes: Set<number>
  hours: Set<number>
  daysOfMonth: Set<number>
  months: Set<number>
  daysOfWeek: Set<number>
  domWildcard: boolean
  dowWildcard: boolean
}

const MONTH_ALIASES: Record<string, number> = {
  jan: 1,
  feb: 2,
  mar: 3,
  apr: 4,
  may: 5,
  jun: 6,
  jul: 7,
  aug: 8,
  sep: 9,
  oct: 10,
  nov: 11,
  dec: 12,
}

const DOW_ALIASES: Record<string, number> = {
  sun: 0,
  mon: 1,
  tue: 2,
  wed: 3,
  thu: 4,
  fri: 5,
  sat: 6,
}

const CRON_SHORTHANDS: Record<string, string> = {
  '@hourly': '0 * * * *',
  '@daily': '0 0 * * *',
  '@midnight': '0 0 * * *',
  '@weekly': '0 0 * * 0',
  '@monthly': '0 0 1 * *',
}

export function getHostTimezone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC'
  } catch {
    return 'UTC'
  }
}

export function isValidTimezone(tz: string): boolean {
  const clean = tz.trim()
  if (!clean) return false
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: clean })
    return true
  } catch {
    return false
  }
}

function parseFieldAtom(
  rawToken: string,
  min: number,
  max: number,
  aliases?: Record<string, number>,
  normalizeValue?: (v: number) => number,
): number {
  const lowered = rawToken.trim().toLowerCase()
  if (!lowered) {
    throw new Error(`Invalid empty cron value`)
  }
  let value: number
  if (aliases && lowered in aliases) {
    value = aliases[lowered]!
  } else if (/^\d+$/.test(lowered)) {
    value = Number.parseInt(lowered, 10)
  } else {
    throw new Error(`Invalid cron token "${rawToken}"`)
  }
  if (value < min || value > max) {
    throw new Error(`Cron value "${rawToken}" out of range (${min}-${max})`)
  }
  return normalizeValue ? normalizeValue(value) : value
}

function parseCronField(
  field: string,
  min: number,
  max: number,
  aliases?: Record<string, number>,
  normalizeValue?: (v: number) => number,
): { values: Set<number>; wildcard: boolean } {
  const trimmed = field.trim()
  if (!trimmed) {
    throw new Error('Cron field cannot be empty')
  }
  const values = new Set<number>()
  const wildcard = trimmed === '*'
  const parts = trimmed.split(',')

  for (const part of parts) {
    const seg = part.trim()
    if (!seg) throw new Error(`Invalid empty segment in cron field "${field}"`)

    const slashParts = seg.split('/')
    if (slashParts.length > 2) {
      throw new Error(`Invalid step syntax in cron field "${field}"`)
    }
    const rangeExpr = slashParts[0]!.trim()
    let step = 1
    if (slashParts.length === 2) {
      const rawStep = slashParts[1]!.trim()
      if (!/^\d+$/.test(rawStep)) {
        throw new Error(`Invalid cron step "${rawStep}"`)
      }
      step = Number.parseInt(rawStep, 10)
      if (step <= 0) {
        throw new Error(`Cron step must be positive: "${rawStep}"`)
      }
    }

    let start: number
    let end: number
    if (rangeExpr === '*') {
      start = min
      end = max === 7 && normalizeValue ? 6 : max
    } else if (rangeExpr.includes('-')) {
      const bounds = rangeExpr.split('-')
      if (bounds.length !== 2) {
        throw new Error(`Invalid cron range "${rangeExpr}"`)
      }
      start = parseFieldAtom(bounds[0]!, min, max, aliases)
      end = parseFieldAtom(bounds[1]!, min, max, aliases)
      if (start > end) {
        throw new Error(`Cron range start (${start}) exceeds end (${end}) in "${rangeExpr}"`)
      }
    } else {
      start = parseFieldAtom(rangeExpr, min, max, aliases)
      end = slashParts.length === 2 ? (max === 7 && normalizeValue ? 6 : max) : start
    }

    for (let v = start; v <= end; v += step) {
      values.add(normalizeValue ? normalizeValue(v) : v)
    }
  }

  if (values.size === 0) {
    throw new Error(`Cron field "${field}" produced no matching values`)
  }
  return { values, wildcard }
}

export function parseCronExpression(rawExpr: string): ParsedCron {
  const trimmed = rawExpr.trim()
  const expanded = CRON_SHORTHANDS[trimmed.toLowerCase()] ?? trimmed
  const fields = expanded.split(/\s+/)
  if (fields.length !== 5) {
    throw new Error(`Cron expression must have exactly 5 fields (got ${fields.length}): "${rawExpr}"`)
  }
  const minuteField = parseCronField(fields[0]!, 0, 59)
  const hourField = parseCronField(fields[1]!, 0, 23)
  const domField = parseCronField(fields[2]!, 1, 31)
  const monthField = parseCronField(fields[3]!, 1, 12, MONTH_ALIASES)
  const dowField = parseCronField(fields[4]!, 0, 7, DOW_ALIASES, v => (v === 7 ? 0 : v))

  return {
    expression: expanded,
    minutes: minuteField.values,
    hours: hourField.values,
    daysOfMonth: domField.values,
    months: monthField.values,
    daysOfWeek: dowField.values,
    domWildcard: domField.wildcard,
    dowWildcard: dowField.wildcard,
  }
}

interface ZonedDateParts {
  year: number
  month: number
  day: number
  hour: number
  minute: number
  dayOfWeek: number
}

const formatterCache = new Map<string, Intl.DateTimeFormat>()

function getZonedFormatter(tz: string): Intl.DateTimeFormat {
  let fmt = formatterCache.get(tz)
  if (!fmt) {
    fmt = new Intl.DateTimeFormat('en-US', {
      timeZone: tz,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      weekday: 'short',
      hourCycle: 'h23',
    })
    formatterCache.set(tz, fmt)
  }
  return fmt
}

function getZonedParts(epochMs: number, tz: string): ZonedDateParts {
  const parts = getZonedFormatter(tz).formatToParts(new Date(epochMs))
  let year = 1970
  let month = 1
  let day = 1
  let hour = 0
  let minute = 0
  let dayOfWeek = 0

  for (const part of parts) {
    switch (part.type) {
      case 'year':
        year = Number.parseInt(part.value, 10)
        break
      case 'month':
        month = Number.parseInt(part.value, 10)
        break
      case 'day':
        day = Number.parseInt(part.value, 10)
        break
      case 'hour':
        hour = Number.parseInt(part.value, 10) % 24
        break
      case 'minute':
        minute = Number.parseInt(part.value, 10)
        break
      case 'weekday': {
        const key = part.value.slice(0, 3).toLowerCase()
        dayOfWeek = DOW_ALIASES[key] ?? 0
        break
      }
    }
  }
  return { year, month, day, hour, minute, dayOfWeek }
}

function matchesDay(parsed: ParsedCron, dom: number, dow: number): boolean {
  if (parsed.domWildcard && parsed.dowWildcard) return true
  if (parsed.domWildcard) return parsed.daysOfWeek.has(dow)
  if (parsed.dowWildcard) return parsed.daysOfMonth.has(dom)
  // Standard Vixie cron: when both DOM and DOW are restricted, match if either holds.
  return parsed.daysOfMonth.has(dom) || parsed.daysOfWeek.has(dow)
}

/**
 * Computes the next trigger timestamp strictly after `afterMs` for a 5-field cron expression
 * in the specified IANA timezone (defaults to Hub host local timezone).
 */
export function computeNextCronRunAt(
  cronExpr: string,
  afterMs: number,
  timezone?: string,
  jitterSeconds?: number,
): number | null {
  const parsed = parseCronExpression(cronExpr)
  const tz = timezone?.trim() ? timezone.trim() : getHostTimezone()
  if (!isValidTimezone(tz)) {
    throw new Error(`Invalid timezone: "${tz}"`)
  }

  // Start at the next whole minute strictly after `afterMs`
  let candidateMs = Math.floor(afterMs / 60_000) * 60_000 + 60_000
  // Bounded search horizon: 4 years (covers leap-year Feb 29 schedules)
  const maxMs = candidateMs + 4 * 366 * 24 * 60 * 60_000

  let guard = 0
  while (candidateMs <= maxMs && guard < 2_500_000) {
    guard++
    const p = getZonedParts(candidateMs, tz)

    if (!parsed.months.has(p.month)) {
      // Jump forward by 1 day (minus current hours/minutes + safe margin)
      const skipMinutes = Math.max(60, (24 - p.hour) * 60 - p.minute)
      candidateMs += skipMinutes * 60_000
      continue
    }

    if (!matchesDay(parsed, p.day, p.dayOfWeek)) {
      // Jump to near start of next local day (back off 1h to stay DST-safe across spring-forward)
      const skipMinutes = Math.max(60, (24 - p.hour) * 60 - p.minute - 60)
      candidateMs += skipMinutes * 60_000
      continue
    }

    if (!parsed.hours.has(p.hour)) {
      const skipMinutes = Math.max(1, 60 - p.minute)
      candidateMs += skipMinutes * 60_000
      continue
    }

    if (!parsed.minutes.has(p.minute)) {
      candidateMs += 60_000
      continue
    }

    // Matched! Apply deterministic-bounded random jitter if requested.
    const maxJitter = Math.min(Math.max(0, Math.floor(jitterSeconds ?? 0)), 600)
    if (maxJitter > 0) {
      const offsetSec = Math.floor(Math.random() * (maxJitter + 1))
      return candidateMs + offsetSec * 1_000
    }
    return candidateMs
  }

  return null
}

/**
 * Computes the next scheduled timestamp strictly after `afterMs` for an `AutomationSchedule`.
 * Returns `null` if a one-shot schedule is already in the past.
 */
export function computeNextScheduleRunAt(
  schedule: AutomationSchedule,
  afterMs: number,
): number | null {
  if (schedule.kind === 'once') {
    if (typeof schedule.runAt !== 'number' || !Number.isFinite(schedule.runAt)) {
      throw new Error('单次定时任务必须指定有效的执行时间')
    }
    return schedule.runAt > afterMs ? schedule.runAt : null
  }
  if (!schedule.cron?.trim()) {
    throw new Error('周期定时任务必须提供 Cron 表达式')
  }
  return computeNextCronRunAt(
    schedule.cron,
    afterMs,
    schedule.timezone,
    schedule.jitterSeconds,
  )
}

export function validateSchedule(schedule: AutomationSchedule): AutomationSchedule {
  const tz = schedule.timezone?.trim() || getHostTimezone()
  if (!isValidTimezone(tz)) {
    throw new Error(`无效的时区：${tz}`)
  }
  if (schedule.kind === 'once') {
    if (typeof schedule.runAt !== 'number' || !Number.isFinite(schedule.runAt) || schedule.runAt <= 0) {
      throw new Error('单次定时任务必须指定有效的执行时间')
    }
    return {
      kind: 'once',
      runAt: Math.floor(schedule.runAt),
      timezone: tz,
    }
  }
  const rawCron = schedule.cron?.trim()
  if (!rawCron) {
    throw new Error('周期定时任务必须指定执行周期')
  }
  const parsed = parseCronExpression(rawCron)
  const jitter =
    typeof schedule.jitterSeconds === 'number' && Number.isFinite(schedule.jitterSeconds)
      ? Math.min(Math.max(0, Math.floor(schedule.jitterSeconds)), 600)
      : undefined
  return {
    kind: 'recurring',
    cron: parsed.expression,
    timezone: tz,
    ...(jitter && jitter > 0 ? { jitterSeconds: jitter } : {}),
  }
}

const WEEKDAY_ZH: Record<number, string> = {
  0: '周日',
  1: '周一',
  2: '周二',
  3: '周三',
  4: '周四',
  5: '周五',
  6: '周六',
}

function pad2(n: number): string {
  return String(n).padStart(2, '0')
}

export function describeScheduleHumanZh(schedule: AutomationSchedule): string {
  if (schedule.kind === 'once') {
    if (!schedule.runAt) return '单次执行'
    const tz = schedule.timezone || getHostTimezone()
    try {
      const p = getZonedParts(schedule.runAt, tz)
      return `单次 · ${p.year}-${pad2(p.month)}-${pad2(p.day)} ${pad2(p.hour)}:${pad2(p.minute)}`
    } catch {
      return '单次执行'
    }
  }

  const cron = schedule.cron?.trim() ?? ''
  const parts = cron.split(/\s+/)
  if (parts.length !== 5) return cron || '定时周期'
  const [min, hour, dom, mon, dow] = parts as [string, string, string, string, string]

  if (hour === '*' && dom === '*' && mon === '*' && dow === '*') {
    if (min.startsWith('*/')) {
      return `每 ${min.slice(2)} 分钟`
    }
    if (/^\d+$/.test(min)) {
      return `每小时第 ${pad2(Number(min))} 分`
    }
  }
  if (/^\d+$/.test(min) && hour.startsWith('*/') && dom === '*' && mon === '*' && dow === '*') {
    return `每 ${hour.slice(2)} 小时`
  }
  if (/^\d+$/.test(min) && /^\d+$/.test(hour) && dom === '*' && mon === '*') {
    const hhmm = `${pad2(Number(hour))}:${pad2(Number(min))}`
    if (dow === '*') return `每天 ${hhmm}`
    if (dow === '1-5') return `每个工作日 ${hhmm}`
    if (dow === '0,6' || dow === '6,0') return `每周末 ${hhmm}`
    if (/^[0-7](,[0-7])*$/.test(dow)) {
      const days = [...new Set(dow.split(',').map(d => (Number(d) === 7 ? 0 : Number(d))))]
        .map(d => WEEKDAY_ZH[d] ?? String(d))
        .join('、')
      return `每${days} ${hhmm}`
    }
  }
  if (/^\d+$/.test(min) && /^\d+$/.test(hour) && /^\d+$/.test(dom) && mon === '*' && dow === '*') {
    return `每月 ${Number(dom)} 日 ${pad2(Number(hour))}:${pad2(Number(min))}`
  }
  return `定时 · ${cron}`
}
