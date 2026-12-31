import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import {
  ErrorCode,
  GrantSpec,
  HubBrand,
  PortalItem,
  QuickActionInvokeResult,
  QuickActionSpec,
  type MethodName,
  type ViewerRole,
} from '@lework/protocol'
import type { EngineAdapter } from '../engines/types.ts'
import { assertNotSensitive, HubRpcError } from '../security/path-guard.ts'
import type {
  AccessPolicyHook,
  HubPluginContext,
  LeworkHubPlugin,
  ModelPluginBridge,
  PortalProvider,
  QuickActionHandler,
  WorkspaceScopeProvider,
  WorkspaceVirtualMount,
} from './types.ts'

/**
 * Methods that remain strictly `owner`-only at the Hub kernel boundary regardless of plugins.
 * Non-owner roles (such as `family_member` / `viewer`) can never open host PTY terminals,
 * mutate Git repositories, add/remove host projects, or reconfigure Hub providers/updates.
 */
const OWNER_ONLY_KERNEL_METHODS = new Set<string>([
  'hub.update.status',
  'hub.update.check',
  'hub.update.apply',
  'hub.update.cancel',
  'hub.update.configure',
  'slave.list',
  'profile.list',
  'profile.upsert',
  'provider.list',
  'provider.upsert',
  'provider.remove',
  'provider.probe',
  'workspace.add',
  'workspace.remove',
  'host.createDir',
  'checkpoint.list',
  'checkpoint.create',
  'checkpoint.restore',
  'usage.summary',
  'usage.quota',
  'usage.proxy',
  'git.stage',
  'git.unstage',
  'git.discard',
  'git.commit',
  'git.push',
  'git.createPr',
  'git.applyWorktree',
  'github.prList',
  'github.prDetail',
  'github.prDiff',
  'github.checkLog',
  'github.rerunFailed',
  'github.prReviewSubmit',
  'github.prThreadReply',
  'github.prThreadResolve',
  'github.prMerge',
  'terminal.open',
  'terminal.list',
  'terminal.write',
  'terminal.resize',
  'terminal.close',
])

/**
 * Workspace/filesystem inspection and jailed-directory methods that are blocked by default for
 * non-owner roles and permitted ONLY when a registered `WorkspaceScopeProvider` returns at least
 * one valid jailed root directory for that viewer (enforced strictly via realpath root jail in Hub).
 */
const SCOPED_WORKSPACE_KERNEL_METHODS = new Set<string>([
  'workspace.files',
  'session.setWorkspace',
  'host.browseDirs',
  'fs.list',
  'fs.read',
  'fs.mkdir',
  'git.status',
  'git.diff',
])

/**
 * Scheduled automation methods that are permitted for non-owner roles ONLY when a registered
 * `WorkspaceScopeProvider` grants them an isolated workspace jail (with Hub-level ownerSubject
 * isolation and allowed-engine verification).
 */
const SCOPED_AUTOMATION_KERNEL_METHODS = new Set<string>([
  'automation.list',
  'automation.upsert',
  'automation.delete',
  'automation.toggle',
  'automation.runNow',
  'automation.cancelRun',
  'automation.runs',
  'automation.markReviewed',
])

export interface ResolvedWorkspaceScope {
  roots: string[]
  virtualMounts: WorkspaceVirtualMount[]
}

function sanitizeVirtualPrefix(raw: string): string | null {
  const trimmed = typeof raw === 'string' ? raw.trim().replace(/\/+$/, '') : ''
  if (!trimmed || trimmed === '/' || !trimmed.startsWith('/') || trimmed.includes('\0') || trimmed.includes('\\')) {
    return null
  }
  const segs = trimmed.split('/').filter(Boolean)
  if (segs.length === 0 || segs.some(s => s === '.' || s === '..')) return null
  return `/${segs.join('/')}`
}

/**
 * Translates an isolated runtime path (e.g. `/workspace/notes/a.md`) back to its real host path
 * when matched against validated `virtualMounts`. Always passes through downstream root-jail checks.
 */
export function translateVirtualWorkspacePath(
  rawPath: string | undefined,
  virtualMounts: readonly WorkspaceVirtualMount[] | undefined,
): string | undefined {
  if (typeof rawPath !== 'string' || !virtualMounts || virtualMounts.length === 0) return rawPath
  const trimmed = rawPath.trim()
  if (!trimmed || trimmed.includes('\0')) return rawPath
  const cleaned = trimmed.startsWith('file://') ? trimmed.slice('file://'.length) : trimmed
  for (const mount of virtualMounts) {
    if (cleaned === mount.containerPrefix) {
      return mount.hostRoot
    }
    if (cleaned.startsWith(`${mount.containerPrefix}/`)) {
      const rel = cleaned.slice(mount.containerPrefix.length + 1)
      const segs = rel.split('/').filter(Boolean)
      if (segs.some(s => s === '.' || s === '..' || s.includes('\\') || s.includes('\0'))) {
        return rawPath
      }
      return segs.length > 0 ? path.join(mount.hostRoot, ...segs) : mount.hostRoot
    }
  }
  return rawPath
}

function sanitizeScopedWorkspaceRoot(rawRoot: string): string | null {
  const trimmed = typeof rawRoot === 'string' ? rawRoot.trim() : ''
  if (!trimmed || trimmed.includes('\0')) return null
  const expanded = trimmed.startsWith('~/') ? path.join(os.homedir(), trimmed.slice(2)) : trimmed
  if (!path.isAbsolute(expanded)) return null
  if (expanded.split(/[/\\]+/).includes('..')) return null
  try {
    const st = fs.statSync(expanded)
    if (!st.isDirectory()) return null
    const real = fs.realpathSync(expanded)
    const parsedRoot = path.parse(real).root
    if (real === parsedRoot) return null
    let realHome = os.homedir()
    try {
      realHome = fs.realpathSync(realHome)
    } catch {
      // ignore
    }
    if (real === realHome) return null
    assertNotSensitive(real)
    return real
  } catch {
    return null
  }
}

const ALLOWED_PLUGIN_EXTENSIONS = new Set(['.js', '.mjs', '.cjs', '.ts'])

function expandLocalPluginPath(raw: string): string {
  const trimmed = raw.trim()
  if (trimmed.startsWith('~/')) {
    return path.join(os.homedir(), trimmed.slice(2))
  }
  return path.resolve(trimmed)
}

function isPluginObject(candidate: unknown): candidate is LeworkHubPlugin {
  return Boolean(
    candidate &&
      typeof candidate === 'object' &&
      typeof (candidate as LeworkHubPlugin).id === 'string' &&
      typeof (candidate as LeworkHubPlugin).version === 'string' &&
      typeof (candidate as LeworkHubPlugin).register === 'function',
  )
}

function extractPluginsFromModule(mod: Record<string, unknown>): LeworkHubPlugin[] {
  const candidates = [mod.default, mod.plugins, mod.plugin]
  for (const candidate of candidates) {
    if (Array.isArray(candidate)) {
      const valid = candidate.filter(isPluginObject)
      if (valid.length > 0) return valid
    } else if (isPluginObject(candidate)) {
      return [candidate]
    }
  }
  return []
}

export class PluginRegistry {
  private brand: HubBrand | undefined
  private readonly engines = new Map<string, EngineAdapter>()
  private readonly grantSpecsByEngine = new Map<string, GrantSpec[]>()
  private readonly portalProviders: PortalProvider[] = []
  private readonly quickActions = new Map<string, QuickActionHandler>()
  private readonly workspaceScopeProviders: WorkspaceScopeProvider[] = []
  private readonly accessPolicies: AccessPolicyHook[] = []
  private readonly stopHooks: Array<() => Promise<void> | void> = []
  private readonly loadedPluginIds: string[] = []

  hasPlugins(): boolean {
    return (
      this.loadedPluginIds.length > 0 ||
      this.brand !== undefined ||
      this.engines.size > 0 ||
      this.portalProviders.length > 0 ||
      this.quickActions.size > 0 ||
      this.workspaceScopeProviders.length > 0 ||
      this.accessPolicies.length > 0
    )
  }

  getLoadedPluginIds(): string[] {
    return [...this.loadedPluginIds]
  }

  getBrand(): HubBrand | undefined {
    return this.brand
  }

  getRegisteredEngines(): EngineAdapter[] {
    return [...this.engines.values()]
  }

  getGrantSpecsForEngine(engineId: string, viewerRole: ViewerRole = 'owner'): GrantSpec[] {
    const raw = this.grantSpecsByEngine.get(engineId) ?? []
    if (viewerRole === 'owner') return [...raw]
    return raw.filter(spec => !spec.ownerOnly)
  }

  createContext(opts: {
    hubId: string
    dataDir: string
    cpaEndpoint: string
    modelBridge?: ModelPluginBridge
  }): HubPluginContext {
    return {
      hubId: opts.hubId,
      dataDir: opts.dataDir,
      cpaEndpoint: opts.cpaEndpoint,
      getModelRegistry: () => opts.modelBridge,
      setHubBrand: brand => {
        this.brand = HubBrand.parse(brand)
      },
      registerEngine: adapter => {
        if (!adapter?.id || typeof adapter.openSession !== 'function') {
          throw new Error('Invalid plugin EngineAdapter')
        }
        this.engines.set(adapter.id, adapter)
      },
      registerGrantSpecs: (engineId, specs) => {
        const parsed = specs.map(s => GrantSpec.parse(s))
        const existing = this.grantSpecsByEngine.get(engineId) ?? []
        const byId = new Map<string, GrantSpec>(existing.map(s => [s.id, s]))
        for (const spec of parsed) {
          byId.set(spec.id, spec)
        }
        this.grantSpecsByEngine.set(engineId, [...byId.values()])
      },
      registerPortalProvider: provider => {
        if (!provider?.id || typeof provider.listPortals !== 'function') {
          throw new Error('Invalid plugin PortalProvider')
        }
        this.portalProviders.push(provider)
      },
      registerQuickAction: handler => {
        const spec = QuickActionSpec.parse(handler.spec)
        if (typeof handler.invoke !== 'function') {
          throw new Error(`QuickAction "${spec.id}" is missing invoke()`)
        }
        this.quickActions.set(spec.id, { spec, invoke: handler.invoke.bind(handler) })
      },
      registerWorkspaceScopeProvider: provider => {
        if (!provider?.id || typeof provider.resolveScope !== 'function') {
          throw new Error('Invalid plugin WorkspaceScopeProvider')
        }
        this.workspaceScopeProviders.push(provider)
      },
      registerAccessPolicy: policy => {
        if (typeof policy !== 'function') {
          throw new Error('AccessPolicyHook must be a function')
        }
        this.accessPolicies.push(policy)
      },
      onStop: cleanup => {
        if (typeof cleanup === 'function') {
          this.stopHooks.push(cleanup)
        }
      },
    }
  }

  async registerPlugins(plugins: LeworkHubPlugin[], ctx: HubPluginContext): Promise<void> {
    for (const plugin of plugins) {
      await plugin.register(ctx)
      if (!this.loadedPluginIds.includes(plugin.id)) {
        this.loadedPluginIds.push(plugin.id)
      }
    }
  }

  async loadFromPaths(pluginPaths: string[] | undefined, ctx: HubPluginContext): Promise<void> {
    if (!pluginPaths || pluginPaths.length === 0) return
    for (const rawPath of pluginPaths) {
      if (!rawPath || !rawPath.trim()) continue
      if (/^[a-zA-Z]+:\/\//.test(rawPath.trim()) && !rawPath.trim().startsWith('file://')) {
        throw new Error(`Remote plugin URLs are forbidden for security: "${rawPath}"`)
      }
      const candidatePath = rawPath.trim().startsWith('file://')
        ? new URL(rawPath.trim()).pathname
        : expandLocalPluginPath(rawPath)
      const realPath = fs.realpathSync(candidatePath)
      const stat = fs.statSync(realPath)
      if (!stat.isFile()) {
        throw new Error(`Plugin path must point to a file: "${realPath}"`)
      }
      const ext = path.extname(realPath).toLowerCase()
      if (!ALLOWED_PLUGIN_EXTENSIONS.has(ext)) {
        throw new Error(`Unsupported plugin file extension "${ext}" at "${realPath}"`)
      }
      const mod = (await import(pathToFileURL(realPath).href)) as Record<string, unknown>
      const extracted = extractPluginsFromModule(mod)
      if (extracted.length === 0) {
        throw new Error(`No valid LeworkHubPlugin export found in "${realPath}"`)
      }
      await this.registerPlugins(extracted, ctx)
      console.log(
        `[lework-plugin] Loaded ${extracted.map(p => `${p.id}@${p.version}`).join(', ')} from ${realPath}`,
      )
    }
  }

  async listPortals(opts: {
    viewerRole: ViewerRole
    viewerSubject?: string
    viewerLabel?: string
    refreshHealth?: boolean
    supportsEmbeddedPortals?: boolean
  }): Promise<PortalItem[]> {
    if (this.portalProviders.length === 0) return []
    const byId = new Map<string, PortalItem>()
    for (const provider of this.portalProviders) {
      const items = await provider.listPortals({
        viewerRole: opts.viewerRole,
        viewerSubject: opts.viewerSubject,
        viewerLabel: opts.viewerLabel,
        refreshHealth: opts.refreshHealth,
        supportsEmbeddedPortals: opts.supportsEmbeddedPortals === true,
      })
      for (const rawItem of items) {
        const parsed = PortalItem.parse(rawItem)
        if (parsed.embeddedOnly && !opts.supportsEmbeddedPortals) continue
        if (parsed.roles && parsed.roles.length > 0 && !parsed.roles.includes(opts.viewerRole)) {
          continue
        }
        byId.set(parsed.id, parsed)
      }
    }
    return [...byId.values()]
  }

  listQuickActions(viewerRole: ViewerRole): QuickActionSpec[] {
    const out: QuickActionSpec[] = []
    for (const handler of this.quickActions.values()) {
      const roles = handler.spec.roles
      if (roles && roles.length > 0 && !roles.includes(viewerRole)) {
        continue
      }
      out.push(handler.spec)
    }
    return out
  }

  async invokeQuickAction(
    actionId: string,
    opts: { viewerRole: ViewerRole; viewerSubject?: string; viewerLabel?: string; values: Record<string, string> },
  ): Promise<QuickActionInvokeResult> {
    const handler = this.quickActions.get(actionId)
    if (!handler) {
      throw new HubRpcError(ErrorCode.NotFound, `未找到快捷动作 "${actionId}"`)
    }
    const roles = handler.spec.roles
    if (roles && roles.length > 0 && !roles.includes(opts.viewerRole)) {
      throw new HubRpcError(ErrorCode.Unauthorized, '当前角色无权执行该快捷动作')
    }
    for (const field of handler.spec.fields) {
      if (field.required) {
        const val = (opts.values[field.id] ?? '').trim()
        if (!val) {
          throw new HubRpcError(ErrorCode.InvalidParams, `请填写「${field.label}」`)
        }
      }
    }
    const rawRes = await handler.invoke({
      viewerRole: opts.viewerRole,
      viewerSubject: opts.viewerSubject,
      viewerLabel: opts.viewerLabel,
      values: opts.values,
    })
    return QuickActionInvokeResult.parse(rawRes)
  }

  async resolveWorkspaceScopeDetails(opts: {
    viewerRole: ViewerRole
    viewerSubject?: string
    viewerLabel?: string
  }): Promise<ResolvedWorkspaceScope> {
    if (opts.viewerRole === 'owner' || this.workspaceScopeProviders.length === 0) {
      return { roots: [], virtualMounts: [] }
    }
    const resolvedRoots = new Set<string>()
    const resolvedMounts = new Map<string, WorkspaceVirtualMount>()
    for (const provider of this.workspaceScopeProviders) {
      try {
        const res = await provider.resolveScope({
          viewerRole: opts.viewerRole,
          viewerSubject: opts.viewerSubject,
          viewerLabel: opts.viewerLabel,
        })
        if (!res || !Array.isArray(res.roots)) continue
        const providerRoots: string[] = []
        for (const candidate of res.roots) {
          const clean = sanitizeScopedWorkspaceRoot(candidate)
          if (clean) {
            resolvedRoots.add(clean)
            providerRoots.push(clean)
          }
        }
        if (Array.isArray(res.virtualMounts) && providerRoots.length > 0) {
          for (const mount of res.virtualMounts) {
            const containerPrefix = sanitizeVirtualPrefix(mount?.containerPrefix)
            const hostRoot = sanitizeScopedWorkspaceRoot(mount?.hostRoot)
            if (!containerPrefix || !hostRoot) continue
            const withinProviderRoot = providerRoots.some(
              root => hostRoot === root || hostRoot.startsWith(`${root}${path.sep}`),
            )
            if (!withinProviderRoot) continue
            if (!resolvedMounts.has(containerPrefix)) {
              resolvedMounts.set(containerPrefix, { containerPrefix, hostRoot })
            }
          }
        }
      } catch {
        // Fail closed if a provider throws while resolving scope.
      }
    }
    return {
      roots: [...resolvedRoots],
      virtualMounts: [...resolvedMounts.values()].sort(
        (a, b) => b.containerPrefix.length - a.containerPrefix.length,
      ),
    }
  }

  async resolveWorkspaceScope(opts: {
    viewerRole: ViewerRole
    viewerSubject?: string
    viewerLabel?: string
  }): Promise<string[]> {
    return (await this.resolveWorkspaceScopeDetails(opts)).roots
  }

  async enforceAccessPolicy(opts: {
    viewerRole: ViewerRole
    viewerSubject?: string
    viewerLabel?: string
    tokenKid?: string
    method: MethodName
    params: unknown
  }): Promise<void> {
    if (opts.viewerRole !== 'owner') {
      if (OWNER_ONLY_KERNEL_METHODS.has(opts.method)) {
        throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权访问主机开发目录或管理接口')
      }
      if (
        SCOPED_WORKSPACE_KERNEL_METHODS.has(opts.method) ||
        SCOPED_AUTOMATION_KERNEL_METHODS.has(opts.method)
      ) {
        const scopedRoots = await this.resolveWorkspaceScope({
          viewerRole: opts.viewerRole,
          viewerSubject: opts.viewerSubject,
          viewerLabel: opts.viewerLabel,
        })
        if (scopedRoots.length === 0) {
          throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权访问主机开发目录或管理接口')
        }
      }
    }
    for (const policy of this.accessPolicies) {
      try {
        await policy(opts)
      } catch (err) {
        if (err instanceof HubRpcError) throw err
        const code =
          err && typeof err === 'object' && typeof (err as { code?: unknown }).code === 'number'
            ? ((err as { code: number }).code)
            : ErrorCode.Unauthorized
        const msg = err instanceof Error ? err.message : '当前身份无权执行该操作'
        throw new HubRpcError(code, msg)
      }
    }
  }

  async canAccessEngine(opts: {
    viewerRole: ViewerRole
    viewerSubject?: string
    viewerLabel?: string
    tokenKid?: string
    engineId: string
  }): Promise<boolean> {
    if (opts.viewerRole === 'owner') return true
    // Non-owner roles can never run host CLI engines unless explicitly permitted by policy,
    // and host CLI adapters (`kind === 'cli'`) are blocked by default for non-owner tokens.
    try {
      await this.enforceAccessPolicy({
        viewerRole: opts.viewerRole,
        viewerSubject: opts.viewerSubject,
        viewerLabel: opts.viewerLabel,
        tokenKid: opts.tokenKid,
        method: 'session.create',
        params: { engineId: opts.engineId, cwd: '' },
      })
      return true
    } catch {
      return false
    }
  }

  async stopAll(): Promise<void> {
    const hooks = [...this.stopHooks].reverse()
    await Promise.allSettled(hooks.map(fn => Promise.resolve().then(() => fn())))
  }
}
