import { describe, expect, it } from 'vitest'
import { PortalItem } from '../src/index.ts'

describe('PortalItem in-app proxy metadata', () => {
  it('accepts companionHosts and tailnetDialHost for split-horizon portals', () => {
    const parsed = PortalItem.parse({
      id: 'lesume',
      title: 'Lesume',
      subtitle: '简历版本管理与发布',
      url: 'https://lesume.example.internal',
      category: '个人应用',
      channel: 'tailnet',
      companionHosts: ['auth.example.internal'],
      tailnetDialHost: '100.80.10.35',
      roles: ['owner'],
    })

    expect(parsed.channel).toBe('tailnet')
    expect(parsed.companionHosts).toEqual(['auth.example.internal'])
    expect(parsed.tailnetDialHost).toBe('100.80.10.35')
  })

  it('remains backward-compatible when companionHosts and tailnetDialHost are omitted', () => {
    const parsed = PortalItem.parse({
      id: 'pi-harness',
      title: 'Pi Harness',
      url: 'https://host.example.ts.net:8449/',
      channel: 'tailnet',
    })

    expect(parsed.companionHosts).toBeUndefined()
    expect(parsed.tailnetDialHost).toBeUndefined()
  })

  it('rejects more than 8 companionHosts', () => {
    const res = PortalItem.safeParse({
      id: 'too-many',
      title: 'Too Many',
      url: 'https://app.example.internal',
      companionHosts: ['a.test', 'b.test', 'c.test', 'd.test', 'e.test', 'f.test', 'g.test', 'h.test', 'i.test'],
    })
    expect(res.success).toBe(false)
  })
})
