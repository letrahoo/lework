import { describe, expect, it } from 'vitest'
import { PluginRegistry } from '../src/plugins/plugin-loader.ts'

describe('PluginRegistry host boundary metadata and subject-aware gating', () => {
  it('forwards viewerSubject and preserves plugin-declared healthArchive and quick-action metadata', async () => {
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

    const seenSubjects: string[] = []
    ctx.registerPortalProvider({
      id: 'acme.portal',
      listPortals: ({ viewerRole, viewerSubject }) => {
        seenSubjects.push(`${viewerRole}:${viewerSubject ?? ''}`)
        return [
          {
            id: 'acme-health',
            title: 'Acme Health',
            url: 'https://acme.tail1234.ts.net:9443/',
            icon: 'heart',
            channel: 'tailnet',
            roles: ['owner', 'family_member'],
            // Plugin decides which subjects receive healthArchive (e.g. owner + mapped family subject)
            ...(viewerRole === 'owner' || viewerSubject === 'tailscale:member@example.com'
              ? { healthArchive: archive }
              : {}),
          },
        ]
      },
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
      invoke: async ({ viewerSubject }) => ({
        ok: true,
        message: `Done:${viewerSubject ?? ''}`,
        portalId: 'acme-health',
        actionLabel: 'Open Acme',
      }),
    })

    const ownerPortals = await registry.listPortals({ viewerRole: 'owner', viewerSubject: 'owner' })
    expect(ownerPortals).toHaveLength(1)
    expect(ownerPortals[0]?.icon).toBe('heart')
    expect(ownerPortals[0]?.healthArchive).toEqual(archive)

    const mappedMemberPortals = await registry.listPortals({
      viewerRole: 'family_member',
      viewerSubject: 'tailscale:member@example.com',
    })
    expect(mappedMemberPortals).toHaveLength(1)
    expect(mappedMemberPortals[0]?.healthArchive).toEqual(archive)

    const unmappedMemberPortals = await registry.listPortals({
      viewerRole: 'family_member',
      viewerSubject: 'tailscale:guest@example.com',
    })
    expect(unmappedMemberPortals).toHaveLength(1)
    expect(unmappedMemberPortals[0]?.healthArchive).toBeUndefined()

    expect(seenSubjects).toEqual([
      'owner:owner',
      'family_member:tailscale:member@example.com',
      'family_member:tailscale:guest@example.com',
    ])

    const actions = registry.listQuickActions('owner')
    expect(actions[0]?.icon).toBe('sync')
    expect(actions[0]?.timeoutMs).toBe(90_000)

    const res = await registry.invokeQuickAction('acme.sync', {
      viewerRole: 'owner',
      viewerSubject: 'owner',
      values: { note: '' },
    })
    expect(res.actionLabel).toBe('Open Acme')
    expect(res.message).toBe('Done:owner')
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
