import { describe, expect, it } from 'vitest'
import { Methods, SessionMeta } from '../src/index.ts'

describe('session.setWorkspace protocol schema', () => {
  it('accepts optional customCwd on SessionMeta', () => {
    const parsed = SessionMeta.parse({
      id: 'host:agy:123',
      engineId: 'agy',
      cwd: '/Users/dev/my-projects/lework',
      customCwd: '/Users/dev/my-projects/lework',
      workspaces: ['/Users/dev/my-projects/lework'],
      title: 'Test session',
      state: 'idle',
      createdAt: 1700000000000,
      updatedAt: 1700000000000,
      lastSeq: 0,
    })
    expect(parsed.customCwd).toBe('/Users/dev/my-projects/lework')
  })

  it('validates session.setWorkspace params (including empty string to restore) and result', () => {
    const moveParams = Methods['session.setWorkspace'].params.parse({
      sessionId: 'host:agy:123',
      cwd: '/Users/dev/letra',
    })
    expect(moveParams.cwd).toBe('/Users/dev/letra')

    const resetParams = Methods['session.setWorkspace'].params.parse({
      sessionId: 'host:agy:123',
      cwd: '',
    })
    expect(resetParams.cwd).toBe('')

    const result = Methods['session.setWorkspace'].result.parse({
      session: {
        id: 'host:agy:123',
        engineId: 'agy',
        cwd: '/Users/dev/letra',
        customCwd: '/Users/dev/letra',
        workspaces: ['/Users/dev/letra'],
        title: 'Test session',
        state: 'idle',
        createdAt: 1700000000000,
        updatedAt: 1700000000000,
        lastSeq: 0,
      },
      workspaces: [{ id: 'ws_1', name: 'letra', path: '/Users/dev/letra', pinned: true }],
    })
    expect(result.workspaces?.[0]?.pinned).toBe(true)
  })
})
