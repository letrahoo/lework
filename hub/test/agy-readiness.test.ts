import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ErrorCode } from '@lework/protocol'
import { AgyEngineAdapter } from '../src/engines/agy-adapter.ts'
import { probeAgyAuth, probeCliAuth } from '../src/engines/cli-auth-status.ts'
import { ModelRegistry } from '../src/registry/model-registry.ts'
import { SessionManager } from '../src/session-manager.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { getCachedAgyCatalog, setCachedAgyCatalog } from '../src/storage/host-history/engine-settings.ts'

let home: string

beforeEach(() => {
  home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-agy-readiness-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', path.join(home, 'hub'))
  vi.stubEnv('GEMINI_API_KEY', '')
  vi.stubEnv('GOOGLE_APPLICATION_CREDENTIALS', '')
  vi.stubEnv('PATH', `${path.join(home, '.local/bin')}:/usr/bin:/bin`)
  fs.mkdirSync(path.join(home, '.local/bin'), { recursive: true })
  setCachedAgyCatalog(null)
})

afterEach(() => {
  setCachedAgyCatalog(null)
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  fs.rmSync(home, { recursive: true, force: true })
})

function writeExecutable(name: string, body: string): string {
  const bin = path.join(home, '.local/bin', name)
  fs.writeFileSync(bin, `#!/bin/sh\n${body}\n`, { mode: 0o700 })
  return bin
}

describe('AGY CLI auth probing and readiness', () => {
  it('classifies agy models output into authenticated, required, and unknown without relaying raw stderr', async () => {
    const authedBin = writeExecutable(
      'agy-authed',
      `[ "$*" = "models" ] || exit 2
printf 'gemini-4-neon-high\\tGemini 4 Neon (High)\\ngemini-4-neon-xhigh\\tGemini 4 Neon (XHigh)\\n'`,
    )
    const authed = await probeAgyAuth(authedBin)
    expect(authed.authStatus).toBe('authenticated')
    expect(authed.models).toEqual([
      {
        id: 'gemini-4-neon',
        name: 'Gemini 4 Neon',
        providerId: 'sub_agy',
        efforts: ['high', 'xhigh'],
        defaultEffort: 'high',
      },
    ])
    expect(await probeCliAuth(authedBin, 'agy')).toBe('authenticated')

    const unauthedBin = writeExecutable(
      'agy-unauthed',
      `printf 'Fetching available models...\\nError: Please sign in to view available models. Launch the CLI without arguments to sign in.\\n' >&2
exit 1`,
    )
    expect(await probeAgyAuth(unauthedBin)).toEqual({ authStatus: 'required', models: [] })
    expect(await probeCliAuth(unauthedBin, 'agy')).toBe('required')

    const offlineBin = writeExecutable(
      'agy-offline',
      `printf 'Error: Post "https://example.invalid": proxyconnect tcp: dial tcp 127.0.0.1:1: connection refused\\n' >&2
exit 1`,
    )
    expect(await probeAgyAuth(offlineBin)).toEqual({ authStatus: 'unknown', models: [] })

    const emptyOkBin = writeExecutable('agy-empty', `exit 0`)
    expect(await probeAgyAuth(emptyOkBin)).toEqual({ authStatus: 'unknown', models: [] })

    const unexpectedCodeBin = writeExecutable('agy-code2', `exit 2`)
    expect(await probeAgyAuth(unexpectedCodeBin)).toEqual({ authStatus: 'unknown', models: [] })

    const timeoutBin = writeExecutable('agy-slow', `sleep 2`)
    expect(await probeAgyAuth(timeoutBin, { timeoutMs: 120 })).toEqual({ authStatus: 'unknown', models: [] })
  })

  it('caches verified authenticated probes, coalesces concurrent probes, and invalidates immediately on logout or binary change', async () => {
    const countFile = path.join(home, 'models-probe-count')
    const stateFile = path.join(home, 'auth-mode')
    const oauthDir = path.join(home, '.gemini', 'antigravity-cli')
    const oauthToken = path.join(oauthDir, 'antigravity-oauth-token')
    fs.mkdirSync(oauthDir, { recursive: true })
    fs.writeFileSync(oauthToken, 'token-v1')
    fs.writeFileSync(stateFile, 'authenticated')

    const bin = writeExecutable(
      'agy',
      `if [ "$1" = "--version" ]; then
  printf '1.5.27\\n'
  exit 0
fi
if [ "$1" = "models" ]; then
  printf 'x' >> "${countFile}"
  mode=$(cat "${stateFile}")
  if [ "$mode" = "authenticated" ]; then
    sleep 0.05
    printf 'gemini-4-carbon-high\\tGemini 4 Carbon (High)\\n'
    exit 0
  elif [ "$mode" = "required" ]; then
    printf 'Error: Please sign in to view available models.\\n' >&2
    exit 1
  else
    printf 'Error: transient network failure\\n' >&2
    exit 1
  fi
fi
exit 2`,
    )

    const adapter = new AgyEngineAdapter({ binary: bin })

    // Concurrent probes coalesce into a single `agy models` subprocess.
    const [p1, p2] = await Promise.all([adapter.probe(), adapter.probe()])
    expect(p1).toMatchObject({ installed: true, ready: true, authStatus: 'authenticated', version: '1.5.27' })
    expect(p2).toEqual(p1)
    expect(fs.readFileSync(countFile, 'utf8')).toHaveLength(1)

    // Subsequent probe hits cache without spawning again.
    const p3 = await adapter.probe()
    expect(p3).toMatchObject({ installed: true, ready: true, authStatus: 'authenticated' })
    expect(fs.readFileSync(countFile, 'utf8')).toHaveLength(1)

    // Removing the local OAuth token immediately invalidates the cache and detects logout.
    fs.unlinkSync(oauthToken)
    fs.writeFileSync(stateFile, 'required')
    const afterLogout = await adapter.probe()
    expect(afterLogout).toMatchObject({ installed: true, ready: false, authStatus: 'required' })
    expect(fs.readFileSync(countFile, 'utf8')).toHaveLength(2)

    // `required` is not cached, so signing back in is picked up on the very next probe.
    fs.writeFileSync(oauthToken, 'token-v2')
    fs.writeFileSync(stateFile, 'authenticated')
    const afterRelogin = await adapter.probe()
    expect(afterRelogin).toMatchObject({ installed: true, ready: true, authStatus: 'authenticated' })
    expect(fs.readFileSync(countFile, 'utf8')).toHaveLength(3)

    // Non-executable binary immediately reports not installed.
    fs.chmodSync(bin, 0o600)
    expect(await adapter.probe()).toMatchObject({ installed: false, ready: false, authStatus: undefined })
  })

  it('does not invoke bin models when explicit args harness override is provided', async () => {
    const sentinel = path.join(home, 'should-not-run')
    const bin = writeExecutable(
      'agy-harness',
      `if [ "$1" = "models" ]; then touch "${sentinel}"; exit 1; fi
if [ "$1" = "--version" ]; then printf '1.5.27\\n'; exit 0; fi
exit 0`,
    )
    const adapter = new AgyEngineAdapter({ binary: bin, args: ['--input-format', 'stream-json'] })
    const status = await adapter.probe()
    expect(status).toMatchObject({ installed: true, ready: false, authStatus: 'unknown', version: '1.5.27' })
    expect(fs.existsSync(sentinel)).toBe(false)
  })

  it('integrates with SessionManager, HostTaskInspector, and ModelRegistry with single-spawn catalog sharing', async () => {
    const countFile = path.join(home, 'host-models-count')
    const stateFile = path.join(home, 'host-auth-mode')
    const oauthDir = path.join(home, '.gemini', 'antigravity-cli')
    const oauthToken = path.join(oauthDir, 'antigravity-oauth-token')
    fs.mkdirSync(oauthDir, { recursive: true })
    fs.writeFileSync(oauthToken, 'token-v1')
    fs.writeFileSync(stateFile, 'authenticated')

    writeExecutable(
      'agy',
      `if [ "$1" = "--version" ]; then
  printf '1.5.27\\n'
  exit 0
fi
if [ "$1" = "models" ]; then
  printf 'x' >> "${countFile}"
  mode=$(cat "${stateFile}")
  if [ "$mode" = "authenticated" ]; then
    printf 'gemini-4-neon-high\\tGemini 4 Neon (High)\\nclaude-opus-5-5-medium\\tClaude Opus 5.5 (Medium)\\n'
    exit 0
  elif [ "$mode" = "required" ]; then
    printf 'Error: Please sign in to view available models.\\n' >&2
    exit 1
  else
    printf 'Error: offline\\n' >&2
    exit 1
  fi
fi
exit 2`,
    )

    const registry = new ModelRegistry('hub_test', 'http://127.0.0.1:8317')
    const inspector = new HostTaskInspector({ homeDir: home })
    const sm = new SessionManager(
      [home],
      [new AgyEngineAdapter()],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      registry,
      inspector,
    )

    // 1. Authenticated: single `agy models` call populates both readiness and model catalog.
    const engines = await sm.listEngines()
    const agy = engines.find(e => e.id === 'agy')
    expect(agy?.status).toMatchObject({
      installed: true,
      ready: true,
      authStatus: 'authenticated',
      version: '1.5.27',
    })
    expect(agy?.models?.map(m => m.id)).toEqual(['gemini-4-neon', 'claude-opus-5-5'])
    expect(fs.readFileSync(countFile, 'utf8')).toHaveLength(1)
    expect(getCachedAgyCatalog()?.length).toBe(2)

    const providers = registry.listProviders(engines)
    expect(providers.find(p => p.id === 'sub_agy')).toMatchObject({
      healthy: true,
      authStatus: 'authenticated',
      models: ['gemini-4-neon', 'claude-opus-5-5'],
    })

    // 2. Logged out: invalidates catalog, marks ready=false + authStatus=required, and blocks session.create cleanly.
    fs.unlinkSync(oauthToken)
    fs.writeFileSync(stateFile, 'required')
    const loggedOutEngines = await sm.listEngines()
    const agyLoggedOut = loggedOutEngines.find(e => e.id === 'agy')
    expect(agyLoggedOut?.status).toMatchObject({
      installed: true,
      ready: false,
      authStatus: 'required',
    })
    expect(agyLoggedOut?.models).toEqual([])
    expect(getCachedAgyCatalog()).toBeUndefined()
    // Only 1 additional spawn (for probe); HostTaskInspector skipped redundant spawn.
    expect(fs.readFileSync(countFile, 'utf8')).toHaveLength(2)

    await expect(sm.createSession({ engineId: 'agy', cwd: home })).rejects.toMatchObject({
      code: ErrorCode.EngineUnavailable,
    })

    // 3. Offline / unknown after cold catalog: HostTaskInspector does not double-spawn `agy models`.
    fs.writeFileSync(stateFile, 'offline')
    const beforeOfflineCount = fs.readFileSync(countFile, 'utf8').length
    const offlineEngines = await sm.listEngines()
    const agyOffline = offlineEngines.find(e => e.id === 'agy')
    expect(agyOffline?.status).toMatchObject({
      installed: true,
      ready: false,
      authStatus: 'unknown',
    })
    expect(fs.readFileSync(countFile, 'utf8')).toHaveLength(beforeOfflineCount + 1)
  })
})
