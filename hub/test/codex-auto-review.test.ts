import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { once } from 'node:events'
import { WebSocket } from 'ws'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { PROTOCOL_VERSION } from '@lework/protocol'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'
import { AutomationStore } from '../src/automation/store.ts'
import { ModelRegistry } from '../src/registry/model-registry.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { readCodexLocalSettings } from '../src/storage/host-history/engine-settings.ts'

let home: string
beforeEach(() => {
  home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-review-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('CODEX_HOME', path.join(home, '.codex'))
  vi.stubEnv('LEWORK_HOME', path.join(home, 'hub'))
})
afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllEnvs()
  fs.rmSync(home, { recursive: true, force: true })
})

it('advertises auto review only when the installed Codex reports an enabled reviewer', async () => {
  const binary = path.join(home, 'codex')
  const codex = new CodexEngineAdapter({ binary })
  expect(await codex.supportsAutoReview()).toBe(false)
  for (const [line, enabled] of [
    ['guardian_approval      stable    true', true],
    ['guardian_approval      stable    false', false],
    ['guardian_approval_experimental stable true', false],
  ] as const) {
    fs.writeFileSync(binary, `#!/bin/sh\n[ "$*" = "features list" ] || exit 1\necho '${line}'\n`, { mode: 0o700 })
    expect(await codex.supportsAutoReview()).toBe(enabled)
  }
  const inspector = new HostTaskInspector({ homeDir: home })
  for (const id of ['claude', 'agy', 'pi', 'dsh']) {
    expect(inspector.getEngineHostDefaults(id, true).supportedModes).not.toContain('autoReview')
    expect(inspector.getEngineHostDefaults(id, true).supportedModes).not.toContain('fullAccess')
  }
})

it('defaults new Codex drafts to auto review only on capable hosts, without changing history defaults', () => {
  const inspector = new HostTaskInspector({ homeDir: home })
  const defaults = (supportsReview = true) => inspector.getEngineHostDefaults('codex', supportsReview)
  expect(defaults().defaultMode).toBe('autoReview')
  expect(defaults(false).defaultMode).toBe('auto')
  expect(readCodexLocalSettings(home).defaultMode).toBe('auto')
  expect(defaults(false).supportedModes).toContain('fullAccess')
  const dir = path.join(home, '.codex')
  fs.mkdirSync(dir, { recursive: true })
  const config = (text: string) => fs.writeFileSync(path.join(dir, 'config.toml'), text)
  config('model = "gpt-5"\n[profiles.local]\napprovals_reviewer = "user"')
  expect(defaults().defaultMode).toBe('autoReview')
  expect(defaults(false).defaultMode).toBe('auto')
  expect(readCodexLocalSettings(home).defaultMode).toBe('auto')
  config('approval_policy = "on-request"')
  expect(defaults().defaultMode).toBe('autoReview')
  config('approvals_reviewer = "auto_review"\n[profiles.local]\napproval_policy = "never"')
  expect(defaults().defaultMode).toBe('autoReview')
  expect(defaults(false).defaultMode).toBe('auto')
  for (const setting of [
    'approval_policy = "on-request"\napprovals_reviewer = "user"',
    '"approvals_reviewer" = "user"',
    'approval_policy = "untrusted"',
    'approval_policy = { granular = { sandbox_approval = true } }',
    'approval_policy.granular.sandbox_approval = true',
    '[approval_policy.granular]\nsandbox_approval = true',
  ]) {
    config(setting)
    expect(defaults().defaultMode, setting).toBe('auto')
  }
  config('sandbox_mode = "read-only"')
  expect(defaults().defaultMode).toBe('default')
  config('sandbox_mode = "read-only"\napproval_policy = "never"')
  expect(defaults().defaultMode).toBe('plan')
  for (const sandbox of ['workspace-write', 'danger-full-access']) {
    config(`sandbox_mode = "${sandbox}"\napproval_policy = "never"`)
    expect(defaults().defaultMode).toBe('bypassPermissions')
  }
  fs.unlinkSync(path.join(dir, 'config.toml'))
  fs.mkdirSync(path.join(dir, 'config.toml'))
  expect(defaults().defaultMode).toBe('auto')
})

it('persists Codex profiles and requires an explicit Codex engine for scheduled reviews', () => {
  const registry = () => new ModelRegistry('test', 'http://127.0.0.1:1')
  const profile = { id: 'review', name: 'Review', engineId: 'codex', mode: 'autoReview' } as const
  registry().upsertProfile(profile)
  expect(registry().listProfiles()).toContainEqual(profile)
  expect(() => registry().upsertProfile({ ...profile, engineId: 'claude' })).toThrow('仅适用于 Codex')

  const store = new AutomationStore(home)
  const task = {
    name: 'Review', prompt: 'test', cwd: home, enabled: false, mode: 'autoReview',
    schedule: { kind: 'recurring', cron: '0 9 * * *', timezone: 'Asia/Shanghai' },
  } as const
  expect(() => store.upsertAutomation(task)).toThrow('指定 Codex')
  expect(() => store.upsertAutomation({ ...task, engineId: 'agy' })).toThrow('指定 Codex')
  expect(store.upsertAutomation({ ...task, engineId: 'codex' }).mode).toBe('autoReview')
  expect(() => store.upsertAutomation({ ...task, engineId: 'codex', mode: 'fullAccess' })).toThrow('完全访问')
  expect(() => registry().upsertProfile({ ...profile, mode: 'fullAccess' })).toThrow('完全访问')
})

const token = 'lework_test_review_local_only'
async function connect(port: number, modern: boolean, fullAccess = false) {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
  await once(ws, 'open')
  let seq = 0
  const updates: string[] = []
  ws.on('message', data => {
    const msg = JSON.parse(String(data))
    if (msg.method === 'session.updated') updates.push(msg.params.session.mode)
  })
  function rpc(method: string, params: unknown = {}) {
    const id = ++seq
    return new Promise<any>((resolve, reject) => {
      function receive(data: WebSocket.RawData) {
        const msg = JSON.parse(String(data))
        if (msg.id !== id) return
        ws.off('message', receive)
        if (msg.error) reject(new Error(msg.error.message))
        else resolve(msg.result)
      }
      ws.on('message', receive)
      ws.send(JSON.stringify({ id, method, params, jsonrpc: '2.0' }))
    })
  }
  await rpc('hub.hello', {
    token, protocolVersion: PROTOCOL_VERSION,
    client: {
      name: 'test', version: '1.0', platform: 'macos', ...(modern && { supportsCodexAutoReview: true }),
      ...(fullAccess && { supportsCodexFullAccess: true }),
    },
  })
  return { ws, rpc, updates }
}

it('negotiates supported modes and projects session metadata separately for older clients', async () => {
  const adapter = new CodexEngineAdapter()
  vi.spyOn(adapter, 'probe').mockResolvedValue({ installed: true, ready: true })
  vi.spyOn(adapter, 'supportsAutoReview').mockResolvedValue(true)
  const setMode = vi.fn(async () => {})
  vi.spyOn(adapter, 'openSession').mockImplementation(async ({ sessionId, cwd }) => ({
    sessionId, cwd, setMode, async prompt() {}, async cancel() {}, async respondPermission() {}, async close() {},
  }))
  const server = new HubServer({
    config: {
      hubId: 'hub_review', name: 'Test', role: 'standalone', host: '127.0.0.1', port: 0,
      token, workspaceRoots: [home], cpaEndpoint: 'http://127.0.0.1:1', relayUrls: [], tsnetEnabled: false,
    },
    adapters: [adapter], hostInspector: new HostTaskInspector({ homeDir: home }),
  })
  const { port } = await server.start()
  try {
    const current = await connect(port, true, true)
    const reviewOnly = await connect(port, true)
    const old = await connect(port, false)
    const engine = (await current.rpc('hub.status')).engines[0]
    expect(engine.defaultMode).toBe('autoReview')
    expect(engine.supportedModes).toContain('autoReview')
    expect(engine.supportedModes).toContain('fullAccess')
    expect((await reviewOnly.rpc('hub.status')).engines[0].supportedModes).not.toContain('fullAccess')
    const legacyEngine = (await old.rpc('hub.status')).engines[0]
    expect(legacyEngine.defaultMode).toBe('auto')
    expect(legacyEngine.supportedModes).not.toContain('autoReview')
    const params = { engineId: 'codex', mode: 'autoReview', title: 'autoReview', cwd: home }
    await expect(current.rpc('session.create', { ...params, engineId: 'claude' })).rejects.toThrow('仅适用于 Codex')
    const { session } = await current.rpc('session.create', params)
    expect(session.mode).toBe('autoReview')
    expect((await old.rpc('session.list')).sessions[0]).toMatchObject({ mode: 'auto', title: 'autoReview' })
    expect((await current.rpc('session.list')).sessions[0].mode).toBe('autoReview')
    expect(old.updates).toContain('auto')
    expect(current.updates).toContain('autoReview')
    expect(reviewOnly.updates).toContain('autoReview')
    const full = { ...params, mode: 'fullAccess', title: 'fullAccess' }
    await expect(current.rpc('session.create', { ...full, engineId: 'agy' })).rejects.toThrow('仅适用于 Codex')
    const { session: unrestricted } = await current.rpc('session.create', full)
    expect(unrestricted.mode).toBe('fullAccess')
    expect(current.updates).toContain('fullAccess')
    for (const client of [old, reviewOnly]) {
      expect(client.updates).not.toContain('fullAccess')
      expect((await client.rpc('session.list')).sessions).toContainEqual(expect.objectContaining({
        id: unrestricted.id, mode: 'auto', title: 'fullAccess',
      }))
    }
    await old.rpc('session.prompt', { sessionId: unrestricted.id, text: 'test' })
    expect(setMode).toHaveBeenCalledWith('auto')
    reviewOnly.ws.close()
    current.ws.close()
    old.ws.close()
  } finally {
    await server.stop()
  }
})
