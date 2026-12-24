import type {
  GrantSpec,
  HubBrand,
  MethodName,
  PortalItem,
  QuickActionInvokeResult,
  QuickActionSpec,
  ViewerRole,
} from '@lework/protocol'
import type { EngineAdapter } from '../engines/types.ts'

export interface ModelPluginBridge {
  getCpaEndpoint(): string
  getCpaApiKey(): string | undefined
  listModels?(): Array<{ id: string; name: string; providerId?: string }>
}

export interface PortalProvider {
  id: string
  listPortals(ctx: {
    viewerRole: ViewerRole
    viewerSubject?: string
    viewerLabel?: string
    refreshHealth?: boolean
    supportsEmbeddedPortals?: boolean
  }): Promise<PortalItem[]> | PortalItem[]
}

export interface QuickActionHandler {
  spec: QuickActionSpec
  invoke(ctx: {
    viewerRole: ViewerRole
    viewerSubject?: string
    viewerLabel?: string
    values: Record<string, string>
  }): Promise<QuickActionInvokeResult> | QuickActionInvokeResult
}

export interface WorkspaceVirtualMount {
  /** Virtual absolute POSIX prefix inside an isolated runtime (e.g. "/workspace"). */
  containerPrefix: string
  /** Corresponding host directory inside `roots`. */
  hostRoot: string
}

export interface WorkspaceScopeResult {
  /** Existing host directories forming this non-owner viewer's strict root jail. */
  roots: string[]
  /** Optional virtual mount mappings translated by Hub before applying root-jail checks. */
  virtualMounts?: WorkspaceVirtualMount[]
}

export interface WorkspaceScopeProvider {
  id: string
  resolveScope(ctx: {
    viewerRole: ViewerRole
    viewerSubject?: string
    viewerLabel?: string
  }): Promise<WorkspaceScopeResult | null | undefined> | WorkspaceScopeResult | null | undefined
}

export type AccessPolicyHook = (ctx: {
  viewerRole: ViewerRole
  viewerSubject?: string
  viewerLabel?: string
  tokenKid?: string
  method: MethodName | string
  params: unknown
}) => void | Promise<void>

export interface HubPluginContext {
  readonly hubId: string
  readonly dataDir: string
  readonly cpaEndpoint: string
  getModelRegistry?(): ModelPluginBridge | undefined
  setHubBrand(brand: HubBrand): void
  registerEngine(adapter: EngineAdapter): void
  registerGrantSpecs(engineId: string, specs: GrantSpec[]): void
  registerPortalProvider(provider: PortalProvider): void
  registerQuickAction(action: QuickActionHandler): void
  registerWorkspaceScopeProvider?(provider: WorkspaceScopeProvider): void
  registerAccessPolicy(policy: AccessPolicyHook): void
  onStop(cleanup: () => Promise<void> | void): void
}

export interface LeworkHubPlugin {
  id: string
  version: string
  register(ctx: HubPluginContext): void | Promise<void>
}
