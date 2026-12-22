import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import { ErrorCode, PROTOCOL_VERSION, type EngineModelSpec, type SessionMode } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import type { EngineAdapter, EngineSession } from '../src/engines/types.ts'
import type { LeworkHubPlugin } from '../src/plugins/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

async function openRpc(
  port: number,
  token: string,
  clientExtra: Record<string, unknown> = {},
) {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
  await new Promise<void>((resolve, reject) => {
    ws.once('open', () => resolve())
    ws.once('error', reject)
  })
  let nextId = 1
  const pending = new Map<string, { resolve: (v: any) => void; reject: (e: any) => void }>()
  ws.on('message', raw => {
    const msg = JSON.parse(String(raw)) as {
      id?: string
      result?: unknown
      error?: { code: number; message: string }
    }
    if (!msg.id) return
    const p = pending.get(msg.id)
    if (!p) return
    pending.delete(msg.id)
    if (msg.error) p.reject(msg.error)
    else p.resolve(msg.result)
  })
  const call = (method: string, params?: unknown) =>
    new Promise<any>((resolve, reject) => {
      const id = String(nextId++)
      pending.set(id, { resolve, reject })
      ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, ...(params !== undefined ? { params } : {}) }))
    })
  const hello = await call('hub.hello', {
    protocolVersion: PROTOCOL_VERSION,
    token,
    client: {
      name: 'test-client',
      version: '1.0.0',
      platform: 'macos',
      ...clientExtra,
    },
  })
  return {
    hello,
    call,
    close: () =>
      new Promise<void>(resolve => {
        if (ws.readyState === WebSocket.CLOSED) return resolve()
        ws.once('close', () => resolve())
        ws.close()
      }),
  }
}

describe('generic plugin engine parity (engineFamily, per-model efforts, engineDefaults, autoReview & steer)', () => {
  const cleanups: Array<() => Promise<void> | void> = []

  afterEach(async () => {
    while (cleanups.length > 0) {
      await cleanups.pop()?.()
    }
  })

  it('preserves plugin EngineModelSpec efforts, engineFamily, engineDefaults, autoReview/fullAccess validation, answerTo steer, and legacy clientEnumFilter', async () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-plugin-parity-')))
    const leworkHome = path.join(tmpDir, 'lework-home')
    const workspaceDir = path.join(tmpDir, 'repo')
    const familyRoot = path.join(tmpDir, 'family-workspace')
    const familyProject = path.join(familyRoot, 'trip')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspaceDir, { recursive: true })
    fs.mkdirSync(familyProject, { recursive: true })
    const prevHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    cleanups.push(() => {
      if (prevHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevHome
      fs.rmSync(tmpDir, { recursive: true, force: true })
    })

    const modeLog: SessionMode[] = []
    const steeredTexts: string[] = []
    let releaseRunningTurn: (() => void) | null = null

    const codexPluginAdapter: EngineAdapter = {
      id: 'sandbox-codex',
      displayName: 'Codex · Container',
      kind: 'embedded',
      engineFamily: 'codex',
      probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated', version: '0.179.0' }),
      supportsAutoReview: async () => true,
      capabilities: () => ({
        permissions: true,
        images: true,
        modelSwitch: true,
        modes: true,
        history: true,
        cancel: true,
        compact: true,
        fork: true,
        steer: true,
        requiresWorkspace: false,
      }),
      listModels: (): EngineModelSpec[] => [
        {
          id: 'gpt-6.3-astra',
          name: 'GPT-6.3-Astra',
          efforts: ['low', 'medium', 'high', 'xhigh', 'max', 'ultra', 'persistent'],
          defaultEffort: 'medium',
        },
        {
          id: 'gpt-6-luna',
          name: 'GPT-6-Luna',
          efforts: ['low', 'medium', 'high', 'xhigh', 'max'],
          defaultEffort: 'medium',
        },
      ],
      defaultModel: () => 'gpt-6.3-astra',
      engineDefaults: ({ supportsAutoReview }) => ({
        defaultModel: 'gpt-6.3-astra',
        defaultMode: supportsAutoReview ? 'autoReview' : 'auto',
        defaultEffort: 'medium',
        supportedModes: supportsAutoReview
          ? ['auto', 'autoReview', 'fullAccess', 'default', 'acceptEdits', 'plan', 'bypassPermissions']
          : ['auto', 'fullAccess', 'default', 'acceptEdits', 'plan', 'bypassPermissions'],
        slashCommands: [{ name: 'review-agent', description: 'Defect-first review', source: 'skill' }],
      }),
      openSession: async init => {
        const session: EngineSession = {
          sessionId: init.sessionId,
          cwd: init.cwd,
          async setMode(mode) {
            modeLog.push(mode)
          },
          async prompt(turnId, text) {
            if (text === 'ask-async') {
              init.emit({
                type: 'message.assistant.delta',
                messageId: 'async_q_1',
                text: 'Which target?',
                delivery: 'async',
                questions: [{ title: 'Which target?', options: ['A', 'B'] }],
              })
              await new Promise<void>(resolve => {
                releaseRunningTurn = resolve
              })
            }
            init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
            init.emit({ type: 'session.state', state: 'idle' })
          },
          async steer(text) {
            steeredTexts.push(text)
            releaseRunningTurn?.()
            releaseRunningTurn = null
          },
          async fork() {
            return { nativeSessionId: `forked_${init.sessionId}` }
          },
          async cancel() {
            releaseRunningTurn?.()
            releaseRunningTurn = null
          },
          async respondPermission() {},
          async close() {
            releaseRunningTurn?.()
            releaseRunningTurn = null
          },
        }
        return session
      },
    }

    const agyPluginAdapter: EngineAdapter = {
      id: 'sandbox-agy',
      displayName: 'AGY · Container',
      kind: 'embedded',
      engineFamily: 'agy',
      probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated', version: '1.6.1' }),
      capabilities: () => ({
        permissions: true,
        images: true,
        modelSwitch: true,
        modes: true,
        history: true,
        cancel: true,
        compact: true,
        fork: true,
        requiresWorkspace: false,
      }),
      listModels: (): EngineModelSpec[] => [
        {
          id: 'gemini-4-neon',
          name: 'Gemini Neon',
          efforts: ['low', 'medium', 'high', 'xhigh'],
          defaultEffort: 'high',
        },
        {
          id: 'gemini-pro-orchestrator-neon',
          name: 'Orchestrator (Neon)',
        },
      ],
      defaultModel: () => 'gemini-4-neon',
      engineDefaults: () => ({
        defaultModel: 'gemini-4-neon',
        defaultMode: 'auto',
        defaultEffort: 'high',
        supportedModes: ['auto', 'default', 'bypassPermissions'],
      }),
      openSession: async init => ({
        sessionId: init.sessionId,
        cwd: init.cwd,
        async prompt(turnId) {
          init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          init.emit({ type: 'session.state', state: 'idle' })
        },
        async cancel() {},
        async respondPermission() {},
        async close() {},
      }),
    }

    const testPlugin: LeworkHubPlugin = {
      id: 'test.sandbox-parity',
      version: '0.1.0',
      register(ctx) {
        ctx.registerEngine(codexPluginAdapter)
        ctx.registerEngine(agyPluginAdapter)
        ctx.registerWorkspaceScopeProvider?.({
          id: 'test-family-scope',
          resolveScope: ({ viewerRole, viewerSubject }) =>
            viewerRole === 'family_member' && viewerSubject === 'tailscale:member@example.com'
              ? { roots: [familyRoot] }
              : null,
        })
      },
    }

    const config = loadOrCreateConfig({
      role: 'standalone',
      port: 0,
      host: '127.0.0.1',
      workspaceRoots: [workspaceDir],
    })
    config.workspaceRoots = [workspaceDir]
    config.projects = [workspaceDir]
    const server = new HubServer({
      config,
      adapters: [],
      plugins: [testPlugin],
      hostInspector: new HostTaskInspector({ homeDir: tmpDir }),
      configFilePath: null,
      automationDataDir: path.join(tmpDir, 'automations'),
    })
    const { port } = await server.start()
    cleanups.push(() => server.stop())

    // Modern client supporting autoReview, fullAccess, and all reasoning efforts
    const modern = await openRpc(port, config.token, {
      supportsCodexAutoReview: true,
      supportsCodexFullAccess: true,
      supportedReasoningEfforts: ['off', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max', 'ultra', 'persistent'],
    })
    cleanups.push(() => modern.close())

    const listed = await modern.call('engine.list')
    const scodex = listed.engines.find((e: any) => e.id === 'sandbox-codex')
    const sagy = listed.engines.find((e: any) => e.id === 'sandbox-agy')

    expect(scodex).toMatchObject({
      id: 'sandbox-codex',
      isPlugin: true,
      engineFamily: 'codex',
      defaultModel: 'gpt-6.3-astra',
      defaultMode: 'autoReview',
      defaultEffort: 'medium',
    })
    expect(scodex.supportedModes).toContain('autoReview')
    expect(scodex.supportedModes).toContain('fullAccess')
    expect(scodex.models[0]).toMatchObject({
      id: 'gpt-6.3-astra',
      efforts: ['low', 'medium', 'high', 'xhigh', 'max', 'ultra', 'persistent'],
      defaultEffort: 'medium',
    })
    expect(scodex.slashCommands).toEqual([
      { name: 'review-agent', description: 'Defect-first review', source: 'skill' },
    ])

    expect(sagy).toMatchObject({
      id: 'sandbox-agy',
      isPlugin: true,
      engineFamily: 'agy',
      defaultModel: 'gemini-4-neon',
      defaultMode: 'auto',
      defaultEffort: 'high',
      supportedModes: ['auto', 'default', 'bypassPermissions'],
    })
    expect(sagy.models[0].efforts).toEqual(['low', 'medium', 'high', 'xhigh'])
    expect(sagy.models[1].efforts).toBeUndefined()

    // autoReview and fullAccess are allowed on engineFamily='codex' plugin, rejected on engineFamily='agy'
    const created = await modern.call('session.create', {
      engineId: 'sandbox-codex',
      cwd: '',
      mode: 'autoReview',
    })
    expect(created.session.mode).toBe('autoReview')
    await modern.call('session.setMode', { sessionId: created.session.id, mode: 'fullAccess' })
    await modern.call('session.setMode', { sessionId: created.session.id, mode: 'autoReview' })
    expect(modeLog).toEqual(['fullAccess', 'autoReview'])

    await expect(
      modern.call('session.create', {
        engineId: 'sandbox-agy',
        cwd: '',
        mode: 'autoReview',
      }),
    ).rejects.toMatchObject({ code: ErrorCode.InvalidParams })

    // Running turn async question answerTo steers into plugin codex session
    await modern.call('session.prompt', {
      sessionId: created.session.id,
      text: 'ask-async',
      mode: 'autoReview',
    })
    await new Promise(resolve => setTimeout(resolve, 40))
    await modern.call('session.prompt', {
      sessionId: created.session.id,
      text: 'A',
      answerTo: 'async_q_1',
    })
    expect(steeredTexts).toEqual(['A'])

    // profile.upsert & automation.upsert allow autoReview on engineFamily='codex' plugin
    const profRes = await modern.call('profile.upsert', {
      profile: {
        id: 'prof_sandbox_codex',
        name: 'Sandbox Codex',
        engineId: 'sandbox-codex',
        mode: 'autoReview',
      },
    })
    expect(profRes.profiles.some((p: any) => p.id === 'prof_sandbox_codex' && p.mode === 'autoReview')).toBe(true)

    const autoRes = await modern.call('automation.upsert', {
      automation: {
        name: 'Sandbox Review Task',
        prompt: 'Check status',
        cwd: workspaceDir,
        engineId: 'sandbox-codex',
        mode: 'autoReview',
        schedule: { kind: 'recurring', cron: '0 * * * *' },
      },
    })
    expect(autoRes.automation.mode).toBe('autoReview')

    // Legacy client without autoReview/fullAccess/ultra support gets filtered plugin payloads safely
    const legacy = await openRpc(port, config.token)
    cleanups.push(() => legacy.close())
    const legacyListed = await legacy.call('engine.list')
    const legacyCodex = legacyListed.engines.find((e: any) => e.id === 'sandbox-codex')
    expect(legacyCodex.supportedModes).not.toContain('autoReview')
    expect(legacyCodex.supportedModes).not.toContain('fullAccess')
    expect(legacyCodex.defaultMode).toBe('auto')
    expect(legacyCodex.models[0].efforts).toEqual(['low', 'medium', 'high', 'xhigh', 'max'])

    // Scoped non-owner viewer can fork a plugin session inside their jailed workspace root
    const memberToken = `lework_dt.member_${Date.now()}`
    ;(server as any).deviceAuth.issued.record(
      memberToken,
      'tailscale:member@example.com',
      'Member',
      Date.now() + 3600_000,
      'family_member',
    )
    const member = await openRpc(port, memberToken, {
      supportsCodexAutoReview: true,
      supportsCodexFullAccess: true,
      supportedReasoningEfforts: ['off', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max', 'ultra', 'persistent'],
    })
    cleanups.push(() => member.close())
    const memberSession = await member.call('session.create', {
      engineId: 'sandbox-codex',
      cwd: familyProject,
      mode: 'autoReview',
    })
    expect(memberSession.session.cwd).toBe(fs.realpathSync(familyProject))
    const forked = await member.call('session.fork', {
      sessionId: memberSession.session.id,
      title: 'Trip Branch',
    })
    expect(forked.session.id).not.toBe(memberSession.session.id)
    expect(forked.session.cwd).toBe(fs.realpathSync(familyProject))
    expect(forked.session.engineId).toBe('sandbox-codex')
    expect(forked.session.mode).toBe('autoReview')
    expect(forked.session.title).toBe('Trip Branch')
  })
})
