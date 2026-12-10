import { describe, expect, it } from 'vitest'
import {
  HUB_PLUGINS_CAPABILITY,
  Methods,
  PortalItem,
  QuickActionSpec,
} from '../src/index.ts'

describe('hub.plugins.v1 protocol extensions', () => {
  it('remained backwards-compatible when plugin fields are omitted', () => {
    const legacyHello = Methods['hub.hello'].result.parse({
      protocolVersion: 1,
      hub: {
        id: 'hub_1',
        name: 'Work Devbox',
        role: 'master',
        platform: 'linux',
        version: '0.10.14',
      },
      capabilities: ['stream.seq-resume.v1'],
    })
    expect(legacyHello.brand).toBeUndefined()
    expect(legacyHello.viewerRole).toBeUndefined()

    const legacyPrompt = Methods['session.prompt'].params.parse({
      sessionId: 'sess_1',
      text: 'hello',
    })
    expect(legacyPrompt.grants).toBeUndefined()
  })

  it('validates Levi brand, viewerRole, grantSpecs, portals, quickActions, and per-turn grants', () => {
    expect(HUB_PLUGINS_CAPABILITY).toBe('hub.plugins.v1')

    const hello = Methods['hub.hello'].result.parse({
      protocolVersion: 1,
      hub: {
        id: 'hub_home',
        name: 'Mac mini',
        role: 'slave',
        platform: 'darwin',
        version: '0.10.14',
      },
      capabilities: [HUB_PLUGINS_CAPABILITY],
      brand: { title: 'Levi' },
      viewerRole: 'family_member',
    })
    expect(hello.brand?.title).toBe('Levi')
    expect(hello.viewerRole).toBe('family_member')

    const portal = PortalItem.parse({
      id: 'monee',
      title: 'Monee',
      url: 'https://monee.test.letra.xin',
      channel: 'customtab',
      requireBiometric: false,
      health: 'online',
      roles: ['owner', 'family_member'],
    })
    expect(portal.channel).toBe('customtab')

    const qa = QuickActionSpec.parse({
      id: 'levi.thoughts.capture',
      title: '随手记',
      submitLabel: '记入思考流',
      roles: ['owner', 'family_member'],
      fields: [
        {
          id: 'kind',
          label: '类型',
          kind: 'select',
          options: [{ value: 'thought', label: '想法' }],
        },
        {
          id: 'content',
          label: '内容',
          kind: 'textarea',
          required: true,
        },
      ],
    })
    expect(qa.fields).toHaveLength(2)

    const prompt = Methods['session.prompt'].params.parse({
      sessionId: 'sess_levi_1',
      text: '帮我算一下今年收益',
      grants: ['sandbox', 'notes'],
      grantSelections: { notes: ['note_2026_goals'] },
    })
    expect(prompt.grants).toEqual(['sandbox', 'notes'])
    expect(prompt.grantSelections?.notes).toEqual(['note_2026_goals'])

    const createNoWs = Methods['session.create'].params.parse({
      engineId: 'levi',
      cwd: '',
    })
    expect(createNoWs.cwd).toBe('')
  })
})
