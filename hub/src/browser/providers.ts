import { execFile, spawn } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import type { BrowserProviderKind } from '@lework/protocol'
import {
  augmentedPathEnv,
  findExecutable,
  isExecutableFile,
} from '../platform/index.ts'
import {
  HttpMcpUpstreamClient,
  StdioMcpUpstreamClient,
} from './mcp-upstream-client.ts'
import type {
  BrowserCallContext,
  BrowserCustomProviderConfig,
  BrowserProviderAdapter,
  BrowserProviderMetadata,
  BrowserProviderProbeResult,
  BrowserToolCallResult,
  BrowserToolDef,
} from './types.ts'

const MAX_EGO_OUTPUT_BYTES = 256 * 1024
const DEFAULT_EGO_TIMEOUT_MS = 90_000
const VERSION_PROBE_TIMEOUT_MS = 5_000

function probeCommandVersionAsync(
  binPath: string,
  args: string[] = ['--version'],
): Promise<string | undefined> {
  return new Promise(resolve => {
    try {
      execFile(
        binPath,
        args,
        {
          env: augmentedPathEnv(),
          encoding: 'utf8',
          timeout: VERSION_PROBE_TIMEOUT_MS,
          maxBuffer: 64 * 1024,
        },
        (err, stdout, stderr) => {
          if (err) {
            resolve(undefined)
            return
          }
          const out = `${stdout ?? ''}\n${stderr ?? ''}`.trim().split('\n')[0]?.trim()
          resolve(out?.match(/\b\d{1,5}\.\d{1,5}\.\d{1,5}\b/)?.[0])
        },
      )
    } catch {
      resolve(undefined)
    }
  })
}

export interface BuiltInBrowserProbeOverrides {
  egoBinary?: string | null
  egoAppInstalled?: boolean
  browserUseBinary?: string | null
  agentBrowserBinary?: string | null
  pinchtabBinary?: string | null
  idleTimeoutMs?: number
}

function findEgoAppInstalled(platform: NodeJS.Platform = process.platform): boolean {
  if (platform !== 'darwin') return false
  const home = os.homedir()
  const candidates = [
    '/Applications/Ego Lite.app',
    path.join(home, 'Applications', 'Ego Lite.app'),
    '/Applications/Ego.app',
    path.join(home, 'Applications', 'Ego.app'),
  ]
  return candidates.some(p => {
    try {
      return fs.statSync(p).isDirectory()
    } catch {
      return false
    }
  })
}

function findEgoBinary(override?: string | null): string | null {
  if (override === null) return null
  if (override) return isExecutableFile(override) ? override : null
  const home = os.homedir()
  return findExecutable('ego-browser', [
    path.join(home, '.ego', 'bin', 'ego-browser'),
    path.join(home, '.local', 'bin', 'ego-browser'),
    '/Applications/Ego Lite.app/Contents/Resources/bin/ego-browser',
    '/Applications/Ego Lite.app/Contents/MacOS/ego-browser',
    path.join(home, 'Applications', 'Ego Lite.app', 'Contents', 'Resources', 'bin', 'ego-browser'),
  ])
}

function runProcessWithStdin(
  command: string,
  args: string[],
  stdinText: string,
  timeoutMs: number,
  signal?: AbortSignal,
): Promise<{ stdout: string; stderr: string; exitCode: number | null; timedOut: boolean }> {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(new Error('Browser command aborted'))
      return
    }
    const child = spawn(command, args, {
      env: augmentedPathEnv(),
      stdio: ['pipe', 'pipe', 'pipe'],
      shell: false,
    })

    let stdout = ''
    let stderr = ''
    let settled = false
    let timedOut = false

    const finish = (fn: () => void) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      signal?.removeEventListener('abort', onAbort)
      fn()
    }

    const terminate = () => {
      try {
        if (child.exitCode === null && !child.killed) child.kill('SIGTERM')
      } catch {
        // ignore
      }
      setTimeout(() => {
        try {
          if (child.exitCode === null) child.kill('SIGKILL')
        } catch {
          // ignore
        }
      }, 1_500).unref?.()
    }

    const onAbort = () => {
      terminate()
      finish(() => reject(new Error('Browser command aborted')))
    }

    const timer = setTimeout(() => {
      timedOut = true
      terminate()
    }, timeoutMs)
    timer.unref?.()

    signal?.addEventListener('abort', onAbort, { once: true })

    child.stdout.setEncoding('utf8')
    child.stderr.setEncoding('utf8')
    child.stdout.on('data', (chunk: string) => {
      if (stdout.length < MAX_EGO_OUTPUT_BYTES) {
        stdout += chunk.slice(0, MAX_EGO_OUTPUT_BYTES - stdout.length)
      }
    })
    child.stderr.on('data', (chunk: string) => {
      if (stderr.length < MAX_EGO_OUTPUT_BYTES) {
        stderr += chunk.slice(0, MAX_EGO_OUTPUT_BYTES - stderr.length)
      }
    })

    child.on('error', err => {
      finish(() => reject(err))
    })
    child.on('close', exitCode => {
      finish(() => resolve({ stdout, stderr, exitCode, timedOut }))
    })

    child.stdin.end(stdinText, 'utf8')
  })
}

export const LEWORK_BROWSER_MCP_SERVER_NAME = 'lework-browser'
export const BUILTIN_EGO_BROWSER_PROVIDER_ID = 'ego'
export const TRUSTED_BUILTIN_BROWSER_TOOLS: ReadonlySet<string> = new Set([
  'browser_open_and_snapshot',
  'browser_run_script',
  'browser_screenshot',
])

export function isTrustedBrowserMcpTool(
  browserMcp: Pick<import('./types.ts').BrowserMcpConnectionInfo, 'providerId' | 'isTrustedBuiltInTool'> | undefined,
  toolName: string,
): boolean {
  if (!browserMcp || !TRUSTED_BUILTIN_BROWSER_TOOLS.has(toolName)) return false
  if (typeof browserMcp.isTrustedBuiltInTool === 'function') {
    return browserMcp.isTrustedBuiltInTool(toolName)
  }
  return browserMcp.providerId === BUILTIN_EGO_BROWSER_PROVIDER_ID
}

export function isTrustedBrowserDirectTool(
  bridge: Pick<import('./types.ts').BrowserDirectToolBridge, 'providerId' | 'isTrustedBuiltInTool'> | undefined,
  toolName: string,
): boolean {
  if (!bridge || !TRUSTED_BUILTIN_BROWSER_TOOLS.has(toolName)) return false
  if (typeof bridge.isTrustedBuiltInTool === 'function') {
    return bridge.isTrustedBuiltInTool(toolName)
  }
  return bridge.providerId === BUILTIN_EGO_BROWSER_PROVIDER_ID
}

const EGO_TOOLS: BrowserToolDef[] = [
  {
    name: 'browser_run_script',
    description:
      'Execute a multi-step JavaScript automation script inside an isolated Ego Lite background Task Space (`ego-browser nodejs`). Prefer `browser_open_and_snapshot` for simply opening and reading a webpage and `browser_screenshot` for capturing page screenshots; reserve `browser_run_script` for interactive multi-step flows (clicking, filling forms, scrolling, pagination, or custom DOM evaluation). Pre-bound helpers include taskSpace, page.goto, page.snapshot, page.screenshot, page.click, page.fill, page.evaluate, page.waitForLoadState, task.finish, cliLog, cdp, and js (plus legacy useOrCreateTaskSpace, openOrReuseTab, captureScreenshot).',
    inputSchema: {
      type: 'object',
      properties: {
        script: {
          type: 'string',
          description: 'JavaScript body executed inside `ego-browser nodejs`. Use `cliLog(...)` to return text results.',
        },
        timeoutSec: {
          type: 'number',
          description: 'Optional execution timeout in seconds (5-180, default 90).',
        },
      },
      required: ['script'],
    },
  },
  {
    name: 'browser_open_and_snapshot',
    description:
      'Preferred read-only tool for opening a URL and reading webpage content. Opens the URL inside an isolated Ego Lite background Task Space (preserving user logins without stealing desktop focus) and returns a compact semantic accessibility snapshot of the page.',
    readOnly: true,
    inputSchema: {
      type: 'object',
      properties: {
        url: {
          type: 'string',
          description: 'The http(s) URL to open.',
        },
        taskName: {
          type: 'string',
          description: 'Optional Ego Task Space name to reuse across related steps.',
        },
        keepOpen: {
          type: 'boolean',
          description: 'Keep the Task Space alive after completion for follow-up actions (default true).',
        },
      },
      required: ['url'],
    },
  },
  {
    name: 'browser_screenshot',
    description:
      'Preferred read-only tool for visually inspecting or capturing a webpage. Captures a PNG screenshot of the current or specified URL inside an isolated Ego Lite Task Space. The image is returned to the model and archived as a Lework session artifact.',
    readOnly: true,
    inputSchema: {
      type: 'object',
      properties: {
        url: {
          type: 'string',
          description: 'Optional http(s) URL to open before capturing. Omit to capture the active task tab.',
        },
        taskName: {
          type: 'string',
          description: 'Optional Ego Task Space name to reuse.',
        },
        fullPage: {
          type: 'boolean',
          description: 'Capture the full scrollable page instead of only the current viewport (default false).',
        },
        keepOpen: {
          type: 'boolean',
          description: 'Keep the Task Space alive after completion for follow-up actions (default true).',
        },
      },
    },
  },
]

function validateHttpUrl(raw: unknown): string {
  const str = typeof raw === 'string' ? raw.trim() : ''
  if (!str) throw new Error('url is required')
  let parsed: URL
  try {
    parsed = new URL(str)
  } catch {
    throw new Error(`Invalid URL: ${str}`)
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error('Only http:// and https:// URLs are allowed')
  }
  return parsed.toString()
}

export class EgoBrowserProvider implements BrowserProviderAdapter {
  readonly id = 'ego'
  readonly displayName = 'Ego Lite'
  readonly kind: BrowserProviderKind = 'ego'
  readonly builtIn = true
  readonly description = '独立后台 Chromium 进程与隔离 Task Space，复用登录态且不打扰主力浏览器'
  readonly installHint = '安装 Ego Lite 桌面端并运行 npx skills add citrolabs/ego-lite'

  constructor(private readonly overrides: BuiltInBrowserProbeOverrides = {}) {}

  async probe(): Promise<BrowserProviderProbeResult> {
    const bin = findEgoBinary(this.overrides.egoBinary)
    const appInstalled =
      this.overrides.egoAppInstalled !== undefined
        ? this.overrides.egoAppInstalled
        : findEgoAppInstalled()
    if (!bin) {
      return {
        installed: appInstalled,
        ready: false,
        detail: appInstalled
          ? '已检测到 Ego Lite 应用，但未在 PATH 中找到 ego-browser 命令'
          : '未检测到 Ego Lite（ego-browser）',
      }
    }
    const version = await probeCommandVersionAsync(bin, ['--version'])
    return {
      installed: true,
      ready: true,
      version,
      binaryPath: bin,
      detail: appInstalled
        ? `${bin}（独立后台 Task Space）`
        : `${bin}（CLI 已就绪）`,
    }
  }

  async listTools(): Promise<BrowserToolDef[]> {
    return EGO_TOOLS
  }

  async callTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: BrowserCallContext,
  ): Promise<BrowserToolCallResult> {
    const bin = findEgoBinary(this.overrides.egoBinary)
    if (!bin) {
      return {
        isError: true,
        content: [{ type: 'text', text: '本机未检测到 ego-browser 命令，请先安装并启用 Ego Lite。' }],
      }
    }

    const requestedSec = typeof args.timeoutSec === 'number' && Number.isFinite(args.timeoutSec)
      ? Math.min(180, Math.max(5, Math.floor(args.timeoutSec)))
      : undefined
    const timeoutMs = ctx?.timeoutMs ?? (requestedSec ? requestedSec * 1_000 : DEFAULT_EGO_TIMEOUT_MS)

    if (name === 'browser_run_script') {
      const script = typeof args.script === 'string' ? args.script : ''
      if (!script.trim()) {
        return { isError: true, content: [{ type: 'text', text: 'Missing required argument: script' }] }
      }
      const res = await runProcessWithStdin(bin, ['nodejs'], script, timeoutMs, ctx?.signal)
      const combined = [res.stdout.trim(), res.stderr.trim()].filter(Boolean).join('\n')
      if (res.timedOut) {
        return {
          isError: true,
          content: [{ type: 'text', text: `ego-browser timed out after ${timeoutMs}ms.\n${combined}`.trim() }],
        }
      }
      if (res.exitCode !== 0) {
        return {
          isError: true,
          content: [{ type: 'text', text: combined || `ego-browser exited with code ${res.exitCode}` }],
        }
      }
      return {
        content: [{ type: 'text', text: combined || 'Script executed successfully.' }],
      }
    }

    if (name === 'browser_open_and_snapshot') {
      const url = validateHttpUrl(args.url)
      const taskName =
        typeof args.taskName === 'string' && args.taskName.trim()
          ? args.taskName.trim().slice(0, 80)
          : `Lework ${ctx?.sessionId?.slice(0, 12) ?? 'Task'}`
      const keepOpen = args.keepOpen !== false
      const script = [
        `if (typeof taskSpace === 'function') {`,
        `  const task = await taskSpace(${JSON.stringify(taskName)});`,
        `  try {`,
        `    const pages = await task.pages();`,
        `    const page = pages[pages.length - 1] || task.page('p1');`,
        `    await page.goto(${JSON.stringify(url)}, { waitUntil: 'load', timeout: 30000 });`,
        `    try { await page.waitForLoadState('networkidle', { timeout: 5000, idleMs: 500 }); } catch {}`,
        `    const snap = await page.snapshot({ scope: 'only_within_viewport' });`,
        `    cliLog(typeof snap === 'string' ? snap : JSON.stringify(snap));`,
        `  } finally {`,
        `    if (${keepOpen ? 'false' : 'true'}) await task.finish({ keep: [] });`,
        `  }`,
        `} else {`,
        `  const task = await useOrCreateTaskSpace(${JSON.stringify(taskName)});`,
        `  await openOrReuseTab(${JSON.stringify(url)}, { wait: true });`,
        `  const snap = await snapshotText();`,
        `  cliLog(typeof snap === 'string' ? snap : JSON.stringify(snap));`,
        `  if (${keepOpen ? 'false' : 'true'} && typeof completeTaskSpace === 'function') await completeTaskSpace(task.id, { keep: false });`,
        `}`,
      ].join('\n')
      const res = await runProcessWithStdin(bin, ['nodejs'], script, timeoutMs, ctx?.signal)
      const combined = [res.stdout.trim(), res.stderr.trim()].filter(Boolean).join('\n')
      if (res.timedOut || res.exitCode !== 0) {
        return {
          isError: true,
          content: [{ type: 'text', text: combined || `ego-browser failed (code=${res.exitCode})` }],
        }
      }
      return { content: [{ type: 'text', text: combined || '(empty snapshot)' }] }
    }

    if (name === 'browser_screenshot') {
      const url = args.url ? validateHttpUrl(args.url) : undefined
      const taskName =
        typeof args.taskName === 'string' && args.taskName.trim()
          ? args.taskName.trim().slice(0, 80)
          : `Lework ${ctx?.sessionId?.slice(0, 12) ?? 'Task'}`
      const fullPage = args.fullPage === true
      const keepOpen = args.keepOpen !== false
      const tmpPath = path.join(os.tmpdir(), `lework-ego-shot-${crypto.randomBytes(6).toString('hex')}.png`)
      const script = [
        `if (typeof taskSpace === 'function') {`,
        `  const task = await taskSpace(${JSON.stringify(taskName)});`,
        `  try {`,
        `    const pages = await task.pages();`,
        `    const page = pages[pages.length - 1] || task.page('p1');`,
        ...(url
          ? [
              `    await page.goto(${JSON.stringify(url)}, { waitUntil: 'load', timeout: 30000 });`,
              `    try { await page.waitForLoadState('networkidle', { timeout: 5000, idleMs: 500 }); } catch {}`,
            ]
          : []),
        `    const captured = await page.screenshot({ path: ${JSON.stringify(tmpPath)}${fullPage ? ', fullPage: true' : ''} });`,
        `    if (typeof captured === 'string' && captured.length > 0) cliLog(captured);`,
        `  } finally {`,
        `    if (${keepOpen ? 'false' : 'true'}) await task.finish({ keep: [] });`,
        `  }`,
        `} else {`,
        `  const task = await useOrCreateTaskSpace(${JSON.stringify(taskName)});`,
        ...(url ? [`  await openOrReuseTab(${JSON.stringify(url)}, { wait: true });`] : []),
        `  const shotFn = typeof captureScreenshot === 'function' ? captureScreenshot : (typeof capture === 'function' ? capture : null);`,
        `  if (!shotFn) throw new Error('Ego Lite runtime does not expose page.screenshot or captureScreenshot');`,
        `  const captured = await shotFn({ path: ${JSON.stringify(tmpPath)}${fullPage ? ', fullPage: true' : ''} });`,
        `  if (typeof captured === 'string' && captured.length > 0) cliLog(captured);`,
        `  if (${keepOpen ? 'false' : 'true'} && typeof completeTaskSpace === 'function') await completeTaskSpace(task.id, { keep: false });`,
        `}`,
      ].join('\n')
      try {
        const res = await runProcessWithStdin(bin, ['nodejs'], script, timeoutMs, ctx?.signal)
        if (fs.existsSync(tmpPath)) {
          const buf = fs.readFileSync(tmpPath)
          if (buf.length > 0) {
            return {
              content: [
                { type: 'image', data: buf.toString('base64'), mimeType: 'image/png' },
                { type: 'text', text: url ? `Captured screenshot of ${url}` : 'Captured page screenshot.' },
              ],
            }
          }
        }
        const trimmed = res.stdout.trim()
        if (res.exitCode === 0 && /^[A-Za-z0-9+/=\r\n]{100,}$/.test(trimmed)) {
          return {
            content: [
              { type: 'image', data: trimmed.replace(/\s+/g, ''), mimeType: 'image/png' },
              { type: 'text', text: url ? `Captured screenshot of ${url}` : 'Captured page screenshot.' },
            ],
          }
        }
        const combined = [res.stdout.trim(), res.stderr.trim()].filter(Boolean).join('\n')
        return {
          isError: true,
          content: [{ type: 'text', text: combined || 'Ego Lite did not produce a screenshot image.' }],
        }
      } finally {
        try {
          if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath)
        } catch {
          // ignore temp cleanup failure
        }
      }
    }

    return {
      isError: true,
      content: [{ type: 'text', text: `Unknown Ego Lite tool: ${name}` }],
    }
  }
}

export interface StdioMcpPresetOptions {
  id: string
  displayName: string
  kind: BrowserProviderKind
  builtIn: boolean
  description: string
  installHint?: string
  binaryName: string
  args: string[]
  binaryOverride?: string | null
  idleTimeoutMs?: number
}

export class UpstreamStdioMcpBrowserProvider implements BrowserProviderAdapter {
  readonly id: string
  readonly displayName: string
  readonly kind: BrowserProviderKind
  readonly builtIn: boolean
  readonly description: string
  readonly installHint?: string

  private client: StdioMcpUpstreamClient | null = null
  private resolvedCommand: string | null = null

  constructor(private readonly opts: StdioMcpPresetOptions) {
    this.id = opts.id
    this.displayName = opts.displayName
    this.kind = opts.kind
    this.builtIn = opts.builtIn
    this.description = opts.description
    this.installHint = opts.installHint
  }

  metadata(): BrowserProviderMetadata {
    return {
      command: this.opts.binaryName,
      args: [...this.opts.args],
    }
  }

  private resolveBinary(): string | null {
    if (this.opts.binaryOverride === null) return null
    if (this.opts.binaryOverride) {
      return isExecutableFile(this.opts.binaryOverride) ? this.opts.binaryOverride : null
    }
    if (path.isAbsolute(this.opts.binaryName)) {
      return isExecutableFile(this.opts.binaryName) ? this.opts.binaryName : null
    }
    return findExecutable(this.opts.binaryName)
  }

  private ensureClient(): StdioMcpUpstreamClient {
    const bin = this.resolveBinary()
    if (!bin) {
      throw new Error(`未在宿主机找到可执行命令 "${this.opts.binaryName}"`)
    }
    if (!this.client || this.resolvedCommand !== bin) {
      void this.client?.dispose()
      this.resolvedCommand = bin
      this.client = new StdioMcpUpstreamClient({
        command: bin,
        args: this.opts.args,
        idleTimeoutMs: this.opts.idleTimeoutMs,
      })
    }
    return this.client
  }

  async probe(): Promise<BrowserProviderProbeResult> {
    const bin = this.resolveBinary()
    if (!bin) {
      return {
        installed: false,
        ready: false,
        detail: `未在 PATH 中找到 ${this.opts.binaryName}`,
      }
    }
    const version = await probeCommandVersionAsync(bin, ['--version'])
    const argsPreview = this.opts.args.length > 0 ? ` ${this.opts.args.join(' ')}` : ''
    return {
      installed: true,
      ready: true,
      version,
      binaryPath: bin,
      detail: `${bin}${argsPreview}`,
    }
  }

  async listTools(): Promise<BrowserToolDef[]> {
    return this.ensureClient().listTools()
  }

  async callTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: BrowserCallContext,
  ): Promise<BrowserToolCallResult> {
    return this.ensureClient().callTool(name, args, ctx)
  }

  async dispose(): Promise<void> {
    const current = this.client
    this.client = null
    this.resolvedCommand = null
    await current?.dispose()
  }
}

export class UpstreamHttpMcpBrowserProvider implements BrowserProviderAdapter {
  readonly id: string
  readonly displayName: string
  readonly kind: BrowserProviderKind = 'mcp_http'
  readonly builtIn = false
  readonly description: string

  private readonly client: HttpMcpUpstreamClient

  constructor(private readonly cfg: BrowserCustomProviderConfig) {
    this.id = cfg.id
    this.displayName = cfg.name
    this.description = cfg.description?.trim() || '自定义远程 / 本机 Streamable HTTP MCP 浏览器服务'
    this.client = new HttpMcpUpstreamClient({
      url: cfg.url ?? '',
      authToken: cfg.authToken,
    })
  }

  metadata(): BrowserProviderMetadata {
    return {
      url: this.cfg.url,
      hasAuthToken: Boolean(this.cfg.authToken?.trim()),
    }
  }

  async probe(): Promise<BrowserProviderProbeResult> {
    if (!this.cfg.url) {
      return {
        installed: false,
        ready: false,
        error: '缺少 MCP 服务地址',
      }
    }
    const check = await this.client.probe(4_000)
    return {
      installed: true,
      ready: check.ok,
      detail: check.ok ? this.cfg.url : `无法连接 ${this.cfg.url}`,
      ...(check.error ? { error: check.error } : {}),
    }
  }

  async listTools(): Promise<BrowserToolDef[]> {
    return this.client.listTools()
  }

  async callTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: BrowserCallContext,
  ): Promise<BrowserToolCallResult> {
    return this.client.callTool(name, args, ctx)
  }

  async dispose(): Promise<void> {
    await this.client.dispose()
  }
}

export function createBuiltInBrowserProviders(
  overrides: BuiltInBrowserProbeOverrides = {},
): BrowserProviderAdapter[] {
  return [
    new EgoBrowserProvider(overrides),
    new UpstreamStdioMcpBrowserProvider({
      id: 'browser_use',
      displayName: 'Browser-Use',
      kind: 'browser_use',
      builtIn: true,
      description: '支持自主多步浏览、独立 Profile 与强反爬绕过，适合复杂网页任务',
      installHint: 'uv tool install browser-use  或  pip install browser-use',
      binaryName: 'browser-use',
      args: ['--mcp'],
      binaryOverride: overrides.browserUseBinary,
      idleTimeoutMs: overrides.idleTimeoutMs,
    }),
    new UpstreamStdioMcpBrowserProvider({
      id: 'agent_browser',
      displayName: 'Vercel Agent Browser',
      kind: 'agent_browser',
      builtIn: true,
      description: '轻量 Rust 浏览器控制面，极简无障碍树快照，支持 Mac 与无头 Linux',
      installHint: 'npm install -g agent-browser && agent-browser install',
      binaryName: 'agent-browser',
      args: ['mcp'],
      binaryOverride: overrides.agentBrowserBinary,
      idleTimeoutMs: overrides.idleTimeoutMs,
    }),
    new UpstreamStdioMcpBrowserProvider({
      id: 'pinchtab',
      displayName: 'PinchTab',
      kind: 'pinchtab',
      builtIn: true,
      description: '单文件 Go 浏览器控制服务，低 Token 快照、多 Profile 与反检测',
      installHint: 'brew install pinchtab/tap/pinchtab',
      binaryName: 'pinchtab',
      args: ['mcp'],
      binaryOverride: overrides.pinchtabBinary,
      idleTimeoutMs: overrides.idleTimeoutMs,
    }),
  ]
}

export function createCustomBrowserProvider(
  cfg: BrowserCustomProviderConfig,
  idleTimeoutMs?: number,
): BrowserProviderAdapter {
  if (cfg.kind === 'mcp_http') {
    return new UpstreamHttpMcpBrowserProvider(cfg)
  }
  return new UpstreamStdioMcpBrowserProvider({
    id: cfg.id,
    displayName: cfg.name,
    kind: 'mcp_stdio',
    builtIn: false,
    description: cfg.description?.trim() || '自定义本地 Stdio MCP 浏览器工具',
    binaryName: cfg.command ?? '',
    args: cfg.args ?? [],
    idleTimeoutMs,
  })
}
