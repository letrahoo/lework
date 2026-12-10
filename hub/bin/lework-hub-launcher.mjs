#!/usr/bin/env node
/**
 * Lework Managed Hub Runtime Supervisor (`lework-hub-launcher.mjs`)
 *
 * Zero-dependency Node.js (>= 22) supervisor for zero-source-code Hub deployments:
 *   - Runs `~/.lework/runtime/current/hub/dist/cli.js serve ...`
 *   - Sets `LEWORK_HUB_SUPERVISED=1` & `LEWORK_RUNTIME_DIR`
 *   - Handles exit code 75 (EXIT_CODE_APPLY_UPDATE): atomically flips `current`/`previous`
 *     symlinks, boots the new release, verifies `/healthz` (HTTP 200 + matching version),
 *     and automatically rolls back to the previous release if the new build crashes or fails
 *     readiness checks.
 *   - Recovers interrupted upgrade transactions across sudden reboots / SIGKILLs.
 */
import { spawn } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'

export const EXIT_CODE_APPLY_UPDATE = 75
const DEFAULT_HEALTH_TIMEOUT_MS = 25_000
const DEFAULT_HEALTH_POLL_MS = 350
const MAX_RETAINED_RELEASES = 3

function log(msg, warn = false) {
  const line = `${new Date().toISOString()} [lework-supervisor] ${msg}`
  if (warn) {
    console.warn(line)
  } else {
    console.log(line)
  }
}

function defaultDataDir() {
  return process.env.LEWORK_HOME?.trim() || path.join(os.homedir(), '.lework')
}

function resolveRuntimeDir() {
  const explicit = process.env.LEWORK_RUNTIME_DIR?.trim()
  if (explicit) return path.resolve(explicit)
  return path.join(defaultDataDir(), 'runtime')
}

function stripV(v) {
  return String(v ?? '').trim().replace(/^v/i, '')
}

function isInsideDir(parentDir, candidate) {
  const rel = path.relative(path.resolve(parentDir), path.resolve(candidate))
  return rel !== '' && !rel.startsWith('..') && !path.isAbsolute(rel)
}

function readJsonSafe(filePath) {
  try {
    const raw = fs.readFileSync(filePath, 'utf8')
    const parsed = JSON.parse(raw)
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : null
  } catch {
    return null
  }
}

function writeJsonAtomic(filePath, data) {
  const dir = path.dirname(filePath)
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
  const tmp = path.join(dir, `.${path.basename(filePath)}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`)
  fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { mode: 0o600 })
  fs.renameSync(tmp, filePath)
}

function atomicSymlink(targetPath, linkPath) {
  const dir = path.dirname(linkPath)
  fs.mkdirSync(dir, { recursive: true, mode: 0o755 })
  const tmp = path.join(dir, `.${path.basename(linkPath)}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`)
  try {
    fs.symlinkSync(targetPath, tmp)
    fs.renameSync(tmp, linkPath)
  } catch (err) {
    try {
      fs.rmSync(tmp, { force: true })
    } catch {
      // ignore
    }
    throw err
  }
}

function resolveCurrentReleaseDir(runtimeDir) {
  const currentLink = path.join(runtimeDir, 'current')
  try {
    return fs.realpathSync(currentLink)
  } catch {
    return null
  }
}

function resolveReleaseEntry(releaseDir) {
  const distCli = path.join(releaseDir, 'hub', 'dist', 'cli.js')
  if (fs.existsSync(distCli)) {
    return { cmd: process.execPath, prefixArgs: [distCli] }
  }
  const binHub = path.join(releaseDir, 'hub', 'bin', 'hub.js')
  if (fs.existsSync(binHub)) {
    return { cmd: process.execPath, prefixArgs: [binHub] }
  }
  throw new Error(`No runnable Hub entrypoint found in ${releaseDir}`)
}

function resolveHealthPort(cliArgs, transactionPort) {
  if (Number.isInteger(transactionPort) && transactionPort > 0 && transactionPort < 65536) {
    return transactionPort
  }
  const idx = cliArgs.indexOf('--port')
  if (idx >= 0 && cliArgs[idx + 1]) {
    const parsed = Number(cliArgs[idx + 1])
    if (Number.isInteger(parsed) && parsed > 0 && parsed < 65536) return parsed
  }
  const cfg = readJsonSafe(path.join(defaultDataDir(), 'config.json'))
  if (cfg && Number.isInteger(cfg.port) && cfg.port > 0 && cfg.port < 65536) {
    return cfg.port
  }
  return 64450
}

function probeHealthOnce(port, timeoutMs = 2_000) {
  return new Promise(resolve => {
    const req = https.request(
      {
        host: '127.0.0.1',
        port,
        method: 'GET',
        path: '/healthz',
        rejectUnauthorized: false,
        timeout: timeoutMs,
        agent: false,
      },
      res => {
        let buf = ''
        res.setEncoding('utf8')
        res.on('data', chunk => {
          if (buf.length < 32_768) buf += chunk
        })
        res.on('end', () => {
          if (res.statusCode !== 200) {
            resolve({ healthy: false, statusCode: res.statusCode ?? 0 })
            return
          }
          try {
            const parsed = JSON.parse(buf)
            resolve({
              healthy: parsed?.ok === true,
              statusCode: 200,
              version: typeof parsed?.hub?.version === 'string' ? parsed.hub.version : typeof parsed?.version === 'string' ? parsed.version : undefined,
            })
          } catch {
            resolve({ healthy: false, statusCode: 200 })
          }
        })
      },
    )
    req.on('error', () => resolve({ healthy: false, statusCode: 0 }))
    req.on('timeout', () => {
      req.destroy()
      resolve({ healthy: false, statusCode: 0 })
    })
    req.end()
  })
}

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms))
}

async function waitForHealth({ port, expectedVersion, timeoutMs, pollMs, childState }) {
  const deadline = Date.now() + timeoutMs
  const targetVer = stripV(expectedVersion)
  while (Date.now() < deadline) {
    if (childState.exited) {
      return {
        ok: false,
        reason: `新版本进程提前退出（code=${childState.code ?? 'null'}, signal=${childState.signal ?? 'none'}）`,
      }
    }
    const res = await probeHealthOnce(port, Math.min(2_000, Math.max(500, deadline - Date.now())))
    if (res.healthy) {
      if (!targetVer || !res.version || stripV(res.version) === targetVer) {
        return { ok: true, version: res.version }
      }
    }
    await sleep(pollMs)
  }
  return { ok: false, reason: `等待新版本健康检查超时（${Math.round(timeoutMs / 1000)} 秒）` }
}

function updateManagedStatus(stateDir, patch) {
  const statusFile = path.join(stateDir, 'status.json')
  const prev = readJsonSafe(statusFile) ?? {}
  const next = { ...prev, ...patch }
  for (const [k, v] of Object.entries(next)) {
    if (v === undefined) delete next[k]
  }
  writeJsonAtomic(statusFile, next)
}

function refreshLauncherCopyIfBundled(runtimeDir, releaseDir) {
  const bundledLauncher = path.join(releaseDir, 'bin', 'lework-hub-launcher.mjs')
  if (!fs.existsSync(bundledLauncher)) return
  const target = path.join(runtimeDir, 'bin', 'lework-hub-launcher.mjs')
  try {
    fs.mkdirSync(path.dirname(target), { recursive: true, mode: 0o755 })
    const tmp = `${target}.${process.pid}.tmp`
    fs.copyFileSync(bundledLauncher, tmp)
    fs.chmodSync(tmp, 0o755)
    fs.renameSync(tmp, target)
  } catch (err) {
    log(`Warning: failed to refresh supervisor launcher script: ${err instanceof Error ? err.message : String(err)}`, true)
  }
}

function refreshGlobalCliLinks(runtimeDir) {
  if (process.env.LEWORK_SKIP_CLI_LINK === '1') return
  const currentLauncher = path.join(runtimeDir, 'current', 'hub', 'bin', 'hub.js')
  if (!fs.existsSync(currentLauncher)) return
  const binDirs = [path.join(os.homedir(), '.local', 'bin')]
  for (const binDir of binDirs) {
    try {
      fs.mkdirSync(binDir, { recursive: true, mode: 0o755 })
      for (const name of ['lework', 'hub']) {
        const linkPath = path.join(binDir, name)
        try {
          const st = fs.lstatSync(linkPath)
          if (!st.isSymbolicLink()) continue
          const curTarget = fs.readlinkSync(linkPath)
          if (!curTarget.includes('hub/bin/hub.js') && !curTarget.includes('lework')) continue
          atomicSymlink(currentLauncher, linkPath)
        } catch (err) {
          if (err && err.code === 'ENOENT') {
            atomicSymlink(currentLauncher, linkPath)
          }
        }
      }
    } catch {
      // non-fatal
    }
  }
}

function pruneOldReleases(runtimeDir, keepCount = MAX_RETAINED_RELEASES) {
  const releasesDir = path.join(runtimeDir, 'releases')
  if (!fs.existsSync(releasesDir)) return
  const protectedRealPaths = new Set()
  for (const name of ['current', 'previous']) {
    try {
      protectedRealPaths.add(fs.realpathSync(path.join(runtimeDir, name)))
    } catch {
      // ignore
    }
  }
  let entries
  try {
    entries = fs.readdirSync(releasesDir, { withFileTypes: true })
  } catch {
    return
  }
  const dirs = []
  for (const entry of entries) {
    if (!entry.isDirectory() || entry.name.startsWith('.')) continue
    const full = path.join(releasesDir, entry.name)
    let real = full
    try {
      real = fs.realpathSync(full)
    } catch {
      // ignore
    }
    let mtimeMs = 0
    try {
      mtimeMs = fs.statSync(full).mtimeMs
    } catch {
      // ignore
    }
    dirs.push({ full, real, mtimeMs })
  }
  dirs.sort((a, b) => b.mtimeMs - a.mtimeMs)
  for (let i = keepCount; i < dirs.length; i++) {
    const item = dirs[i]
    if (protectedRealPaths.has(item.real)) continue
    try {
      fs.rmSync(item.full, { recursive: true, force: true })
      log(`Pruned old release directory ${path.basename(item.full)}`)
    } catch {
      // ignore
    }
  }
}

async function terminateChild(child, graceMs = 5_000) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return
  try {
    child.kill('SIGTERM')
  } catch {
    return
  }
  const exited = await Promise.race([
    new Promise(resolve => child.once('exit', () => resolve(true))),
    sleep(graceMs).then(() => false),
  ])
  if (!exited && child.exitCode === null) {
    try {
      child.kill('SIGKILL')
    } catch {
      // ignore
    }
    await Promise.race([
      new Promise(resolve => child.once('exit', () => resolve(true))),
      sleep(1_500),
    ])
  }
}

function spawnHubRelease(releaseDir, runtimeDir, cliArgs) {
  const { cmd, prefixArgs } = resolveReleaseEntry(releaseDir)
  const childState = { exited: false, code: null, signal: null }
  const child = spawn(cmd, [...prefixArgs, ...cliArgs], {
    cwd: releaseDir,
    stdio: 'inherit',
    env: {
      ...process.env,
      LEWORK_HUB_SUPERVISED: '1',
      LEWORK_RUNTIME_DIR: runtimeDir,
    },
  })
  const exitPromise = new Promise(resolve => {
    child.once('exit', (code, signal) => {
      childState.exited = true
      childState.code = code
      childState.signal = signal
      resolve({ code, signal })
    })
    child.once('error', err => {
      log(`Child spawn error: ${err.message}`, true)
      childState.exited = true
      childState.code = 1
      resolve({ code: 1, signal: null })
    })
  })
  return { child, childState, exitPromise }
}

async function runSupervisedServe(runtimeDir, cliArgs) {
  const releasesDir = path.join(runtimeDir, 'releases')
  const stateDir = path.join(runtimeDir, 'state')
  const currentLink = path.join(runtimeDir, 'current')
  const previousLink = path.join(runtimeDir, 'previous')
  const transactionFile = path.join(stateDir, 'transaction.json')

  const healthTimeoutMs = Math.max(
    1_000,
    Number(process.env.LEWORK_HUB_HEALTH_TIMEOUT_MS) || DEFAULT_HEALTH_TIMEOUT_MS,
  )
  const healthPollMs = Math.max(
    50,
    Number(process.env.LEWORK_HUB_HEALTH_POLL_MS) || DEFAULT_HEALTH_POLL_MS,
  )

  let activeChild = null
  let shuttingDown = false

  const handleShutdownSignal = sig => {
    if (shuttingDown) return
    shuttingDown = true
    log(`Received ${sig}; stopping Hub child process...`)
    void terminateChild(activeChild, 8_000).then(() => {
      process.exit(0)
    })
  }
  process.on('SIGTERM', () => handleShutdownSignal('SIGTERM'))
  process.on('SIGINT', () => handleShutdownSignal('SIGINT'))
  process.on('SIGHUP', () => handleShutdownSignal('SIGHUP'))

  async function applyPendingTransaction(tx) {
    const toTarget = typeof tx.toTarget === 'string' ? path.resolve(tx.toTarget) : ''
    const fromTarget = typeof tx.fromTarget === 'string' && tx.fromTarget ? path.resolve(tx.fromTarget) : ''
    const toVersion = stripV(tx.toVersion) || 'unknown'
    const fromVersion = stripV(tx.fromVersion) || 'unknown'

    if (!toTarget || !isInsideDir(releasesDir, toTarget) || !fs.existsSync(toTarget)) {
      log(`Invalid upgrade transaction target (${toTarget}); clearing transaction`, true)
      fs.rmSync(transactionFile, { force: true })
      updateManagedStatus(stateDir, {
        phase: 'failed',
        error: '升级目标目录无效或已丢失，已取消本次切换。',
        message: '升级失败',
      })
      return null
    }

    if (fromTarget && isInsideDir(releasesDir, fromTarget) && fs.existsSync(fromTarget) && fromTarget !== toTarget) {
      atomicSymlink(fromTarget, previousLink)
    }
    atomicSymlink(toTarget, currentLink)
    refreshLauncherCopyIfBundled(runtimeDir, toTarget)
    refreshGlobalCliLinks(runtimeDir)

    log(`Switched current -> ${path.basename(toTarget)} (v${fromVersion} -> v${toVersion}); booting and verifying /healthz...`)
    const spawned = spawnHubRelease(toTarget, runtimeDir, cliArgs)
    activeChild = spawned.child

    const healthPort = resolveHealthPort(cliArgs, tx.port)
    const health = await waitForHealth({
      port: healthPort,
      expectedVersion: toVersion,
      timeoutMs: healthTimeoutMs,
      pollMs: healthPollMs,
      childState: spawned.childState,
    })

    if (shuttingDown) {
      return spawned
    }

    if (health.ok) {
      log(`Upgrade verified healthy: v${toVersion}`)
      updateManagedStatus(stateDir, {
        phase: 'up_to_date',
        previousVersion: fromVersion,
        latestVersion: toVersion,
        latestTag: `v${toVersion}`,
        lastUpdatedAt: Date.now(),
        message: `已成功升级至 v${toVersion}`,
        error: undefined,
      })
      fs.rmSync(transactionFile, { force: true })
      pruneOldReleases(runtimeDir)
      return spawned
    }

    log(`Upgrade health check FAILED for v${toVersion}: ${health.reason}; rolling back to v${fromVersion}`, true)
    await terminateChild(spawned.child, 3_000)
    activeChild = null

    if (fromTarget && isInsideDir(releasesDir, fromTarget) && fs.existsSync(fromTarget)) {
      atomicSymlink(fromTarget, currentLink)
      refreshGlobalCliLinks(runtimeDir)
      updateManagedStatus(stateDir, {
        phase: 'rolled_back',
        previousVersion: fromVersion,
        latestVersion: toVersion,
        latestTag: `v${toVersion}`,
        lastUpdatedAt: Date.now(),
        message: `新版本启动失败，已自动回滚至 v${fromVersion}`,
        error: `新版本 v${toVersion} 启动未通过健康检查（${health.reason}），已自动回滚至 v${fromVersion}。`,
      })
      fs.rmSync(transactionFile, { force: true })
      const rolledBack = spawnHubRelease(fromTarget, runtimeDir, cliArgs)
      activeChild = rolledBack.child
      return rolledBack
    }

    updateManagedStatus(stateDir, {
      phase: 'failed',
      error: `新版本 v${toVersion} 启动失败（${health.reason}），且未找到可回滚的上一版本。`,
      message: '升级失败',
    })
    fs.rmSync(transactionFile, { force: true })
    return null
  }

  // Cold-boot crash recovery: if a previous switch was interrupted before commit, verify/recover it now.
  let running = null
  const pendingAtBoot = readJsonSafe(transactionFile)
  if (pendingAtBoot) {
    log('Detected unfinished upgrade transaction on startup; resuming verification/recovery...')
    running = await applyPendingTransaction(pendingAtBoot)
  }

  while (!shuttingDown) {
    if (!running) {
      const currentDir = resolveCurrentReleaseDir(runtimeDir)
      if (!currentDir || !fs.existsSync(currentDir)) {
        log(`No active Hub runtime found at ${currentLink}. Run install-hub-runtime.sh or 'lework runtime install'.`, true)
        process.exit(1)
      }
      running = spawnHubRelease(currentDir, runtimeDir, cliArgs)
      activeChild = running.child
    }

    const { code, signal } = await running.exitPromise
    activeChild = null
    running = null

    if (shuttingDown) {
      process.exit(0)
    }

    if (code === EXIT_CODE_APPLY_UPDATE) {
      const tx = readJsonSafe(transactionFile)
      if (tx) {
        running = await applyPendingTransaction(tx)
        continue
      }
      log('Hub exited with upgrade code 75, but no transaction.json was found; restarting current release.', true)
      continue
    }

    if (signal) {
      log(`Hub exited due to signal ${signal}`)
      process.exit(1)
    }
    process.exit(code ?? 0)
  }
}

async function main() {
  const runtimeDir = resolveRuntimeDir()
  const rawArgs = process.argv.slice(2)
  const sub = rawArgs[0]

  // Only `serve` (or empty args defaulting to `serve`) enters the long-lived supervision loop.
  if (!sub || sub === 'serve' || sub.startsWith('-')) {
    const serveArgs = !sub || sub.startsWith('-') ? ['serve', ...rawArgs] : rawArgs
    await runSupervisedServe(runtimeDir, serveArgs)
    return
  }

  const currentDir = resolveCurrentReleaseDir(runtimeDir)
  if (!currentDir || !fs.existsSync(currentDir)) {
    console.error(`[lework] Managed Hub runtime not installed at ${path.join(runtimeDir, 'current')}`)
    process.exit(1)
  }
  const { cmd, prefixArgs } = resolveReleaseEntry(currentDir)
  const child = spawn(cmd, [...prefixArgs, ...rawArgs], {
    cwd: currentDir,
    stdio: 'inherit',
    env: {
      ...process.env,
      LEWORK_RUNTIME_DIR: runtimeDir,
    },
  })
  child.on('exit', (code, signal) => {
    if (signal) {
      process.kill(process.pid, signal)
      return
    }
    process.exit(code ?? 0)
  })
}

void main()
