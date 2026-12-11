import crypto from 'node:crypto'
import fs from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import {
  BROWSER_CAPABILITY,
  PROTOCOL_VERSION,
  type AgentEvent,
  type BrowserStateResult,
} from '@lework/protocol'
import {
  BrowserManager,
  listBrowserCaptureArtifacts,
  readBrowserCaptureArtifact,
} from '../src/browser/index.ts'
import type { HubConfig } from '../src/config.ts'
import { buildCodexLaunchArgs, CODEX_BROWSER_MCP_TOKEN_ENV } from '../src/engines/codex-adapter.ts'
import { PiEngineAdapter } from '../src/engines/pi-adapter.ts'
import { HubServer } from '../src/server.ts'
import { listSessionArtifacts, readSessionArtifact } from '../src/storage/artifacts.ts'
import { loadOrCreateHubTls } from '../src/security/tls.ts'

// 1x1 transparent PNG
const TINY_PNG_BASE64 =
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII='

function createTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix))
}

function writeExecutableScript(dir: string, name: string, source: string): string {
  const full = path.join(dir, name)
  fs.writeFileSync(full, source, { encoding: 'utf8', mode: 0o755 })
  return full
}

function createMockEgoBinary(dir: string): string {
  const statePath = path.join(dir, 'ego-spaces-state.json')
  return writeExecutableScript(
    dir,
    'ego-browser',
    `#!/usr/bin/env node
const fs = require('node:fs');
const vm = require('node:vm');
const statePath = ${JSON.stringify(statePath)};
const args = process.argv.slice(2);
if (args.includes('--version')) {
  console.log('ego-browser 0.6.4');
  process.exit(0);
}
function loadState() {
  try { return JSON.parse(fs.readFileSync(statePath, 'utf8')); }
  catch { return { nextId: 1, spaces: {} }; }
}
function saveState(st) {
  fs.writeFileSync(statePath, JSON.stringify(st), 'utf8');
}
if (args[0] === 'nodejs') {
  let script = '';
  process.stdin.setEncoding('utf8');
  process.stdin.on('data', c => { script += c; });
  process.stdin.on('end', async () => {
    const cliLog = (...parts) => console.log(parts.map(p => (typeof p === 'string' ? p : JSON.stringify(p))).join(' '));
    const taskSpace = async (name) => {
      const st = loadState();
      let rec = st.spaces[name];
      if (rec) {
        if (rec.ownership !== 'agent') {
          throw new Error(\`taskSpace: A task space named "\${name}" already exists and belongs to the user (id \${rec.id}).\`);
        }
      } else {
        rec = { id: st.nextId++, name, ownership: 'agent', url: 'about:blank', fullPageShots: 0 };
        st.spaces[name] = rec;
        saveState(st);
      }
      const makePage = (label) => ({
        label,
        goto: async (u) => {
          const cur = loadState();
          cur.spaces[name].url = u;
          saveState(cur);
        },
        waitForLoadState: async () => {},
        snapshot: async () => {
          const cur = loadState();
          return 'SNAPSHOT:' + cur.spaces[name].url + ' [heading "Lework Test Page"] [button @1 "Continue"]';
        },
        screenshot: async (opts = {}) => {
          const cur = loadState();
          if (opts.fullPage) cur.spaces[name].fullPageShots = (cur.spaces[name].fullPageShots || 0) + 1;
          saveState(cur);
          if (opts.path) {
            fs.writeFileSync(opts.path, Buffer.from(${JSON.stringify(TINY_PNG_BASE64)}, 'base64'));
            return opts.path;
          }
          return ${JSON.stringify(TINY_PNG_BASE64)};
        },
      });
      return {
        spaceId: rec.id,
        name,
        ownership: rec.ownership,
        pages: async () => [makePage('p1')],
        page: (label) => makePage(label),
        finish: async ({ keep } = {}) => {
          const cur = loadState();
          if (Array.isArray(keep) && keep.length === 0) {
            delete cur.spaces[name];
          } else if (cur.spaces[name]) {
            // Mirrors real Ego Lite: finishing while retaining pages transfers space back to user ownership
            cur.spaces[name].ownership = 'user';
          }
          saveState(cur);
          return { closed: Array.isArray(keep) && keep.length === 0 ? ['p1'] : [], retained: [] };
        },
      };
    };
    try {
      const fn = vm.runInNewContext('(async () => {\\n' + script + '\\n})', {
        taskSpace,
        cliLog,
        console,
      });
      await fn();
      process.exit(0);
    } catch (err) {
      console.error(err && err.stack ? err.stack : String(err));
      process.exit(1);
    }
  });
} else {
  process.exit(1);
}
`,
  )
}

function createLegacyMockEgoBinary(dir: string): string {
  return writeExecutableScript(
    dir,
    'ego-browser-legacy',
    `#!/usr/bin/env node
const fs = require('node:fs');
const vm = require('node:vm');
const args = process.argv.slice(2);
if (args.includes('--version')) {
  console.log('ego-browser 0.5.0');
  process.exit(0);
}
if (args[0] === 'nodejs') {
  let script = '';
  process.stdin.setEncoding('utf8');
  process.stdin.on('data', c => { script += c; });
  process.stdin.on('end', async () => {
    let lastUrl = 'about:blank';
    const cliLog = (...parts) => console.log(parts.map(p => (typeof p === 'string' ? p : JSON.stringify(p))).join(' '));
    const useOrCreateTaskSpace = async (name) => ({ id: 1, name });
    const openOrReuseTab = async (u) => { lastUrl = u; };
    const snapshotText = async () => 'LEGACY_SNAPSHOT:' + lastUrl;
    const captureScreenshot = async (opts = {}) => {
      if (opts.path) {
        fs.writeFileSync(opts.path, Buffer.from(${JSON.stringify(TINY_PNG_BASE64)}, 'base64'));
        return opts.path;
      }
      return ${JSON.stringify(TINY_PNG_BASE64)};
    };
    const completeTaskSpace = async () => {};
    try {
      // Intentionally omits \`capture\` to verify fallback uses \`captureScreenshot\`
      const fn = vm.runInNewContext('(async () => {\\n' + script + '\\n})', {
        useOrCreateTaskSpace,
        openOrReuseTab,
        snapshotText,
        captureScreenshot,
        completeTaskSpace,
        cliLog,
        console,
      });
      await fn();
      process.exit(0);
    } catch (err) {
      console.error(err && err.stack ? err.stack : String(err));
      process.exit(1);
    }
  });
} else {
  process.exit(1);
}
`,
  )
}

function createMockStdioMcpBinary(dir: string, binName: string, version: string, tag: string): string {
  return writeExecutableScript(
    dir,
    binName,
    `#!/usr/bin/env node
const readline = require('node:readline');
const args = process.argv.slice(2);
if (args.includes('--version')) {
  console.log('${binName} ${version}');
  process.exit(0);
}
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on('line', line => {
  const trimmed = line.trim();
  if (!trimmed) return;
  let req;
  try { req = JSON.parse(trimmed); } catch { return; }
  if (req.id === undefined) return;
  if (req.method === 'initialize') {
    process.stdout.write(JSON.stringify({
      jsonrpc: '2.0',
      id: req.id,
      result: {
        protocolVersion: '2025-03-26',
        capabilities: { tools: {} },
        serverInfo: { name: '${tag}', version: '${version}' },
      },
    }) + '\\n');
    return;
  }
  if (req.method === 'tools/list') {
    process.stdout.write(JSON.stringify({
      jsonrpc: '2.0',
      id: req.id,
      result: {
        tools: [
          {
            name: '${tag}_browse',
            description: 'Run autonomous browser task via ${tag}',
            inputSchema: {
              type: 'object',
              properties: { task: { type: 'string' } },
              required: ['task'],
            },
          },
        ],
      },
    }) + '\\n');
    return;
  }
  if (req.method === 'tools/call') {
    const task = req.params?.arguments?.task ?? '';
    process.stdout.write(JSON.stringify({
      jsonrpc: '2.0',
      id: req.id,
      result: {
        content: [
          { type: 'text', text: '${tag}_RESULT:' + task },
          { type: 'image', data: ${JSON.stringify(TINY_PNG_BASE64)}, mimeType: 'image/png' },
        ],
      },
    }) + '\\n');
    return;
  }
  process.stdout.write(JSON.stringify({
    jsonrpc: '2.0',
    id: req.id,
    error: { code: -32601, message: 'Method not found' },
  }) + '\\n');
});
`,
  )
}

async function mcpPost(
  url: string,
  token: string | null,
  body: unknown,
  extraHeaders: Record<string, string> = {},
): Promise<Response> {
  return fetch(url, {
    method: 'POST',
    headers: {
      'content-type': 'application/json',
      ...(token ? { authorization: `Bearer ${token}` } : {}),
      ...extraHeaders,
    },
    body: JSON.stringify(body),
  })
}

async function startMockRemoteHttpMcpServer(expectedToken: string) {
  const server = http.createServer((req, res) => {
    if (req.headers.authorization !== `Bearer ${expectedToken}`) {
      res.writeHead(401, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ error: 'unauthorized' }))
      return
    }
    if (req.method === 'DELETE') {
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ ok: true }))
      return
    }
    const chunks: Buffer[] = []
    req.on('data', (c: Buffer) => chunks.push(c))
    req.on('end', () => {
      const rpc = JSON.parse(Buffer.concat(chunks).toString('utf8')) as {
        id?: number
        method?: string
        params?: { arguments?: { query?: string } }
      }
      if (rpc.id === undefined) {
        res.writeHead(202)
        res.end()
        return
      }
      let result: unknown = {}
      if (rpc.method === 'initialize') {
        result = {
          protocolVersion: '2025-03-26',
          capabilities: { tools: {} },
          serverInfo: { name: 'custom-http-browser', version: '1.0.0' },
        }
      } else if (rpc.method === 'tools/list') {
        result = {
          tools: [
            {
              name: 'remote_browser_query',
              description: 'Query via custom HTTP MCP browser',
              inputSchema: { type: 'object', properties: { query: { type: 'string' } } },
            },
          ],
        }
      } else if (rpc.method === 'tools/call') {
        result = {
          content: [{ type: 'text', text: `HTTP_MCP_OK:${rpc.params?.arguments?.query ?? ''}` }],
        }
      }
      const out = JSON.stringify({ jsonrpc: '2.0', id: rpc.id, result })
      res.writeHead(200, {
        'content-type': 'application/json',
        'mcp-session-id': 'remote_sess_1',
      })
      res.end(out)
    })
  })
  await new Promise<void>(resolve => server.listen(0, '127.0.0.1', () => resolve()))
  const addr = server.address() as { port: number }
  return {
    url: `http://127.0.0.1:${addr.port}/mcp`,
    close: () => new Promise<void>(resolve => server.close(() => resolve())),
  }
}

describe('Pluggable Browser Capability & Unified Streamable HTTP MCP Gateway', () => {
  const cleanups: Array<() => Promise<void> | void> = []

  afterEach(async () => {
    while (cleanups.length > 0) {
      const fn = cleanups.pop()!
      await fn()
    }
  })

  it('stays disabled with zero MCP injection when no host browser tool is installed', async () => {
    const tmp = createTempDir('lework-browser-empty-')
    cleanups.push(() => fs.rmSync(tmp, { recursive: true, force: true }))

    const mgr = new BrowserManager({
      dataDir: tmp,
      builtInOverrides: {
        egoBinary: null,
        egoAppInstalled: false,
        browserUseBinary: null,
        agentBrowserBinary: null,
        pinchtabBinary: null,
      },
    })
    await mgr.start()
    cleanups.push(() => mgr.stop())

    const state = await mgr.getState()
    expect(state.enabled).toBe(false)
    expect(state.activeProviderId).toBeUndefined()
    expect(state.mcpEndpointReady).toBe(true)
    expect(state.providers.every(p => !p.ready)).toBe(true)

    expect(await mgr.getSessionMcpConfig('sess_empty')).toBeNull()
    expect(await mgr.getDirectToolBridge('sess_empty')).toBeNull()
  })

  it('auto-discovers Ego Lite & Browser-Use, serves loopback Streamable HTTP MCP, hot-switches providers, and archives screenshots', async () => {
    const tmp = createTempDir('lework-browser-hot-')
    cleanups.push(() => fs.rmSync(tmp, { recursive: true, force: true }))

    const egoBin = createMockEgoBinary(tmp)
    const buBin = createMockStdioMcpBinary(tmp, 'browser-use', '0.9.3', 'bu')
    const persisted: unknown[] = []

    const mgr = new BrowserManager({
      dataDir: tmp,
      builtInOverrides: {
        egoBinary: egoBin,
        egoAppInstalled: true,
        browserUseBinary: buBin,
        agentBrowserBinary: null,
        pinchtabBinary: null,
        idleTimeoutMs: 60_000,
      },
      onPersistConfig: cfg => persisted.push(cfg),
    })
    await mgr.start()
    cleanups.push(() => mgr.stop())

    const initial = await mgr.getState()
    expect(initial.enabled).toBe(true)
    expect(initial.activeProviderId).toBe('ego')
    expect(initial.providers.find(p => p.id === 'ego')?.version).toBe('0.6.4')
    expect(initial.providers.find(p => p.id === 'browser_use')?.ready).toBe(true)

    const sessionId = 'sess_browser_e2e'
    const mcp = await mgr.getSessionMcpConfig(sessionId)
    expect(mcp).not.toBeNull()
    expect(mcp!.url).toMatch(/^http:\/\/127\.0\.0\.1:\d+\/mcp\/sess_browser_e2e$/)

    // Security gates on loopback MCP endpoint
    const unauth = await mcpPost(mcp!.url, null, { jsonrpc: '2.0', id: 1, method: 'ping' })
    expect(unauth.status).toBe(401)
    const wrongTok = await mcpPost(mcp!.url, 'wrong-token', { jsonrpc: '2.0', id: 1, method: 'ping' })
    expect(wrongTok.status).toBe(401)
    const crossOrigin = await mcpPost(
      mcp!.url,
      mcp!.token,
      { jsonrpc: '2.0', id: 1, method: 'ping' },
      { origin: 'https://evil.example' },
    )
    expect(crossOrigin.status).toBe(403)
    const getRes = await fetch(mcp!.url, {
      method: 'GET',
      headers: { authorization: `Bearer ${mcp!.token}` },
    })
    expect(getRes.status).toBe(405)

    // MCP initialize + tools/list (currently routed to Ego Lite)
    const initRes = await mcpPost(mcp!.url, mcp!.token, {
      jsonrpc: '2.0',
      id: 1,
      method: 'initialize',
      params: { protocolVersion: '2025-03-26', capabilities: {}, clientInfo: { name: 'test', version: '1.0' } },
    })
    expect(initRes.status).toBe(200)
    expect(initRes.headers.get('mcp-session-id')).toMatch(/^mcp_/)

    const notifRes = await mcpPost(mcp!.url, mcp!.token, {
      jsonrpc: '2.0',
      method: 'notifications/initialized',
    })
    expect(notifRes.status).toBe(202)

    const egoToolsRes = (await (
      await mcpPost(mcp!.url, mcp!.token, { jsonrpc: '2.0', id: 2, method: 'tools/list', params: {} })
    ).json()) as { result: { tools: Array<{ name: string }> } }
    expect(egoToolsRes.result.tools.map(t => t.name)).toEqual([
      'browser_run_script',
      'browser_open_and_snapshot',
      'browser_screenshot',
    ])

    // Call Ego snapshot & screenshot through unified MCP gateway
    const snapRes = (await (
      await mcpPost(mcp!.url, mcp!.token, {
        jsonrpc: '2.0',
        id: 3,
        method: 'tools/call',
        params: { name: 'browser_open_and_snapshot', arguments: { url: 'https://example.com' } },
      })
    ).json()) as { result: { content: Array<{ type: string; text?: string }> } }
    expect(snapRes.result.content[0]?.text).toContain('SNAPSHOT:https://example.com/')

    const shotRes = (await (
      await mcpPost(mcp!.url, mcp!.token, {
        jsonrpc: '2.0',
        id: 4,
        method: 'tools/call',
        params: { name: 'browser_screenshot', arguments: { url: 'https://example.com' } },
      })
    ).json()) as { result: { content: Array<{ type: string; data?: string; text?: string }> } }
    expect(shotRes.result.content.some(b => b.type === 'image' && b.data === TINY_PNG_BASE64)).toBe(true)

    const capturesAfterEgo = listBrowserCaptureArtifacts(tmp, sessionId)
    expect(capturesAfterEgo).toHaveLength(1)
    expect(capturesAfterEgo[0]!.source).toBe('browser_capture')
    const readBack = readBrowserCaptureArtifact(tmp, sessionId, capturesAfterEgo[0]!.id)
    expect(readBack.isBase64).toBe(true)
    expect(readBack.content).toBe(TINY_PNG_BASE64)

    // Hot-switch active provider from Ego -> Browser-Use WITHOUT changing MCP URL or restarting
    const switched = await mgr.select({ enabled: true, providerId: 'browser_use' })
    expect(switched.activeProviderId).toBe('browser_use')
    expect(persisted.length).toBeGreaterThan(0)

    const buToolsRes = (await (
      await mcpPost(mcp!.url, mcp!.token, { jsonrpc: '2.0', id: 5, method: 'tools/list', params: {} })
    ).json()) as { result: { tools: Array<{ name: string }> } }
    expect(buToolsRes.result.tools.map(t => t.name)).toEqual(['bu_browse'])

    const buCallRes = (await (
      await mcpPost(mcp!.url, mcp!.token, {
        jsonrpc: '2.0',
        id: 6,
        method: 'tools/call',
        params: { name: 'bu_browse', arguments: { task: 'check release status' } },
      })
    ).json()) as { result: { content: Array<{ type: string; text?: string }> } }
    expect(buCallRes.result.content[0]?.text).toBe('bu_RESULT:check release status')
    // Browser-Use screenshot image also auto-archived into session artifacts!
    expect(listBrowserCaptureArtifacts(tmp, sessionId)).toHaveLength(2)

    // Disable browser mid-session -> graceful error instead of transport failure
    await mgr.select({ enabled: false })
    const disabledCall = (await (
      await mcpPost(mcp!.url, mcp!.token, {
        jsonrpc: '2.0',
        id: 7,
        method: 'tools/call',
        params: { name: 'bu_browse', arguments: { task: 'after disable' } },
      })
    ).json()) as { result: { isError?: boolean; content: Array<{ text?: string }> } }
    expect(disabledCall.result.isError).toBe(true)
    expect(disabledCall.result.content[0]?.text).toContain('未启用')
  })

  it('supports adding, probing, invoking, and removing custom HTTP MCP browser providers while redacting auth tokens', async () => {
    const tmp = createTempDir('lework-browser-http-')
    cleanups.push(() => fs.rmSync(tmp, { recursive: true, force: true }))

    const remote = await startMockRemoteHttpMcpServer('top-secret-token')
    cleanups.push(() => remote.close())

    const mgr = new BrowserManager({
      dataDir: tmp,
      builtInOverrides: {
        egoBinary: null,
        egoAppInstalled: false,
        browserUseBinary: null,
        agentBrowserBinary: null,
        pinchtabBinary: null,
      },
    })
    await mgr.start()
    cleanups.push(() => mgr.stop())

    const { provider, state } = await mgr.upsertCustomProvider({
      name: 'Remote Browser MCP',
      kind: 'mcp_http',
      url: remote.url,
      authToken: 'top-secret-token',
    })
    expect(provider.ready).toBe(true)
    expect(provider.hasAuthToken).toBe(true)
    expect(JSON.stringify(provider)).not.toContain('top-secret-token')
    expect(state.enabled).toBe(true)
    expect(state.activeProviderId).toBe(provider.id)

    const tools = await mgr.listActiveTools()
    expect(tools.map(t => t.name)).toEqual(['remote_browser_query'])

    const res = await mgr.callActiveTool('remote_browser_query', { query: 'hello' })
    expect(res.content[0]?.type === 'text' ? res.content[0].text : '').toBe('HTTP_MCP_OK:hello')

    const afterRemove = await mgr.removeCustomProvider(provider.id)
    expect(afterRemove.providers.some(p => p.id === provider.id)).toBe(false)
    expect(afterRemove.enabled).toBe(false)
  })

  it('injects Codex browser MCP config via -c flags without leaking Bearer token into CLI arguments', () => {
    const args = buildCodexLaunchArgs(['app-server'], {
      browserMcp: {
        serverName: 'lework-browser',
        url: 'http://127.0.0.1:41234/mcp/sess_1',
        token: 'super-secret-bearer-token',
        providerId: 'ego',
        providerName: 'Ego Lite',
      },
    })
    expect(args).toContain('mcp_servers.lework_browser.url="http://127.0.0.1:41234/mcp/sess_1"')
    expect(args).toContain(`mcp_servers.lework_browser.bearer_token_env_var="${CODEX_BROWSER_MCP_TOKEN_ENV}"`)
    expect(args.join(' ')).not.toContain('super-secret-bearer-token')
  })

  it('exposes browser tools as native function calling to Pi Engine and completes tool-use round-trip', async () => {
    const tmp = createTempDir('lework-browser-pi-')
    cleanups.push(() => fs.rmSync(tmp, { recursive: true, force: true }))

    const egoBin = createMockEgoBinary(tmp)
    const mgr = new BrowserManager({
      dataDir: tmp,
      builtInOverrides: {
        egoBinary: egoBin,
        egoAppInstalled: true,
        browserUseBinary: null,
        agentBrowserBinary: null,
        pinchtabBinary: null,
      },
    })
    await mgr.start()
    cleanups.push(() => mgr.stop())

    let turnCount = 0
    let receivedToolNames: string[] = []
    let receivedToolResult = ''
    const mockLlm = http.createServer((req, res) => {
      const chunks: Buffer[] = []
      req.on('data', (c: Buffer) => chunks.push(c))
      req.on('end', () => {
        const payload = JSON.parse(Buffer.concat(chunks).toString('utf8')) as {
          tools?: Array<{ function?: { name?: string } }>
          messages?: Array<{ role?: string; content?: string }>
        }
        turnCount += 1
        if (turnCount === 1) {
          receivedToolNames = (payload.tools ?? []).map(t => t.function?.name ?? '')
          res.writeHead(200, { 'content-type': 'application/json' })
          res.end(
            JSON.stringify({
              choices: [
                {
                  message: {
                    role: 'assistant',
                    content: null,
                    tool_calls: [
                      {
                        id: 'call_browser_1',
                        type: 'function',
                        function: {
                          name: 'browser_open_and_snapshot',
                          arguments: JSON.stringify({ url: 'https://lework.dev' }),
                        },
                      },
                    ],
                  },
                },
              ],
            }),
          )
          return
        }
        const toolMsg = (payload.messages ?? []).find(m => m.role === 'tool')
        receivedToolResult = toolMsg?.content ?? ''
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(
          JSON.stringify({
            choices: [
              {
                message: {
                  role: 'assistant',
                  content: `Verified page content via Ego Lite: ${receivedToolResult.slice(0, 40)}`,
                },
              },
            ],
          }),
        )
      })
    })
    await new Promise<void>(resolve => mockLlm.listen(0, '127.0.0.1', () => resolve()))
    cleanups.push(() => new Promise<void>(resolve => mockLlm.close(() => resolve())))
    const llmPort = (mockLlm.address() as { port: number }).port

    const pi = new PiEngineAdapter(`http://127.0.0.1:${llmPort}`)
    const bridge = await mgr.getDirectToolBridge('sess_pi_1')
    expect(bridge).not.toBeNull()

    const emitted: Array<{ type: string; text?: string; title?: string; status?: string }> = []
    const session = await pi.openSession({
      sessionId: 'sess_pi_1',
      cwd: tmp,
      modelId: 'mock-model',
      mode: 'auto',
      browserBridge: bridge!,
      emit: body => emitted.push(body as { type: string; text?: string; title?: string; status?: string }),
    })
    cleanups.push(() => session.close())

    await session.prompt('t1', 'Check https://lework.dev')
    expect(turnCount).toBe(2)
    expect(receivedToolNames).toContain('browser_open_and_snapshot')
    expect(receivedToolResult).toContain('SNAPSHOT:https://lework.dev/')
    expect(emitted.some(e => e.type === 'tool.call' && e.title?.includes('Browser (Ego Lite)'))).toBe(true)
    expect(emitted.some(e => e.type === 'message.assistant.delta' && e.text?.includes('Verified page content'))).toBe(true)
  })

  it('wires browser.* RPC methods, browser.updated notifications, and browser_capture artifacts end-to-end on HubServer', async () => {
    const tmp = createTempDir('lework-browser-hub-')
    cleanups.push(() => fs.rmSync(tmp, { recursive: true, force: true }))

    const egoBin = createMockEgoBinary(tmp)
    const token = crypto.randomBytes(16).toString('hex')
    const cfg: HubConfig = {
      hubId: 'hub_browser_test',
      name: 'BrowserTestMac',
      role: 'standalone',
      host: '127.0.0.1',
      port: 0,
      token,
      workspaceRoots: [tmp],
      cpaEndpoint: 'http://127.0.0.1:8317',
    }
    const browserManager = new BrowserManager({
      dataDir: tmp,
      builtInOverrides: {
        egoBinary: egoBin,
        egoAppInstalled: true,
        browserUseBinary: null,
        agentBrowserBinary: null,
        pinchtabBinary: null,
      },
    })
    const server = new HubServer({
      config: cfg,
      adapters: [],
      tls: loadOrCreateHubTls({ dir: path.join(tmp, 'tls'), commonName: 'lework-browser-test' }),
      configFilePath: null,
      browserManager,
      browserDataDir: tmp,
    })
    const { port } = await server.start()
    cleanups.push(() => server.stop())

    const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
    await new Promise<void>((resolve, reject) => {
      ws.once('open', () => resolve())
      ws.once('error', reject)
    })
    cleanups.push(() => {
      ws.close()
    })

    const notifications: Array<{ method: string; params: unknown }> = []
    let rpcId = 1
    const rpcCall = <T = unknown>(method: string, params: Record<string, unknown> = {}): Promise<T> => {
      const id = rpcId++
      return new Promise((resolve, reject) => {
        const onMsg = (raw: Buffer) => {
          const msg = JSON.parse(raw.toString('utf8')) as {
            id?: number
            method?: string
            params?: unknown
            result?: T
            error?: { message: string }
          }
          if (msg.method && msg.id === undefined) {
            notifications.push({ method: msg.method, params: msg.params })
            return
          }
          if (msg.id === id) {
            ws.off('message', onMsg)
            if (msg.error) reject(new Error(msg.error.message))
            else resolve(msg.result as T)
          }
        }
        ws.on('message', onMsg)
        ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
      })
    }

    const hello = await rpcCall<{ capabilities: string[] }>('hub.hello', {
      protocolVersion: PROTOCOL_VERSION,
      token,
      client: { name: 'test-client', version: '1.0.0', platform: 'macos' },
    })
    expect(hello.capabilities).toContain(BROWSER_CAPABILITY)

    const status = await rpcCall<{ browser?: BrowserStateResult }>('hub.status')
    expect(status.browser?.enabled).toBe(true)
    expect(status.browser?.activeProviderId).toBe('ego')

    const listed = await rpcCall<BrowserStateResult>('browser.list', { forceRefresh: true })
    expect(listed.providers.find(p => p.id === 'ego')?.ready).toBe(true)

    const disabled = await rpcCall<BrowserStateResult>('browser.select', { enabled: false })
    expect(disabled.enabled).toBe(false)

    // Verify screenshot captured through browserManager appears via storage/artifacts.ts helper
    await browserManager.select({ enabled: true, providerId: 'ego' })
    await browserManager.callActiveTool(
      'browser_screenshot',
      { url: 'https://example.com' },
      { sessionId: 'sess_art_1' },
    )
    const arts = listSessionArtifacts({
      sessionId: 'sess_art_1',
      engineId: 'claude',
      homeDir: tmp,
      dataDir: tmp,
      events: [] as AgentEvent[],
    })
    expect(arts).toHaveLength(1)
    expect(arts[0]!.source).toBe('browser_capture')
    const artContent = readSessionArtifact(
      {
        sessionId: 'sess_art_1',
        engineId: 'claude',
        homeDir: tmp,
        dataDir: tmp,
        events: [] as AgentEvent[],
      },
      arts[0]!.id,
    )
    expect(artContent.content).toBe(TINY_PNG_BASE64)
  })

  it('reuses Ego Lite Task Space across snapshot -> screenshot without losing ownership and falls back to legacy captureScreenshot', async () => {
    const tmp = createTempDir('lework-ego-reuse-')
    cleanups.push(() => fs.rmSync(tmp, { recursive: true, force: true }))
    const mockEgo = createMockEgoBinary(tmp)
    const statePath = path.join(tmp, 'ego-spaces-state.json')

    const mgr = new BrowserManager({
      dataDir: tmp,
      builtInOverrides: {
        egoBinary: mockEgo,
        egoAppInstalled: true,
        browserUseBinary: null,
        agentBrowserBinary: null,
        pinchtabBinary: null,
      },
      initialConfig: { enabled: true, activeProviderId: 'ego' },
    })
    cleanups.push(() => mgr.stop())

    // Step 1: open_and_snapshot with keepOpen=true (default) must NOT hand ownership back to user
    const snapRes = await mgr.callActiveTool(
      'browser_open_and_snapshot',
      { url: 'https://cloud.example.internal/workflow/123', taskName: 'shared-wf' },
      { sessionId: 'sess_reuse_1' },
    )
    expect(snapRes.isError).not.toBe(true)
    const snapFirst = snapRes.content[0]
    expect(snapFirst?.type === 'text' ? snapFirst.text : '').toContain(
      'SNAPSHOT:https://cloud.example.internal/workflow/123',
    )

    // Step 2: follow-up browser_screenshot on the SAME taskName (no url) reuses the active page cleanly
    const shotRes = await mgr.callActiveTool(
      'browser_screenshot',
      { taskName: 'shared-wf', fullPage: true, keepOpen: false },
      { sessionId: 'sess_reuse_1' },
    )
    expect(shotRes.isError).not.toBe(true)
    expect(shotRes.content.some(b => b.type === 'image' && b.data === TINY_PNG_BASE64)).toBe(true)

    // keepOpen=false closed and removed the temporary task space cleanly
    const stateAfter = JSON.parse(fs.readFileSync(statePath, 'utf8')) as { spaces: Record<string, unknown> }
    expect(stateAfter.spaces['shared-wf']).toBeUndefined()

    // Legacy Ego Lite runtime (no taskSpace, no capture — only captureScreenshot) also works end-to-end
    const legacyBin = createLegacyMockEgoBinary(tmp)
    const legacyMgr = new BrowserManager({
      dataDir: tmp,
      builtInOverrides: {
        egoBinary: legacyBin,
        egoAppInstalled: true,
        browserUseBinary: null,
        agentBrowserBinary: null,
        pinchtabBinary: null,
      },
      initialConfig: { enabled: true, activeProviderId: 'ego' },
    })
    cleanups.push(() => legacyMgr.stop())

    const legacySnap = await legacyMgr.callActiveTool(
      'browser_open_and_snapshot',
      { url: 'https://legacy.example.internal', taskName: 'legacy-wf' },
      { sessionId: 'sess_legacy_1' },
    )
    expect(legacySnap.isError).not.toBe(true)
    const legacyFirst = legacySnap.content[0]
    expect(legacyFirst?.type === 'text' ? legacyFirst.text : '').toContain(
      'LEGACY_SNAPSHOT:https://legacy.example.internal/',
    )

    const legacyShot = await legacyMgr.callActiveTool(
      'browser_screenshot',
      { url: 'https://legacy.example.internal', taskName: 'legacy-wf' },
      { sessionId: 'sess_legacy_1' },
    )
    expect(legacyShot.isError).not.toBe(true)
    expect(legacyShot.content.some(b => b.type === 'image' && b.data === TINY_PNG_BASE64)).toBe(true)
  })
})
