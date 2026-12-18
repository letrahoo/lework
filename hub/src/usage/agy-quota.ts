import { execFile } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { promisify } from 'node:util'
import type { QuotaWindowInfo } from '@lework/protocol'
import { augmentedPathEnv, findExecutable } from '../platform/index.ts'

const execFileAsync = promisify(execFile)

const DEFAULT_AGY_QUOTA_CACHE_TTL_MS = 60_000
const DEFAULT_AGY_QUOTA_TIMEOUT_MS = 6_000

interface AgyUsageBucket {
  id?: string
  name?: string
  description?: string
  window?: string
  remaining_fraction?: number
  reset_time?: string
}

interface AgyUsageGroup {
  name?: string
  description?: string
  buckets?: AgyUsageBucket[]
}

function round1(val: number): number {
  return Math.round(val * 10) / 10
}

function formatAgyGroupLabel(rawName: string): string {
  const lower = rawName.trim().toLowerCase()
  if (lower === 'gemini models' || lower === 'gemini') return 'Gemini'
  if (lower === 'claude and gpt models' || lower === 'claude & gpt models') return 'Claude / GPT'
  return rawName.trim() || 'AGY'
}

/**
 * Parses `agy usage --json` stdout into normalized Lework `QuotaWindowInfo[]`.
 * Pure function — handles missing fields, malformed JSON, and future model groups gracefully.
 */
export function parseAgyUsageCliJson(
  stdout: string,
  opts?: { usedTokens5h?: number; usedTokens7d?: number },
): QuotaWindowInfo[] {
  let parsed: unknown
  try {
    parsed = JSON.parse(stdout)
  } catch {
    return []
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return []
  const root = parsed as Record<string, unknown>
  const cmd =
    root.command && typeof root.command === 'object'
      ? (root.command as Record<string, unknown>)
      : null
  const data =
    cmd?.data && typeof cmd.data === 'object'
      ? (cmd.data as Record<string, unknown>)
      : null
  const groups = Array.isArray(data?.groups) ? (data.groups as AgyUsageGroup[]) : []
  if (groups.length === 0) return []

  const windows: QuotaWindowInfo[] = []
  for (const group of groups) {
    if (!group || typeof group !== 'object' || !Array.isArray(group.buckets)) continue
    const groupLabel = formatAgyGroupLabel(typeof group.name === 'string' ? group.name : '')
    // Sort 5h ahead of weekly within each group for consistent UX with Claude/Codex
    const sortedBuckets = [...group.buckets].sort((a, b) => {
      const rank = (w?: string) => (w === '5h' ? 0 : w === 'weekly' ? 1 : 2)
      return rank(a?.window) - rank(b?.window)
    })

    for (const bucket of sortedBuckets) {
      if (!bucket || typeof bucket !== 'object') continue
      if (typeof bucket.remaining_fraction !== 'number' || !Number.isFinite(bucket.remaining_fraction)) {
        continue
      }
      const rawWindow = typeof bucket.window === 'string' ? bucket.window.trim().toLowerCase() : ''
      const isFiveHour = rawWindow === '5h' || rawWindow === 'five_hour'
      const isWeekly = rawWindow === 'weekly' || rawWindow === '7d'
      if (!isFiveHour && !isWeekly) continue

      const remaining = Math.max(0, Math.min(1, bucket.remaining_fraction))
      const usedPercent = round1(Math.max(0, Math.min(100, (1 - remaining) * 100)))
      const rawReset = typeof bucket.reset_time === 'string' ? bucket.reset_time.trim() : ''
      const parsedReset = rawReset ? Date.parse(rawReset) : NaN
      const resetsAt = Number.isFinite(parsedReset) && parsedReset > 0 ? Math.floor(parsedReset) : undefined
      const bucketId = typeof bucket.id === 'string' && bucket.id.trim()
        ? bucket.id.trim()
        : `${groupLabel.toLowerCase().replace(/[^a-z0-9]+/g, '-')}-${isFiveHour ? '5h' : 'weekly'}`

      windows.push({
        id: `agy:${bucketId}`,
        engineId: 'agy',
        windowKind: isFiveHour ? 'five_hour' : 'weekly',
        label: `AGY · ${groupLabel} ${isFiveHour ? '5 小时额度' : '周额度'}`,
        source: 'reported',
        active: usedPercent > 0 || resetsAt !== undefined,
        usedPercent,
        usedTokens: Math.max(0, Math.floor(isFiveHour ? (opts?.usedTokens5h ?? 0) : (opts?.usedTokens7d ?? 0))),
        windowMinutes: isFiveHour ? 300 : 10_080,
        ...(resetsAt !== undefined ? { resetsAt } : {}),
      })
    }
  }
  return windows
}

export interface FetchAgyQuotaOptions {
  homeDir?: string
  binary?: string
  bypassMemo?: boolean
  cacheTtlMs?: number
  timeoutMs?: number
  now?: () => number
}

let cachedAgyQuota: {
  homeDir: string
  fetchedAt: number
  windows: QuotaWindowInfo[]
} | null = null

let inFlightAgyQuota: {
  homeDir: string
  promise: Promise<QuotaWindowInfo[]>
} | null = null

export function clearAgyQuotaCacheForTests(): void {
  cachedAgyQuota = null
  inFlightAgyQuota = null
}

/**
 * Fetches official AGY account quota via `agy usage --json` with 60s memoization,
 * concurrent deduplication, and fail-safe degradation (returns `[]` on error/uninstalled).
 */
export async function fetchAgyOfficialQuota(
  opts?: FetchAgyQuotaOptions,
): Promise<QuotaWindowInfo[]> {
  const homeDir = opts?.homeDir ?? process.env.HOME ?? os.homedir()
  const nowFn = opts?.now ?? (() => Date.now())
  const now = nowFn()
  const ttlMs = opts?.cacheTtlMs ?? DEFAULT_AGY_QUOTA_CACHE_TTL_MS

  // Skip spawning in isolated/temp homes where AGY has never been configured.
  const agyDir = path.join(homeDir, '.gemini', 'antigravity-cli')
  if (!opts?.binary && !fs.existsSync(agyDir)) {
    return []
  }

  if (
    !opts?.bypassMemo &&
    cachedAgyQuota &&
    cachedAgyQuota.homeDir === homeDir &&
    now - cachedAgyQuota.fetchedAt < ttlMs
  ) {
    return cachedAgyQuota.windows
  }

  if (inFlightAgyQuota && inFlightAgyQuota.homeDir === homeDir && !opts?.bypassMemo) {
    return inFlightAgyQuota.promise
  }

  const bin = opts?.binary ?? findExecutable('agy')
  if (!bin) return []

  const entry: { homeDir: string; promise: Promise<QuotaWindowInfo[]> } = {
    homeDir,
    promise: Promise.resolve([]),
  }
  const run = (async (): Promise<QuotaWindowInfo[]> => {
    try {
      const { stdout } = await execFileAsync(bin, ['usage', '--json'], {
        env: { ...augmentedPathEnv(), HOME: homeDir },
        timeout: opts?.timeoutMs ?? DEFAULT_AGY_QUOTA_TIMEOUT_MS,
        maxBuffer: 512 * 1024,
        encoding: 'utf8',
      })
      const windows = parseAgyUsageCliJson(stdout)
      cachedAgyQuota = { homeDir, fetchedAt: nowFn(), windows }
      return windows
    } catch {
      return cachedAgyQuota?.homeDir === homeDir ? cachedAgyQuota.windows : []
    } finally {
      if (inFlightAgyQuota === entry) {
        inFlightAgyQuota = null
      }
    }
  })()

  entry.promise = run
  inFlightAgyQuota = entry
  return run
}
