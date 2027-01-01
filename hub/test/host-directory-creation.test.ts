import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ErrorCode, HostDirBrowseResult } from '@lework/protocol'
import { browseHostDirectories, createHostDirectory } from '../src/storage/workspace-fs.ts'

describe('project picker directory creation', () => {
  let tmp: string
  let opts: { homeDir: string; workspaceRoots: string[]; projects: string[] }

  beforeEach(() => {
    tmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-project-picker-')))
    opts = { homeDir: path.join(tmp, 'home'), workspaceRoots: [path.join(tmp, 'work')], projects: [path.join(tmp, 'pinned')] }
    vi.stubEnv('HOME', opts.homeDir)
    vi.stubEnv('LEWORK_HOME', path.join(opts.homeDir, 'hub-data'))
    for (const dir of [opts.homeDir, ...opts.workspaceRoots, ...opts.projects]) fs.mkdirSync(dir)
  })

  afterEach(() => {
    vi.unstubAllEnvs()
    fs.rmSync(tmp, { recursive: true, force: true })
  })

  it('opens the new child under home, a visible home descendant, a configured root or a pinned project', () => {
    const personal = path.join(opts.homeDir, 'personal')
    fs.mkdirSync(personal)
    for (const parent of [opts.homeDir, personal, ...opts.workspaceRoots, ...opts.projects]) {
      expect(browseHostDirectories(parent, opts).canCreateDirectory).toBe(true)
      const view = createHostDirectory(parent, '示例 项目', opts)
      expect(view).toMatchObject({ path: path.join(parent, '示例 项目'), parentPath: parent, entries: [], canCreateDirectory: true })
      expect(view).toEqual(browseHostDirectories(view.path, opts))
    }
  })

  it('rejects duplicate files and folders, invalid child names and sensitive destinations without changing disk', () => {
    const parent = opts.homeDir
    fs.mkdirSync(path.join(parent, 'project'))
    fs.writeFileSync(path.join(parent, 'notes'), 'keep')
    for (const name of ['project', 'notes']) {
      expect(() => createHostDirectory(parent, name, opts)).toThrow(expect.objectContaining({ code: ErrorCode.Conflict }))
    }
    for (const name of [' ', '.', '..', '.hidden', '../other', 'nested/child', 'nested\\child', 'node_modules']) {
      expect(() => createHostDirectory(parent, name, opts)).toThrow(expect.objectContaining({ code: ErrorCode.InvalidParams }))
    }
    expect(() => createHostDirectory(parent, 'hub-data', opts)).toThrow(expect.objectContaining({ code: ErrorCode.PathNotAllowed }))
    expect(fs.readFileSync(path.join(parent, 'notes'), 'utf8')).toBe('keep')
    expect(fs.readdirSync(parent).sort()).toEqual(['notes', 'project'])
  })

  it('only advertises and accepts creation inside visible, non-root allowed locations after realpath', () => {
    const outside = path.join(tmp, 'home-other')
    const hidden = path.join(opts.homeDir, 'repo', '.git', 'objects')
    const alias = path.join(opts.homeDir, 'alias')
    fs.mkdirSync(outside)
    fs.mkdirSync(hidden, { recursive: true })
    fs.symlinkSync(outside, alias, 'dir')
    const root = path.parse(tmp).root
    opts.workspaceRoots.push(root) // a broad browse root must not grant global write access
    for (const parent of [outside, hidden, alias]) {
      expect(browseHostDirectories(parent, opts).canCreateDirectory).not.toBe(true)
      expect(() => createHostDirectory(parent, 'child', opts)).toThrow(expect.objectContaining({ code: ErrorCode.PathNotAllowed }))
    }
    // The invalid leaf guarantees this check never mutates the real filesystem root, even on regression.
    expect(() => createHostDirectory(root, '.', opts)).toThrow(expect.objectContaining({ code: ErrorCode.PathNotAllowed }))
    expect(fs.readdirSync(outside)).toEqual([])
    const legacyView = { path: opts.homeDir, homePath: opts.homeDir, entries: [] }
    expect(HostDirBrowseResult.parse(legacyView).canCreateDirectory).toBeUndefined()
  })

  it.skipIf(process.platform === 'win32' || process.getuid?.() === 0)('does not offer creation under a read-only parent', () => {
    const readOnly = path.join(opts.homeDir, 'read-only')
    fs.mkdirSync(readOnly, { mode: 0o555 })
    try {
      expect(browseHostDirectories(readOnly, opts).canCreateDirectory).not.toBe(true)
      expect(() => createHostDirectory(readOnly, 'child', opts)).toThrow(expect.objectContaining({ code: ErrorCode.PathNotAllowed }))
    } finally {
      fs.chmodSync(readOnly, 0o700)
    }
  })

  it('does not touch unrelated pinned projects when checking creation under home', () => {
    const remoteMount = path.join(tmp, 'unreachable-network-mount')
    const realpathSpy = vi.spyOn(fs, 'realpathSync')
    try {
      const view = browseHostDirectories(opts.homeDir, {
        homeDir: opts.homeDir,
        workspaceRoots: opts.workspaceRoots,
        projects: [...opts.projects, remoteMount],
      })
      expect(view.canCreateDirectory).toBe(true)
      const touchedPaths = realpathSpy.mock.calls.map(([p]) => String(p))
      expect(touchedPaths).not.toContain(remoteMount)
      expect(touchedPaths).not.toContain(opts.projects[0])
    } finally {
      realpathSpy.mockRestore()
    }
  })
})
