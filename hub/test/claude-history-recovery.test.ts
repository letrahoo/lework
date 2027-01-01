import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { EngineAdapter, EngineSessionInit } from '../src/engines/types.ts'
import { SessionManager } from '../src/session-manager.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

const mismatch = 'API Error: 400 signed or encrypted thinking belongs to another model or origin; start a new session or explicitly clear thinking Request ID: test-id.'
let home: string
let hub: SessionManager
let inspector: HostTaskInspector

beforeEach(() => {
  home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-claude-recovery-')))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', path.join(home, 'hub'))
  vi.stubEnv('CLAUDE_CONFIG_DIR', path.join(home, '.claude'))
})
afterEach(async () => {
  await hub?.closeAll()
  vi.unstubAllEnvs()
  fs.rmSync(home, { recursive: true, force: true })
})

function fixture(engineId = 'claude', beforeReject?: () => Promise<void>) {
  const opens: EngineSessionInit[] = []
  const prompts: Array<{ id: string; text: string }> = []
  const adapter: EngineAdapter = {
    id: engineId, displayName: engineId, kind: 'cli',
    capabilities: () => ({ permissions: false, images: false, modelSwitch: true, modes: true, history: true, cancel: true }),
    probe: async () => ({ installed: true, ready: true }),
    async openSession(init) {
      opens.push(init)
      const id = init.resumeNativeId ?? `native-${opens.length}`
      init.onNativeSessionLinked?.(id)
      return {
        sessionId: init.sessionId, cwd: init.cwd, setModel: async () => {},
        async prompt(turnId, text) {
          prompts.push({ id, text })
          if (text === 'switch model' || text === 'bad parameter') {
            if (beforeReject) await beforeReject()
            const message = text === 'switch model' ? `Internal error: ${mismatch}` : 'API Error: 400 invalid model'
            init.emit({ type: 'error', message })
            init.emit({ type: 'turn.done', turnId, stopReason: 'error', error: message })
          } else {
            init.emit({ type: 'reasoning.delta', messageId: turnId, text: 'reasoning marker' })
            init.emit({ type: 'tool.call', toolCallId: turnId, title: 'Read', kind: 'read', status: 'completed', output: 'tool output marker' })
            init.emit({ type: 'message.assistant.delta', messageId: turnId, text: text === 'quote error' ? mismatch : 'visible reply' })
            init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          }
          init.emit({ type: 'session.state', state: 'idle' })
        },
        async close() {}, async cancel() {}, async respondPermission() {},
      }
    },
  }
  function startHub() {
    inspector = new HostTaskInspector({ homeDir: home })
    hub = new SessionManager([home], [adapter], { onEvent() {}, onSessionUpdated() {} }, undefined, inspector)
  }
  startHub()
  return { opens, prompts, startHub }
}

it.each([false, true])('recovers only after rejection, keeping a working switch native (picker before send: %s)', async usePicker => {
  const { opens, prompts, startHub } = fixture()
  const { id } = await hub.createSession({ engineId: 'claude', cwd: home, modelId: 'model-a', providerId: 'provider-a' })
  await hub.prompt(id, 'original task')
  await hub.setModel(id, 'model-b', { providerId: 'provider-a' })
  await hub.prompt(id, 'switch model')
  expect(opens).toHaveLength(1)
  expect(prompts.map(p => p.text)).toEqual(['original task', 'switch model']) // no automatic replay

  const target = { providerId: 'provider-b', modelId: 'model-c' }
  if (usePicker) {
    await hub.setModel(id, target.modelId, { providerId: target.providerId })
    expect(opens).toHaveLength(1) // don't try to open the rejected session just to store a preference
  }
  await hub.prompt(id, 'new instruction', usePicker ? undefined : target)
  expect(opens).toHaveLength(2)
  expect(opens[1]?.resumeNativeId).toBeUndefined()
  expect(opens[1]).toMatchObject({ sessionId: id, providerId: 'provider-b', modelId: 'model-c', cwd: home })
  const recovered = prompts.at(-1)!
  expect(recovered.id).toBe('native-2')
  expect(recovered.text).toContain('original task')
  expect(recovered.text).toContain('visible reply')
  expect(recovered.text).toMatch(/Current user request:\s*new instruction$/)
  for (const privateData of ['reasoning marker', 'tool output marker', 'Request ID: test-id']) {
    expect(recovered.text).not.toContain(privateData)
  }
  expect(hub.subscribeSnapshot(id, -1).events.filter(e => e.type === 'message.user').map(e => e.text))
    .toEqual(['original task', 'switch model', 'new instruction'])

  await hub.closeAll()
  startHub()
  await hub.prompt(id, 'one more turn')
  expect(opens.at(-1)?.resumeNativeId).toBe('native-2')
  expect(prompts.at(-1)).toEqual({ id: 'native-2', text: 'one more turn' })
})

it('delivers a separately queued message once, to the fresh native session', async () => {
  let finish!: () => void
  const gate = new Promise<void>(resolve => { finish = resolve })
  const { opens, prompts } = fixture('claude', () => gate)
  const { id } = await hub.createSession({ engineId: 'claude', cwd: home })
  await hub.prompt(id, 'original task')
  await hub.prompt(id, 'switch model')
  try {
    await hub.prompt(id, 'queued question')
    expect(prompts).toHaveLength(2)
  } finally {
    finish()
  }
  await vi.waitFor(() => expect(prompts).toHaveLength(3))
  expect(opens).toHaveLength(2)
  expect(opens[1]?.resumeNativeId).toBeUndefined()
  expect(prompts.at(-1)?.text).toMatch(/Current user request:\s*queued question$/)
})

it.each([['claude', 'bad parameter'], ['claude', 'quote error'], ['other', 'switch model']])(
  'does not replace native history for %s / %s', async (engineId, text) => {
    const { opens, prompts } = fixture(engineId)
    const { id } = await hub.createSession({ engineId, cwd: home })
    await hub.prompt(id, text)
    await hub.prompt(id, 'follow up')
    expect(opens).toHaveLength(1)
    expect(prompts.at(-1)?.text).toBe('follow up')
  },
)

it('continues a rejected host transcript without restoring the old native ID or its synthetic model', async () => {
  const { opens, prompts, startHub } = fixture()
  const nativeId = '11111111-2222-4333-a444-555555555555'
  const id = `host:claude:${nativeId}`
  const projects = path.join(home, '.claude', 'projects', '-example')
  fs.mkdirSync(projects, { recursive: true })
  const rows = [
    { type: 'user', message: { role: 'user', content: 'host task' } },
    { type: 'assistant', message: { role: 'assistant', model: 'model-a', content: [{ type: 'text', text: 'host answer' }] } },
    { type: 'user', message: { role: 'user', content: 'old instruction' } },
    { type: 'assistant', isApiErrorMessage: true, message: { role: 'assistant', model: '<synthetic>', content: [{ type: 'text', text: mismatch }] } },
  ].map(row => JSON.stringify({ ...row, cwd: home, timestamp: new Date().toISOString() })).join('\n') + '\n'
  const file = path.join(projects, `${nativeId}.jsonl`)
  fs.writeFileSync(file, rows)
  expect(inspector.getHostSession(id)?.meta.model).toBe('model-a')
  const history = inspector.readHostSessionEvents(id)!
  expect(history.session.model).toBe('model-a')
  expect(history.events.findLast(e => e.type === 'error')?.message).toContain('test-id')
  await hub.prompt(id, 'continue here')
  expect(opens).toHaveLength(1)
  expect(opens[0]?.resumeNativeId).toBeUndefined()
  expect(opens[0]?.modelId).toBe('model-a')
  expect(prompts[0]?.text).toContain('host answer')
  expect(prompts[0]?.text).not.toContain('Request ID: test-id')
  expect(fs.readFileSync(file, 'utf8')).toBe(rows)

  const checkTerminal = async () => {
    const lookup = vi.spyOn(inspector, 'resolveLiveSessionTmuxTarget').mockResolvedValue(null)
    expect(hub.getSessionNativeId(id)).toBe('native-1')
    expect(await hub.prepareSessionTerminalContext(id, { releaseIdleHandle: false })).toMatchObject({
      sessionId: id, hostAliasId: 'host:claude:native-1', nativeId: 'native-1',
    })
    expect(lookup).toHaveBeenCalledWith('host:claude:native-1')
  }
  await checkTerminal()
  await hub.closeAll()
  startHub()
  await checkTerminal()
})
