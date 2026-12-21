import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { mergeUniqueWorkspaces } from '../src/storage/host-history/common.ts'

const tempDirs: string[] = []

function makeTempDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tempDirs.push(dir)
  return fs.realpathSync(dir)
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

describe('mergeUniqueWorkspaces exact launch-directory preservation', () => {
  it('treats ~/work, ~/personal, ~/Desktop, and ~/my-projects as concrete launch directories instead of generic fallbacks', () => {
    const root = makeTempDir('lework-exact-launch-dirs-')
    const home = path.join(root, 'home', 'alice')
    const workDir = path.join(home, 'work')
    const personalDir = path.join(home, 'personal')
    const desktopDir = path.join(home, 'Desktop')
    const repoDir = path.join(workDir, 'service-a')
    fs.mkdirSync(repoDir, { recursive: true })
    fs.mkdirSync(personalDir, { recursive: true })
    fs.mkdirSync(desktopDir, { recursive: true })

    // Launching directly in ~/work or ~/personal keeps it primary ahead of incidental tool-call repos
    expect(mergeUniqueWorkspaces([workDir, repoDir], home)).toEqual([workDir, repoDir])
    expect(mergeUniqueWorkspaces([personalDir, repoDir], home)).toEqual([personalDir, repoDir])
    expect(mergeUniqueWorkspaces([desktopDir, repoDir], home)).toEqual([desktopDir, repoDir])

    // Only $HOME itself remains a fallback behind concrete directories
    expect(mergeUniqueWorkspaces([home, workDir], home)).toEqual([workDir])
    expect(mergeUniqueWorkspaces([home], home)).toEqual([home])
  })
})
