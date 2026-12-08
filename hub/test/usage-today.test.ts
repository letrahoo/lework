import fs from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import {
  Methods,
  PROTOCOL_VERSION,
  type ProxyUsageResult,
  type UsageSummaryResult,
} from '@lework/protocol'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { UsageService, clearPricingOverrideCache } from '../src/usage/index.ts'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(__dirname, '../..')

process.env.LEWORK_HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-usage-today-test-'))

function makeTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix))
}

function localDateKey(tsMs: number): string {
  const d = new Date(tsMs)
  const y = d.getFullYear()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${y}-${m}-${day}`
}

class SimpleWsClient {
  private ws!: WebSocket
  private nextId = 1
  private readonly pending = new Map<
    number,
    { resolve: (v: any) => void; reject: (e: any) => void }
  >()

  async connect(url: string): Promise<void> {
    this.ws = new WebSocket(url, { rejectUnauthorized: false })
    await new Promise<void>((resolve, reject) => {
      this.ws.once('open', () => resolve())
      this.ws.once('error', reject)
    })
    this.ws.on('message', raw => {
      const msg = JSON.parse(String(raw))
      if (typeof msg.id === 'number') {
        const waiter = this.pending.get(msg.id)
        if (!waiter) return
        this.pending.delete(msg.id)
        if (msg.error) waiter.reject(msg.error)
        else waiter.resolve(msg.result)
      }
    })
  }

  call<T = any>(method: string, params?: unknown): Promise<T> {
    const id = this.nextId++
    return new Promise<T>((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
    })
  }

  close(): void {
    this.ws?.close()
  }
}

describe('Today Token Usage Dimension (Hourly, Yesterday Delta, Active Sessions & Force Refresh)', () => {
  const cleanupDirs: string[] = []
  let activeServer: HubServer | null = null
  let mockCpaServer: http.Server | null = null

  afterEach(async () => {
    clearPricingOverrideCache()
    if (activeServer) {
      await activeServer.stop()
      activeServer = null
    }
    if (mockCpaServer) {
      await new Promise<void>(resolve => mockCpaServer!.close(() => resolve()))
      mockCpaServer = null
    }
    while (cleanupDirs.length > 0) {
      const dir = cleanupDirs.pop()!
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('1. computes today totals, yesterday comparison, hourly buckets, active sessions & engine/model breakdown across days=14 and days=1', () => {
    const homeDir = makeTempDir('lework-today-multi-')
    cleanupDirs.push(homeDir)

    // Local clock: 2026-12-08 16:30:00
    const nowMs = new Date(2026, 11, 8, 16, 30, 0, 0).getTime()
    const todayDate = localDateKey(nowMs)
    const threeDaysAgoTs = new Date(2026, 11, 5, 11, 0, 0, 0).getTime()
    const yesterdayTs = new Date(2026, 11, 7, 15, 20, 0, 0).getTime()
    const today09Ts = new Date(2026, 11, 8, 9, 15, 0, 0).getTime()
    const today14Ts = new Date(2026, 11, 8, 14, 10, 0, 0).getTime()
    const today14SecondTs = new Date(2026, 11, 8, 14, 45, 0, 0).getTime()

    // Seed Claude sessions (session A: 3 days ago + yesterday + today 09:15; session B: today 14:10)
    const claudeProjDir = path.join(homeDir, '.claude', 'projects', '-work')
    fs.mkdirSync(claudeProjDir, { recursive: true })
    fs.writeFileSync(
      path.join(claudeProjDir, 'claude-sess-a.jsonl'),
      [
        JSON.stringify({
          type: 'assistant',
          requestId: 'req_3d',
          timestamp: new Date(threeDaysAgoTs).toISOString(),
          message: {
            id: 'm_3d',
            role: 'assistant',
            model: 'claude-sonnet-4-5',
            usage: { input_tokens: 50_000, output_tokens: 5_000, cache_creation_input_tokens: 0, cache_read_input_tokens: 0 },
          },
        }),
        JSON.stringify({
          type: 'assistant',
          requestId: 'req_yest',
          timestamp: new Date(yesterdayTs).toISOString(),
          message: {
            id: 'm_yest',
            role: 'assistant',
            model: 'claude-sonnet-4-5',
            usage: { input_tokens: 20_000, output_tokens: 2_000, cache_creation_input_tokens: 0, cache_read_input_tokens: 8_000 },
          },
        }),
        JSON.stringify({
          type: 'assistant',
          requestId: 'req_today_9',
          timestamp: new Date(today09Ts).toISOString(),
          message: {
            id: 'm_t9',
            role: 'assistant',
            model: 'claude-opus-4-6',
            usage: { input_tokens: 10_000, output_tokens: 1_000, cache_creation_input_tokens: 2_000, cache_read_input_tokens: 7_000 },
          },
        }),
      ].join('\n') + '\n',
      'utf8',
    )
    fs.writeFileSync(
      path.join(claudeProjDir, 'claude-sess-b.jsonl'),
      JSON.stringify({
        type: 'assistant',
        requestId: 'req_today_14_claude',
        timestamp: new Date(today14Ts).toISOString(),
        message: {
          id: 'm_t14',
          role: 'assistant',
          model: 'claude-sonnet-4-5',
          usage: { input_tokens: 5_000, output_tokens: 500, cache_creation_input_tokens: 0, cache_read_input_tokens: 15_000 },
        },
      }) + '\n',
      'utf8',
    )

    // Seed Codex session today at 14:45
    const codexDir = path.join(homeDir, '.codex', 'sessions', '2026', '12', '08')
    fs.mkdirSync(codexDir, { recursive: true })
    fs.writeFileSync(
      path.join(codexDir, 'rollout-2026-12-08T14-45-00-aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee.jsonl'),
      [
        JSON.stringify({
          timestamp: new Date(today14SecondTs).toISOString(),
          type: 'turn_context',
          payload: { model: 'gpt-5.2', cwd: '/work' },
        }),
        JSON.stringify({
          timestamp: new Date(today14SecondTs).toISOString(),
          type: 'event_msg',
          payload: {
            type: 'token_count',
            info: {
              total_token_usage: {
                input_tokens: 12_000,
                cached_input_tokens: 8_000,
                cache_write_input_tokens: 0,
                output_tokens: 1_000,
                total_tokens: 13_000,
              },
              last_token_usage: {
                input_tokens: 12_000,
                cached_input_tokens: 8_000,
                cache_write_input_tokens: 0,
                output_tokens: 1_000,
                total_tokens: 13_000,
              },
            },
          },
        }),
      ].join('\n') + '\n',
      'utf8',
    )

    const service = new UsageService({
      cpaEndpoint: 'http://127.0.0.1:8317',
      homeDir,
      memoTtlMs: 0,
      now: () => nowMs,
    })

    // Querying 14-day summary STILL populates complete `today` breakdown!
    const summary14 = service.getSummary({ days: 14 })
    expect(Methods['usage.summary'].result.parse(summary14)).toBeTruthy()
    expect(summary14.todayDate).toBe(todayDate)
    expect(summary14.today).toBeDefined()

    // Window 14d total = 3d(55k) + yest(30k) + today9(20k) + today14_claude(20.5k) + today14_codex(13k) = 138_500
    expect(summary14.totals.totalTokens).toBe(138_500)
    expect(summary14.daily.length).toBe(3)

    // Today total = 20_000 + 20_500 + 13_000 = 53_500 across 3 unique sessions
    const today = summary14.today!
    expect(today.date).toBe(todayDate)
    expect(today.totals.totalTokens).toBe(53_500)
    expect(today.totals.requests).toBe(3)
    expect(today.activeSessions).toBe(3)

    // Yesterday total = 30_000 (input 20k, output 2k, cacheRead 8k)
    expect(today.yesterdayTotals?.totalTokens).toBe(30_000)
    expect(today.yesterdayTotals?.requests).toBe(1)

    // Hourly buckets: hour 9 (20_000) and hour 14 (20_500 + 13_000 = 33_500)
    expect(today.hourly.map(h => h.hour)).toEqual([9, 14])
    expect(today.hourly[0]!.totalTokens).toBe(20_000)
    expect(today.hourly[0]!.requests).toBe(1)
    expect(today.hourly[1]!.totalTokens).toBe(33_500)
    expect(today.hourly[1]!.requests).toBe(2)

    // Today engine breakdown: Claude (40_500) > Codex (13_000) > AGY (0)
    expect(today.byEngine.find(e => e.engineId === 'claude')?.totalTokens).toBe(40_500)
    expect(today.byEngine.find(e => e.engineId === 'codex')?.totalTokens).toBe(13_000)
    expect(today.byEngine.find(e => e.engineId === 'agy')?.totalTokens).toBe(0)

    // Today model ranking excludes 3d/yesterday only counts
    expect(today.byModel.map(m => m.model)).toEqual([
      'claude-sonnet-4-5',
      'claude-opus-4-6',
      'gpt-5.2',
    ])

    // Querying days=1 returns identical today totals AND still preserves yesterdayTotals!
    const summary1 = service.getSummary({ days: 1 })
    expect(Methods['usage.summary'].result.parse(summary1)).toBeTruthy()
    expect(summary1.days).toBe(1)
    expect(summary1.totals.totalTokens).toBe(53_500)
    expect(summary1.today?.totals.totalTokens).toBe(53_500)
    expect(summary1.today?.yesterdayTotals?.totalTokens).toBe(30_000)
    expect(summary1.today?.hourly.map(h => h.hour)).toEqual([9, 14])
    expect(summary1.daily.length).toBe(1)
    expect(summary1.daily[0]!.date).toBe(todayDate)
  })

  it('2. returns clean zeroed today structure while keeping yesterdayTotals when there is no activity today', () => {
    const homeDir = makeTempDir('lework-today-empty-')
    cleanupDirs.push(homeDir)

    const nowMs = new Date(2026, 11, 8, 10, 0, 0, 0).getTime()
    const yesterdayTs = new Date(2026, 11, 7, 21, 0, 0, 0).getTime()
    const claudeDir = path.join(homeDir, '.claude', 'projects', '-idle')
    fs.mkdirSync(claudeDir, { recursive: true })
    fs.writeFileSync(
      path.join(claudeDir, 'yest-only.jsonl'),
      JSON.stringify({
        type: 'assistant',
        requestId: 'req_yest_only',
        timestamp: new Date(yesterdayTs).toISOString(),
        message: {
          id: 'm_yest_only',
          role: 'assistant',
          model: 'claude-sonnet-4-5',
          usage: { input_tokens: 15_000, output_tokens: 1_500, cache_creation_input_tokens: 0, cache_read_input_tokens: 0 },
        },
      }) + '\n',
      'utf8',
    )

    const service = new UsageService({
      cpaEndpoint: 'http://127.0.0.1:8317',
      homeDir,
      memoTtlMs: 0,
      now: () => nowMs,
    })

    const summary = service.getSummary({ days: 1 })
    expect(summary.totals.totalTokens).toBe(0)
    expect(summary.today?.totals.totalTokens).toBe(0)
    expect(summary.today?.totals.requests).toBe(0)
    expect(summary.today?.totals.estimatedCostUsd).toBe(0)
    expect(summary.today?.activeSessions).toBe(0)
    expect(summary.today?.hourly).toEqual([])
    expect(summary.today?.yesterdayTotals?.totalTokens).toBe(16_500)
  })

  it('3. supports forceRefresh over WSS to bypass 10s scan memo immediately for live today usage updates', async () => {
    const fakeHome = makeTempDir('lework-today-refresh-')
    cleanupDirs.push(fakeHome)

    const claudeDir = path.join(fakeHome, '.claude', 'projects', '-live')
    fs.mkdirSync(claudeDir, { recursive: true })
    const logPath = path.join(claudeDir, 'live-sess.jsonl')
    const nowIso = new Date().toISOString()

    fs.writeFileSync(
      logPath,
      JSON.stringify({
        type: 'assistant',
        requestId: 'req_live_1',
        timestamp: nowIso,
        message: {
          id: 'msg_live_1',
          role: 'assistant',
          model: 'claude-sonnet-4-5',
          usage: { input_tokens: 10_000, output_tokens: 1_000, cache_creation_input_tokens: 0, cache_read_input_tokens: 0 },
        },
      }) + '\n',
      'utf8',
    )

    const usageService = new UsageService({
      cpaEndpoint: 'http://127.0.0.1:8317',
      homeDir: fakeHome,
      memoTtlMs: 60_000,
    })

    activeServer = new HubServer({
      config: {
        hubId: 'hub_today_refresh',
        name: 'TodayRefreshMac',
        role: 'slave',
        host: '127.0.0.1',
        port: 0,
        token: 'today-refresh-token',
        workspaceRoots: [repoRoot],
        cpaEndpoint: 'http://127.0.0.1:8317',
      },
      adapters: [new DiagnosticEchoAdapter()],
      hostInspector: new HostTaskInspector({ homeDir: fakeHome }),
      usageService,
    })

    const { port } = await activeServer.start()
    const client = new SimpleWsClient()
    await client.connect(`wss://127.0.0.1:${port}/v1/ws`)
    await client.call('hub.hello', {
      protocolVersion: PROTOCOL_VERSION,
      token: 'today-refresh-token',
      client: { name: 'lework-test', version: '0.9.17', platform: 'macos' },
    })

    const initial = await client.call<UsageSummaryResult>('usage.summary', { days: 1 })
    expect(initial.today?.totals.totalTokens).toBe(11_000)

    // Append another turn immediately within memo TTL
    fs.appendFileSync(
      logPath,
      JSON.stringify({
        type: 'assistant',
        requestId: 'req_live_2',
        timestamp: new Date().toISOString(),
        message: {
          id: 'msg_live_2',
          role: 'assistant',
          model: 'claude-sonnet-4-5',
          usage: { input_tokens: 5_000, output_tokens: 500, cache_creation_input_tokens: 0, cache_read_input_tokens: 0 },
        },
      }) + '\n',
      'utf8',
    )

    // Without forceRefresh, 60s memo still serves cached 11_000
    const cached = await client.call<UsageSummaryResult>('usage.summary', { days: 1 })
    expect(cached.today?.totals.totalTokens).toBe(11_000)

    // With forceRefresh: true, Hub bypasses memo and returns updated 16_500 immediately
    const refreshed = await client.call<UsageSummaryResult>('usage.summary', {
      days: 1,
      forceRefresh: true,
    })
    expect(refreshed.today?.totals.totalTokens).toBe(16_500)
    expect(refreshed.today?.totals.requests).toBe(2)

    client.close()
  })

  it('4. extracts todayRequests and todayTokens from CLIProxyAPI management usage payload (by_day and details fallback)', async () => {
    const nowMs = new Date(2026, 11, 8, 15, 0, 0, 0).getTime()
    const todayDate = localDateKey(nowMs)
    let mode: 'by_day' | 'details' = 'by_day'

    mockCpaServer = http.createServer((req, res) => {
      if (req.url === '/v1/models') {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify({ data: [{ id: 'claude-sonnet-4-5' }] }))
        return
      }
      if (req.url === '/v0/management/usage') {
        res.writeHead(200, { 'content-type': 'application/json' })
        if (mode === 'by_day') {
          res.end(
            JSON.stringify({
              usage: {
                total_requests: 50,
                success_count: 48,
                failure_count: 2,
                total_tokens: 1_200_000,
                requests_by_day: {
                  '2026-12-07': 32,
                  [todayDate]: 18,
                },
                tokens_by_day: {
                  '2026-12-07': 800_000,
                  [todayDate]: 400_000,
                },
                apis: {
                  '/v1/messages': {
                    models: {
                      'claude-sonnet-4-5': { total_requests: 50, total_tokens: 1_200_000 },
                    },
                  },
                },
              },
            }),
          )
        } else {
          res.end(
            JSON.stringify({
              usage: {
                total_requests: 3,
                total_tokens: 90_000,
                apis: {
                  '/v1/messages': {
                    models: {
                      'claude-sonnet-4-5': {
                        total_requests: 3,
                        total_tokens: 90_000,
                        details: [
                          {
                            timestamp: new Date(2026, 11, 7, 10, 0, 0).toISOString(),
                            tokens: { total_tokens: 50_000 },
                          },
                          {
                            timestamp: new Date(2026, 11, 8, 11, 0, 0).toISOString(),
                            tokens: { total_tokens: 25_000 },
                          },
                          {
                            timestamp: new Date(2026, 11, 8, 14, 0, 0).toISOString(),
                            tokens: { total_tokens: 15_000 },
                          },
                        ],
                      },
                    },
                  },
                },
              },
            }),
          )
        }
        return
      }
      res.writeHead(404)
      res.end()
    })
    await new Promise<void>(resolve => mockCpaServer!.listen(0, '127.0.0.1', () => resolve()))
    const cpaPort = (mockCpaServer.address() as { port: number }).port

    const service = new UsageService({
      cpaEndpoint: `http://127.0.0.1:${cpaPort}`,
      cpaManagementKey: 'secret',
      now: () => nowMs,
    })

    const byDayRes: ProxyUsageResult = await service.getProxyUsage()
    expect(Methods['usage.proxy'].result.parse(byDayRes)).toBeTruthy()
    expect(byDayRes.todayRequests).toBe(18)
    expect(byDayRes.todayTokens).toBe(400_000)

    mode = 'details'
    const detailsRes: ProxyUsageResult = await service.getProxyUsage()
    expect(Methods['usage.proxy'].result.parse(detailsRes)).toBeTruthy()
    expect(detailsRes.todayRequests).toBe(2)
    expect(detailsRes.todayTokens).toBe(40_000)
  })
})
