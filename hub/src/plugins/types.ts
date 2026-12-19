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
  registerAccessPolicy(policy: AccessPolicyHook): void
  onStop(cleanup: () => Promise<void> | void): void
}

export interface LeworkHubPlugin {
  id: string
  version: string
  register(ctx: HubPluginContext): void | Promise<void>
}
