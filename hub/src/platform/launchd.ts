import { spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { defaultDataDir } from './index.ts'

export interface LaunchctlResult {
  status: number | null
  stdout: string
  stderr: string
}

export type LaunchctlRunner = (args: string[]) => LaunchctlResult

export function defaultLaunchctlRunner(args: string[]): LaunchctlResult {
  const res = spawnSync('launchctl', args, { encoding: 'utf8' })
  return {
    status: res.status,
    stdout: String(res.stdout ?? ''),
    stderr: String(res.stderr ?? ''),
  }
}

export function defaultSleepMs(ms: number): Promise<void> {
  if (ms <= 0) return Promise.resolve()
  return new Promise(resolve => setTimeout(resolve, ms))
}

export function parseLaunchctlServicePid(output: string): number | null {
  const match = output.match(/^\s*pid\s*=\s*(\d+)\s*$/m)
  if (!match) return null
  const pid = Number(match[1])
  return Number.isInteger(pid) && pid > 0 ? pid : null
}

export function defaultGetParentPid(pid: number): number | null {
  if (!Number.isInteger(pid) || pid <= 1) return null
  try {
    const res = spawnSync('ps', ['-o', 'ppid=', '-p', String(pid)], {
      encoding: 'utf8',
      timeout: 2_000,
    })
    if (res.status !== 0) return null
    const parsed = Number((res.stdout ?? '').trim())
    return Number.isInteger(parsed) && parsed > 0 ? parsed : null
  } catch {
    return null
  }
}

/**
 * Returns true if `selfPid` is `targetPid` or a descendant process of `targetPid`.
 */
export function isProcessDescendantOf(
  targetPid: number,
  opts?: {
    selfPid?: number
    getParentPid?: (pid: number) => number | null
  },
): boolean {
  if (!Number.isInteger(targetPid) || targetPid <= 1) return false
  const getParentPid = opts?.getParentPid ?? defaultGetParentPid
  let cur: number | null = opts?.selfPid ?? process.pid
  const visited = new Set<number>()
  for (let depth = 0; depth < 64 && cur && cur > 1; depth++) {
    if (cur === targetPid) return true
    if (visited.has(cur)) break
    visited.add(cur)
    cur = getParentPid(cur)
  }
  return false
}

export function isInsideDarwinLaunchAgent(opts: {
  domain: string
  label: string
  runLaunchctl?: LaunchctlRunner
  selfPid?: number
  getParentPid?: (pid: number) => number | null
}): { inside: boolean; servicePid: number | null } {
  const run = opts.runLaunchctl ?? defaultLaunchctlRunner
  const printRes = run(['print', `${opts.domain}/${opts.label}`])
  if (printRes.status !== 0) {
    return { inside: false, servicePid: null }
  }
  const servicePid = parseLaunchctlServicePid(printRes.stdout)
  if (!servicePid) {
    return { inside: false, servicePid: null }
  }
  const inside = isProcessDescendantOf(servicePid, {
    selfPid: opts.selfPid,
    getParentPid: opts.getParentPid,
  })
  return { inside, servicePid }
}

function xmlEscape(raw: string): string {
  return raw
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;')
}

function shQuote(raw: string): string {
  return `'${raw.replace(/'/g, `'\\''`)}'`
}

function formatLaunchctlError(res: LaunchctlResult): string {
  const detail = [res.stderr, res.stdout]
    .map(s => s.trim())
    .filter(Boolean)
    .join(' | ')
  return detail || `exit code ${res.status ?? 'unknown'}`
}

function writeFileAtomic(filePath: string, content: string, mode: number): void {
  const dir = path.dirname(filePath)
  fs.mkdirSync(dir, { recursive: true, mode: 0o755 })
  const tmp = path.join(dir, `.${path.basename(filePath)}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`)
  try {
    fs.writeFileSync(tmp, content, { encoding: 'utf8', mode })
    fs.chmodSync(tmp, mode)
    fs.renameSync(tmp, filePath)
  } finally {
    try {
      fs.rmSync(tmp, { force: true })
    } catch {
      // ignore
    }
  }
}

async function waitForServiceUnloaded(opts: {
  domain: string
  label: string
  run: LaunchctlRunner
  sleepMs: (ms: number) => Promise<void>
  timeoutMs: number
  pollIntervalMs: number
}): Promise<boolean> {
  const { domain, label, run, sleepMs, timeoutMs, pollIntervalMs } = opts
  const deadline = Date.now() + Math.max(0, timeoutMs)
  while (true) {
    const check = run(['print', `${domain}/${label}`])
    if (check.status !== 0) return true
    if (Date.now() >= deadline) return false
    await sleepMs(pollIntervalMs)
  }
}

async function bootstrapWithRetries(opts: {
  domain: string
  label: string
  plistPath: string
  run: LaunchctlRunner
  sleepMs: (ms: number) => Promise<void>
  retryDelaysMs: number[]
}): Promise<{ ok: boolean; attempts: number; lastError: string }> {
  const { domain, label, plistPath, run, sleepMs, retryDelaysMs } = opts
  const delays = retryDelaysMs.length > 0 ? retryDelaysMs : [0]
  let attempts = 0
  let lastError = ''

  for (let i = 0; i < delays.length; i++) {
    if (delays[i]! > 0) {
      await sleepMs(delays[i]!)
    }
    attempts++
    const boot = run(['bootstrap', domain, plistPath])
    if (boot.status === 0) {
      return { ok: true, attempts, lastError: '' }
    }
    // Check whether launchd actually loaded the service despite a race status code.
    if (run(['print', `${domain}/${label}`]).status === 0) {
      return { ok: true, attempts, lastError: '' }
    }
    lastError = formatLaunchctlError(boot)
  }

  return { ok: false, attempts, lastError }
}

export interface DarwinCutoverResult {
  ok: boolean
  mode: 'cutover'
  cutoverLabel: string
  cutoverLogPath: string
  scriptPath: string
  plistPath: string
  error?: string
}

export interface DarwinDirectResult {
  ok: boolean
  mode: 'direct'
  pid?: number | null
  bootstrapAttempts: number
  error?: string
}

export type DarwinLaunchAgentActionResult = DarwinDirectResult | DarwinCutoverResult

export interface DarwinLaunchAgentCommonOptions {
  domain: string
  label: string
  plistPath: string
  logDir?: string
  cutoverDir?: string
  cutoverDelaySec?: number
  bootoutTimeoutMs?: number
  pollIntervalMs?: number
  bootstrapRetryDelaysMs?: number[]
  forceDirect?: boolean
  isInsideSelf?: boolean
  selfPid?: number
  getParentPid?: (pid: number) => number | null
  runLaunchctl?: LaunchctlRunner
  sleepMs?: (ms: number) => Promise<void>
}

export interface InstallDarwinLaunchAgentOptions extends DarwinLaunchAgentCommonOptions {
  plistContent: string
}

function buildCutoverScript(opts: {
  action: 'install' | 'restart'
  domain: string
  label: string
  targetPlistPath: string
  cutoverLabel: string
  cutoverScriptPath: string
  cutoverPlistPath: string
  delaySec: number
}): string {
  const { action, domain, label, targetPlistPath, cutoverLabel, cutoverScriptPath, cutoverPlistPath, delaySec } = opts
  const serviceId = `${domain}/${label}`
  const cutoverId = `${domain}/${cutoverLabel}`

  const lines = [
    '#!/usr/bin/env bash',
    'set -u',
    `DOMAIN=${shQuote(domain)}`,
    `LABEL=${shQuote(label)}`,
    `SERVICE_ID=${shQuote(serviceId)}`,
    `TARGET_PLIST=${shQuote(targetPlistPath)}`,
    `CUTOVER_ID=${shQuote(cutoverId)}`,
    `CUTOVER_SCRIPT=${shQuote(cutoverScriptPath)}`,
    `CUTOVER_PLIST=${shQuote(cutoverPlistPath)}`,
    'log() { printf "[%s] %s\\n" "$(date "+%Y-%m-%d %H:%M:%S")" "$*"; }',
    'cleanup() {',
    '  rm -f "$CUTOVER_PLIST" "$CUTOVER_SCRIPT" 2>/dev/null || true',
    '  launchctl bootout "$CUTOVER_ID" >/dev/null 2>&1 || true',
    '}',
    'trap cleanup EXIT',
    `log "Scheduled detached macOS LaunchAgent ${action} for $SERVICE_ID (waiting ${delaySec}s)..."`,
    `sleep ${Math.max(0, Math.round(delaySec))}`,
  ]

  if (action === 'restart') {
    lines.push(
      'if launchctl print "$SERVICE_ID" >/dev/null 2>&1; then',
      '  log "Kickstarting $SERVICE_ID..."',
      '  if launchctl kickstart -k "$SERVICE_ID"; then',
      '    log "Restarted $SERVICE_ID cleanly."',
      '    exit 0',
      '  fi',
      '  log "Kickstart failed; falling back to bootout + bootstrap..."',
      'fi',
    )
  }

  lines.push(
    'if launchctl print "$SERVICE_ID" >/dev/null 2>&1; then',
    '  log "Booting out existing $SERVICE_ID..."',
    '  launchctl bootout "$SERVICE_ID" >/dev/null 2>&1 || true',
    '  for _ in $(seq 1 40); do',
    '    if ! launchctl print "$SERVICE_ID" >/dev/null 2>&1; then break; fi',
    '    sleep 0.25',
    '  done',
    'fi',
    'launchctl enable "$SERVICE_ID" >/dev/null 2>&1 || true',
    'BOOTED=0',
    'for delay in 0 0.3 0.6 1 1.5 2; do',
    '  if [ "$delay" != "0" ]; then sleep "$delay"; fi',
    '  if launchctl bootstrap "$DOMAIN" "$TARGET_PLIST" 2>&1 || launchctl print "$SERVICE_ID" >/dev/null 2>&1; then',
    '    BOOTED=1',
    '    break',
    '  fi',
    'done',
    'if [ "$BOOTED" -ne 1 ]; then',
    '  log "bootstrap retries exhausted; trying launchctl load -w..."',
    '  if launchctl load -w "$TARGET_PLIST" 2>&1 || launchctl print "$SERVICE_ID" >/dev/null 2>&1; then',
    '    BOOTED=1',
    '  fi',
    'fi',
    'if [ "$BOOTED" -ne 1 ]; then',
    '  log "ERROR: Failed to bootstrap $SERVICE_ID from $TARGET_PLIST"',
    '  exit 1',
    'fi',
    'launchctl kickstart -k "$SERVICE_ID" 2>&1 || true',
    'if launchctl print "$SERVICE_ID" >/dev/null 2>&1; then',
    '  log "Cutover complete: $SERVICE_ID is loaded and running."',
    '  exit 0',
    'fi',
    'log "ERROR: $SERVICE_ID is not loaded after cutover."',
    'exit 1',
    '',
  )

  return lines.join('\n')
}

function buildCutoverPlist(opts: { cutoverLabel: string; scriptPath: string; logPath: string }): string {
  return `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>${xmlEscape(opts.cutoverLabel)}</string>
  <key>ProgramArguments</key>
  <array>
    <string>/bin/bash</string>
    <string>${xmlEscape(opts.scriptPath)}</string>
  </array>
  <key>RunAtLoad</key>
  <true/>
  <key>KeepAlive</key>
  <false/>
  <key>StandardOutPath</key>
  <string>${xmlEscape(opts.logPath)}</string>
  <key>StandardErrorPath</key>
  <string>${xmlEscape(opts.logPath)}</string>
</dict>
</plist>
`
}

export async function scheduleDarwinLaunchAgentCutover(
  opts: DarwinLaunchAgentCommonOptions & { action: 'install' | 'restart' },
): Promise<DarwinCutoverResult> {
  const run = opts.runLaunchctl ?? defaultLaunchctlRunner
  const sleepMs = opts.sleepMs ?? defaultSleepMs
  const logDir = opts.logDir ?? path.join(os.homedir(), 'Library', 'Logs')
  const cutoverDir = opts.cutoverDir ?? path.join(defaultDataDir(), 'cutover')
  const cutoverLabel = `${opts.label}.cutover`
  const cutoverLogPath = path.join(logDir, `${cutoverLabel}.log`)
  const scriptPath = path.join(cutoverDir, `${cutoverLabel}.sh`)
  const cutoverPlistPath = path.join(cutoverDir, `${cutoverLabel}.plist`)
  const delaySec = opts.cutoverDelaySec ?? 2

  fs.mkdirSync(logDir, { recursive: true, mode: 0o755 })
  fs.mkdirSync(cutoverDir, { recursive: true, mode: 0o700 })

  const script = buildCutoverScript({
    action: opts.action,
    domain: opts.domain,
    label: opts.label,
    targetPlistPath: opts.plistPath,
    cutoverLabel,
    cutoverScriptPath: scriptPath,
    cutoverPlistPath,
    delaySec,
  })
  const plist = buildCutoverPlist({
    cutoverLabel,
    scriptPath,
    logPath: cutoverLogPath,
  })

  writeFileAtomic(scriptPath, script, 0o700)
  writeFileAtomic(cutoverPlistPath, plist, 0o644)

  // Clear any leftover transient cutover job before bootstrapping the new one.
  if (run(['print', `${opts.domain}/${cutoverLabel}`]).status === 0) {
    run(['bootout', `${opts.domain}/${cutoverLabel}`])
    await waitForServiceUnloaded({
      domain: opts.domain,
      label: cutoverLabel,
      run,
      sleepMs,
      timeoutMs: Math.min(opts.bootoutTimeoutMs ?? 3_000, 3_000),
      pollIntervalMs: opts.pollIntervalMs ?? 150,
    })
  }

  run(['enable', `${opts.domain}/${cutoverLabel}`])
  const boot = await bootstrapWithRetries({
    domain: opts.domain,
    label: cutoverLabel,
    plistPath: cutoverPlistPath,
    run,
    sleepMs,
    retryDelaysMs: opts.bootstrapRetryDelaysMs ?? [0, 200, 500, 1000],
  })

  if (!boot.ok) {
    try {
      fs.rmSync(cutoverPlistPath, { force: true })
      fs.rmSync(scriptPath, { force: true })
    } catch {
      // ignore
    }
    return {
      ok: false,
      mode: 'cutover',
      cutoverLabel,
      cutoverLogPath,
      scriptPath,
      plistPath: cutoverPlistPath,
      error: `Failed to schedule detached cutover LaunchAgent ${cutoverLabel}: ${boot.lastError}`,
    }
  }

  return {
    ok: true,
    mode: 'cutover',
    cutoverLabel,
    cutoverLogPath,
    scriptPath,
    plistPath: cutoverPlistPath,
  }
}

/**
 * Safely installs and starts a macOS LaunchAgent:
 * - Atomically writes the plist
 * - If invoked from inside the target LaunchAgent process tree (e.g., an agent session hosted by Hub),
 *   delegates cutover to an independent transient LaunchAgent so `bootout` does not terminate the installer
 *   before `bootstrap` completes
 * - Otherwise runs `bootout`, waits for launchd teardown to complete, retries `bootstrap` across transient
 *   macOS EIO (error 5) races, verifies `kickstart` + `launchctl print`, and never reports false success.
 */
export async function installDarwinLaunchAgent(
  opts: InstallDarwinLaunchAgentOptions,
): Promise<DarwinLaunchAgentActionResult> {
  const run = opts.runLaunchctl ?? defaultLaunchctlRunner
  const sleepMs = opts.sleepMs ?? defaultSleepMs
  const logDir = opts.logDir ?? path.join(os.homedir(), 'Library', 'Logs')
  const bootoutTimeoutMs = opts.bootoutTimeoutMs ?? 8_000
  const pollIntervalMs = opts.pollIntervalMs ?? 200
  const bootstrapRetryDelaysMs = opts.bootstrapRetryDelaysMs ?? [0, 250, 500, 800, 1200, 1800]

  fs.mkdirSync(path.dirname(opts.plistPath), { recursive: true, mode: 0o755 })
  fs.mkdirSync(logDir, { recursive: true, mode: 0o755 })
  writeFileAtomic(opts.plistPath, opts.plistContent, 0o644)

  const insideSelf =
    opts.isInsideSelf ??
    isInsideDarwinLaunchAgent({
      domain: opts.domain,
      label: opts.label,
      runLaunchctl: run,
      selfPid: opts.selfPid,
      getParentPid: opts.getParentPid,
    }).inside

  if (insideSelf && !opts.forceDirect) {
    return scheduleDarwinLaunchAgentCutover({ ...opts, action: 'install' })
  }

  const serviceId = `${opts.domain}/${opts.label}`
  if (run(['print', serviceId]).status === 0) {
    run(['bootout', serviceId])
    await waitForServiceUnloaded({
      domain: opts.domain,
      label: opts.label,
      run,
      sleepMs,
      timeoutMs: bootoutTimeoutMs,
      pollIntervalMs,
    })
  }

  // Best-effort clear any prior disabled override before bootstrapping.
  run(['enable', serviceId])

  const boot = await bootstrapWithRetries({
    domain: opts.domain,
    label: opts.label,
    plistPath: opts.plistPath,
    run,
    sleepMs,
    retryDelaysMs: bootstrapRetryDelaysMs,
  })

  let loaded = boot.ok
  let lastError = boot.lastError

  if (!loaded) {
    const loadRes = run(['load', '-w', opts.plistPath])
    if (loadRes.status === 0 || run(['print', serviceId]).status === 0) {
      loaded = true
    } else {
      const loadErr = formatLaunchctlError(loadRes)
      lastError = lastError ? `bootstrap: ${lastError}; load -w: ${loadErr}` : loadErr
    }
  }

  if (!loaded) {
    return {
      ok: false,
      mode: 'direct',
      bootstrapAttempts: boot.attempts,
      error: `Failed to load macOS LaunchAgent ${opts.label} (${serviceId}): ${lastError}`,
    }
  }

  let kick = run(['kickstart', '-k', serviceId])
  if (kick.status !== 0) {
    await sleepMs(300)
    kick = run(['kickstart', '-k', serviceId])
  }

  const finalPrint = run(['print', serviceId])
  if (finalPrint.status !== 0) {
    return {
      ok: false,
      mode: 'direct',
      bootstrapAttempts: boot.attempts,
      error: `LaunchAgent ${opts.label} is not loaded in ${opts.domain} after installation (${formatLaunchctlError(finalPrint)}).`,
    }
  }
  if (kick.status !== 0) {
    return {
      ok: false,
      mode: 'direct',
      bootstrapAttempts: boot.attempts,
      error: `Failed to start macOS LaunchAgent ${opts.label}: ${formatLaunchctlError(kick)}`,
    }
  }

  return {
    ok: true,
    mode: 'direct',
    pid: parseLaunchctlServicePid(finalPrint.stdout),
    bootstrapAttempts: boot.attempts,
  }
}

/**
 * Safely starts or restarts a macOS LaunchAgent:
 * - If invoked from inside the target LaunchAgent process tree, delegates via an independent
 *   transient cutover job so the active session isn't terminated mid-command.
 * - If the service was previously unloaded (e.g. after a failed bootout) but the plist exists on disk,
 *   automatically bootstraps it before kickstarting instead of failing with "Could not find service".
 */
export async function restartDarwinLaunchAgent(
  opts: DarwinLaunchAgentCommonOptions,
): Promise<DarwinLaunchAgentActionResult> {
  const run = opts.runLaunchctl ?? defaultLaunchctlRunner
  const sleepMs = opts.sleepMs ?? defaultSleepMs
  const bootstrapRetryDelaysMs = opts.bootstrapRetryDelaysMs ?? [0, 250, 500, 800, 1200]
  const serviceId = `${opts.domain}/${opts.label}`

  const insideSelf =
    opts.isInsideSelf ??
    isInsideDarwinLaunchAgent({
      domain: opts.domain,
      label: opts.label,
      runLaunchctl: run,
      selfPid: opts.selfPid,
      getParentPid: opts.getParentPid,
    }).inside

  if (insideSelf && !opts.forceDirect) {
    return scheduleDarwinLaunchAgentCutover({ ...opts, action: 'restart' })
  }

  let bootstrapAttempts = 0
  if (run(['print', serviceId]).status !== 0) {
    if (!fs.existsSync(opts.plistPath)) {
      return {
        ok: false,
        mode: 'direct',
        bootstrapAttempts: 0,
        error: `LaunchAgent ${opts.label} is not loaded and plist was not found at ${opts.plistPath}. Run 'lework service install' first.`,
      }
    }
    run(['enable', serviceId])
    const boot = await bootstrapWithRetries({
      domain: opts.domain,
      label: opts.label,
      plistPath: opts.plistPath,
      run,
      sleepMs,
      retryDelaysMs: bootstrapRetryDelaysMs,
    })
    bootstrapAttempts = boot.attempts
    if (!boot.ok) {
      const loadRes = run(['load', '-w', opts.plistPath])
      if (loadRes.status !== 0 && run(['print', serviceId]).status !== 0) {
        return {
          ok: false,
          mode: 'direct',
          bootstrapAttempts,
          error: `Failed to load macOS LaunchAgent ${opts.label}: bootstrap: ${boot.lastError}; load -w: ${formatLaunchctlError(loadRes)}`,
        }
      }
    }
  }

  let kick = run(['kickstart', '-k', serviceId])
  if (kick.status !== 0) {
    await sleepMs(300)
    kick = run(['kickstart', '-k', serviceId])
  }

  const finalPrint = run(['print', serviceId])
  if (kick.status !== 0 || finalPrint.status !== 0) {
    return {
      ok: false,
      mode: 'direct',
      bootstrapAttempts,
      error: `Failed to restart macOS LaunchAgent ${opts.label}: ${formatLaunchctlError(kick.status !== 0 ? kick : finalPrint)}`,
    }
  }

  return {
    ok: true,
    mode: 'direct',
    pid: parseLaunchctlServicePid(finalPrint.stdout),
    bootstrapAttempts,
  }
}
