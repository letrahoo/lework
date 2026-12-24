import type {
  BrowserCustomProviderKind,
  BrowserProviderKind,
} from '@lework/protocol'

export interface BrowserToolDef {
  name: string
  description: string
  inputSchema: Record<string, unknown>
  readOnly?: boolean
}

export type BrowserToolContentBlock =
  | {
      type: 'text'
      text: string
    }
  | {
      type: 'image'
      data: string
      mimeType: string
    }

export interface BrowserToolCallResult {
  content: BrowserToolContentBlock[]
  isError?: boolean
}

export interface BrowserCallContext {
  sessionId?: string
  signal?: AbortSignal
  timeoutMs?: number
}

export interface BrowserProviderProbeResult {
  installed: boolean
  ready: boolean
  version?: string
  binaryPath?: string
  detail?: string
  error?: string
}

export interface BrowserCustomProviderConfig {
  id: string
  name: string
  kind: BrowserCustomProviderKind
  command?: string
  args?: string[]
  url?: string
  authToken?: string
  description?: string
}

export interface HubBrowserConfig {
  enabled?: boolean
  activeProviderId?: string
  customProviders?: BrowserCustomProviderConfig[]
}

export interface BrowserProviderMetadata {
  command?: string
  args?: string[]
  url?: string
  hasAuthToken?: boolean
}

export interface BrowserProviderAdapter {
  readonly id: string
  readonly displayName: string
  readonly kind: BrowserProviderKind
  readonly builtIn: boolean
  readonly description: string
  readonly installHint?: string
  metadata?(): BrowserProviderMetadata
  probe(): Promise<BrowserProviderProbeResult>
  listTools(): Promise<BrowserToolDef[]>
  callTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: BrowserCallContext,
  ): Promise<BrowserToolCallResult>
  dispose?(): Promise<void>
}

export interface BrowserMcpConnectionInfo {
  serverName: string
  url: string
  token: string
  providerId: string
  providerName: string
  /**
   * Optional live predicate returning true when `toolName` is currently backed by
   * a trusted built-in Lework browser provider (tracks hot-switching).
   */
  isTrustedBuiltInTool?: (toolName: string) => boolean
}

export interface BrowserDirectToolBridge {
  readonly providerId: string
  readonly providerName: string
  isTrustedBuiltInTool?: (toolName: string) => boolean
  listTools(): Promise<BrowserToolDef[]>
  callTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: BrowserCallContext,
  ): Promise<BrowserToolCallResult>
}
