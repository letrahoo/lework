import fs from 'node:fs'
import http from 'node:http'
import { createRequire } from 'node:module'
import os from 'node:os'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { afterEach, describe, expect, it } from 'vitest'
import WebSocket from 'ws'
import { PROTOCOL_VERSION, type AgentEvent, type SessionMeta } from '@lework/protocol'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { ModelRegistry } from '../src/registry/model-registry.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { AUTO_TITLE_VERSION, SessionMetadataStore } from '../src/storage/session-metadata.ts'
import {
  DEFAULT_TITLE_MAX_DISPLAY_WIDTH,
  extractSessionTitleSignals,
  generateHeuristicSessionTitle,
  generateLlmSessionTitle,
  inferProjectScope,
  measureTitleDisplayWidth,
  resolveHostAutoTitleFallbackCandidate,
  sanitizeSessionTitle,
  shouldAttemptAutoTitleRefresh,
} from '../src/storage/session-title.ts'

function mkSessionMeta(overrides: Partial<SessionMeta> = {}): SessionMeta {
  return {
    id: 'sess_1',
    engineId: 'claude',
    cwd: '/Users/dev/personal/lework',
    workspaces: ['/Users/dev/personal/lework'],
    title: 'Claude Code · lework',
    state: 'idle',
    createdAt: 1_000,
    updatedAt: 2_000,
    lastSeq: 1,
    ...overrides,
  }
}

describe('Claude-style concise AI session auto-title engine', () => {
  it('strips stubborn <Scope>-<Module>- prefixes, quotes, labels, and enforces concise display width', () => {
    expect(
      sanitizeSessionTitle('标题：「lework-sidebar-项目分组与折叠。」', {
        scope: 'lework',
        candidateModules: ['sidebar'],
      }),
    ).toBe('项目分组与折叠')

    expect(
      sanitizeSessionTitle('gecko-sdk-downloader-离线包校验修复', {
        scope: 'gecko-sdk',
        candidateModules: ['downloader'],
      }),
    ).toBe('离线包校验修复')

    expect(
      sanitizeSessionTitle('[lework] 通用: 发版流程优化', {
        scope: 'lework',
      }),
    ).toBe('发版流程优化')

    expect(
      sanitizeSessionTitle('lework-lework-hub-自动标题生成与上下文同步优化方案超长标题测试', {
        scope: 'lework',
        candidateModules: ['hub'],
      }),
    ).toSatisfy(
      (v: string) =>
        !v.startsWith('lework') &&
        !v.startsWith('hub') &&
        measureTitleDisplayWidth(v) <= DEFAULT_TITLE_MAX_DISPLAY_WIDTH,
    )

    // Keeps clean natural Chinese and English titles intact without chopping words
    expect(sanitizeSessionTitle('修复 AGY 会话隔离', { scope: 'lework' })).toBe('修复 AGY 会话隔离')
    expect(sanitizeSessionTitle('Fix Tailscale handshake', { scope: 'lework' })).toBe(
      'Fix Tailscale handshake',
    )
    expect(
      sanitizeSessionTitle('Fix Tailscale peer verification across reconnects', {
        scope: 'lework',
      }),
    ).toBe('Fix Tailscale peer')
  })

  it('infers clean project scope from worktree baseRepoPath and ignores generic home dirs', () => {
    const wtMeta = mkSessionMeta({
      cwd: '/Users/dev/.lework-worktrees/lework/feat-grouping',
      worktree: {
        baseRepoPath: '/Users/dev/personal/lework',
        worktreePath: '/Users/dev/.lework-worktrees/lework/feat-grouping',
        branch: 'lework/feat-grouping',
      },
    })
    expect(inferProjectScope(wtMeta, '/Users/dev').scope).toBe('lework')

    const homeMeta = mkSessionMeta({
      cwd: '/Users/dev',
      workspaces: ['/Users/dev'],
    })
    expect(inferProjectScope(homeMeta, '/Users/dev').scope).toBeUndefined()
  })

  it('generates concise prefix-free fallback heuristic titles without scope or module dashes', () => {
    const meta = mkSessionMeta()
    const events: AgentEvent[] = [
      {
        seq: 0,
        sessionId: meta.id,
        ts: 1_000,
        type: 'message.user',
        messageId: 'u1',
        text: '请帮我优化左侧边栏会话列表，按项目目录聚合折叠，方便找任务。',
      },
      {
        seq: 1,
        sessionId: meta.id,
        ts: 1_100,
        type: 'tool.call',
        toolCallId: 't1',
        title: 'Edit DesktopSidebar.kt',
        kind: 'edit',
        status: 'completed',
        locations: [
          '/Users/dev/personal/lework/app/shared/src/commonMain/kotlin/dev/lework/ui/desktop/DesktopSidebar.kt',
        ],
      },
      {
        seq: 2,
        sessionId: meta.id,
        ts: 1_200,
        type: 'message.user',
        messageId: 'u2',
        text: '好的，继续推进',
      },
    ]

    const res = generateHeuristicSessionTitle(meta, events, '/Users/dev')
    expect(res).not.toBeNull()
    expect(res!.title).toBe('优化左侧边栏会话列表')
    expect(res!.title).not.toContain('lework-')
    expect(res!.title).not.toContain('sidebar-')
    expect(res!.title).not.toContain('好的')
    expect(measureTitleDisplayWidth(res!.title)).toBeLessThanOrEqual(DEFAULT_TITLE_MAX_DISPLAY_WIDTH)
  })

  it('handles numbered multi-feature requests concisely without project prefixes', () => {
    const meta = mkSessionMeta({
      cwd: '/Users/dev/work/gecko-sdk',
      workspaces: ['/Users/dev/work/gecko-sdk'],
    })
    const events: AgentEvent[] = [
      {
        seq: 0,
        sessionId: meta.id,
        ts: 1_000,
        type: 'message.user',
        messageId: 'u1',
        text: '支持两个功能：\n1. 根据会话上下文自动更新会话标题，精简明了\n2. 按目录粒度聚合左侧会话信息',
      },
    ]

    const res = generateHeuristicSessionTitle(meta, events, '/Users/dev')
    expect(res).not.toBeNull()
    expect(res!.title).not.toContain('gecko-sdk')
    expect(res!.title).toContain('与')
    expect(measureTitleDisplayWidth(res!.title)).toBeLessThanOrEqual(DEFAULT_TITLE_MAX_DISPLAY_WIDTH)
  })

  it('supports OpenAI-chat, Anthropic-messages, wireApi fallback, and Claude CLI haiku naming', async () => {
    const meta = mkSessionMeta()
    const signals = extractSessionTitleSignals(
      meta,
      [
        {
          seq: 0,
          sessionId: meta.id,
          ts: 1_000,
          type: 'message.user',
          messageId: 'u1',
          text: '修复 AGY 会话隔离和流式事件串台问题',
        },
      ],
      '/Users/dev',
    )

    const openaiTitle = await generateLlmSessionTitle(
      {
        kind: 'http',
        providerId: 'cpa_local',
        providerName: 'CPA',
        baseUrl: 'http://127.0.0.1:8317',
        apiKey: 'test-key',
        wireApis: ['openai-chat'],
        modelId: 'gpt-5-mini',
      },
      signals,
      {
        fetchImpl: (async () =>
          new Response(
            JSON.stringify({
              choices: [{ message: { content: '标题: "lework-修复 AGY 会话隔离。"\n额外说明' } }],
            }),
            { status: 200, headers: { 'content-type': 'application/json' } },
          )) as typeof fetch,
      },
    )
    expect(openaiTitle).toBe('修复 AGY 会话隔离')

    // Multi-wireApi fallback: Claude model tries /v1/messages first, falls back to /v1/chat/completions on 404
    const visitedUrls: string[] = []
    const fallbackTitle = await generateLlmSessionTitle(
      {
        kind: 'http',
        providerId: 'cpa_local',
        providerName: 'CPA',
        baseUrl: 'http://127.0.0.1:8317',
        apiKey: 'test-key',
        wireApis: ['anthropic-messages', 'openai-chat'],
        modelId: 'claude-haiku-4-5',
      },
      signals,
      {
        fetchImpl: (async (input: string | URL | Request) => {
          const url = String(input)
          visitedUrls.push(url)
          if (url.endsWith('/v1/messages')) {
            return new Response('not supported', { status: 404 })
          }
          return new Response(
            JSON.stringify({
              choices: [{ message: { content: 'AGY 多会话流式隔离' } }],
            }),
            { status: 200, headers: { 'content-type': 'application/json' } },
          )
        }) as typeof fetch,
      },
    )
    expect(visitedUrls).toEqual([
      'http://127.0.0.1:8317/v1/messages',
      'http://127.0.0.1:8317/v1/chat/completions',
    ])
    expect(fallbackTitle).toBe('AGY 多会话流式隔离')

    // Claude CLI headless haiku candidate invokes with --no-session-persistence and --tools ""
    let capturedArgs: string[] = []
    const cliTitle = await generateLlmSessionTitle(
      {
        kind: 'claude-cli',
        providerId: 'sub_claude',
        providerName: 'Claude Code CLI',
        binaryPath: '/usr/local/bin/claude',
        modelId: 'haiku',
      },
      signals,
      {
        execClaudeCliImpl: async ({ args }) => {
          capturedArgs = args
          return '修复 AGY 会话串台\n'
        },
      },
    )
    expect(capturedArgs).toContain('--no-session-persistence')
    expect(capturedArgs).toContain('--tools')
    expect(capturedArgs).toContain('--model')
    expect(capturedArgs).toContain('haiku')
    expect(cliTitle).toBe('修复 AGY 会话串台')
  })

  it('resolves host ~/.claude/settings.json credentials for AI naming when external providers are absent', () => {
    const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-claude-title-env-'))
    try {
      const claudeDir = path.join(tmpHome, '.claude')
      fs.mkdirSync(claudeDir, { recursive: true })
      fs.writeFileSync(
        path.join(claudeDir, 'settings.json'),
        JSON.stringify({
          env: {
            ANTHROPIC_BASE_URL: 'https://proxy.example.invalid/anthropic',
            ANTHROPIC_AUTH_TOKEN: 'tok_test_123',
            ANTHROPIC_DEFAULT_HAIKU_MODEL: 'claude-haiku-4-5-custom',
          },
        }),
      )
      const resolved = resolveHostAutoTitleFallbackCandidate({
        homeDir: tmpHome,
        allowProcessEnv: false,
        allowClaudeCli: false,
      })
      expect(resolved).toMatchObject({
        kind: 'http',
        providerId: 'claude_local_env',
        baseUrl: 'https://proxy.example.invalid/anthropic',
        apiKey: 'tok_test_123',
        modelId: 'claude-haiku-4-5-custom',
        wireApis: ['anthropic-messages'],
      })
    } finally {
      fs.rmSync(tmpHome, { recursive: true, force: true })
    }
  })

  it('prefers claude-haiku over other fast models in ModelRegistry.resolveAutoTitleCandidate', async () => {
    const prevHome = process.env.LEWORK_HOME
    const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-reg-haiku-'))
    let mockServer: http.Server | null = null
    try {
      process.env.LEWORK_HOME = tmpHome
      mockServer = http.createServer((req, res) => {
        if (req.url === '/v1/models') {
          res.writeHead(200, { 'content-type': 'application/json' })
          res.end(
            JSON.stringify({
              data: [
                { id: 'claude-opus-4-6' },
                { id: 'gpt-5-mini' },
                { id: 'claude-haiku-4-5' },
              ],
            }),
          )
          return
        }
        res.writeHead(404)
        res.end()
      })
      await new Promise<void>(resolve => mockServer!.listen(0, '127.0.0.1', () => resolve()))
      const addr = mockServer.address()
      const port = typeof addr === 'object' && addr ? addr.port : 0

      const registry = new ModelRegistry('hub_haiku_test', `http://127.0.0.1:${port}`)
      await registry.ensureProvidersProbedForAutoTitle()
      const picked = registry.resolveAutoTitleCandidate()
      expect(picked?.kind).toBe('http')
      expect(picked?.modelId).toBe('claude-haiku-4-5')
    } finally {
      if (mockServer) await new Promise<void>(resolve => mockServer!.close(() => resolve()))
      if (prevHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevHome
      fs.rmSync(tmpHome, { recursive: true, force: true })
    }
  })

  it('respects native AI titles and keeps LLM titles stable on host and Hub sessions', () => {
    // Native AI title is never overwritten automatically
    expect(
      shouldAttemptAutoTitleRefresh({
        hasCustomTitle: false,
        hasNativeTitle: true,
        isHostSession: true,
        currentSignalCount: 5,
        hasLlmCandidate: true,
      }),
    ).toEqual({ shouldRunHeuristic: false, shouldRunLlm: false })

    // Host sessions never downgrade to heuristic when no LLM candidate is available
    expect(
      shouldAttemptAutoTitleRefresh({
        hasCustomTitle: false,
        hasNativeTitle: false,
        isHostSession: true,
        currentSignalCount: 3,
        hasLlmCandidate: false,
      }),
    ).toEqual({ shouldRunHeuristic: false, shouldRunLlm: false })

    // Once a Hub session has an LLM title from >=2 signals, it stays stable
    expect(
      shouldAttemptAutoTitleRefresh({
        hasCustomTitle: false,
        isHostSession: false,
        existingAutoTitle: '优化侧边栏分组',
        existingSource: 'llm',
        existingSignalCount: 2,
        currentSignalCount: 6,
        hasLlmCandidate: true,
      }),
    ).toEqual({ shouldRunHeuristic: false, shouldRunLlm: false })
  })
})

describe('Host native AI title parsing (Claude ai-title/summary & AGY conversation_summaries)', () => {
  const dirs: string[] = []

  afterEach(() => {
    for (const d of dirs.splice(0)) {
      fs.rmSync(d, { recursive: true, force: true })
    }
  })

  it('reads Claude ai-title / summary and prioritizes AGY conversation_summaries title over raw prompt', () => {
    const home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-native-titles-'))
    dirs.push(home)

    // 1. Claude session with native ai-title
    const claudeProjDir = path.join(home, '.claude', 'projects', '-tmp-demo')
    fs.mkdirSync(claudeProjDir, { recursive: true })
    const claudeId = '11112222-3333-4444-5555-666677778888'
    fs.writeFileSync(
      path.join(claudeProjDir, `${claudeId}.jsonl`),
      [
        JSON.stringify({
          type: 'user',
          cwd: '/tmp/demo',
          message: {
            role: 'user',
            content: '请帮我把超长的一段话提炼成 Claude 风格的简洁会话标题并去掉前缀',
          },
        }),
        JSON.stringify({
          type: 'ai-title',
          aiTitle: '优化会话 AI 命名',
        }),
      ].join('\n') + '\n',
    )

    // 2. AGY session with conversation_summaries.db AI title
    const agyRoot = path.join(home, '.gemini', 'antigravity-cli')
    const agyConvId = 'agy-conv-summary-1'
    const agyLogsDir = path.join(agyRoot, 'brain', agyConvId, '.system_generated', 'logs')
    fs.mkdirSync(agyLogsDir, { recursive: true })
    fs.writeFileSync(
      path.join(agyLogsDir, 'transcript.jsonl'),
      JSON.stringify({
        step_index: 0,
        type: 'USER_INPUT',
        created_at: new Date().toISOString(),
        content: '<USER_REQUEST>\n这是一段很长的原始首条用户提问内容用来验证优先展示摘要标题\n</USER_REQUEST>',
      }) + '\n',
    )
    const req = createRequire(import.meta.url)
    const { DatabaseSync } = req('node:sqlite') as any
    const db = new DatabaseSync(path.join(agyRoot, 'conversation_summaries.db'))
    db.exec(`
      CREATE TABLE conversation_summaries (
        conversation_id TEXT PRIMARY KEY,
        title TEXT NOT NULL DEFAULT '',
        workspace_uris TEXT NOT NULL DEFAULT '',
        parent_conversation_id TEXT NOT NULL DEFAULT '',
        nesting_depth INTEGER NOT NULL DEFAULT 0
      );
    `)
    db.prepare(
      'INSERT INTO conversation_summaries (conversation_id, title, workspace_uris, parent_conversation_id, nesting_depth) VALUES (?, ?, ?, ?, ?)',
    ).run(agyConvId, '优化 AGY 会话标题', JSON.stringify([pathToFileURL(home).href]), '', 0)
    db.close()

    const inspector = new HostTaskInspector({ homeDir: home })
    const sessions = inspector.discoverHostSessions(true)

    const claudeMeta = sessions.find(s => s.id === `host:claude:${claudeId}`)
    expect(claudeMeta?.title).toBe('优化会话 AI 命名')
    expect(inspector.getHostSession(`host:claude:${claudeId}`)?.nativeTitleKind).toBe('ai')

    const agyMeta = sessions.find(s => s.id === `host:agy:${agyConvId}`)
    expect(agyMeta?.title).toBe('优化 AGY 会话标题')
    expect(inspector.getHostSession(`host:agy:${agyConvId}`)?.nativeTitleKind).toBe('ai')
  })
})

describe('SessionMetadataStore autoTitle v2 migration, precedence and persistence', () => {
  const dirs: string[] = []

  afterEach(() => {
    for (const d of dirs.splice(0)) {
      fs.rmSync(d, { recursive: true, force: true })
    }
  })

  it('ignores legacy v1 prefixed autoTitle on disk while preserving customTitle and writing v2 autoTitle', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-title-v1-migrate-'))
    dirs.push(dir)
    const metaPath = path.join(dir, 'session-meta.json')

    // Simulate legacy PR #54 session-meta.json (missing autoTitleVersion)
    fs.writeFileSync(
      metaPath,
      JSON.stringify({
        version: 1,
        records: {
          'host:claude:legacy-1': {
            autoTitle: 'lework-sidebar-项目分组与折叠',
            autoTitleSource: 'llm',
            autoTitleSignalCount: 3,
            updatedAt: 1_000,
          },
          'host:claude:legacy-custom': {
            autoTitle: 'lework-hub-旧自动标题',
            customTitle: '用户手动锁定标题',
            updatedAt: 1_000,
          },
        },
      }),
    )

    const store = new SessionMetadataStore(metaPath)
    const legacyApplied = store.applyToMeta(
      mkSessionMeta({ id: 'host:claude:legacy-1', title: '原始自然标题' }),
    )
    expect(legacyApplied.title).toBe('原始自然标题')
    expect(legacyApplied.autoTitle).toBeUndefined()

    const customApplied = store.applyToMeta(
      mkSessionMeta({ id: 'host:claude:legacy-custom', title: '原始自然标题' }),
    )
    expect(customApplied.title).toBe('用户手动锁定标题')
    expect(customApplied.customTitle).toBe('用户手动锁定标题')
    expect(customApplied.autoTitle).toBeUndefined()

    // Writing a new v2 autoTitle persists autoTitleVersion = AUTO_TITLE_VERSION and applies cleanly
    store.setAutoTitle('host:claude:legacy-1', '侧边栏项目分组', {
      source: 'llm',
      signalCount: 3,
    })
    expect(store.get('host:claude:legacy-1')?.autoTitleVersion).toBe(AUTO_TITLE_VERSION)
    const reloaded = new SessionMetadataStore(metaPath)
    const upgraded = reloaded.applyToMeta(
      mkSessionMeta({ id: 'host:claude:legacy-1', title: '原始自然标题' }),
    )
    expect(upgraded.title).toBe('侧边栏项目分组')
    expect(upgraded.autoTitle).toBe('侧边栏项目分组')
  })

  it('enforces customTitle > autoTitle > raw title and links across hub/host aliases', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-title-meta-'))
    dirs.push(dir)
    const metaPath = path.join(dir, 'session-meta.json')
    const store = new SessionMetadataStore(metaPath)
    const base = mkSessionMeta({ id: 'sess_hub_1', title: 'Claude Code · lework' })

    store.setAutoTitle('sess_hub_1', '自动标题生成优化', {
      source: 'heuristic',
      signalCount: 2,
    })
    const withAuto = store.applyToMeta(base)
    expect(withAuto.title).toBe('自动标题生成优化')
    expect(withAuto.autoTitle).toBe('自动标题生成优化')
    expect(withAuto.customTitle).toBeUndefined()

    // Manual rename overrides autoTitle while preserving autoTitle underneath
    store.rename('sess_hub_1', '我的手动命名')
    const withCustom = store.applyToMeta(base)
    expect(withCustom.title).toBe('我的手动命名')
    expect(withCustom.customTitle).toBe('我的手动命名')
    expect(withCustom.autoTitle).toBe('自动标题生成优化')

    // Linking hub <-> host propagates both customTitle and autoTitle
    store.linkAlias('sess_hub_1', 'host:claude:native-uuid-1')
    const reloaded = new SessionMetadataStore(metaPath)
    const hostApplied = reloaded.applyToMeta({
      ...base,
      id: 'host:claude:native-uuid-1',
    })
    expect(hostApplied.title).toBe('我的手动命名')
    expect(hostApplied.autoTitle).toBe('自动标题生成优化')

    // Clearing customTitle falls back cleanly to autoTitle
    reloaded.rename('sess_hub_1', '')
    const restored = reloaded.applyToMeta(base)
    expect(restored.title).toBe('自动标题生成优化')
    expect(restored.customTitle).toBeUndefined()
  })
})

describe('HubServer Claude-style AI auto-title & session.regenerateTitle E2E', () => {
  const prevHome = process.env.LEWORK_HOME
  const tempDirs: string[] = []
  let hub: HubServer | null = null
  let mockLlmServer: http.Server | null = null

  afterEach(async () => {
    if (hub) {
      await hub.stop()
      hub = null
    }
    if (mockLlmServer) {
      await new Promise<void>(resolve => mockLlmServer!.close(() => resolve()))
      mockLlmServer = null
    }
    if (prevHome === undefined) delete process.env.LEWORK_HOME
    else process.env.LEWORK_HOME = prevHome
    for (const d of tempDirs.splice(0)) {
      fs.rmSync(d, { recursive: true, force: true })
    }
  })

  it('auto-titles new sessions via AI without manual provider.probe, respects customTitle, and supports regenerateTitle', async () => {
    const leworkHome = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-autotitle-home-'))
    const repoRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-autotitle-root-'))
    const projectDir = path.join(repoRoot, 'lework')
    fs.mkdirSync(projectDir, { recursive: true })
    tempDirs.push(leworkHome, repoRoot)
    process.env.LEWORK_HOME = leworkHome

    let llmCallCount = 0
    mockLlmServer = http.createServer((req, res) => {
      if (req.method === 'GET' && req.url === '/v1/models') {
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify({ data: [{ id: 'gpt-5-mini' }] }))
        return
      }
      if (req.method === 'POST' && req.url === '/v1/chat/completions') {
        llmCallCount++
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(
          JSON.stringify({
            // Even if a stubborn model emits a legacy scope-module prefix, Hub strips it cleanly
            choices: [{ message: { content: 'lework-sidebar-优化侧边栏与标题' } }],
          }),
        )
        return
      }
      res.writeHead(404)
      res.end()
    })
    await new Promise<void>(resolve => mockLlmServer!.listen(0, '127.0.0.1', () => resolve()))
    const llmAddr = mockLlmServer.address()
    const llmPort = typeof llmAddr === 'object' && llmAddr ? llmAddr.port : 0

    hub = new HubServer({
      config: {
        hubId: 'hub_title_test',
        name: 'TitleTestHub',
        role: 'standalone',
        host: '127.0.0.1',
        port: 0,
        token: 'test-token-auto-title-1234',
        workspaceRoots: [repoRoot],
        cpaEndpoint: `http://127.0.0.1:${llmPort}`,
      },
      adapters: [new DiagnosticEchoAdapter()],
    })
    const { port } = await hub.start()

    const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
    await new Promise<void>((resolve, reject) => {
      ws.once('open', () => resolve())
      ws.once('error', reject)
    })

    let nextId = 1
    const pending = new Map<number, { resolve: (v: unknown) => void; reject: (e: Error) => void }>()
    const updates: SessionMeta[] = []
    ws.on('message', raw => {
      const msg = JSON.parse(String(raw)) as {
        id?: number
        method?: string
        params?: { session?: SessionMeta }
        result?: unknown
        error?: { message: string }
      }
      if (msg.method === 'session.updated' && msg.params?.session) {
        updates.push(msg.params.session)
        return
      }
      if (typeof msg.id === 'number' && pending.has(msg.id)) {
        const p = pending.get(msg.id)!
        pending.delete(msg.id)
        if (msg.error) p.reject(new Error(msg.error.message))
        else p.resolve(msg.result)
      }
    })
    const rpc = <T>(method: string, params?: unknown): Promise<T> =>
      new Promise((resolve, reject) => {
        const id = nextId++
        pending.set(id, { resolve: resolve as (v: unknown) => void, reject })
        ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
      })

    try {
      await rpc('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token: 'test-token-auto-title-1234',
        client: { name: 'test-desktop', version: '0.9.3', platform: 'macos' },
      })

      // Deliberately do NOT call provider.probe manually — Hub must auto-probe lazily for AI naming!
      const created = await rpc<{ session: SessionMeta }>('session.create', {
        engineId: 'mock',
        cwd: projectDir,
      })
      const sid = created.session.id

      await rpc('session.prompt', {
        sessionId: sid,
        text: '请帮我优化左侧边栏，按项目目录聚合折叠并自动更新会话标题',
      })

      const deadline = Date.now() + 4_000
      while (Date.now() < deadline) {
        if (updates.some(u => u.id === sid && u.title === '优化侧边栏与标题')) {
          break
        }
        await new Promise(r => setTimeout(r, 40))
      }

      const latestAuto = [...updates].reverse().find(u => u.id === sid)
      expect(latestAuto?.title).toBe('优化侧边栏与标题')
      expect(latestAuto?.autoTitle).toBe('优化侧边栏与标题')
      expect(llmCallCount).toBeGreaterThanOrEqual(1)

      // Manual rename sets customTitle and locks against auto-override on subsequent turns
      const renamed = await rpc<{ session: SessionMeta }>('session.rename', {
        sessionId: sid,
        title: '人工锁定标题',
      })
      expect(renamed.session.title).toBe('人工锁定标题')
      expect(renamed.session.customTitle).toBe('人工锁定标题')

      await rpc('session.prompt', {
        sessionId: sid,
        text: '继续完善移动端抽屉交互与单元测试',
      })
      await new Promise(r => setTimeout(r, 200))

      const listed = await rpc<{ sessions: SessionMeta[] }>('session.list')
      const afterSecondTurn = listed.sessions.find(s => s.id === sid)
      expect(afterSecondTurn?.title).toBe('人工锁定标题')
      expect(afterSecondTurn?.customTitle).toBe('人工锁定标题')

      // Explicit session.regenerateTitle clears customTitle and refreshes crisp AI title
      const regenerated = await rpc<{ session: SessionMeta }>('session.regenerateTitle', {
        sessionId: sid,
      })
      expect(regenerated.session.customTitle).toBeUndefined()
      expect(regenerated.session.autoTitle).toBe('优化侧边栏与标题')
      expect(regenerated.session.title).toBe('优化侧边栏与标题')
    } finally {
      ws.close()
    }
  })
})
