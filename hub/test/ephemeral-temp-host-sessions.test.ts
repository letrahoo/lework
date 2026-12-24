import fs from 'node:fs'
import { createRequire } from 'node:module'
import os from 'node:os'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import zlib from 'node:zlib'
import { afterEach, describe, expect, it } from 'vitest'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import {
  isEphemeralOnlyWorkspaceList,
  isEphemeralTempWorkspacePath,
  mergeUniqueWorkspaces,
  mergeWorkspacesPreservingPrimary,
} from '../src/storage/host-history/common.ts'
import { clearDshScanCacheForTests } from '../src/storage/host-history/dsh-history.ts'

const nodeRequire = createRequire(import.meta.url)

const tempDirs: string[] = []

function makeTempDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tempDirs.push(dir)
  return fs.realpathSync(dir)
}

afterEach(() => {
  clearDshScanCacheForTests()
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

describe('ephemeral temp workspace path classification', () => {
  it('detects OS temp roots, nested subdirs, and deleted temp subdirs while sparing real paths and prefix lookalikes', () => {
    const fakeUserHome = '/Users/alice'
    expect(isEphemeralTempWorkspacePath('/tmp', fakeUserHome)).toBe(true)
    expect(isEphemeralTempWorkspacePath('/private/tmp', fakeUserHome)).toBe(true)
    expect(isEphemeralTempWorkspacePath('/private/tmp/lework-verify-deleted', fakeUserHome)).toBe(true)
    expect(
      isEphemeralTempWorkspacePath('/var/folders/5n/prm5cl9n66g722rkm4mgp4680000gn/T', fakeUserHome),
    ).toBe(true)
    expect(
      isEphemeralTempWorkspacePath(
        '/var/folders/5n/prm5cl9n66g722rkm4mgp4680000gn/T/lework-real-agy-verify-C6lsVn',
        fakeUserHome,
      ),
    ).toBe(true)

    // Prefix lookalikes and user home/project directories must never be classified as ephemeral
    expect(isEphemeralTempWorkspacePath('/tmp2/project', fakeUserHome)).toBe(false)
    expect(isEphemeralTempWorkspacePath('/Users/alice', fakeUserHome)).toBe(false)
    expect(isEphemeralTempWorkspacePath('/Users/alice/personal/lework', fakeUserHome)).toBe(false)

    // Ephemeral-only list check vs mixed list check
    expect(
      isEphemeralOnlyWorkspaceList(
        ['/var/folders/5n/abc/T', '/private/var/folders/5n/abc/T/deleted-run'],
        fakeUserHome,
      ),
    ).toBe(true)
    expect(
      isEphemeralOnlyWorkspaceList(
        ['/tmp', '/Users/alice/personal/lework'],
        fakeUserHome,
      ),
    ).toBe(false)
    expect(isEphemeralOnlyWorkspaceList([], fakeUserHome)).toBe(false)
  })

  it('deprioritizes ephemeral temp workspaces behind real project directories in merge helpers', () => {
    const root = makeTempDir('lework-ephemeral-merge-')
    const fakeHome = path.join(root, 'home')
    const realRepo = path.join(fakeHome, 'personal', 'lework')
    const fakeTmpRoot = path.join(root, 'tmp-root')
    const fakeTmpSub = path.join(fakeTmpRoot, 'scratch')
    fs.mkdirSync(realRepo, { recursive: true })
    fs.mkdirSync(fakeTmpSub, { recursive: true })

    expect(mergeUniqueWorkspaces([fakeTmpRoot, realRepo], fakeHome, [fakeTmpRoot])).toEqual([realRepo])
    expect(mergeUniqueWorkspaces([fakeTmpSub, fakeHome], fakeHome, [fakeTmpRoot])).toEqual([fakeHome])
    // Explicit single temp directory still resolves when no non-temp candidate exists
    expect(mergeUniqueWorkspaces([fakeTmpSub], fakeHome, [fakeTmpRoot])).toEqual([fakeTmpSub])

    expect(
      mergeWorkspacesPreservingPrimary(fakeTmpRoot, [realRepo], fakeHome, [fakeTmpRoot]),
    ).toEqual([realRepo])
  })

  it('does not treat sandboxed test home subdirectories as ephemeral under default temp roots', () => {
    const fakeHome = makeTempDir('lework-fake-home-')
    const fakeRepo = path.join(fakeHome, 'personal', 'demo')
    fs.mkdirSync(fakeRepo, { recursive: true })

    expect(isEphemeralTempWorkspacePath(fakeHome, fakeHome)).toBe(false)
    expect(isEphemeralTempWorkspacePath(fakeRepo, fakeHome)).toBe(false)
    expect(isEphemeralTempWorkspacePath(os.tmpdir(), fakeHome)).toBe(true)
  })
})

describe('HostTaskInspector ephemeral temp-dir filtering across all engines', () => {
  it('filters temp-dir and deleted-temp-dir sessions across AGY, Claude, Codex, DSH, and Pi without crowding out real sessions', () => {
    const root = makeTempDir('lework-host-ephemeral-e2e-')
    const fakeHome = path.join(root, 'home')
    const realRepo = path.join(fakeHome, 'personal', 'lework')
    const fakeTmpRoot = path.join(root, 'os-tmp')
    const existingTmpRun = path.join(fakeTmpRoot, 'run-active')
    const deletedTmpRun = path.join(fakeTmpRoot, 'lework-real-agy-verify-deleted')
    fs.mkdirSync(realRepo, { recursive: true })
    fs.mkdirSync(existingTmpRun, { recursive: true })

    const nowSec = Math.floor(Date.now() / 1000)

    // 1. AGY: 22 newer temp-dir sessions + 1 deleted-temp-dir session + 1 mixed-workspace session + 1 older real session
    const agyRoot = path.join(fakeHome, '.gemini', 'antigravity-cli')
    fs.mkdirSync(agyRoot, { recursive: true })
    const sqliteMod = nodeRequire('node:sqlite') as {
      DatabaseSync: new (loc: string) => {
        exec: (sql: string) => void
        prepare: (sql: string) => { run: (...args: unknown[]) => void }
        close: () => void
      }
    }
    const db = new sqliteMod.DatabaseSync(path.join(agyRoot, 'conversation_summaries.db'))
    db.exec(
      'CREATE TABLE conversation_summaries (conversation_id TEXT, title TEXT, workspace_uris TEXT, parent_conversation_id TEXT, nesting_depth INTEGER)',
    )
    const ins = db.prepare(
      'INSERT INTO conversation_summaries (conversation_id, title, workspace_uris, parent_conversation_id, nesting_depth) VALUES (?, ?, ?, ?, ?)',
    )

    const writeAgySession = (id: string, title: string, uris: string[], mtimeOffsetSec: number) => {
      const tp = path.join(agyRoot, 'brain', id, '.system_generated', 'logs', 'transcript.jsonl')
      fs.mkdirSync(path.dirname(tp), { recursive: true })
      fs.writeFileSync(
        tp,
        JSON.stringify({
          type: 'USER_INPUT',
          created_at: new Date((nowSec + mtimeOffsetSec) * 1000).toISOString(),
          content: `<USER_REQUEST>${title}</USER_REQUEST>`,
        }) + '\n',
      )
      fs.utimesSync(tp, nowSec + mtimeOffsetSec, nowSec + mtimeOffsetSec)
      ins.run(id, title, JSON.stringify(uris.map(u => pathToFileURL(u).href)), '', 0)
    }

    // 22 newer throwaway temp sessions should NOT crowd out the older real session
    for (let i = 0; i < 22; i++) {
      writeAgySession(`agy-tmp-${i}`, `Call MCP browser tools ${i}`, [fakeTmpRoot], 100 + i)
    }
    // Deleted temp subdirectory must NOT fall back to fakeHome
    writeAgySession('agy-tmp-deleted', 'Call browser tools deleted tmp', [deletedTmpRun], 200)
    // Mixed [temp, realRepo] session must be kept and anchored to realRepo
    writeAgySession('agy-mixed', 'Mixed repo session', [fakeTmpRoot, realRepo], -10)
    // Older real session must survive the 22 newer temp runs
    writeAgySession('agy-real', 'Real Lework task', [realRepo], -50)
    db.close()

    // 2. Claude Code: existing temp dir + deleted temp dir + real repo
    const claudeProj = path.join(fakeHome, '.claude', 'projects', '-demo')
    fs.mkdirSync(claudeProj, { recursive: true })
    const writeClaude = (id: string, cwd: string | undefined, prompt: string, offsetSec: number, projDir = claudeProj) => {
      fs.mkdirSync(projDir, { recursive: true })
      const fp = path.join(projDir, `${id}.jsonl`)
      fs.writeFileSync(
        fp,
        JSON.stringify({
          type: 'user',
          timestamp: new Date((nowSec + offsetSec) * 1000).toISOString(),
          ...(cwd ? { cwd } : {}),
          message: { role: 'user', content: prompt },
        }) + '\n',
      )
      fs.utimesSync(fp, nowSec + offsetSec, nowSec + offsetSec)
    }
    writeClaude('claude-tmp-1', existingTmpRun, 'Temp claude smoke', 10)
    writeClaude('claude-tmp-deleted', deletedTmpRun, 'Deleted temp claude smoke', 12)
    writeClaude(
      'claude-tmp-slug-only',
      undefined,
      'Slug-only temp claude smoke',
      14,
      path.join(fakeHome, '.claude', 'projects', `-${fakeTmpRoot.slice(1).replace(/[\\/]/g, '-')}-ephemeral`),
    )
    writeClaude('claude-real-1', realRepo, 'Real claude task', -20)

    // 3. Codex: temp dir + deleted temp dir + real repo
    const codexDay = path.join(fakeHome, '.codex', 'sessions', '2026', '12', '24')
    fs.mkdirSync(codexDay, { recursive: true })
    const writeCodex = (id: string, cwd: string) => {
      const fp = path.join(codexDay, `rollout-2026-12-24T06-00-00-${id}.jsonl`)
      fs.writeFileSync(
        fp,
        JSON.stringify({
          type: 'session_meta',
          timestamp: '2026-12-24T06:00:00.000Z',
          payload: { cwd },
        }) + '\n',
      )
    }
    writeCodex('11111111-1111-1111-1111-111111111111', existingTmpRun)
    writeCodex('22222222-2222-2222-2222-222222222222', deletedTmpRun)
    writeCodex('33333333-3333-3333-3333-333333333333', realRepo)

    // 4. DSH: temp dir + real repo
    const writeDsh = (id: string, cwd: string, title: string) => {
      const fp = path.join(fakeHome, '.dsh', 'sessions', '--demo--', id, 'session.v4.jsonl.zstd')
      fs.mkdirSync(path.dirname(fp), { recursive: true })
      const lines = [
        JSON.stringify({ type: 'session', id, cwd, createdAt: Date.now() }),
        JSON.stringify({ type: 'session/title', data: { title } }),
      ].join('\n')
      fs.writeFileSync(fp, zlib.zstdCompressSync(Buffer.from(lines, 'utf8')))
    }
    writeDsh('dsh-tmp-1', existingTmpRun, 'Temp DSH test')
    writeDsh('dsh-tmp-deleted', deletedTmpRun, 'Deleted temp DSH test')
    writeDsh('dsh-real-1', realRepo, 'Real DSH task')

    // 5. Pi: temp dir + real repo
    const piDir = path.join(fakeHome, '.pi', 'agent', 'sessions', '--demo--')
    fs.mkdirSync(piDir, { recursive: true })
    const writePi = (id: string, cwd: string, prompt: string) => {
      const fp = path.join(piDir, `2026-12-24_${id}.jsonl`)
      const lines = [
        JSON.stringify({ type: 'session', version: 3, id, timestamp: '2026-12-24T06:00:00Z', cwd }),
        JSON.stringify({
          type: 'message',
          id: 'm1',
          parentId: null,
          timestamp: '2026-12-24T06:00:01Z',
          message: { role: 'user', content: [{ type: 'text', text: prompt }] },
        }),
      ].join('\n')
      fs.writeFileSync(fp, lines + '\n')
    }
    writePi('pi-tmp-1', existingTmpRun, 'Temp Pi test')
    writePi('pi-tmp-deleted', deletedTmpRun, 'Deleted temp Pi test')
    writePi('pi-real-1', realRepo, 'Real Pi task')

    const inspector = new HostTaskInspector({
      homeDir: fakeHome,
      ephemeralTempRoots: [fakeTmpRoot],
    })
    const discovered = inspector.discoverHostSessions(true)
    const ids = discovered.map(s => s.id)

    expect(ids).toContain('host:agy:agy-real')
    expect(ids).toContain('host:agy:agy-mixed')
    expect(ids).toContain('host:claude:claude-real-1')
    expect(ids).toContain('host:codex:33333333-3333-3333-3333-333333333333')
    expect(ids).toContain('host:dsh:dsh-real-1')
    expect(ids).toContain('host:pi:pi-real-1')

    // None of the pure temp-dir or deleted-temp-dir sessions may appear
    expect(ids.some(id => id.includes('tmp'))).toBe(false)
    expect(ids).not.toContain('host:codex:11111111-1111-1111-1111-111111111111')
    expect(ids).not.toContain('host:codex:22222222-2222-2222-2222-222222222222')

    // Mixed AGY session must anchor on realRepo, never fakeTmpRoot
    const mixed = discovered.find(s => s.id === 'host:agy:agy-mixed')
    expect(mixed?.cwd).toBe(realRepo)
    expect(mixed?.workspaces).toEqual([realRepo])
  })
})
