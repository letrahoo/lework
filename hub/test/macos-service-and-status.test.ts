import { spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { probeLocalHubStatus } from '../src/cli-status.ts'
import { ensureUserCliLinks } from '../src/platform/index.ts'
import {
  installDarwinLaunchAgent,
  isInsideDarwinLaunchAgent,
  isProcessDescendantOf,
  parseLaunchctlServicePid,
  restartDarwinLaunchAgent,
  type LaunchctlResult,
} from '../src/platform/launchd.ts'
import { loadOrCreateHubTls } from '../src/security/tls.ts'

describe('macOS LaunchAgent install/restart lifecycle (launchd.ts)', () => {
  let tmpDir: string

  beforeEach(() => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-launchd-test-'))
  })

  afterEach(() => {
    fs.rmSync(tmpDir, { recursive: true, force: true })
  })

  it('parses service PID from launchctl print output and detects ancestor lineage', () => {
    const sample = `gui/501/dev.lework.hub-slave = {\n\tstate = running\n\tpid = 72285\n\tlast exit code = 0\n}\n`
    expect(parseLaunchctlServicePid(sample)).toBe(72285)
    expect(parseLaunchctlServicePid('state = not running')).toBeNull()

    const parentMap = new Map<number, number>([
      [9000, 8000],
      [8000, 72285],
      [72285, 1],
    ])
    const getParentPid = (pid: number) => parentMap.get(pid) ?? null
    expect(isProcessDescendantOf(72285, { selfPid: 9000, getParentPid })).toBe(true)
    expect(isProcessDescendantOf(72285, { selfPid: 72285, getParentPid })).toBe(true)
    expect(isProcessDescendantOf(99999, { selfPid: 9000, getParentPid })).toBe(false)

    const insideRes = isInsideDarwinLaunchAgent({
      domain: 'gui/501',
      label: 'dev.lework.hub-slave',
      selfPid: 9000,
      getParentPid,
      runLaunchctl: () => ({ status: 0, stdout: sample, stderr: '' }),
    })
    expect(insideRes).toEqual({ inside: true, servicePid: 72285 })
  })

  it('waits for bootout teardown and retries transient EIO (error 5) on bootstrap before kickstarting', async () => {
    const plistPath = path.join(tmpDir, 'LaunchAgents', 'dev.lework.hub-slave.plist')
    const logDir = path.join(tmpDir, 'Logs')
    const calls: string[] = []
    let unloadedChecks = 0
    let bootstrapAttempts = 0
    let loaded = true

    const runLaunchctl = (args: string[]): LaunchctlResult => {
      calls.push(args.join(' '))
      const cmd = args[0]
      if (cmd === 'print') {
        if (!loaded) return { status: 113, stdout: '', stderr: 'Could not find service' }
        if (calls.some(c => c.startsWith('bootout ')) && bootstrapAttempts === 0) {
          unloadedChecks++
          if (unloadedChecks < 2) {
            return { status: 0, stdout: '\tstate = running\n\tpid = 14398\n', stderr: '' }
          }
          loaded = false
          return { status: 113, stdout: '', stderr: 'Could not find service' }
        }
        return { status: 0, stdout: '\tstate = running\n\tpid = 72285\n', stderr: '' }
      }
      if (cmd === 'bootout') {
        return { status: 0, stdout: '', stderr: '' }
      }
      if (cmd === 'enable') {
        return { status: 0, stdout: '', stderr: '' }
      }
      if (cmd === 'bootstrap') {
        bootstrapAttempts++
        if (bootstrapAttempts <= 2) {
          return { status: 5, stdout: '', stderr: 'Bootstrap failed: 5: Input/output error' }
        }
        loaded = true
        return { status: 0, stdout: '', stderr: '' }
      }
      if (cmd === 'kickstart') {
        return { status: 0, stdout: '', stderr: '' }
      }
      return { status: 1, stdout: '', stderr: 'unexpected' }
    }

    const slept: number[] = []
    const res = await installDarwinLaunchAgent({
      domain: 'gui/501',
      label: 'dev.lework.hub-slave',
      plistPath,
      plistContent: '<plist>v2</plist>',
      logDir,
      isInsideSelf: false,
      runLaunchctl,
      sleepMs: async ms => {
        slept.push(ms)
      },
      pollIntervalMs: 10,
      bootoutTimeoutMs: 500,
      bootstrapRetryDelaysMs: [0, 50, 100, 200],
    })

    expect(res).toEqual({
      ok: true,
      mode: 'direct',
      pid: 72285,
      bootstrapAttempts: 3,
    })
    expect(fs.readFileSync(plistPath, 'utf8')).toBe('<plist>v2</plist>')
    expect(calls.filter(c => c.startsWith('bootstrap ')).length).toBe(3)
    expect(calls.some(c => c.startsWith('kickstart -k gui/501/dev.lework.hub-slave'))).toBe(true)
    expect(slept).toEqual([10, 50, 100])
  })

  it('returns ok=false with diagnostic error instead of false success when bootstrap and load -w both fail with EIO', async () => {
    const plistPath = path.join(tmpDir, 'LaunchAgents', 'dev.lework.hub-slave.plist')
    const logDir = path.join(tmpDir, 'Logs')
    let bootedOut = false

    const runLaunchctl = (args: string[]): LaunchctlResult => {
      const cmd = args[0]
      if (cmd === 'print') {
        return bootedOut
          ? { status: 113, stdout: '', stderr: 'Could not find service' }
          : { status: 0, stdout: '\tpid = 14398\n', stderr: '' }
      }
      if (cmd === 'bootout') {
        bootedOut = true
        return { status: 0, stdout: '', stderr: '' }
      }
      if (cmd === 'enable') return { status: 0, stdout: '', stderr: '' }
      if (cmd === 'bootstrap') {
        return { status: 5, stdout: '', stderr: 'Bootstrap failed: 5: Input/output error' }
      }
      if (cmd === 'load') {
        return { status: 5, stdout: '', stderr: 'Load failed: 5: Input/output error' }
      }
      return { status: 1, stdout: '', stderr: 'should not reach kickstart' }
    }

    const res = await installDarwinLaunchAgent({
      domain: 'gui/501',
      label: 'dev.lework.hub-slave',
      plistPath,
      plistContent: '<plist>v2</plist>',
      logDir,
      isInsideSelf: false,
      runLaunchctl,
      sleepMs: async () => {},
      bootstrapRetryDelaysMs: [0, 10],
    })

    expect(res.ok).toBe(false)
    expect(res.mode).toBe('direct')
    expect(res.error).toContain('Bootstrap failed: 5: Input/output error')
    expect(res.error).toContain('Load failed: 5: Input/output error')
  })

  it('schedules an independent transient cutover LaunchAgent when invoked from inside the target LaunchAgent', async () => {
    const plistPath = path.join(tmpDir, 'LaunchAgents', 'dev.lework.hub-slave.plist')
    const logDir = path.join(tmpDir, 'Logs')
    const cutoverDir = path.join(tmpDir, 'cutover')
    const calls: string[] = []

    const runLaunchctl = (args: string[]): LaunchctlResult => {
      calls.push(args.join(' '))
      if (args[0] === 'print' && args[1] === 'gui/501/dev.lework.hub-slave') {
        return { status: 0, stdout: '\tstate = running\n\tpid = 14398\n', stderr: '' }
      }
      if (args[0] === 'print' && args[1] === 'gui/501/dev.lework.hub-slave.cutover') {
        return { status: 113, stdout: '', stderr: 'not loaded' }
      }
      if (args[0] === 'enable' || args[0] === 'bootstrap') {
        return { status: 0, stdout: '', stderr: '' }
      }
      return { status: 1, stdout: '', stderr: `unexpected: ${args.join(' ')}` }
    }

    const res = await installDarwinLaunchAgent({
      domain: 'gui/501',
      label: 'dev.lework.hub-slave',
      plistPath,
      plistContent: '<plist>managed</plist>',
      logDir,
      cutoverDir,
      selfPid: 25936,
      getParentPid: pid => (pid === 25936 ? 14404 : pid === 14404 ? 14398 : 1),
      runLaunchctl,
      sleepMs: async () => {},
    })

    expect(res.ok).toBe(true)
    expect(res.mode).toBe('cutover')
    if (res.mode === 'cutover') {
      expect(res.cutoverLabel).toBe('dev.lework.hub-slave.cutover')
      expect(fs.existsSync(res.scriptPath)).toBe(true)
      expect(fs.existsSync(res.plistPath)).toBe(true)
      const scriptText = fs.readFileSync(res.scriptPath, 'utf8')
      expect(scriptText).toContain('launchctl bootout "$SERVICE_ID"')
      expect(scriptText).toContain('launchctl bootstrap "$DOMAIN" "$TARGET_PLIST"')
      expect(scriptText).toContain('trap cleanup EXIT')
      const syntax = spawnSync('bash', ['-n', res.scriptPath], { encoding: 'utf8' })
      expect(syntax.status).toBe(0)
    }
    // Target service was NOT directly booted out from inside itself.
    expect(calls.some(c => c === 'bootout gui/501/dev.lework.hub-slave')).toBe(false)
    expect(calls.some(c => c.startsWith('bootstrap gui/501 ') && c.endsWith('.cutover.plist'))).toBe(true)
  })

  it('auto-bootstraps an unloaded LaunchAgent during restart when plist exists on disk', async () => {
    const plistPath = path.join(tmpDir, 'LaunchAgents', 'dev.lework.hub-slave.plist')
    fs.mkdirSync(path.dirname(plistPath), { recursive: true })
    fs.writeFileSync(plistPath, '<plist/>', 'utf8')

    let loaded = false
    const calls: string[] = []
    const runLaunchctl = (args: string[]): LaunchctlResult => {
      calls.push(args.join(' '))
      if (args[0] === 'print') {
        return loaded
          ? { status: 0, stdout: '\tstate = running\n\tpid = 81234\n', stderr: '' }
          : { status: 113, stdout: '', stderr: 'Could not find service' }
      }
      if (args[0] === 'enable') return { status: 0, stdout: '', stderr: '' }
      if (args[0] === 'bootstrap') {
        loaded = true
        return { status: 0, stdout: '', stderr: '' }
      }
      if (args[0] === 'kickstart') return { status: 0, stdout: '', stderr: '' }
      return { status: 1, stdout: '', stderr: 'unexpected' }
    }

    const res = await restartDarwinLaunchAgent({
      domain: 'gui/501',
      label: 'dev.lework.hub-slave',
      plistPath,
      isInsideSelf: false,
      runLaunchctl,
      sleepMs: async () => {},
    })

    expect(res).toEqual({
      ok: true,
      mode: 'direct',
      pid: 81234,
      bootstrapAttempts: 1,
    })
    expect(calls).toContain(`bootstrap gui/501 ${plistPath}`)
    expect(calls).toContain('kickstart -k gui/501/dev.lework.hub-slave')
  })

  it('keeps ~/.local/bin/lework pinned to runtime/current symlink instead of a versioned release dir', () => {
    const runtimeDir = path.join(tmpDir, 'runtime')
    const relDir = path.join(runtimeDir, 'releases', 'v0.10.12')
    const binDir = path.join(tmpDir, 'bin')
    fs.mkdirSync(path.join(relDir, 'hub', 'bin'), { recursive: true })
    fs.writeFileSync(path.join(relDir, 'hub', 'bin', 'hub.js'), '#!/usr/bin/env node\n', { mode: 0o755 })
    fs.symlinkSync(relDir, path.join(runtimeDir, 'current'))

    const linked = ensureUserCliLinks(runtimeDir, binDir)
    expect(linked).toContain(path.join(binDir, 'lework'))
    expect(fs.readlinkSync(path.join(binDir, 'lework'))).toBe(path.join(runtimeDir, 'current', 'hub', 'bin', 'hub.js'))
  })
})

describe('local Hub status probe resilience (cli-status.ts)', () => {
  let tmpDir: string
  let server: https.Server | null = null

  beforeEach(() => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-status-probe-'))
  })

  afterEach(async () => {
    if (server) {
      await new Promise<void>(resolve => server!.close(() => resolve()))
      server = null
    }
    fs.rmSync(tmpDir, { recursive: true, force: true })
  })

  async function startMockHub(
    tls: { key: string; cert: string },
    handler: (req: import('node:http').IncomingMessage, res: import('node:http').ServerResponse) => void,
  ): Promise<number> {
    server = https.createServer({ key: tls.key, cert: tls.cert }, handler)
    await new Promise<void>(resolve => server!.listen(0, '127.0.0.1', () => resolve()))
    const addr = server.address()
    if (!addr || typeof addr === 'string') throw new Error('Failed to bind ephemeral port')
    return addr.port
  }

  it('reports online when /v1/status succeeds within the extended status timeout', async () => {
    const tls = loadOrCreateHubTls({ dir: path.join(tmpDir, 'tls'), commonName: 'lework-probe-ok' })
    const port = await startMockHub(tls, (req, res) => {
      if (req.url === '/v1/status' && req.headers.authorization === 'Bearer secret') {
        setTimeout(() => {
          res.writeHead(200, { 'content-type': 'application/json' })
          res.end(
            JSON.stringify({
              hub: { id: 'hub_ok', name: 'mini-ok', role: 'slave', platform: 'darwin', version: '0.10.12' },
              engines: [],
              providers: [],
              profiles: [],
              slaves: [],
              connectedClients: [],
            }),
          )
        }, 120)
        return
      }
      res.writeHead(401)
      res.end()
    })

    const res = await probeLocalHubStatus({
      port,
      expectedFp: tls.fingerprint,
      token: 'secret',
      statusTimeoutMs: 2_000,
      healthTimeoutMs: 500,
    })

    expect(res.state).toBe('online')
    if (res.state === 'online') {
      expect(res.status.hub.version).toBe('0.10.12')
    }
  })

  it('reports online_degraded instead of offline when /v1/status times out while /healthz is healthy', async () => {
    const tls = loadOrCreateHubTls({ dir: path.join(tmpDir, 'tls'), commonName: 'lework-probe-test' })
    const port = await startMockHub(tls, (req, res) => {
      if (req.url === '/v1/status') {
        // Simulate a slow cold-start engine probe exceeding statusTimeoutMs
        setTimeout(() => {
          if (!res.writableEnded) {
            res.writeHead(200, { 'content-type': 'application/json' })
            res.end(JSON.stringify({ ok: true }))
          }
        }, 600)
        return
      }
      if (req.url === '/healthz') {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(
          JSON.stringify({
            ok: true,
            version: '0.10.12',
            hub: { id: 'hub_test', name: 'test-mini', role: 'slave', platform: 'darwin', version: '0.10.12' },
          }),
        )
        return
      }
      res.writeHead(404)
      res.end()
    })

    const res = await probeLocalHubStatus({
      port,
      expectedFp: tls.fingerprint,
      token: 'secret',
      statusTimeoutMs: 120,
      healthTimeoutMs: 1_000,
    })

    expect(res.state).toBe('online_degraded')
    if (res.state === 'online_degraded') {
      expect(res.statusFailureReason).toBe('timeout')
      expect(res.health?.hub?.version).toBe('0.10.12')
    }
  })

  it('falls back to /v1/auth/discover when /healthz returns 404 on older Hubs', async () => {
    const tls = loadOrCreateHubTls({ dir: path.join(tmpDir, 'tls'), commonName: 'lework-probe-legacy' })
    const port = await startMockHub(tls, (req, res) => {
      if (req.url === '/v1/status') {
        setTimeout(() => {
          if (!res.writableEnded) res.end()
        }, 500)
        return
      }
      if (req.url === '/healthz') {
        res.writeHead(404)
        res.end()
        return
      }
      if (req.url === '/v1/auth/discover') {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(
          JSON.stringify({
            ok: true,
            hub: { id: 'hub_legacy', name: 'legacy-mini', role: 'slave', platform: 'darwin', version: '0.10.2' },
          }),
        )
        return
      }
      res.writeHead(404)
      res.end()
    })

    const res = await probeLocalHubStatus({
      port,
      expectedFp: tls.fingerprint,
      token: 'secret',
      statusTimeoutMs: 100,
      healthTimeoutMs: 1_000,
    })

    expect(res.state).toBe('online_degraded')
    if (res.state === 'online_degraded') {
      expect(res.health?.hub?.version).toBe('0.10.2')
    }
  })

  it('reports tls_mismatch when port responds with a different certificate fingerprint', async () => {
    const tls = loadOrCreateHubTls({ dir: path.join(tmpDir, 'tls'), commonName: 'lework-probe-fp' })
    const port = await startMockHub(tls, (_req, res) => {
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ ok: true }))
    })

    const wrongFp = crypto.createHash('sha256').update('wrong-cert').digest('hex')
    const res = await probeLocalHubStatus({
      port,
      expectedFp: wrongFp,
      token: 'secret',
      statusTimeoutMs: 1_000,
      healthTimeoutMs: 1_000,
    })

    expect(res.state).toBe('tls_mismatch')
  })

  it('reports offline immediately on ECONNREFUSED when no daemon is listening', async () => {
    // Grab and immediately close an ephemeral port to guarantee ECONNREFUSED.
    const tls = loadOrCreateHubTls({ dir: path.join(tmpDir, 'tls'), commonName: 'lework-probe-off' })
    const port = await startMockHub(tls, (_req, res) => res.end())
    await new Promise<void>(resolve => server!.close(() => resolve()))
    server = null

    const res = await probeLocalHubStatus({
      port,
      expectedFp: tls.fingerprint,
      token: 'secret',
      statusTimeoutMs: 1_000,
      healthTimeoutMs: 500,
    })

    expect(res.state).toBe('offline')
    if (res.state === 'offline') {
      expect(res.reason).toBe('connection_refused')
    }
  })
})
