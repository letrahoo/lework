import { describe, expect, it } from 'vitest'
import {
  EngineInfo,
  PortalHealthArchiveSpec,
  PortalItem,
  QuickActionInvokeResult,
  QuickActionSpec,
} from '../src/index.ts'

describe('generic plugin host boundary schemas', () => {
  const validArchive = {
    sessionPath: '/api/v2/health/session',
    missingPath: '/api/v2/health/missing',
    ingestPath: '/api/v2/health/ingest',
    groups: [{ id: 'steps', label: 'Steps', metrics: ['StepCount'], defaultEnabled: true }],
    utcOffsetMinutes: -300,
    timeZoneLabel: 'UTC-05:00',
    dayStartOffsetMinutesByKind: { SleepAnalysis: -720 },
    dayBoundaryNote: 'Noon boundary.',
    actionTitle: 'Sync Health',
    purpose: 'Sync selected metrics to your private host.',
  }

  it('accepts PortalItem.healthArchive with validated relative paths', () => {
    const portal = PortalItem.parse({
      id: 'wellness',
      title: 'Wellness',
      url: 'https://box.tail1234.ts.net:9443/',
      channel: 'tailnet',
      healthArchive: validArchive,
    })
    expect(portal.healthArchive).toEqual(validArchive)
  })

  it('rejects traversal, full URLs, query strings, or out-of-range offsets in healthArchive', () => {
    for (const badPath of ['', 'api/s', '//evil.example/s', '/a/../b', '/a/./b', '/a?x=1', '/a#b', 'https://x/y']) {
      expect(() => PortalHealthArchiveSpec.parse({ ...validArchive, sessionPath: badPath })).toThrow()
      expect(() => PortalHealthArchiveSpec.parse({ ...validArchive, missingPath: badPath })).toThrow()
      expect(() => PortalHealthArchiveSpec.parse({ ...validArchive, ingestPath: badPath })).toThrow()
    }
    expect(() => PortalHealthArchiveSpec.parse({ ...validArchive, groups: [] })).toThrow()
    expect(() => PortalHealthArchiveSpec.parse({ ...validArchive, utcOffsetMinutes: 900 })).toThrow()
    expect(() =>
      PortalHealthArchiveSpec.parse({ ...validArchive, dayStartOffsetMinutesByKind: { StepCount: 721 } }),
    ).toThrow()
  })

  it('accepts QuickActionSpec icon/timeoutMs, QuickActionInvokeResult.actionLabel, and EngineInfo.isPlugin', () => {
    const spec = QuickActionSpec.parse({
      id: 'plugin.sync',
      title: 'Sync',
      icon: 'sync',
      timeoutMs: 90_000,
      fields: [{ id: 'range', label: 'Range', kind: 'text' }],
    })
    expect(spec.icon).toBe('sync')
    expect(spec.timeoutMs).toBe(90_000)
    expect(() => QuickActionSpec.parse({ ...spec, timeoutMs: 500 })).toThrow()
    expect(() => QuickActionSpec.parse({ ...spec, timeoutMs: 400_000 })).toThrow()

    const result = QuickActionInvokeResult.parse({
      ok: true,
      message: 'Done',
      portalId: 'wellness',
      actionLabel: 'View Report',
    })
    expect(result.actionLabel).toBe('View Report')

    const engine = EngineInfo.parse({
      id: 'custom',
      displayName: 'Custom',
      kind: 'embedded',
      status: { installed: true, ready: true },
      capabilities: {
        permissions: true,
        images: false,
        modelSwitch: false,
        modes: false,
        history: true,
        cancel: true,
      },
      isPlugin: true,
    })
    expect(engine.isPlugin).toBe(true)
  })
})
