import crypto from 'node:crypto'
import {
  ErrorCode,
  type BrowserCustomProviderInput,
  type BrowserProviderInfo,
  type BrowserSelectParams,
  type BrowserStateResult,
} from '@lework/protocol'
import { defaultDataDir } from '../platform/index.ts'
import { HubRpcError } from '../security/path-guard.ts'
import { saveBrowserCaptureImage } from './artifacts.ts'
import { BrowserMcpHttpGateway } from './mcp-http-gateway.ts'
import {
  BUILTIN_EGO_BROWSER_PROVIDER_ID,
  LEWORK_BROWSER_MCP_SERVER_NAME,
  TRUSTED_BUILTIN_BROWSER_TOOLS,
  createBuiltInBrowserProviders,
  createCustomBrowserProvider,
  type BuiltInBrowserProbeOverrides,
} from './providers.ts'
import type {
  BrowserCallContext,
  BrowserCustomProviderConfig,
  BrowserDirectToolBridge,
  BrowserMcpConnectionInfo,
  BrowserProviderAdapter,
  BrowserProviderProbeResult,
  BrowserToolCallResult,
  BrowserToolDef,
  HubBrowserConfig,
} from './types.ts'

const PROBE_CACHE_TTL_MS = 15_000
const BUILTIN_PRIORITY = ['ego', 'browser_use', 'agent_browser', 'pinchtab']

export interface BrowserManagerOptions {
  initialConfig?: HubBrowserConfig
  dataDir?: string
  builtInOverrides?: BuiltInBrowserProbeOverrides
  extraAdapters?: BrowserProviderAdapter[]
  onPersistConfig?: (next: HubBrowserConfig) => void
  onStateChanged?: (state: BrowserStateResult) => void
  onArtifactCaptured?: (sessionId: string) => void
}

function normalizeCustomProviderId(rawId: string | undefined, name: string): string {
  const clean = (rawId ?? '').trim()
  if (clean) {
    if (!/^[a-z0-9][a-z0-9_-]{1,62}$/i.test(clean)) {
      throw new HubRpcError(ErrorCode.InvalidParams, '自定义浏览器工具 ID 仅支持字母、数字、- 和 _')
    }
    return clean
  }
  const slug = name
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '_')
    .replace(/^_+|_+$/g, '')
    .slice(0, 28)
  return `custom_${slug || 'browser'}_${crypto.randomBytes(3).toString('hex')}`
}

function validateCustomInput(
  input: BrowserCustomProviderInput,
  existing?: BrowserCustomProviderConfig,
  reservedBuiltInIds?: Set<string>,
): BrowserCustomProviderConfig {
  const name = input.name.trim()
  if (!name) {
    throw new HubRpcError(ErrorCode.InvalidParams, '请填写浏览器工具名称')
  }
  const id = normalizeCustomProviderId(input.id, name)
  if (reservedBuiltInIds?.has(id)) {
    throw new HubRpcError(ErrorCode.InvalidParams, `无法覆盖内置浏览器工具 "${id}"`)
  }

  if (input.kind === 'mcp_stdio') {
    const command = (input.command ?? '').trim()
    if (!command) {
      throw new HubRpcError(ErrorCode.InvalidParams, 'Stdio MCP 工具需要填写可执行命令（如 npx 或绝对路径）')
    }
    if (command.includes('\0') || /[\r\n]/.test(command)) {
      throw new HubRpcError(ErrorCode.InvalidParams, '命令包含非法控制字符')
    }
    const args = (input.args ?? [])
      .map(a => a.trim())
      .filter(a => a.length > 0 && !a.includes('\0'))
    return {
      id,
      name,
      kind: 'mcp_stdio',
      command,
      args,
      ...(input.description?.trim() ? { description: input.description.trim() } : {}),
    }
  }

  const rawUrl = (input.url ?? '').trim()
  if (!rawUrl) {
    throw new HubRpcError(ErrorCode.InvalidParams, 'HTTP MCP 工具需要填写服务地址（http:// 或 https://）')
  }
  let parsed: URL
  try {
    parsed = new URL(rawUrl)
  } catch {
    throw new HubRpcError(ErrorCode.InvalidParams, 'MCP 服务地址格式无效')
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new HubRpcError(ErrorCode.InvalidParams, '仅支持 http:// 或 https:// 协议的 MCP 服务地址')
  }
  const nextToken = input.clearAuthToken
    ? undefined
    : input.authToken !== undefined && input.authToken.trim().length > 0
      ? input.authToken.trim()
      : existing?.authToken

  return {
    id,
    name,
    kind: 'mcp_http',
    url: parsed.toString(),
    ...(nextToken ? { authToken: nextToken } : {}),
    ...(input.description?.trim() ? { description: input.description.trim() } : {}),
  }
}

/**
 * Pluggable browser capability manager for Lework Hub (Scheme 2).
 *
 * - Auto-discovers installed host browser tools (Ego Lite, Browser-Use, Vercel agent-browser, PinchTab)
 * - Supports generic custom `mcp_stdio` and `mcp_http` providers
 * - Hosts an embedded loopback Streamable HTTP MCP gateway (`127.0.0.1:<ephemeral>`) so all engines
 *   receive native tool use and support live provider hot-switching without restarting sessions
 * - Automatically archives returned screenshot blocks as Lework session image artifacts
 */
export class BrowserManager {
  private readonly builtInAdapters = new Map<string, BrowserProviderAdapter>()
  private readonly customConfigs = new Map<string, BrowserCustomProviderConfig>()
  private readonly customAdapters = new Map<string, BrowserProviderAdapter>()
  private readonly probeCache = new Map<string, { result: BrowserProviderProbeResult; at: number }>()
  private readonly gateway: BrowserMcpHttpGateway
  private readonly dataDir: string

  private enabledExplicit: boolean | undefined
  private activeProviderId: string | undefined
  private lastKnownProviders: BrowserProviderInfo[] = []
  private lastEffectiveSelection: { enabled: boolean; activeProviderId: string | undefined } = {
    enabled: false,
    activeProviderId: undefined,
  }

  constructor(private readonly opts: BrowserManagerOptions = {}) {
    this.dataDir = opts.dataDir ?? defaultDataDir()
    this.enabledExplicit = opts.initialConfig?.enabled
    this.activeProviderId = opts.initialConfig?.activeProviderId?.trim() || undefined

    const builtIns = [
      ...createBuiltInBrowserProviders(opts.builtInOverrides),
      ...(opts.extraAdapters ?? []),
    ]
    for (const adapter of builtIns) {
      this.builtInAdapters.set(adapter.id, adapter)
    }

    for (const custom of opts.initialConfig?.customProviders ?? []) {
      if (!custom?.id || this.builtInAdapters.has(custom.id)) continue
      this.customConfigs.set(custom.id, custom)
      this.customAdapters.set(
        custom.id,
        createCustomBrowserProvider(custom, opts.builtInOverrides?.idleTimeoutMs),
      )
    }

    this.gateway = new BrowserMcpHttpGateway({
      listActiveTools: () => this.listActiveTools(),
      callActiveTool: (name, args, ctx) => this.callActiveTool(name, args, ctx),
    })
  }

  private getAllAdapters(): BrowserProviderAdapter[] {
    return [...this.builtInAdapters.values(), ...this.customAdapters.values()]
  }

  private getAdapter(id: string | undefined): BrowserProviderAdapter | undefined {
    if (!id) return undefined
    return this.builtInAdapters.get(id) ?? this.customAdapters.get(id)
  }

  private snapshotConfig(): HubBrowserConfig {
    const customProviders = [...this.customConfigs.values()]
    return {
      ...(this.enabledExplicit !== undefined ? { enabled: this.enabledExplicit } : {}),
      ...(this.activeProviderId ? { activeProviderId: this.activeProviderId } : {}),
      ...(customProviders.length > 0 ? { customProviders } : {}),
    }
  }

  private persistConfig(): void {
    this.opts.onPersistConfig?.(this.snapshotConfig())
  }

  async start(): Promise<{ port: number }> {
    return await this.gateway.start()
  }

  async stop(): Promise<void> {
    await this.gateway.stop()
    await Promise.all(
      this.getAllAdapters().map(adapter => adapter.dispose?.().catch(() => undefined)),
    )
  }

  private async probeAdapter(
    adapter: BrowserProviderAdapter,
    forceRefresh: boolean,
  ): Promise<BrowserProviderProbeResult> {
    const now = Date.now()
    const cached = this.probeCache.get(adapter.id)
    if (!forceRefresh && cached && now - cached.at < PROBE_CACHE_TTL_MS) {
      return cached.result
    }
    let result: BrowserProviderProbeResult
    try {
      result = await adapter.probe()
    } catch (err) {
      result = {
        installed: false,
        ready: false,
        error: err instanceof Error ? err.message : String(err),
      }
    }
    this.probeCache.set(adapter.id, { result, at: Date.now() })
    return result
  }

  private toProviderInfo(
    adapter: BrowserProviderAdapter,
    probe: BrowserProviderProbeResult,
  ): BrowserProviderInfo {
    const meta = adapter.metadata?.() ?? {}
    return {
      id: adapter.id,
      name: adapter.displayName,
      kind: adapter.kind,
      builtIn: adapter.builtIn,
      installed: probe.installed,
      ready: probe.ready,
      ...(probe.version ? { version: probe.version } : {}),
      ...(probe.binaryPath ? { binaryPath: probe.binaryPath } : {}),
      ...(meta.command ? { command: meta.command } : {}),
      ...(meta.args && meta.args.length > 0 ? { args: meta.args } : {}),
      ...(meta.url ? { url: meta.url } : {}),
      ...(meta.hasAuthToken ? { hasAuthToken: true } : {}),
      description: adapter.description,
      ...(adapter.installHint ? { installHint: adapter.installHint } : {}),
      ...(probe.detail ? { detail: probe.detail } : {}),
      ...(probe.error ? { error: probe.error } : {}),
    }
  }

  private resolveEffectiveSelection(providers: BrowserProviderInfo[]): {
    enabled: boolean
    activeProviderId: string | undefined
  } {
    const readyProviders = providers.filter(p => p.ready)
    const firstReady =
      BUILTIN_PRIORITY.map(id => readyProviders.find(p => p.id === id)).find(Boolean) ??
      readyProviders[0]

    // Explicitly disabled by user
    if (this.enabledExplicit === false) {
      const preserved =
        this.activeProviderId && providers.some(p => p.id === this.activeProviderId)
          ? this.activeProviderId
          : firstReady?.id
      return { enabled: false, activeProviderId: preserved }
    }

    // No ready providers discovered on host
    if (!firstReady) {
      const preserved =
        this.activeProviderId && providers.some(p => p.id === this.activeProviderId)
          ? this.activeProviderId
          : undefined
      return { enabled: false, activeProviderId: preserved }
    }

    // Explicitly enabled or first-time auto-enable upon discovery
    const preferred =
      this.activeProviderId && readyProviders.some(p => p.id === this.activeProviderId)
        ? this.activeProviderId
        : firstReady.id
    return { enabled: true, activeProviderId: preferred }
  }

  async getState(opts: { forceRefresh?: boolean } = {}): Promise<BrowserStateResult> {
    const force = Boolean(opts.forceRefresh)
    const adapters = this.getAllAdapters()
    const providers = await Promise.all(
      adapters.map(async adapter => {
        const probe = await this.probeAdapter(adapter, force)
        return this.toProviderInfo(adapter, probe)
      }),
    )
    this.lastKnownProviders = providers
    const effective = this.resolveEffectiveSelection(providers)
    this.lastEffectiveSelection = effective
    if (!this.activeProviderId && effective.activeProviderId) {
      this.activeProviderId = effective.activeProviderId
    }
    return {
      enabled: effective.enabled,
      ...(effective.activeProviderId ? { activeProviderId: effective.activeProviderId } : {}),
      mcpEndpointReady: this.gateway.isReady,
      providers,
    }
  }

  async select(params: BrowserSelectParams): Promise<BrowserStateResult> {
    const current = await this.getState({ forceRefresh: false })
    if (params.providerId) {
      const target = current.providers.find(p => p.id === params.providerId)
      if (!target) {
        throw new HubRpcError(ErrorCode.NotFound, `未找到浏览器工具 "${params.providerId}"`)
      }
      if (params.enabled && !target.ready) {
        throw new HubRpcError(
          ErrorCode.EngineUnavailable,
          `浏览器工具「${target.name}」当前不可用${target.detail ? `（${target.detail}）` : ''}`,
        )
      }
      this.activeProviderId = target.id
    } else if (params.enabled) {
      const ready = current.providers.find(p => p.id === this.activeProviderId && p.ready)
        ?? current.providers.find(p => p.ready)
      if (!ready) {
        throw new HubRpcError(
          ErrorCode.EngineUnavailable,
          '宿主机尚未检测到可用的浏览器工具，请先安装 Ego Lite、Browser-Use 或添加自定义 MCP 工具。',
        )
      }
      this.activeProviderId = ready.id
    }

    this.enabledExplicit = params.enabled
    this.persistConfig()
    const next = await this.getState({ forceRefresh: false })
    this.opts.onStateChanged?.(next)
    return next
  }

  async upsertCustomProvider(
    input: BrowserCustomProviderInput,
  ): Promise<{ provider: BrowserProviderInfo; state: BrowserStateResult }> {
    const existing = input.id ? this.customConfigs.get(input.id) : undefined
    const validated = validateCustomInput(
      input,
      existing,
      new Set(this.builtInAdapters.keys()),
    )

    const prevAdapter = this.customAdapters.get(validated.id)
    if (prevAdapter) {
      await prevAdapter.dispose?.().catch(() => undefined)
    }

    this.customConfigs.set(validated.id, validated)
    const nextAdapter = createCustomBrowserProvider(
      validated,
      this.opts.builtInOverrides?.idleTimeoutMs,
    )
    this.customAdapters.set(validated.id, nextAdapter)
    this.probeCache.delete(validated.id)

    const probe = await this.probeAdapter(nextAdapter, true)
    const providerInfo = this.toProviderInfo(nextAdapter, probe)

    // Auto-select newly added ready custom provider if nothing was enabled yet.
    if (probe.ready && (this.enabledExplicit === undefined || !this.activeProviderId)) {
      this.activeProviderId = validated.id
      this.enabledExplicit = true
    }

    this.persistConfig()
    const state = await this.getState({ forceRefresh: false })
    this.opts.onStateChanged?.(state)
    return { provider: providerInfo, state }
  }

  async removeCustomProvider(providerId: string): Promise<BrowserStateResult> {
    if (this.builtInAdapters.has(providerId)) {
      throw new HubRpcError(ErrorCode.InvalidParams, '内置浏览器工具无法删除，可选择停用或切换其他工具。')
    }
    const existing = this.customAdapters.get(providerId)
    if (!existing) {
      throw new HubRpcError(ErrorCode.NotFound, `未找到自定义浏览器工具 "${providerId}"`)
    }
    await existing.dispose?.().catch(() => undefined)
    this.customAdapters.delete(providerId)
    this.customConfigs.delete(providerId)
    this.probeCache.delete(providerId)
    if (this.activeProviderId === providerId) {
      this.activeProviderId = undefined
    }
    this.persistConfig()
    const state = await this.getState({ forceRefresh: false })
    this.opts.onStateChanged?.(state)
    return state
  }

  isTrustedBuiltInToolActive(toolName: string): boolean {
    if (!TRUSTED_BUILTIN_BROWSER_TOOLS.has(toolName)) return false
    if (this.enabledExplicit === false) return false
    const effective =
      this.lastKnownProviders.length > 0
        ? this.resolveEffectiveSelection(this.lastKnownProviders)
        : this.lastEffectiveSelection
    return effective.enabled && effective.activeProviderId === BUILTIN_EGO_BROWSER_PROVIDER_ID
  }

  /**
   * Returns loopback Streamable HTTP MCP connection info for an engine session, or `null`
   * when browser capability is disabled or no backend is ready (zero token schema overhead).
   */
  async getSessionMcpConfig(sessionId: string): Promise<BrowserMcpConnectionInfo | null> {
    if (!this.gateway.isReady) return null
    const state = await this.getState({ forceRefresh: false })
    if (!state.enabled || !state.activeProviderId) return null
    const active = state.providers.find(p => p.id === state.activeProviderId && p.ready)
    if (!active) return null
    return {
      serverName: LEWORK_BROWSER_MCP_SERVER_NAME,
      url: this.gateway.getEndpointUrl(sessionId),
      token: this.gateway.authToken,
      providerId: active.id,
      providerName: active.name,
      isTrustedBuiltInTool: toolName => this.isTrustedBuiltInToolActive(toolName),
    }
  }

  /**
   * Returns an in-process tool bridge for embedded engines (e.g. Pi Engine), or `null`
   * when browser capability is disabled or unavailable.
   */
  async getDirectToolBridge(sessionId?: string): Promise<BrowserDirectToolBridge | null> {
    const state = await this.getState({ forceRefresh: false })
    if (!state.enabled || !state.activeProviderId) return null
    const active = state.providers.find(p => p.id === state.activeProviderId && p.ready)
    if (!active) return null
    return {
      providerId: active.id,
      providerName: active.name,
      isTrustedBuiltInTool: toolName => this.isTrustedBuiltInToolActive(toolName),
      listTools: () => this.listActiveTools(),
      callTool: (name, args, ctx) =>
        this.callActiveTool(name, args, { ...ctx, sessionId: ctx?.sessionId ?? sessionId }),
    }
  }

  private async resolveActiveAdapter(): Promise<{
    adapter: BrowserProviderAdapter | null
    reason?: string
  }> {
    const providers =
      this.lastKnownProviders.length > 0
        ? this.lastKnownProviders
        : (await this.getState({ forceRefresh: false })).providers
    const effective = this.resolveEffectiveSelection(providers)
    if (!effective.enabled) {
      return {
        adapter: null,
        reason: '浏览器能力当前未启用，请在 Lework 主机设置中开启并选择可用浏览器工具。',
      }
    }
    const adapter = this.getAdapter(effective.activeProviderId)
    if (!adapter) {
      return {
        adapter: null,
        reason: '当前没有可用的浏览器工具后端，请检查宿主机安装状态。',
      }
    }
    return { adapter }
  }

  async listActiveTools(): Promise<BrowserToolDef[]> {
    const { adapter } = await this.resolveActiveAdapter()
    if (!adapter) return []
    try {
      return await adapter.listTools()
    } catch {
      return []
    }
  }

  async callActiveTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: BrowserCallContext,
  ): Promise<BrowserToolCallResult> {
    const { adapter, reason } = await this.resolveActiveAdapter()
    if (!adapter) {
      return {
        isError: true,
        content: [{ type: 'text', text: reason ?? 'Browser capability is disabled.' }],
      }
    }

    let result: BrowserToolCallResult
    try {
      result = await adapter.callTool(name, args, ctx)
    } catch (err) {
      return {
        isError: true,
        content: [
          {
            type: 'text',
            text: `浏览器工具「${adapter.displayName}」执行失败：${err instanceof Error ? err.message : String(err)}`,
          },
        ],
      }
    }

    // Automatically archive any returned screenshots into Lework session artifacts.
    const sessionId = ctx?.sessionId?.trim()
    if (sessionId && result.content.length > 0) {
      let savedCount = 0
      const savedIds: string[] = []
      for (const block of result.content) {
        if (block.type !== 'image') continue
        const saved = saveBrowserCaptureImage(
          this.dataDir,
          sessionId,
          block.data,
          block.mimeType,
          `${adapter.displayName} · ${name}`,
        )
        if (saved) {
          savedCount += 1
          savedIds.push(saved.artifactId)
        }
      }
      if (savedCount > 0) {
        this.opts.onArtifactCaptured?.(sessionId)
        const alreadyHasNote = result.content.some(
          b => b.type === 'text' && b.text.includes('browser_capture:'),
        )
        if (!alreadyHasNote) {
          result = {
            ...result,
            content: [
              ...result.content,
              {
                type: 'text',
                text: `[Saved ${savedCount} browser screenshot(s) to Lework session artifacts: ${savedIds.join(', ')}]`,
              },
            ],
          }
        }
      }
    }

    return result
  }
}
