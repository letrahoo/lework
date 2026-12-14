import { once } from 'node:events'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { WebSocket } from 'ws'
import { Methods, PROTOCOL_VERSION } from '@lework/protocol'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import type { HostTranscriptEntry } from '../src/storage/host-history/common.ts'
import { parseCodexTranscript, scanCodexSessions } from '../src/storage/host-history/codex-history.ts'

const astra = 'gpt-6.3-astra'
const levels = ['low', 'medium', 'high', 'xhigh', 'max', 'ultra', 'persistent']
let home: string
let codex: string

beforeEach(() => {
  home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-codex-effort-'))
  codex = path.join(home, '.codex')
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', path.join(home, '.lework'))
  vi.stubEnv('CODEX_HOME', codex)
  fs.mkdirSync(codex)
  fs.writeFileSync(path.join(codex, 'config.toml'), `model = "${astra}"\nmodel_reasoning_effort = "ultra"\n`)
  fs.writeFileSync(path.join(codex, 'models_cache.json'), JSON.stringify({
    models: [
      { slug: astra, default_reasoning_level: 'medium', supported_reasoning_levels:
        [...levels.toReversed(), 'ultra', 'future'].map(effort => ({ effort })) },
      { slug: 'gpt-6.2-astra', default_reasoning_level: 'low', supported_reasoning_levels: levels.slice(0, -1) },
      { id: 'limited', default_reasoning_level: 'persistent', supported_reasoning_levels: [null, { effort: 'low' }, {}] },
      { id: 'legacy' },
    ],
  }))
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllEnvs()
  fs.rmSync(home, { recursive: true, force: true })
})

it('keeps Codex model defaults distinct from local choices and same-name proxies', async () => {
  const inspector = new HostTaskInspector({ homeDir: home })
  const models = await inspector.getModelsForEngine('codex', [astra])
  expect(models).toMatchObject([
    { id: astra, efforts: levels, defaultEffort: 'medium' },
    { id: 'gpt-6.2-astra', efforts: levels.slice(0, -1), defaultEffort: 'low' },
    { id: 'limited', efforts: ['low'], defaultEffort: 'low' },
    { id: 'legacy', efforts: levels.slice(0, 4), defaultEffort: 'high' },
    { id: astra, providerId: 'cpa_local', efforts: levels.slice(0, 4), defaultEffort: 'medium' },
  ])
  expect(inspector.getEngineHostDefaults('codex', true, models).defaultEffort).toBe('ultra')
  for (const settings of ['model_reasoning_effort = "persistent"', '[profiles.other]\nmodel_reasoning_effort = "high"']) {
    fs.writeFileSync(path.join(codex, 'config.toml'), `model = "gpt-6.2-astra"\n${settings}`)
    expect(inspector.getEngineHostDefaults('codex', false, models).defaultEffort).toBe('low')
  }
})

it('honors a restricted Astra catalog and only falls back when the cache is unavailable', async () => {
  const inspector = new HostTaskInspector({ homeDir: home })
  const cache = path.join(codex, 'models_cache.json')
  fs.writeFileSync(cache, JSON.stringify({ models: [{ slug: astra, supported_reasoning_levels: ['high'] }] }))
  expect(await inspector.getModelsForEngine('codex', [])).toMatchObject([{ efforts: ['high'], defaultEffort: 'high' }])
  fs.writeFileSync(cache, '{')
  expect(await inspector.getModelsForEngine('codex', [])).toMatchObject([{ id: astra, efforts: levels, defaultEffort: 'medium' }])
})

it('restores the last turn effort instead of the current config when reopening host history', () => {
  const dir = path.join(codex, 'sessions')
  fs.mkdirSync(dir)
  const file = path.join(dir, 'fixture.jsonl')
  fs.writeFileSync(file, ['high', 'persistent'].map(effort =>
    JSON.stringify({ type: 'turn_context', payload: { cwd: home, model: astra, effort } }),
  ).join('\n'))
  const sessions = new Map<string, HostTranscriptEntry>()
  scanCodexSessions(home, sessions)
  const expected = { model: astra, reasoningEffort: 'persistent' }
  expect(sessions.get('host:codex:fixture')?.meta).toMatchObject(expected)
  expect(parseCodexTranscript('host:codex:fixture', file)).toMatchObject(expected)
})

it('negotiates auto review and effort levels independently for each client', async () => {
  const adapter = new CodexEngineAdapter()
  vi.spyOn(adapter, 'probe').mockResolvedValue({ installed: true, ready: true, authStatus: 'authenticated' })
  vi.spyOn(adapter, 'supportsAutoReview').mockResolvedValue(true)
  const token = 'codex-test-token'
  const server = new HubServer({
    config: {
      hubId: 'test_effort', name: 'Test', role: 'standalone', host: '127.0.0.1', port: 0, token,
      cpaEndpoint: 'http://127.0.0.1:1', workspaceRoots: [home],
    },
    adapters: [adapter], hostInspector: new HostTaskInspector({ homeDir: home }),
    automationDataDir: home, configFilePath: null,
  })
  const { port } = await server.start()
  const status = async (supportsCodexAutoReview?: boolean, supportedReasoningEfforts?: string[]) => {
    const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
    try {
      await once(ws, 'open')
      const call = async (id: number, method: string, params: unknown) => {
        ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
        for (;;) {
          const [raw] = await once(ws, 'message')
          const frame = JSON.parse(String(raw))
          if (frame.id !== id) continue
          expect(frame.error).toBeUndefined()
          return frame.result
        }
      }
      await call(1, 'hub.hello', {
        protocolVersion: PROTOCOL_VERSION, token,
        client: { name: 'lework-mobile', platform: 'test', version: 'test', supportsCodexAutoReview, supportedReasoningEfforts },
      })
      return Methods['hub.status'].result.parse(await call(2, 'hub.status', {})).engines[0]!
    } finally {
      ws.close()
    }
  }
  try {
    const [legacy, reviewOnly, effortsOnly, current] = await Promise.all([
      status(), status(true), status(false, levels), status(true, levels),
    ])
    for (const engine of [legacy, reviewOnly]) {
      expect(engine.models?.[0]?.efforts).toEqual(levels.slice(0, 5))
      expect(engine.defaultEffort).toBeUndefined()
    }
    for (const engine of [effortsOnly, current]) {
      expect(engine.models?.[0]?.efforts).toEqual(levels)
      expect(engine.defaultEffort).toBe('ultra')
    }
    for (const engine of [legacy, effortsOnly]) expect(engine.supportedModes).not.toContain('autoReview')
    for (const engine of [reviewOnly, current]) expect(engine.supportedModes).toContain('autoReview')
  } finally {
    await server.stop()
  }
})
