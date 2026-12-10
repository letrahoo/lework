import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import type { AgentEvent, AgentEventBody } from '@lework/protocol'
import { AgyEngineAdapter, readAgyAuthIdentityFingerprint } from '../src/engines/agy-adapter.ts'
import { SessionManager } from '../src/session-manager.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { setCachedAgyCatalog } from '../src/storage/host-history/engine-settings.ts'

const tmpDirs: string[] = []
function mkTmpDir(prefix = 'lework-agy-auth-'): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

let prevHome: string | undefined
let prevLeworkHome: string | undefined
let prevGeminiApiKey: string | undefined
let prevAdc: string | undefined
let isolatedHome: string

beforeEach(() => {
  prevHome = process.env.HOME
  prevLeworkHome = process.env.LEWORK_HOME
  prevGeminiApiKey = process.env.GEMINI_API_KEY
  prevAdc = process.env.GOOGLE_APPLICATION_CREDENTIALS
  isolatedHome = mkTmpDir('lework-agy-auth-home-')
  process.env.HOME = isolatedHome
  process.env.LEWORK_HOME = path.join(isolatedHome, '.lework')
  delete process.env.GEMINI_API_KEY
  delete process.env.GOOGLE_APPLICATION_CREDENTIALS
  setCachedAgyCatalog(null)
})

afterEach(() => {
  setCachedAgyCatalog(null)
  if (prevHome === undefined) delete process.env.HOME
  else process.env.HOME = prevHome
  if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
  else process.env.LEWORK_HOME = prevLeworkHome
  if (prevGeminiApiKey === undefined) delete process.env.GEMINI_API_KEY
  else process.env.GEMINI_API_KEY = prevGeminiApiKey
  if (prevAdc === undefined) delete process.env.GOOGLE_APPLICATION_CREDENTIALS
  else process.env.GOOGLE_APPLICATION_CREDENTIALS = prevAdc
  while (tmpDirs.length > 0) {
    const dir = tmpDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

function oauthTokenPath(homeDir = isolatedHome): string {
  return path.join(homeDir, '.gemini', 'antigravity-cli', 'antigravity-oauth-token')
}

function writeAgyOAuthToken(
  params: {
    email: string
    refreshToken: string
    accessToken?: string
    expiry?: string
    writerId?: string
    authMethod?: string
    atomicRename?: boolean
  },
  homeDir = isolatedHome,
): void {
  const target = oauthTokenPath(homeDir)
  fs.mkdirSync(path.dirname(target), { recursive: true })
  const payload = JSON.stringify({
    token: {
      access_token: params.accessToken ?? `access-${Date.now()}-${Math.random()}`,
      token_type: 'Bearer',
      refresh_token: params.refreshToken,
      expiry: params.expiry ?? new Date(Date.now() + 3_600_000).toISOString(),
      expires_in: 3599,
    },
    auth_method: params.authMethod ?? 'oauth-web',
    id_token_email: params.email,
    writer_id: params.writerId ?? `writer-${Math.random().toString(36).slice(2)}`,
  })
  if (params.atomicRename) {
    const tmp = `${target}.tmp.${Math.random().toString(36).slice(2)}`
    fs.writeFileSync(tmp, payload, { mode: 0o600 })
    fs.renameSync(tmp, target)
  } else {
    fs.writeFileSync(target, payload, { mode: 0o600 })
  }
}

function createAuthAwareMockAgyAcpBinary(dir: string, logPath: string): string {
  const binPath = path.join(dir, 'mock-agy-auth-acp.mjs')
  fs.writeFileSync(
    binPath,
    `#!/usr/bin/env node
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import readline from 'node:readline'

// Support \`--version\` and \`models\` probes when used through SessionManager.
if (process.argv[2] === '--version') {
  process.stdout.write('1.5.27\\n')
  process.exit(0)
}
if (process.argv[2] === 'models') {
  process.stdout.write('gemini-4-neon-high\\tGemini 4 Neon (High)\\nclaude-opus-5-5-xhigh\\tClaude Opus 5.5 (XHigh)\\n')
  process.exit(0)
}

// Simulate real \`agy acp\`: credentials are read ONCE at process startup and cached in memory!
const tokenFile = path.join(process.env.HOME || os.homedir(), '.gemini', 'antigravity-cli', 'antigravity-oauth-token')
let cachedEmail = 'anonymous'
try {
  const parsed = JSON.parse(fs.readFileSync(tokenFile, 'utf8'))
  cachedEmail = parsed.id_token_email || 'anonymous'
} catch {
  cachedEmail = 'missing'
}

const pid = process.pid
let activeSessionId = ''
let currentModel = 'gemini-4-neon-high'
let currentEffort = 'high'
let currentMode = 'default'

function record(event) {
  fs.appendFileSync(${JSON.stringify(logPath)}, JSON.stringify({ pid, email: cachedEmail, ...event }) + '\\n')
}

function send(obj) {
  process.stdout.write(JSON.stringify(obj) + '\\n')
}

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
rl.on('line', line => {
  const trimmed = line.trim()
  if (!trimmed) return
  let msg
  try { msg = JSON.parse(trimmed) } catch { return }
  const { id, method, params = {} } = msg
  record({ method, params })

  if (method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id,
      result: {
        protocolVersion: 1,
        agentCapabilities: { loadSession: true },
        agentInfo: { name: 'Mock Auth AGY ACP', version: '1.5.27' },
      },
    })
    return
  }

  if (method === 'session/new') {
    activeSessionId = 'agy-conv-' + pid
    send({
      jsonrpc: '2.0',
      id,
      result: {
        sessionId: activeSessionId,
        models: {
          currentModelId: currentModel,
          availableModels: [
            { modelId: 'gemini-4-neon-high', name: 'Gemini 4 Neon (High)' },
            { modelId: 'claude-opus-5-5-xhigh', name: 'Claude Opus 5.5 (XHigh)' },
          ],
        },
      },
    })
    return
  }

  if (method === 'session/resume') {
    activeSessionId = params.sessionId
    // Emit a stale replay chunk during session/resume to ensure Lework ignores pre-turn replays.
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: activeSessionId,
        update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: '[STALE_REPLAY]' } },
      },
    })
    send({
      jsonrpc: '2.0',
      id,
      result: {
        sessionId: activeSessionId,
        models: {
          currentModelId: currentModel,
          availableModels: [
            { modelId: 'gemini-4-neon-high', name: 'Gemini 4 Neon (High)' },
            { modelId: 'claude-opus-5-5-xhigh', name: 'Claude Opus 5.5 (XHigh)' },
          ],
        },
      },
    })
    return
  }

  if (method === 'session/set_model') {
    currentModel = params.modelId
    send({ jsonrpc: '2.0', id, result: {} })
    return
  }

  if (method === 'session/set_config_option') {
    if (params.configId === 'thought_level') currentEffort = params.value
    if (params.configId === 'model') currentModel = params.value
    send({ jsonrpc: '2.0', id, result: { configOptions: [] } })
    return
  }

  if (method === 'session/set_mode') {
    currentMode = params.modeId
    send({ jsonrpc: '2.0', id, result: {} })
    return
  }

  if (method === 'session/prompt') {
    const blocks = Array.isArray(params.prompt) ? params.prompt : []
    const text = blocks.find(b => b.type === 'text')?.text || ''
    if (text.includes('hit-quota') && cachedEmail === 'old@example.com') {
      send({
        jsonrpc: '2.0',
        id,
        error: { code: -32000, message: 'Quota exhausted for old@example.com' },
      })
      return
    }
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: activeSessionId,
        update: {
          sessionUpdate: 'agent_message_chunk',
          content: {
            type: 'text',
            text: \`REPLY pid=\${pid} email=\${cachedEmail} conv=\${activeSessionId} model=\${currentModel} effort=\${currentEffort} mode=\${currentMode}\`,
          },
        },
      },
    })
    send({ jsonrpc: '2.0', id, result: { stopReason: 'end_turn' } })
    return
  }

  if (method === 'session/close') {
    send({ jsonrpc: '2.0', id, result: {} })
    return
  }

  if (id !== undefined) {
    send({ jsonrpc: '2.0', id, result: {} })
  }
})
`,
    { mode: 0o755 },
  )
  return binPath
}

function createAuthAwareMockAgyStreamBinary(dir: string): string {
  const binPath = path.join(dir, 'mock-agy-auth-stream.mjs')
  fs.writeFileSync(
    binPath,
    `#!/usr/bin/env node
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import readline from 'node:readline'

const tokenFile = path.join(process.env.HOME || os.homedir(), '.gemini', 'antigravity-cli', 'antigravity-oauth-token')
let cachedEmail = 'anonymous'
try {
  const parsed = JSON.parse(fs.readFileSync(tokenFile, 'utf8'))
  cachedEmail = parsed.id_token_email || 'anonymous'
} catch {
  cachedEmail = 'missing'
}

const args = process.argv.slice(2)
const convIdx = args.indexOf('--conversation')
const convId = convIdx >= 0 && args[convIdx + 1] ? args[convIdx + 1] : 'stream-conv-' + process.pid

const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
send({ event: 'init', conversation_id: convId })

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
rl.on('line', line => {
  const trimmed = line.trim()
  if (!trimmed) return
  let msg
  try { msg = JSON.parse(trimmed) } catch { return }
  if (msg.event === 'user') {
    send({
      event: 'step_update',
      step_update: {
        conversation_id: convId,
        step_type: 'agent_response',
        text_delta: \`STREAM pid=\${process.pid} email=\${cachedEmail} conv=\${convId}\`,
      },
    })
    send({
      event: 'result',
      result: { conversation_id: convId, status: 'OK' },
    })
  }
})
`,
    { mode: 0o755 },
  )
  return binPath
}

function collectAssistantText(events: AgentEventBody[]): string {
  return events
    .filter((e): e is Extract<AgentEventBody, { type: 'message.assistant.delta' }> => e.type === 'message.assistant.delta')
    .map(e => e.text)
    .join('')
}

function readRpcLog(logPath: string): Array<{ pid: number; email: string; method: string; params: Record<string, unknown> }> {
  if (!fs.existsSync(logPath)) return []
  return fs
    .readFileSync(logPath, 'utf8')
    .trim()
    .split('\n')
    .filter(Boolean)
    .map(l => JSON.parse(l) as { pid: number; email: string; method: string; params: Record<string, unknown> })
}

describe('AGY account switch auto-restart & seamless task continuation', () => {
  it('keeps auth identity fingerprint stable across routine OAuth access-token refreshes and detects real account/credential changes without leaking secrets', () => {
    const missingFp = readAgyAuthIdentityFingerprint()
    expect(missingFp).toContain('|missing|')

    writeAgyOAuthToken({
      email: 'alice@example.com',
      refreshToken: '1//refresh-alice-secret',
      accessToken: 'ya29.access-1',
      expiry: '2026-12-10T15:00:00Z',
      writerId: 'writer-1',
    })
    const fp1 = readAgyAuthIdentityFingerprint()
    expect(fp1).not.toBe(missingFp)
    // Privacy: raw email, refresh token, and access token must never appear in the fingerprint.
    expect(fp1).not.toContain('alice@example.com')
    expect(fp1).not.toContain('refresh-alice-secret')
    expect(fp1).not.toContain('ya29.access-1')

    // Routine access-token refresh (atomic rename changes inode, mtime, access_token, expiry, writer_id)
    writeAgyOAuthToken({
      email: 'alice@example.com',
      refreshToken: '1//refresh-alice-secret',
      accessToken: 'ya29.access-2-refreshed',
      expiry: '2026-12-10T16:00:00Z',
      writerId: 'writer-2',
      atomicRename: true,
    })
    const fpAfterRefresh = readAgyAuthIdentityFingerprint()
    expect(fpAfterRefresh).toBe(fp1)

    // Re-login grant on same email (new refresh_token)
    writeAgyOAuthToken({
      email: 'alice@example.com',
      refreshToken: '1//refresh-alice-new-grant',
      atomicRename: true,
    })
    const fpNewGrant = readAgyAuthIdentityFingerprint()
    expect(fpNewGrant).not.toBe(fp1)

    // Switch to a different Google account
    writeAgyOAuthToken({
      email: 'bob@example.com',
      refreshToken: '1//refresh-bob-secret',
      atomicRename: true,
    })
    const fpBob = readAgyAuthIdentityFingerprint()
    expect(fpBob).not.toBe(fp1)
    expect(fpBob).not.toBe(fpNewGrant)
    expect(fpBob).not.toContain('bob@example.com')

    // Logout removes token file
    fs.unlinkSync(oauthTokenPath())
    expect(readAgyAuthIdentityFingerprint()).toBe(missingFp)

    // API key rotation changes fingerprint without leaking key plaintext
    process.env.GEMINI_API_KEY = 'secret-gemini-key-A'
    const fpKeyA = readAgyAuthIdentityFingerprint()
    expect(fpKeyA).not.toContain('secret-gemini-key-A')
    process.env.GEMINI_API_KEY = 'secret-gemini-key-B'
    const fpKeyB = readAgyAuthIdentityFingerprint()
    expect(fpKeyB).not.toBe(fpKeyA)
    expect(fpKeyB).not.toContain('secret-gemini-key-B')
  })

  it('auto-restarts AgyAcpSession on account switch, resumes the exact conversation, applies deferred model/effort/mode switches, and skips restart on routine token refresh', async () => {
    const dir = mkTmpDir()
    const logPath = path.join(dir, 'rpc.jsonl')
    const bin = createAuthAwareMockAgyAcpBinary(dir, logPath)
    const emitted: AgentEventBody[] = []

    writeAgyOAuthToken({
      email: 'old@example.com',
      refreshToken: 'refresh-old',
      accessToken: 'access-old-1',
    })

    const adapter = new AgyEngineAdapter({ binary: bin, transport: 'acp' })
    const sess = await adapter.openSession({
      sessionId: 'sess_agy_switch',
      cwd: dir,
      modelId: 'gemini-4-neon',
      reasoningEffort: 'high',
      mode: 'default',
      emit: ev => emitted.push(ev),
    })

    // Turn 1 runs on old@example.com (PID 1)
    await sess.prompt('turn_1', 'step 1')
    const reply1 = collectAssistantText(emitted)
    const pid1 = Number(reply1.match(/pid=(\d+)/)?.[1])
    const convId = reply1.match(/conv=(\S+)/)?.[1]
    expect(pid1).toBeGreaterThan(0)
    expect(convId).toBe(`agy-conv-${pid1}`)
    expect(reply1).toContain('email=old@example.com')

    // Routine access-token refresh on the SAME account must NOT restart agy acp!
    writeAgyOAuthToken({
      email: 'old@example.com',
      refreshToken: 'refresh-old',
      accessToken: 'access-old-2-refreshed',
      writerId: 'writer-refreshed',
      atomicRename: true,
    })
    emitted.length = 0
    await sess.prompt('turn_2', 'step 2 after routine refresh')
    const reply2 = collectAssistantText(emitted)
    expect(reply2).toContain(`pid=${pid1}`)
    expect(reply2).toContain('email=old@example.com')

    // Turn 3 hits quota exhaustion on old account
    emitted.length = 0
    await sess.prompt('turn_3', 'hit-quota')
    expect(emitted.some(e => e.type === 'error' && e.message.includes('Quota exhausted'))).toBe(true)

    // User switches to new account in Terminal
    writeAgyOAuthToken({
      email: 'new@example.com',
      refreshToken: 'refresh-new',
      accessToken: 'access-new-1',
      atomicRename: true,
    })

    // User switches model, effort, and mode before continuing — must defer RPCs instead of talking to stale PID 1
    const logCountBeforeSwitch = readRpcLog(logPath).length
    await sess.setModel!('claude-opus-5-5')
    await sess.setEffort!('xhigh')
    await sess.setMode!('plan')
    expect(readRpcLog(logPath).length).toBe(logCountBeforeSwitch)

    // Turn 4: seamlessly restarts agy acp on new@example.com, resumes exact convId, applies new model/effort/mode
    emitted.length = 0
    await sess.prompt('turn_4', 'continue task seamlessly')
    const reply4 = collectAssistantText(emitted)
    const pid2 = Number(reply4.match(/pid=(\d+)/)?.[1])
    expect(pid2).toBeGreaterThan(0)
    expect(pid2).not.toBe(pid1)
    expect(reply4).toContain('email=new@example.com')
    expect(reply4).toContain(`conv=${convId}`)
    expect(reply4).toContain('model=claude-opus-5-5-xhigh')
    expect(reply4).toContain('effort=xhigh')
    expect(reply4).toContain('mode=plan')
    // Must never leak pre-turn session/resume replay frames into assistant transcript
    expect(reply4).not.toContain('[STALE_REPLAY]')
    // Must not emit spurious error state during clean restart
    expect(emitted.some(e => e.type === 'error')).toBe(false)

    // Verify old PID received session/close and new PID used session/resume (NOT session/new)
    const rpcLog = readRpcLog(logPath)
    expect(rpcLog.some(e => e.pid === pid1 && e.method === 'session/close')).toBe(true)
    expect(rpcLog.some(e => e.pid === pid2 && e.method === 'session/resume' && e.params.sessionId === convId)).toBe(true)
    expect(rpcLog.some(e => e.pid === pid2 && e.method === 'session/new')).toBe(false)

    // Turn 5: normal zero-restart model switch on new account stays on PID 2
    await sess.setModel!('gemini-4-neon')
    emitted.length = 0
    await sess.prompt('turn_5', 'follow-up on new account')
    const reply5 = collectAssistantText(emitted)
    expect(reply5).toContain(`pid=${pid2}`)
    expect(reply5).toContain('email=new@example.com')
    expect(reply5).toContain('model=gemini-4-neon-xhigh')

    await sess.close()
  })

  it('starts a clean session/new on account switch when no turns have been sent yet', async () => {
    const dir = mkTmpDir()
    const logPath = path.join(dir, 'empty-rpc.jsonl')
    const bin = createAuthAwareMockAgyAcpBinary(dir, logPath)
    const emitted: AgentEventBody[] = []
    const linkedIds: string[] = []

    writeAgyOAuthToken({ email: 'old@example.com', refreshToken: 'refresh-old' })

    const adapter = new AgyEngineAdapter({ binary: bin, transport: 'acp' })
    const sess = await adapter.openSession({
      sessionId: 'sess_agy_empty',
      cwd: dir,
      emit: ev => emitted.push(ev),
      onNativeSessionLinked: id => linkedIds.push(id),
    })

    // Switch account BEFORE sending the first turn
    writeAgyOAuthToken({ email: 'new@example.com', refreshToken: 'refresh-new', atomicRename: true })

    await sess.prompt('turn_first', 'hello from new account')
    const reply = collectAssistantText(emitted)
    const pid2 = Number(reply.match(/pid=(\d+)/)?.[1])
    expect(reply).toContain('email=new@example.com')

    const rpcLog = readRpcLog(logPath)
    expect(rpcLog.some(e => e.pid === pid2 && e.method === 'session/new')).toBe(true)
    expect(rpcLog.some(e => e.pid === pid2 && e.method === 'session/resume')).toBe(false)
    expect(linkedIds.length).toBe(2)
    expect(linkedIds[1]).toBe(`agy-conv-${pid2}`)

    await sess.close()
  })

  it('preserves pendingAuthRestart if model was changed while switched to account B and then switched back to account A', async () => {
    const dir = mkTmpDir()
    const logPath = path.join(dir, 'roundtrip-rpc.jsonl')
    const bin = createAuthAwareMockAgyAcpBinary(dir, logPath)
    const emitted: AgentEventBody[] = []

    writeAgyOAuthToken({ email: 'acct-a@example.com', refreshToken: 'refresh-a' })
    const adapter = new AgyEngineAdapter({ binary: bin, transport: 'acp' })
    const sess = await adapter.openSession({
      sessionId: 'sess_agy_roundtrip',
      cwd: dir,
      modelId: 'gemini-4-neon',
      reasoningEffort: 'high',
      emit: ev => emitted.push(ev),
    })

    await sess.prompt('t1', 'hello')
    const pid1 = Number(collectAssistantText(emitted).match(/pid=(\d+)/)?.[1])

    // Switch A -> B, change model (deferred), then switch back B -> A
    writeAgyOAuthToken({ email: 'acct-b@example.com', refreshToken: 'refresh-b', atomicRename: true })
    await sess.setModel!('claude-opus-5-5')
    writeAgyOAuthToken({ email: 'acct-a@example.com', refreshToken: 'refresh-a', atomicRename: true })

    emitted.length = 0
    await sess.prompt('t2', 'after roundtrip')
    const reply2 = collectAssistantText(emitted)
    const pid2 = Number(reply2.match(/pid=(\d+)/)?.[1])
    expect(pid2).not.toBe(pid1)
    expect(reply2).toContain('model=claude-opus-5-5-high')

    await sess.close()
  })

  it('auto-restarts legacy AgyStreamSession on account switch while preserving conversation ID and skipping routine refreshes', async () => {
    const dir = mkTmpDir()
    const bin = createAuthAwareMockAgyStreamBinary(dir)
    const emitted: AgentEventBody[] = []

    writeAgyOAuthToken({ email: 'old@example.com', refreshToken: 'refresh-old', accessToken: 'acc-1' })

    const adapter = new AgyEngineAdapter({ binary: bin, transport: 'stream-json' })
    const sess = await adapter.openSession({
      sessionId: 'sess_agy_stream_switch',
      cwd: dir,
      emit: ev => emitted.push(ev),
    })

    await sess.prompt('t1', 'first')
    const r1 = collectAssistantText(emitted)
    const pid1 = Number(r1.match(/pid=(\d+)/)?.[1])
    const convId = r1.match(/conv=(\S+)/)?.[1]
    expect(pid1).toBeGreaterThan(0)
    expect(r1).toContain('email=old@example.com')

    // Routine access-token refresh must keep same stream worker PID
    writeAgyOAuthToken({
      email: 'old@example.com',
      refreshToken: 'refresh-old',
      accessToken: 'acc-2',
      atomicRename: true,
    })
    emitted.length = 0
    await sess.prompt('t2', 'second')
    expect(collectAssistantText(emitted)).toContain(`pid=${pid1}`)

    // Account switch restarts stream worker with `--conversation <convId>`
    writeAgyOAuthToken({
      email: 'new@example.com',
      refreshToken: 'refresh-new',
      atomicRename: true,
    })
    emitted.length = 0
    await sess.prompt('t3', 'third')
    const r3 = collectAssistantText(emitted)
    const pid2 = Number(r3.match(/pid=(\d+)/)?.[1])
    expect(pid2).not.toBe(pid1)
    expect(r3).toContain('email=new@example.com')
    expect(r3).toContain(`conv=${convId}`)

    await sess.close()
  })

  it('integrates end-to-end with SessionManager: setModel + prompt after account switch resumes on new account', async () => {
    const dir = mkTmpDir()
    const logPath = path.join(dir, 'sm-rpc.jsonl')
    const bin = createAuthAwareMockAgyAcpBinary(dir, logPath)
    const allEvents: AgentEvent[] = []

    writeAgyOAuthToken({ email: 'old@example.com', refreshToken: 'refresh-old' })

    const inspector = new HostTaskInspector({ homeDir: isolatedHome })
    const sm = new SessionManager(
      [dir],
      [new AgyEngineAdapter({ binary: bin, transport: 'acp' })],
      {
        onEvent: ev => allEvents.push(ev),
        onSessionUpdated: () => {},
      },
      undefined,
      inspector,
    )

    const waitTurnDone = async (turnId: string): Promise<void> => {
      const deadline = Date.now() + 10_000
      while (Date.now() < deadline) {
        if (allEvents.some(e => e.type === 'turn.done' && e.turnId === turnId)) return
        await new Promise(r => setTimeout(r, 20))
      }
      throw new Error(`Timed out waiting for turn ${turnId}`)
    }

    const meta = await sm.createSession({
      engineId: 'agy',
      cwd: dir,
      modelId: 'gemini-4-neon',
      reasoningEffort: 'high',
    })

    const t1 = await sm.prompt(meta.id, 'initial work')
    await waitTurnDone(t1.turnId)
    const text1 = collectAssistantText(allEvents)
    const convId = text1.match(/conv=(\S+)/)?.[1]
    expect(text1).toContain('email=old@example.com')

    // Switch account on host, then change model and continue via SessionManager
    writeAgyOAuthToken({ email: 'new@example.com', refreshToken: 'refresh-new', atomicRename: true })
    await sm.setModel(meta.id, 'claude-opus-5-5', { reasoningEffort: 'xhigh' })

    const beforeIdx = allEvents.length
    const t2 = await sm.prompt(meta.id, 'resume after switching account')
    await waitTurnDone(t2.turnId)
    const text2 = collectAssistantText(allEvents.slice(beforeIdx))
    expect(text2).toContain('email=new@example.com')
    expect(text2).toContain(`conv=${convId}`)
    expect(text2).toContain('model=claude-opus-5-5-xhigh')

    await sm.closeAll()
  })
})
