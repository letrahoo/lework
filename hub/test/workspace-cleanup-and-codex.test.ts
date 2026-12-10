import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { resolveStoredWorkspaceRoots } from '../src/config.ts'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { scanCodexSessions } from '../src/storage/host-history/codex-history.ts'
import type { HostTranscriptEntry } from '../src/storage/host-history/common.ts'

describe('workspace hygiene & empty Codex rollout filtering', () => {
  let tmpDir: string

  beforeEach(() => {
    tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-ws-hygiene-')))
  })

  afterEach(() => {
    fs.rmSync(tmpDir, { recursive: true, force: true })
  })

  it('skips 0-byte and malformed empty Codex rollout files so they do not pollute home sessions or crowd out valid ones', () => {
    const fakeHome = path.join(tmpDir, 'home')
    const dayDir = path.join(fakeHome, '.codex', 'sessions', '2026', '04', '30')
    fs.mkdirSync(dayDir, { recursive: true })

    // Create 22 empty 0-byte rollout files with newer mtimes than a real session
    const now = Date.now() / 1000
    for (let i = 0; i < 22; i++) {
      const id = `019dda${String(i).padStart(2, '0')}-9d33-7142-ab29-4a3ccde405cb`
      const p = path.join(dayDir, `rollout-2026-04-30T02-00-${String(i).padStart(2, '0')}-${id}.jsonl`)
      fs.writeFileSync(p, '', 'utf8')
      fs.utimesSync(p, now + i, now + i)
    }

    // Create a corrupted whitespace/non-JSON rollout file
    const badPath = path.join(dayDir, 'rollout-2026-04-30T03-00-00-019ddaff-9d33-7142-ab29-4a3ccde405cb.jsonl')
    fs.writeFileSync(badPath, '   \nnot-valid-json\n', 'utf8')
    fs.utimesSync(badPath, now + 50, now + 50)

    // Create a valid Codex rollout file with an older mtime
    const projectDir = path.join(fakeHome, 'my-projects', 'lework')
    fs.mkdirSync(projectDir, { recursive: true })
    const validId = '019ddb99-57d2-7981-8d5c-8742a7b24eff'
    const validPath = path.join(dayDir, `rollout-2026-04-30T01-00-00-${validId}.jsonl`)
    fs.writeFileSync(
      validPath,
      JSON.stringify({
        type: 'session_meta',
        timestamp: '2026-04-30T01:00:00.000Z',
        payload: { cwd: projectDir },
      }) + '\n',
      'utf8',
    )
    fs.utimesSync(validPath, now - 100, now - 100)

    const out = new Map<string, HostTranscriptEntry>()
    scanCodexSessions(fakeHome, out)

    expect(out.size).toBe(1)
    const entry = out.get(`host:codex:${validId}`)
    expect(entry).toBeDefined()
    expect(entry?.meta.cwd).toBe(projectDir)
  })

  it('auto-migrates legacy [$HOME]-only workspaceRoots to discovered project container roots while preserving explicit configs', () => {
    const fakeHome = path.join(tmpDir, 'home-mig')
    const myProjects = path.join(fakeHome, 'my-projects')
    const developer = path.join(fakeHome, 'Developer')
    fs.mkdirSync(myProjects, { recursive: true })
    fs.mkdirSync(developer, { recursive: true })

    // Legacy [$HOME]-only config migrates cleanly to existing defaultRoots
    expect(
      resolveStoredWorkspaceRoots([fakeHome], {
        homeDir: fakeHome,
        defaultRoots: [myProjects, developer],
        fallbackRoot: path.join(fakeHome, 'Projects'),
      }),
    ).toEqual([myProjects, developer])

    // Legacy ["~"] also migrates
    expect(
      resolveStoredWorkspaceRoots(['~'], {
        homeDir: fakeHome,
        defaultRoots: [myProjects],
        fallbackRoot: path.join(fakeHome, 'Projects'),
      }),
    ).toEqual([myProjects])

    // If no defaultRoots exist yet, preserve legacy [$HOME] rather than inventing a missing folder
    expect(
      resolveStoredWorkspaceRoots([fakeHome], {
        homeDir: fakeHome,
        defaultRoots: [],
        fallbackRoot: path.join(fakeHome, 'Projects'),
      }),
    ).toEqual([fakeHome])

    // Custom non-home or mixed configs are preserved verbatim
    const custom = path.join(fakeHome, 'custom')
    expect(
      resolveStoredWorkspaceRoots([fakeHome, custom], {
        homeDir: fakeHome,
        defaultRoots: [myProjects],
        fallbackRoot: path.join(fakeHome, 'Projects'),
      }),
    ).toEqual([fakeHome, custom])

    // Explicit overrides always win
    expect(
      resolveStoredWorkspaceRoots([fakeHome], {
        homeDir: fakeHome,
        defaultRoots: [myProjects],
        fallbackRoot: path.join(fakeHome, 'Projects'),
        overrideRoots: [custom],
      }),
    ).toEqual([custom])
  })

  it('omits $HOME and expanded container parent roots from discoverWorkspaces while keeping empty roots and child projects', () => {
    const fakeHome = path.join(tmpDir, 'home-ws')
    const myProjects = path.join(fakeHome, 'my-projects')
    const emptyRoot = path.join(fakeHome, 'empty-workspace')
    const leworkRepo = path.join(myProjects, 'lework')
    const moneeRepo = path.join(myProjects, 'monee')
    fs.mkdirSync(path.join(leworkRepo, '.git'), { recursive: true })
    fs.mkdirSync(path.join(moneeRepo, '.git'), { recursive: true })
    fs.mkdirSync(emptyRoot, { recursive: true })

    const server = new HubServer({
      config: {
        hubId: 'hub_ws_clean',
        name: 'TestMini',
        role: 'slave',
        host: '127.0.0.1',
        port: 0,
        token: 'test-token-123456',
        workspaceRoots: [fakeHome, myProjects, emptyRoot],
        cpaEndpoint: 'http://127.0.0.1:8317',
      },
      adapters: [new DiagnosticEchoAdapter()],
      hostInspector: new HostTaskInspector({ homeDir: fakeHome }),
      configFilePath: null,
      browseHomeDir: fakeHome,
    })

    const workspaces = server.discoverWorkspaces()
    const paths = workspaces.map(w => w.path)

    expect(paths).toContain(leworkRepo)
    expect(paths).toContain(moneeRepo)
    expect(paths).toContain(emptyRoot)
    expect(paths).not.toContain(fakeHome)
    expect(paths).not.toContain(myProjects)
  })
})
