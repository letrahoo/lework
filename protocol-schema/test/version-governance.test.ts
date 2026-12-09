import { describe, expect, it } from 'vitest'
import { ConnectedClientInfo, Methods } from '../src/index.ts'

describe('Version Governance & Observability protocol schema', () => {
  it('validates ConnectedClientInfo and hub.status with connectedClients', () => {
    const client = ConnectedClientInfo.parse({
      id: 'c_1',
      name: 'Lework Desktop',
      platform: 'macOS Desktop',
      version: '0.9.22-dev+db77f9e',
      protocolVersion: 1,
      channel: 'loopback',
      remoteAddress: '127.0.0.1',
      connectedAt: 1_760_000_000_000,
      lastActiveAt: 1_760_000_010_000,
      subscribedSessionCount: 2,
    })
    expect(client.channel).toBe('loopback')

    const statusWithClients = Methods['hub.status'].result.parse({
      hub: { id: 'hub_1', name: 'MacBook', role: 'standalone', platform: 'darwin', version: '0.9.22-dev+db77f9e' },
      slaves: [],
      engines: [],
      providers: [],
      profiles: [],
      connectedClients: [client],
    })
    expect(statusWithClients.connectedClients).toHaveLength(1)
    expect(statusWithClients.connectedClients?.[0]?.version).toBe('0.9.22-dev+db77f9e')
  })

  it('keeps hub.status backward compatible when connectedClients is omitted by older Hubs', () => {
    const legacyStatus = Methods['hub.status'].result.parse({
      hub: { id: 'hub_old', name: 'Old Devbox', role: 'standalone', platform: 'linux', version: '0.9.0' },
      slaves: [],
      engines: [],
      providers: [],
      profiles: [],
    })
    expect(legacyStatus.connectedClients).toBeUndefined()
  })
})
