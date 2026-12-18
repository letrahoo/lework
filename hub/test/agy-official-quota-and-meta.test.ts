import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { Methods, type AgentEventBody } from '@lework/protocol'
import { AgyEngineAdapter } from '../src/engines/agy-adapter.ts'
import { parseAgyModelsCliOutput, parseAgyModelString } from '../src/storage/host-history/engine-settings.ts'
import {
  clearAgyQuotaCacheForTests,
  fetchAgyOfficialQuota,
  parseAgyUsageCliJson,
} from '../src/usage/agy-quota.ts'
import { UsageService } from '../src/usage/service.ts'

const tmpDirs: string[] = []
function makeTmpDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

beforeEach(() => {
  clearAgyQuotaCacheForTests()
})

afterEach(() => {
  clearAgyQuotaCacheForTests()
  while (tmpDirs.length > 0) {
    fs.rmSync(tmpDirs.pop()!, { recursive: true, force: true })
  }
})

const SAMPLE_AGY_USAGE_JSON = JSON.stringify({
  status: 'SUCCESS',
  command: {
    name: 'usage',
    data: {
      groups: [
        {
          name: 'Gemini Models',
          buckets: [
            {
              id: 'gemini-weekly',
              name: 'Weekly Limit Remaining',
              window: 'weekly',
              remaining_fraction: 0.50668,
              reset_time: '2026-12-21T03:08:21Z',
            },
            {
              id: 'gemini-5h',
              name: 'Five Hour Limit Remaining',
              window: '5h',
              remaining_fraction: 0.74227,
              reset_time: '2026-12-18T07:52:09Z',
            },
          ],
        },
        {
          name: 'Claude and GPT models',
          buckets: [
            { id: '3p-weekly', window: 'weekly', remaining_fraction: 1 },
            { id: '3p-5h', window: '5h', remaining_fraction: 0.85, reset_time: '2026-12-18T09:00:00Z' },
          ],
        },
      ],
    },
  },
})

describe('AGY 1.6.0 official quota, _meta.antigravity.turnUsage, and 7-level effort parsing', () => {
  it('parses agy usage --json into schema-valid reported QuotaWindowInfo entries ordered 5h -> weekly', () => {
    const windows = parseAgyUsageCliJson(SAMPLE_AGY_USAGE_JSON)
    expect(windows).toHaveLength(4)
    expect(windows.map(w => w.id)).toEqual([
      'agy:gemini-5h',
      'agy:gemini-weekly',
      'agy:3p-5h',
      'agy:3p-weekly',
    ])
    expect(windows[0]).toMatchObject({
      engineId: 'agy',
      windowKind: 'five_hour',
      label: 'AGY · Gemini 5 小时额度',
      source: 'reported',
      active: true,
      usedPercent: 25.8,
      windowMinutes: 300,
      resetsAt: Date.parse('2026-12-18T07:52:09Z'),
    })
    expect(windows[1]).toMatchObject({
      engineId: 'agy',
      windowKind: 'weekly',
      label: 'AGY · Gemini 周额度',
      source: 'reported',
      active: true,
      usedPercent: 49.3,
      windowMinutes: 10_080,
      resetsAt: Date.parse('2026-12-21T03:08:21Z'),
    })
    expect(windows[2]).toMatchObject({
      label: 'AGY · Claude / GPT 5 小时额度',
      usedPercent: 15,
      active: true,
    })
    expect(windows[3]).toMatchObject({
      label: 'AGY · Claude / GPT 周额度',
      usedPercent: 0,
      active: false,
    })

    // Invalid JSON degrades safely to empty array
    expect(parseAgyUsageCliJson('not-json')).toEqual([])
  })

  it('merges live AGY official quota via UsageService.getQuotaAsync with memoization and temp-home isolation', async () => {
    const fakeHome = makeTmpDir('lework-agy-quota-')
    const mockAgyBin = path.join(fakeHome, 'mock-agy')
    const countFile = path.join(fakeHome, 'invocations.txt')
    fs.writeFileSync(
      mockAgyBin,
      `#!/usr/bin/env node
const fs = require('fs')
fs.appendFileSync(${JSON.stringify(countFile)}, '1\\n')
process.stdout.write(${JSON.stringify(SAMPLE_AGY_USAGE_JSON)})
`,
      { mode: 0o755 },
    )

    // Without binary override and without ~/.gemini/antigravity-cli in temp home, never spawns host CLI
    const isolatedService = new UsageService({
      cpaEndpoint: 'http://127.0.0.1:1',
      homeDir: fakeHome,
      memoTtlMs: 0,
    })
    const isolatedQuota = await isolatedService.getQuotaAsync()
    expect(isolatedQuota.windows.some(w => w.engineId === 'agy')).toBe(false)

    // With explicit binary, fetches & caches for 60s
    const w1 = await fetchAgyOfficialQuota({ homeDir: fakeHome, binary: mockAgyBin })
    const w2 = await fetchAgyOfficialQuota({ homeDir: fakeHome, binary: mockAgyBin })
    expect(w1).toHaveLength(4)
    expect(w2).toHaveLength(4)
    expect(fs.readFileSync(countFile, 'utf8').trim().split('\n')).toHaveLength(1)

    // bypassMemo triggers a fresh CLI fetch
    await fetchAgyOfficialQuota({ homeDir: fakeHome, binary: mockAgyBin, bypassMemo: true })
    expect(fs.readFileSync(countFile, 'utf8').trim().split('\n')).toHaveLength(2)

    // Service merges Claude, Codex, and AGY reported quota windows cleanly
    const service = new UsageService({
      cpaEndpoint: 'http://127.0.0.1:1',
      homeDir: fakeHome,
      memoTtlMs: 0,
      fetchAgyQuota: async () => w1,
    })
    const combined = await service.getQuotaAsync()
    expect(Methods['usage.quota'].result.parse(combined)).toBeTruthy()
    expect(combined.windows.filter(w => w.engineId === 'agy')).toHaveLength(4)
  })

  it('captures _meta.antigravity.turnUsage from AGY ACP session/prompt response', async () => {
    const dir = makeTmpDir('lework-agy-turn-usage-')
    const mockBin = path.join(dir, 'mock-agy-acp.mjs')
    fs.writeFileSync(
      mockBin,
      `#!/usr/bin/env node
import readline from 'node:readline'
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
rl.on('line', line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (msg.method === 'initialize') {
    send({ jsonrpc: '2.0', id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true } } })
  } else if (msg.method === 'session/new') {
    send({ jsonrpc: '2.0', id: msg.id, result: { sessionId: 'agy-meta-1' } })
  } else if (msg.method === 'session/set_model' || msg.method === 'session/set_mode' || msg.method === 'session/set_config_option' || msg.method === 'session/close') {
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
  } else if (msg.method === 'session/prompt') {
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: { sessionId: 'agy-meta-1', update: { sessionUpdate: 'usage_update', used: 90000, size: 1048576 } },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: { sessionId: 'agy-meta-1', update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: 'OK' } } },
    })
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        stopReason: 'end_turn',
        _meta: {
          antigravity: {
            turnUsage: { inputTokens: 4321, outputTokens: 890 },
          },
        },
      },
    })
  }
})
`,
      { mode: 0o755 },
    )

    const events: AgentEventBody[] = []
    const adapter = new AgyEngineAdapter({ binary: process.execPath, args: [mockBin], transport: 'acp' })
    const session = await adapter.openSession({
      sessionId: 'sess_agy_meta',
      cwd: dir,
      emit: ev => events.push(ev),
    })
    await session.prompt('t1', 'hello')
    await session.close()

    expect(events.filter(e => e.type === 'usage')).toEqual([
      { type: 'usage', inputTokens: 4321, outputTokens: 890 },
    ])
  })

  it('parses all 7 reasoning effort levels (including ultra and persistent) in AGY models CLI output', () => {
    const specs = parseAgyModelsCliOutput(
      [
        'gemini-4-neon-low\tGemini 4 Neon (Low)',
        'gemini-4-neon-xhigh\tGemini 4 Neon (XHigh)',
        'gemini-4-neon-ultra\tGemini 4 Neon (Ultra)',
        'gemini-4-neon-persistent\tGemini 4 Neon (Persistent)',
      ].join('\n'),
    )
    expect(specs).toHaveLength(1)
    expect(specs[0]).toMatchObject({
      id: 'gemini-4-neon',
      name: 'Gemini 4 Neon',
      efforts: ['low', 'xhigh', 'ultra', 'persistent'],
    })
    expect(parseAgyModelString('gemini-4-neon-ultra', specs)).toEqual({
      modelId: 'gemini-4-neon',
      effort: 'ultra',
    })
    expect(parseAgyModelString('Gemini 4 Neon (Persistent)', specs)).toEqual({
      modelId: 'gemini-4-neon',
      effort: 'persistent',
    })
  })
})
