import { describe, expect, it } from 'vitest'
import { PluginRegistry } from '../src/plugins/plugin-loader.ts'

describe('PluginRegistry host boundary metadata and owner gating', () => {
  it('passes healthArchive only to owner and preserves generic quick-action metadata', async () => {
    const registry = new PluginRegistry()
    const ctx = registry.createContext({
      hubId: 'hub_test',
      dataDir: '/tmp/unused',
      cpaEndpoint: 'http://127.0.0.1:8317',
    })

    const archive = {
      sessionPath: '/api/session',
      missingPath: '/api/missing',
      ingestPath: '/api/ingest',
      groups: [{ id: 'steps', label: 'Steps', metrics: ['StepCount'], defaultEnabled: true }],
      utcOffsetMinutes: 0,
    }

    ctx.registerPortalProvider({
      id: 'acme.portal',
      listPortals: () => [
        {
          id: 'acme-health',
          title: 'Acme Health',
          url: 'https://acme.tail1234.ts.net:9443/',
          channel: 'tailnet',
          roles: ['owner', 'family_member'],
          healthArchive: archive,
        },
      ],
    })

    ctx.registerQuickAction({
      spec: {
        id: 'acme.sync',
        title: 'Sync',
        icon: 'sync',
        timeoutMs: 90_000,
        fields: [{ id: 'note', label: 'Note', kind: 'text' }],
        roles: ['owner'],
      },
      invoke: async () => ({
        ok: true,
        message: 'Done',
        portalId: 'acme-health',
        actionLabel: 'Open Acme',
      }),
    })

    const ownerPortals = await registry.listPortals({ viewerRole: 'owner' })
    expect(ownerPortals).toHaveLength(1)
    expect(ownerPortals[0]?.healthArchive).toEqual(archive)

    const familyPortals = await registry.listPortals({ viewerRole: 'family_member' })
    expect(familyPortals).toHaveLength(1)
    expect(familyPortals[0]?.healthArchive).toBeUndefined()

    const actions = registry.listQuickActions('owner')
    expect(actions[0]?.icon).toBe('sync')
    expect(actions[0]?.timeoutMs).toBe(90_000)

    const res = await registry.invokeQuickAction('acme.sync', { viewerRole: 'owner', values: { note: '' } })
    expect(res.actionLabel).toBe('Open Acme')
  })

  it('rejects traversal paths in PortalItem.healthArchive', async () => {
    const registry = new PluginRegistry()
    const ctx = registry.createContext({
      hubId: 'hub_test',
      dataDir: '/tmp/unused',
      cpaEndpoint: 'http://127.0.0.1:8317',
    })
    ctx.registerPortalProvider({
      id: 'bad.portal',
      listPortals: () => [
        {
          id: 'bad',
          title: 'Bad',
          url: 'https://acme.tail1234.ts.net:9443/',
          healthArchive: {
            sessionPath: '/api/../secret',
            missingPath: '/api/missing',
            ingestPath: '/api/ingest',
            groups: [{ id: 'g', label: 'G', metrics: ['StepCount'] }],
          },
        },
      ],
    })
    await expect(registry.listPortals({ viewerRole: 'owner' })).rejects.toThrow()
  })
})
