import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { SessionManager } from '../src/session-manager.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { resolveStableFileCreatedAt } from '../src/storage/host-history/common.ts'
import type { ClaudeLiveSessionMeta, TerminalBridge } from '../src/storage/terminal-bridge.ts'

describe('Session ordering stability (active createdAt & host updatedAt consistency)', () => {
  const tempDirs: string[] = []
  const prevLeworkHome = process.env.LEWORK_HOME

  function makeTempDir(prefix: string): string {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
    tempDirs.push(dir)
    return dir
  }

  afterEach(() => {
    if (prevLeworkHome === undefined) {
      delete process.env.LEWORK_HOME
    } else {
      process.env.LEWORK_HOME = prevLeworkHome
    }
    for (const dir of tempDirs.splice(0)) {
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('keeps running sessions ordered by createdAt in SessionManager.listSessions even when updatedAt advances', async () => {
    const fakeHome = makeTempDir('lework-order-home-')
    const ws = path.join(fakeHome, 'lework')
    fs.mkdirSync(ws, { recursive: true })
    process.env.LEWORK_HOME = path.join(fakeHome, '.lework')

    const inspector = new HostTaskInspector({ homeDir: fakeHome })
    const mgr = new SessionManager(
      [ws],
      [new DiagnosticEchoAdapter()],
      { onEvent: () => {}, onSessionUpdated: () => {} },
      undefined,
      inspector,
    )

    try {
      const oldest = await mgr.createSession({ engineId: 'mock', cwd: ws, title: '较早启动' })
      await new Promise(r => setTimeout(r, 15))
      const middle = await mgr.createSession({ engineId: 'mock', cwd: ws, title: '中间启动' })
      await new Promise(r => setTimeout(r, 15))
      const newest = await mgr.createSession({ engineId: 'mock', cwd: ws, title: '最新启动' })

      const sessionsMap = (mgr as unknown as {
        sessions: Map<string, { meta: { state: string; createdAt: number; updatedAt: number } }>
      }).sessions
      const base = Date.now()
      sessionsMap.get(oldest.id)!.meta.state = 'running'
      sessionsMap.get(oldest.id)!.meta.createdAt = base - 300_000
      sessionsMap.get(oldest.id)!.meta.updatedAt = base + 90_000 // freshest streaming write!

      sessionsMap.get(middle.id)!.meta.state = 'running'
      sessionsMap.get(middle.id)!.meta.createdAt = base - 105_000
      sessionsMap.get(middle.id)!.meta.updatedAt = base + 30_000

      sessionsMap.get(newest.id)!.meta.state = 'running'
      sessionsMap.get(newest.id)!.meta.createdAt = base - 102_000
      sessionsMap.get(newest.id)!.meta.updatedAt = base

      expect(mgr.listSessions().map(s => s.id)).toEqual([newest.id, middle.id, oldest.id])
    } finally {
      await mgr.closeAll()
    }
  })

  it('keeps Claude host session updatedAt consistent between discoverHostSessions and readHostSessionEvents', () => {
    const fakeHome = makeTempDir('lework-claude-order-')
    const projectDir = path.join(fakeHome, '.claude', 'projects', '-tmp-lework')
    fs.mkdirSync(projectDir, { recursive: true })
    const nativeId = '11111111-2222-3333-4444-555555555555'
    const jsonlPath = path.join(projectDir, `${nativeId}.jsonl`)
    const firstIso = '2026-12-08T06:00:00.000Z'
    fs.writeFileSync(
      jsonlPath,
      [
        JSON.stringify({
          type: 'user',
          uuid: 'u1',
          cwd: '/tmp/lework',
          timestamp: firstIso,
          message: { role: 'user', content: '检查列表排序稳定性' },
        }),
        JSON.stringify({
          type: 'assistant',
          uuid: 'a1',
          cwd: '/tmp/lework',
          timestamp: '2026-12-08T06:01:00.000Z',
          message: { role: 'assistant', content: [{ type: 'text', text: '已完成检查' }] },
        }),
      ].join('\n') + '\n',
    )

    const st = fs.statSync(jsonlPath)
    const runtimeUpdatedAt = Math.floor(st.mtimeMs) + 45_000
    const fakeRuntimeMap = new Map<string, ClaudeLiveSessionMeta>([
      [
        nativeId,
        {
          pid: 4242,
          sessionId: nativeId,
          cwd: '/tmp/lework',
          status: 'idle',
          updatedAt: runtimeUpdatedAt,
        },
      ],
    ])
    const fakeBridge = {
      readClaudeRuntimeMap: () => fakeRuntimeMap,
    } as unknown as TerminalBridge

    const inspector = new HostTaskInspector({ homeDir: fakeHome, terminalBridge: fakeBridge })
    const discovered = inspector.discoverHostSessions(true)
    const target = discovered.find(s => s.id === `host:claude:${nativeId}`)
    expect(target).toBeDefined()
    expect(target!.updatedAt).toBe(runtimeUpdatedAt)

    const loaded = inspector.readHostSessionEvents(`host:claude:${nativeId}`)
    expect(loaded).not.toBeNull()
    expect(loaded!.session.updatedAt).toBe(runtimeUpdatedAt)
  })

  it('resolves immutable createdAt when birthtimeMs is missing or reset after atomic rewrite', () => {
    const headerTs = Date.parse('2026-12-08T06:00:00.000Z')
    // Normal FS: birthtimeMs matches header within 5s -> keep sub-second birthtimeMs
    expect(resolveStableFileCreatedAt(headerTs + 420, headerTs + 60_000, headerTs)).toBe(headerTs + 420)
    // Linux tmpfs/overlayfs: birthtimeMs is 0 -> use immutable header timestamp
    expect(resolveStableFileCreatedAt(0, headerTs + 60_000, headerTs)).toBe(headerTs)
    // File atomically rewritten minutes later: birthtimeMs jumped far ahead of header -> use header
    expect(resolveStableFileCreatedAt(headerTs + 120_000, headerTs + 120_000, headerTs)).toBe(headerTs)
    // Synthetic fixture with no header timestamp -> keep birthtimeMs or fallback to mtimeMs
    expect(resolveStableFileCreatedAt(0, headerTs + 5_000, undefined)).toBe(headerTs + 5_000)
  })
})
