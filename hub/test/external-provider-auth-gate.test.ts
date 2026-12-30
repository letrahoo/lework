import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ErrorCode, type EngineCapabilities, type EngineStatus } from '@lework/protocol'
import { PiEngineAdapter } from '../src/engines/pi-adapter.ts'
import type { EngineAdapter, EngineSession, EngineSessionInit } from '../src/engines/types.ts'
import { ModelRegistry } from '../src/registry/model-registry.ts'
import { SessionManager } from '../src/session-manager.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

let tmpDir: string

beforeEach(() => {
  tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-ext-auth-gate-'))
  vi.stubEnv('HOME', tmpDir)
  vi.stubEnv('LEWORK_HOME', path.join(tmpDir, 'hub'))
  vi.stubEnv('LEWORK_CPA_CONFIG', path.join(tmpDir, 'hub', 'cpa-config.yaml'))
  vi.stubEnv('LEWORK_CPA_KEY', '')
  vi.stubEnv('ANTHROPIC_BASE_URL', '')
  vi.stubEnv('ANTHROPIC_API_KEY', '')
  vi.stubEnv('ANTHROPIC_AUTH_TOKEN', '')
  vi.stubEnv('OPENAI_BASE_URL', '')
  vi.stubEnv('OPENAI_API_KEY', '')
})

afterEach(() => {
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
  fs.rmSync(tmpDir, { recursive: true, force: true })
})

class StubCliAdapter implements EngineAdapter {
  readonly kind = 'cli' as const
  readonly openCalls: EngineSessionInit[] = []
  probeCalls = 0

  constructor(
    readonly id: string,
    readonly displayName: string,
    private readonly status: EngineStatus,
  ) {}

  async probe(): Promise<EngineStatus> {
    this.probeCalls += 1
    return this.status
  }

  capabilities(): EngineCapabilities {
    return {
      permissions: true,
      images: true,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
    }
  }

  async openSession(init: EngineSessionInit): Promise<EngineSession> {
    this.openCalls.push(init)
    const nativeId = init.resumeNativeId ?? `native_${this.id}_${this.openCalls.length}`
    init.onNativeSessionLinked?.(nativeId)
    return {
      sessionId: init.sessionId,
      cwd: init.cwd,
      isAlive: () => true,
      prompt: async turnId => {
        init.emit({ type: 'session.state', state: 'running' })
        init.emit({ type: 'message.assistant.delta', messageId: `m_${turnId}`, text: 'ok' })
        init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
        init.emit({ type: 'session.state', state: 'idle' })
      },
      cancel: async () => {},
      respondPermission: async () => {},
      close: async () => {},
    }
  }
}

describe('External Provider Auth Gate in SessionManager.resolveEngine', () => {
  it('allows Claude and Codex sessions via any healthy custom external provider even when host CLI authStatus is required', async () => {
    const fetchStub = vi.fn().mockImplementation(async (url: string, init?: RequestInit) => {
      if (url === 'http://127.0.0.1:19999/v1/models') {
        const headers = new Headers(init?.headers)
        if (headers.get('authorization') !== 'Bearer custom-gateway-token') {
          return new Response('', { status: 401 })
        }
        return Response.json({
          data: [{ id: 'custom-model-a' }, { id: 'custom-model-b' }],
        })
      }
      return new Response('', { status: 503 })
    })
    vi.stubGlobal('fetch', fetchStub)

    const registry = new ModelRegistry('hub_ext', 'http://127.0.0.1:1')
    await registry.upsertProvider({
      id: 'prov_custom_gateway',
      name: 'Custom Gateway',
      adapter: 'generic',
      baseUrl: 'http://127.0.0.1:19999',
      apiKey: 'custom-gateway-token',
      wireApis: ['openai-responses', 'anthropic-messages'],
      enabledEngines: ['claude', 'codex'],
    })

    const claudeAdapter = new StubCliAdapter('claude', 'Claude Code', {
      installed: true,
      ready: false,
      authStatus: 'required',
    })
    const codexAdapter = new StubCliAdapter('codex', 'Codex', {
      installed: true,
      ready: false,
      authStatus: 'required',
    })

    const sm = new SessionManager(
      [tmpDir],
      [claudeAdapter, codexAdapter],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      registry,
      new HostTaskInspector({ homeDir: tmpDir }),
    )

    // listEngines marks both engines ready because an external route is healthy
    const engines = await sm.listEngines()
    expect(engines.find(e => e.id === 'claude')?.status).toMatchObject({
      installed: true,
      ready: true,
      authStatus: 'required',
    })
    expect(engines.find(e => e.id === 'codex')?.status).toMatchObject({
      installed: true,
      ready: true,
      authStatus: 'required',
    })

    // Claude session with explicit model on custom external provider succeeds
    const claudeSession = await sm.createSession({
      engineId: 'claude',
      cwd: tmpDir,
      providerId: 'prov_custom_gateway',
      modelId: 'custom-model-b',
    })
    expect(claudeSession.providerId).toBe('prov_custom_gateway')
    expect(claudeAdapter.openCalls).toHaveLength(1)
    expect(claudeAdapter.openCalls[0]?.env).toMatchObject({
      ANTHROPIC_BASE_URL: 'http://127.0.0.1:19999',
      ANTHROPIC_API_KEY: 'custom-gateway-token',
      ANTHROPIC_AUTH_TOKEN: '',
      ANTHROPIC_MODEL: 'custom-model-b',
    })

    // Claude session with omitted model refreshes provider before resolving default ANTHROPIC_MODEL
    const freshRegistry = new ModelRegistry('hub_ext', 'http://127.0.0.1:1')
    const freshSm = new SessionManager(
      [tmpDir],
      [claudeAdapter],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      freshRegistry,
      new HostTaskInspector({ homeDir: tmpDir }),
    )
    await freshSm.createSession({
      engineId: 'claude',
      cwd: tmpDir,
      providerId: 'prov_custom_gateway',
    })
    expect(claudeAdapter.openCalls[1]?.env?.ANTHROPIC_MODEL).toBe('custom-model-a')

    // Codex session on custom external provider also succeeds without native Codex login
    const codexSession = await sm.createSession({
      engineId: 'codex',
      cwd: tmpDir,
      providerId: 'prov_custom_gateway',
      modelId: 'custom-model-a',
    })
    expect(codexSession.providerId).toBe('prov_custom_gateway')
    expect(codexAdapter.openCalls).toHaveLength(1)
    expect(codexAdapter.openCalls[0]?.env).toMatchObject({
      OPENAI_BASE_URL: 'http://127.0.0.1:19999/v1',
      OPENAI_API_KEY: 'custom-gateway-token',
      LEWORK_PROVIDER_NAME: 'Custom Gateway',
      LEWORK_CODEX_WIRE_API: 'responses',
    })

    // Native routes still enforce host CLI authorization when authStatus === 'required'
    await expect(
      sm.createSession({ engineId: 'claude', cwd: tmpDir, providerId: 'sub_claude' }),
    ).rejects.toMatchObject({
      code: ErrorCode.EngineUnavailable,
      message: '请先在主机上完成授权',
    })
    await expect(
      sm.createSession({ engineId: 'claude', cwd: tmpDir }),
    ).rejects.toMatchObject({
      code: ErrorCode.EngineUnavailable,
      message: '请先在主机上完成授权',
    })
  })

  it('allows resuming a host Claude session via prompt with a custom external provider when native CLI is unauthenticated', async () => {
    const fetchStub = vi.fn().mockImplementation(async () =>
      Response.json({ data: [{ id: 'custom-model-a' }] }),
    )
    vi.stubGlobal('fetch', fetchStub)

    const nativeId = '11111111-2222-3333-4444-555555555555'
    const projDir = path.join(tmpDir, '.claude', 'projects', '-proj')
    fs.mkdirSync(projDir, { recursive: true })
    fs.writeFileSync(
      path.join(projDir, `${nativeId}.jsonl`),
      [
        JSON.stringify({
          type: 'user',
          cwd: tmpDir,
          timestamp: new Date().toISOString(),
          message: { role: 'user', content: 'previous prompt' },
        }),
        JSON.stringify({
          type: 'assistant',
          cwd: tmpDir,
          timestamp: new Date().toISOString(),
          message: { role: 'assistant', content: [{ type: 'text', text: 'previous answer' }] },
        }),
      ].join('\n') + '\n',
    )

    const registry = new ModelRegistry('hub_ext', 'http://127.0.0.1:1')
    await registry.upsertProvider({
      id: 'prov_custom_gateway',
      name: 'Custom Gateway',
      adapter: 'generic',
      baseUrl: 'http://127.0.0.1:19999',
      apiKey: 'custom-gateway-token',
      wireApis: ['anthropic-messages'],
      enabledEngines: ['claude'],
    })

    const claudeAdapter = new StubCliAdapter('claude', 'Claude Code', {
      installed: true,
      ready: false,
      authStatus: 'required',
    })
    const sm = new SessionManager(
      [tmpDir],
      [claudeAdapter],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      registry,
      new HostTaskInspector({ homeDir: tmpDir }),
    )

    const result = await sm.prompt(`host:claude:${nativeId}`, 'follow up', {
      providerId: 'prov_custom_gateway',
      modelId: 'custom-model-a',
    })
    expect(result.turnId).toBeTruthy()
    expect(claudeAdapter.openCalls).toHaveLength(1)
    expect(claudeAdapter.openCalls[0]?.resumeNativeId).toBe(nativeId)
    expect(claudeAdapter.openCalls[0]?.env?.ANTHROPIC_BASE_URL).toBe('http://127.0.0.1:19999')
  })

  it('reports external provider error instead of host CLI auth prompt when the custom provider fails, and still requires installed CLI', async () => {
    let providerStatus = 401
    const fetchStub = vi.fn().mockImplementation(async () => {
      if (providerStatus === 401) return new Response('', { status: 401 })
      if (providerStatus === 404) return new Response('', { status: 404 })
      return Response.json({ data: [{ id: 'custom-model-a' }] })
    })
    vi.stubGlobal('fetch', fetchStub)

    const registry = new ModelRegistry('hub_ext', 'http://127.0.0.1:1')
    await registry.upsertProvider({
      id: 'prov_custom_gateway',
      name: 'Custom Gateway',
      adapter: 'generic',
      baseUrl: 'http://127.0.0.1:19999',
      apiKey: 'bad-token',
      wireApis: ['anthropic-messages'],
      enabledEngines: ['claude'],
    })

    const unauthClaude = new StubCliAdapter('claude', 'Claude Code', {
      installed: true,
      ready: false,
      authStatus: 'required',
    })
    const sm = new SessionManager(
      [tmpDir],
      [unauthClaude],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      registry,
      new HostTaskInspector({ homeDir: tmpDir }),
    )

    // 401 on external provider surfaces provider-specific error, never the host CLI auth message
    await expect(
      sm.createSession({
        engineId: 'claude',
        cwd: tmpDir,
        providerId: 'prov_custom_gateway',
        modelId: 'custom-model-a',
      }),
    ).rejects.toMatchObject({
      code: ErrorCode.EngineUnavailable,
      message: '模型服务「Custom Gateway」不可用：访问密钥无效或未授权',
    })

    // Provider without /v1/models (404) + manualModels succeeds for unauthenticated Claude CLI
    providerStatus = 404
    await registry.upsertProvider({
      id: 'prov_custom_gateway',
      name: 'Custom Gateway',
      adapter: 'generic',
      baseUrl: 'http://127.0.0.1:19999',
      apiKey: 'good-token',
      wireApis: ['anthropic-messages'],
      enabledEngines: ['claude'],
      manualModels: ['manual-claude-model'],
    })
    const manualSession = await sm.createSession({
      engineId: 'claude',
      cwd: tmpDir,
      providerId: 'prov_custom_gateway',
      modelId: 'manual-claude-model',
    })
    expect(manualSession.providerId).toBe('prov_custom_gateway')

    // Missing local CLI binary still fails even when external provider is healthy
    providerStatus = 200
    const missingClaude = new StubCliAdapter('claude', 'Claude Code', {
      installed: false,
      ready: false,
    })
    const smMissing = new SessionManager(
      [tmpDir],
      [missingClaude],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      registry,
      new HostTaskInspector({ homeDir: tmpDir }),
    )
    await expect(
      smMissing.createSession({
        engineId: 'claude',
        cwd: tmpDir,
        providerId: 'prov_custom_gateway',
        modelId: 'custom-model-a',
      }),
    ).rejects.toMatchObject({
      code: ErrorCode.EngineUnavailable,
      message: 'Engine "Claude Code" is not ready',
    })
  })

  it('rejects incompatible external providers with InvalidParams before probing network or CLI', async () => {
    const fetchStub = vi.fn().mockResolvedValue(Response.json({ data: [{ id: 'gpt-5.4' }] }))
    vi.stubGlobal('fetch', fetchStub)

    const registry = new ModelRegistry('hub_ext', 'http://127.0.0.1:1')
    await registry.upsertProvider({
      id: 'prov_openai_only',
      name: 'OpenAI Only',
      adapter: 'generic',
      baseUrl: 'http://127.0.0.1:19998',
      apiKey: 'openai-token',
      wireApis: ['openai-responses'],
      enabledEngines: ['codex'],
    })
    fetchStub.mockClear()

    const claudeAdapter = new StubCliAdapter('claude', 'Claude Code', {
      installed: true,
      ready: false,
      authStatus: 'required',
    })
    const sm = new SessionManager(
      [tmpDir],
      [claudeAdapter],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      registry,
      new HostTaskInspector({ homeDir: tmpDir }),
    )

    await expect(
      sm.createSession({
        engineId: 'claude',
        cwd: tmpDir,
        providerId: 'prov_openai_only',
        modelId: 'gpt-5.4',
      }),
    ).rejects.toMatchObject({ code: ErrorCode.InvalidParams })

    expect(fetchStub).not.toHaveBeenCalled()
    expect(claudeAdapter.probeCalls).toBe(0)
  })

  it('refreshes non-CPA external providers for embedded Pi sessions when cpa_local is removed', async () => {
    const fetchStub = vi.fn().mockImplementation(async (url: string) => {
      if (url === 'http://127.0.0.1:19997/v1/models') {
        return Response.json({ data: [{ id: 'pi-custom-model' }] })
      }
      return new Response('', { status: 404 })
    })
    vi.stubGlobal('fetch', fetchStub)

    const registry = new ModelRegistry('hub_ext', 'http://127.0.0.1:1')
    registry.removeProvider('cpa_local')
    await registry.upsertProvider({
      id: 'prov_pi_gateway',
      name: 'Pi Gateway',
      adapter: 'generic',
      baseUrl: 'http://127.0.0.1:19997',
      apiKey: 'pi-token',
      wireApis: ['openai-chat'],
      enabledEngines: ['pi'],
    })

    // Reload from disk so probeStates starts cold (simulating Hub restart before first refresh)
    const coldRegistry = new ModelRegistry('hub_ext', 'http://127.0.0.1:1')
    const piAdapter = new PiEngineAdapter('http://127.0.0.1:1', coldRegistry, { mode: 'embedded' })
    const sm = new SessionManager(
      [tmpDir],
      [piAdapter],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      coldRegistry,
      new HostTaskInspector({ homeDir: tmpDir }),
    )

    const sessExplicit = await sm.createSession({
      engineId: 'pi',
      cwd: tmpDir,
      providerId: 'prov_pi_gateway',
      modelId: 'pi-custom-model',
    })
    expect(sessExplicit.engineId).toBe('pi')
    expect(sessExplicit.providerId).toBe('prov_pi_gateway')

    const coldRegistry2 = new ModelRegistry('hub_ext', 'http://127.0.0.1:1')
    const piAdapter2 = new PiEngineAdapter('http://127.0.0.1:1', coldRegistry2, { mode: 'embedded' })
    const sm2 = new SessionManager(
      [tmpDir],
      [piAdapter2],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      coldRegistry2,
      new HostTaskInspector({ homeDir: tmpDir }),
    )
    const sessDefault = await sm2.createSession({
      engineId: 'pi',
      cwd: tmpDir,
    })
    expect(sessDefault.engineId).toBe('pi')
  })
})
