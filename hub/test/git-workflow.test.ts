import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { SessionManager } from '../src/session-manager.ts'
import {
  applySessionWorktreeToBase,
  commitWorkspaceChanges,
  createWorkspacePullRequest,
  discardWorkspaceFile,
  inspectWorkspaceGitStatus,
  pushWorkspaceBranch,
  resetGhAvailabilityCacheForTest,
  stageWorkspaceFiles,
  unstageWorkspaceFiles,
} from '../src/storage/workspace-fs.ts'

const GIT_TEST_ENV = {
  GIT_AUTHOR_NAME: 'Lework Test',
  GIT_AUTHOR_EMAIL: 'test@lework.dev',
  GIT_COMMITTER_NAME: 'Lework Test',
  GIT_COMMITTER_EMAIL: 'test@lework.dev',
}

function git(cwd: string, args: string[]): string {
  const res = spawnSync('git', args, {
    cwd,
    encoding: 'utf8',
    env: { ...process.env, ...GIT_TEST_ENV },
  })
  if (res.status !== 0) {
    throw new Error(`git ${args.join(' ')} failed: ${res.stderr || res.stdout}`)
  }
  return res.stdout.trim()
}

describe('Git workflow RPC helpers (stage, unstage, discard, commit, push, PR, worktree apply)', () => {
  let tmpRoot: string
  let repoDir: string
  let remoteDir: string
  let worktreesDir: string
  let dataDir: string
  const prevWorktreesEnv = process.env.LEWORK_WORKTREES_DIR
  const prevHomeEnv = process.env.LEWORK_HOME
  const prevPathEnv = process.env.PATH

  beforeEach(() => {
    tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-git-wf-'))
    repoDir = path.join(tmpRoot, 'repo')
    remoteDir = path.join(tmpRoot, 'remote.git')
    worktreesDir = path.join(tmpRoot, 'worktrees')
    dataDir = path.join(tmpRoot, 'lework-home')
    fs.mkdirSync(repoDir, { recursive: true })
    fs.mkdirSync(remoteDir, { recursive: true })

    git(remoteDir, ['init', '--bare'])
    git(repoDir, ['init', '-b', 'main'])
    git(repoDir, ['config', 'user.name', 'Lework Test'])
    git(repoDir, ['config', 'user.email', 'test@lework.dev'])
    fs.writeFileSync(path.join(repoDir, 'README.md'), '# Demo\nline2\n', 'utf8')
    fs.writeFileSync(path.join(repoDir, 'app.ts'), 'export const version = 1\n', 'utf8')
    git(repoDir, ['add', '.'])
    git(repoDir, ['commit', '-m', 'chore: init'])
    git(repoDir, ['remote', 'add', 'origin', remoteDir])
    git(repoDir, ['push', '-u', 'origin', 'main'])

    process.env.LEWORK_WORKTREES_DIR = worktreesDir
    process.env.LEWORK_HOME = dataDir
    resetGhAvailabilityCacheForTest()
  })

  afterEach(() => {
    if (prevWorktreesEnv === undefined) delete process.env.LEWORK_WORKTREES_DIR
    else process.env.LEWORK_WORKTREES_DIR = prevWorktreesEnv

    if (prevHomeEnv === undefined) delete process.env.LEWORK_HOME
    else process.env.LEWORK_HOME = prevHomeEnv

    process.env.PATH = prevPathEnv
    resetGhAvailabilityCacheForTest()
    fs.rmSync(tmpRoot, { recursive: true, force: true })
  })

  it('tracks staged/unstaged states, stages/unstages files, skips sensitive .env, and commits cleanly', () => {
    fs.writeFileSync(path.join(repoDir, 'app.ts'), 'export const version = 2\n', 'utf8')
    fs.writeFileSync(path.join(repoDir, 'new-file.ts'), 'export const added = true\n', 'utf8')
    fs.writeFileSync(path.join(repoDir, '.env'), 'SECRET=should_never_stage\n', 'utf8')

    // Initial status: both files unstaged, `.env` hidden, upstream synced (0 ahead)
    const initial = inspectWorkspaceGitStatus(repoDir, [tmpRoot])
    expect(initial.isGitRepo).toBe(true)
    expect(initial.hasUpstream).toBe(true)
    expect(initial.ahead).toBe(0)
    expect(initial.behind).toBe(0)
    expect(initial.files.map(f => f.path).sort()).toEqual(['app.ts', 'new-file.ts'])
    for (const f of initial.files) {
      expect(f.staged).toBe(false)
      expect(f.unstaged).toBe(true)
    }

    // Stage single file
    const afterStageOne = stageWorkspaceFiles(repoDir, [tmpRoot], { filePath: 'app.ts' })
    const appEntry = afterStageOne.status.files.find(f => f.path === 'app.ts')!
    const newEntry = afterStageOne.status.files.find(f => f.path === 'new-file.ts')!
    expect(appEntry.staged).toBe(true)
    expect(appEntry.unstaged).toBe(false)
    expect(newEntry.staged).toBe(false)
    expect(newEntry.unstaged).toBe(true)

    // Modify staged file again -> partially staged (`MM`: staged=true AND unstaged=true)
    fs.writeFileSync(path.join(repoDir, 'app.ts'), 'export const version = 3\n', 'utf8')
    const partial = inspectWorkspaceGitStatus(repoDir, [tmpRoot])
    const partialApp = partial.files.find(f => f.path === 'app.ts')!
    expect(partialApp.staged).toBe(true)
    expect(partialApp.unstaged).toBe(true)

    // Unstage single file
    const afterUnstageOne = unstageWorkspaceFiles(repoDir, [tmpRoot], { filePath: 'app.ts' })
    expect(afterUnstageOne.status.files.find(f => f.path === 'app.ts')?.staged).toBe(false)

    // Stage all must skip sensitive `.env`
    const afterStageAll = stageWorkspaceFiles(repoDir, [tmpRoot], { all: true })
    expect(afterStageAll.status.files.every(f => f.staged === true && f.unstaged === false)).toBe(true)
    const cachedNames = git(repoDir, ['diff', '--cached', '--name-only']).split('\n')
    expect(cachedNames).not.toContain('.env')
    expect(cachedNames.sort()).toEqual(['app.ts', 'new-file.ts'])

    // Unstage all
    const afterUnstageAll = unstageWorkspaceFiles(repoDir, [tmpRoot], { all: true })
    expect(afterUnstageAll.status.files.every(f => f.staged === false)).toBe(true)

    // Commit without staged files rejects cleanly
    expect(() =>
      commitWorkspaceChanges(repoDir, [tmpRoot], { message: 'feat: empty', stageAll: false }),
    ).toThrow(/没有已暂存/)

    // Commit with `stageAll: true` succeeds and increments `ahead` to 1
    const committed = commitWorkspaceChanges(repoDir, [tmpRoot], {
      message: 'feat: bump version to 3',
      stageAll: true,
    })
    expect(committed.commitSha).toMatch(/^[0-9a-f]{7,}$/)
    expect(committed.summary).toBe('feat: bump version to 3')
    expect(committed.status.files).toHaveLength(0)
    expect(committed.status.hasUpstream).toBe(true)
    expect(committed.status.ahead).toBe(1)

    // `.env` still must never have been committed
    const committedTree = git(repoDir, ['ls-tree', '-r', '--name-only', 'HEAD']).split('\n')
    expect(committedTree).not.toContain('.env')
  })

  it('discards modified tracked, newly staged, and untracked files while blocking path traversal and sensitive targets', () => {
    // 1. Modified tracked file
    fs.writeFileSync(path.join(repoDir, 'app.ts'), 'export const version = 999\n', 'utf8')
    const afterDiscardMod = discardWorkspaceFile(repoDir, [tmpRoot], 'app.ts')
    expect(fs.readFileSync(path.join(repoDir, 'app.ts'), 'utf8')).toBe('export const version = 1\n')
    expect(afterDiscardMod.status.files).toHaveLength(0)

    // 2. Untracked file
    fs.writeFileSync(path.join(repoDir, 'temp.txt'), 'throwaway\n', 'utf8')
    discardWorkspaceFile(repoDir, [tmpRoot], 'temp.txt')
    expect(fs.existsSync(path.join(repoDir, 'temp.txt'))).toBe(false)

    // 3. Newly added staged file (not in HEAD)
    fs.writeFileSync(path.join(repoDir, 'staged-new.ts'), 'export const x = 1\n', 'utf8')
    stageWorkspaceFiles(repoDir, [tmpRoot], { filePath: 'staged-new.ts' })
    const afterDiscardNew = discardWorkspaceFile(repoDir, [tmpRoot], 'staged-new.ts')
    expect(fs.existsSync(path.join(repoDir, 'staged-new.ts'))).toBe(false)
    expect(afterDiscardNew.status.files).toHaveLength(0)

    // 4. Security guards: path traversal, absolute path, `.git`, and sensitive `.env`
    fs.writeFileSync(path.join(repoDir, '.env'), 'TOP_SECRET=1\n', 'utf8')
    expect(() => discardWorkspaceFile(repoDir, [tmpRoot], '../outside.txt')).toThrow()
    expect(() => discardWorkspaceFile(repoDir, [tmpRoot], '/etc/passwd')).toThrow()
    expect(() => discardWorkspaceFile(repoDir, [tmpRoot], '.git/config')).toThrow()
    expect(() => discardWorkspaceFile(repoDir, [tmpRoot], '.env')).toThrow()
    expect(fs.existsSync(path.join(repoDir, '.env'))).toBe(true)
  })

  it('pushes branches with upstream setup and creates PR via gh CLI without shell interpolation', () => {
    // Create a local branch without upstream and commit
    git(repoDir, ['checkout', '-b', 'feat/diff-review'])
    fs.writeFileSync(path.join(repoDir, 'feature.ts'), 'export const ok = true\n', 'utf8')
    commitWorkspaceChanges(repoDir, [tmpRoot], { message: 'feat: diff review', stageAll: true })

    const beforePush = inspectWorkspaceGitStatus(repoDir, [tmpRoot])
    expect(beforePush.branch).toBe('feat/diff-review')
    expect(beforePush.hasUpstream).toBe(false)

    const pushRes = pushWorkspaceBranch(repoDir, [tmpRoot], { setUpstream: true })
    expect(pushRes.branch).toBe('feat/diff-review')

    const afterPush = inspectWorkspaceGitStatus(repoDir, [tmpRoot])
    expect(afterPush.hasUpstream).toBe(true)
    expect(afterPush.ahead).toBe(0)

    // Test missing gh -> ghAvailable === false and createPr throws cleanly
    const emptyBin = path.join(tmpRoot, 'empty-bin')
    fs.mkdirSync(emptyBin, { recursive: true })
    process.env.PATH = `${emptyBin}:${path.dirname(spawnSync('which', ['git'], { encoding: 'utf8' }).stdout.trim())}`
    resetGhAvailabilityCacheForTest()
    expect(inspectWorkspaceGitStatus(repoDir, [tmpRoot]).ghAvailable).toBe(false)
    expect(() =>
      createWorkspacePullRequest(repoDir, [tmpRoot], { title: 'Test PR' }),
    ).toThrow(/GitHub CLI/)

    // Test mock gh script -> ghAvailable === true and arguments are passed verbatim (no shell expansion)
    const mockBin = path.join(tmpRoot, 'mock-bin')
    fs.mkdirSync(mockBin, { recursive: true })
    const argvDump = path.join(tmpRoot, 'gh-argv.json')
    const mockGh = path.join(mockBin, 'gh')
    fs.writeFileSync(
      mockGh,
      `#!${process.execPath}
const fs = require('node:fs');
const args = process.argv.slice(2);
if (args[0] === 'auth' && args[1] === 'status') {
  console.log('Logged in to github.com');
  process.exit(0);
}
fs.writeFileSync(${JSON.stringify(argvDump)}, JSON.stringify(args), 'utf8');
console.log('https://github.com/lework/demo/pull/99');
`,
      { mode: 0o755 },
    )
    process.env.PATH = `${mockBin}:${prevPathEnv ?? ''}`
    resetGhAvailabilityCacheForTest()

    expect(inspectWorkspaceGitStatus(repoDir, [tmpRoot]).ghAvailable).toBe(true)
    const weirdTitle = 'feat: diff $(touch pwned) "quoted"'
    const prRes = createWorkspacePullRequest(repoDir, [tmpRoot], {
      title: weirdTitle,
      body: 'Body with `backticks` and $HOME',
      base: 'main',
      draft: true,
    })
    expect(prRes.url).toBe('https://github.com/lework/demo/pull/99')
    expect(prRes.title).toBe(weirdTitle)
    const capturedArgs = JSON.parse(fs.readFileSync(argvDump, 'utf8')) as string[]
    expect(capturedArgs).toEqual([
      'pr',
      'create',
      '--title',
      weirdTitle,
      '--body',
      'Body with `backticks` and $HOME',
      '--base',
      'main',
      '--draft',
    ])
    expect(fs.existsSync(path.join(repoDir, 'pwned'))).toBe(false)
  })

  it('merges/squashes session worktree safely and aborts cleanly on merge conflicts', async () => {
    const mgr = new SessionManager(
      [repoDir],
      [new DiagnosticEchoAdapter()],
      { onEvent: () => {}, onSessionUpdated: () => {} },
    )

    // Session 1: normal merge workflow + guards
    const sess1 = await mgr.createSession({
      engineId: 'mock',
      cwd: repoDir,
      useWorktree: true,
      worktreeBranch: 'wt-merge-clean',
    })
    const wt1 = sess1.worktree!

    // Guard 1: 0 commits ahead
    const noCommitsRes = mgr.applySessionWorktree(sess1.id, 'merge')
    expect(noCommitsRes.ok).toBe(false)
    expect(noCommitsRes.message).toMatch(/暂无领先/)

    // Guard 2: uncommitted changes inside worktree
    fs.writeFileSync(path.join(wt1.worktreePath, 'wt-file.ts'), 'export const wt = 1\n', 'utf8')
    const dirtyWtRes = mgr.applySessionWorktree(sess1.id, 'merge')
    expect(dirtyWtRes.ok).toBe(false)
    expect(dirtyWtRes.message).toMatch(/未提交改动/)

    // Commit in worktree
    commitWorkspaceChanges(wt1.worktreePath, [repoDir, worktreesDir], {
      message: 'feat: add wt-file',
      stageAll: true,
    })

    // Guard 3: base repo dirty -> refuses cleanly without modifying base repo
    fs.writeFileSync(path.join(repoDir, 'local-wip.txt'), 'wip\n', 'utf8')
    const dirtyBaseRes = mgr.applySessionWorktree(sess1.id, 'merge')
    expect(dirtyBaseRes.ok).toBe(false)
    expect(dirtyBaseRes.message).toMatch(/主仓库存在未提交/)
    fs.unlinkSync(path.join(repoDir, 'local-wip.txt'))

    // Clean merge succeeds!
    const mergedRes = mgr.applySessionWorktree(sess1.id, 'merge')
    expect(mergedRes.ok).toBe(true)
    expect(mergedRes.mergedCommitSha).toBeTruthy()
    expect(mergedRes.baseBranch).toBe('main')
    expect(fs.existsSync(path.join(repoDir, 'wt-file.ts'))).toBe(true)

    // Session 2: squash merge of 2 commits into 1 commit on main
    const sess2 = await mgr.createSession({
      engineId: 'mock',
      cwd: repoDir,
      useWorktree: true,
      worktreeBranch: 'wt-squash',
    })
    const wt2 = sess2.worktree!
    fs.writeFileSync(path.join(wt2.worktreePath, 'squash.ts'), 'export const s = 1\n', 'utf8')
    commitWorkspaceChanges(wt2.worktreePath, [repoDir, worktreesDir], { message: 'wip 1', stageAll: true })
    fs.writeFileSync(path.join(wt2.worktreePath, 'squash.ts'), 'export const s = 2\n', 'utf8')
    commitWorkspaceChanges(wt2.worktreePath, [repoDir, worktreesDir], { message: 'wip 2', stageAll: true })

    const beforeCount = Number.parseInt(git(repoDir, ['rev-list', '--count', 'HEAD']), 10)
    const squashRes = mgr.applySessionWorktree(sess2.id, 'squash')
    expect(squashRes.ok).toBe(true)
    const afterCount = Number.parseInt(git(repoDir, ['rev-list', '--count', 'HEAD']), 10)
    expect(afterCount).toBe(beforeCount + 1)
    expect(fs.readFileSync(path.join(repoDir, 'squash.ts'), 'utf8')).toContain('s = 2')

    // Session 3: merge conflict MUST auto-abort and leave base repo 100% clean
    const sess3 = await mgr.createSession({
      engineId: 'mock',
      cwd: repoDir,
      useWorktree: true,
      worktreeBranch: 'wt-conflict',
    })
    const wt3 = sess3.worktree!

    // Diverging edits on the same line of `app.ts`
    fs.writeFileSync(path.join(wt3.worktreePath, 'app.ts'), 'export const version = "from-worktree"\n', 'utf8')
    commitWorkspaceChanges(wt3.worktreePath, [repoDir, worktreesDir], {
      message: 'feat: worktree version',
      stageAll: true,
    })
    fs.writeFileSync(path.join(repoDir, 'app.ts'), 'export const version = "from-main"\n', 'utf8')
    commitWorkspaceChanges(repoDir, [repoDir], { message: 'feat: main version', stageAll: true })

    const conflictMerge = applySessionWorktreeToBase(wt3, [repoDir], 'merge')
    expect(conflictMerge.ok).toBe(false)
    expect(conflictMerge.conflictFiles).toContain('app.ts')
    expect(git(repoDir, ['status', '--porcelain=v1'])).toBe('')
    expect(fs.readFileSync(path.join(repoDir, 'app.ts'), 'utf8')).toBe('export const version = "from-main"\n')

    const conflictSquash = applySessionWorktreeToBase(wt3, [repoDir], 'squash')
    expect(conflictSquash.ok).toBe(false)
    expect(conflictSquash.conflictFiles).toContain('app.ts')
    expect(git(repoDir, ['status', '--porcelain=v1'])).toBe('')
    expect(fs.readFileSync(path.join(repoDir, 'app.ts'), 'utf8')).toBe('export const version = "from-main"\n')
  })
})
