import { describe, expect, it } from 'vitest'
import {
  GitApplyWorktreeResult,
  GitChangedFileEntry,
  GitCommitResult,
  GitCreatePrResult,
  GitPushResult,
  GitStatusResult,
  Methods,
} from '../src/index.ts'

describe('Git workflow protocol schemas', () => {
  it('accepts backward-compatible and enriched GitStatusResult payloads', () => {
    const legacy = GitStatusResult.parse({
      path: '/repo',
      isGitRepo: true,
      branch: 'main',
      headSha: 'abc1234',
      totalAdditions: 3,
      totalDeletions: 1,
      files: [{ path: 'README.md', status: 'modified', additions: 3, deletions: 1 }],
    })
    expect(legacy.ahead).toBeUndefined()
    expect(legacy.ghAvailable).toBeUndefined()
    expect(legacy.files[0]?.staged).toBeUndefined()

    const enriched = GitStatusResult.parse({
      path: '/repo',
      isGitRepo: true,
      branch: 'feat/diff',
      headSha: 'abc1234',
      totalAdditions: 10,
      totalDeletions: 2,
      ahead: 2,
      behind: 0,
      hasUpstream: true,
      ghAvailable: true,
      files: [
        {
          path: 'hub/src/server.ts',
          status: 'modified',
          additions: 10,
          deletions: 2,
          staged: true,
          unstaged: false,
        },
      ],
    })
    expect(enriched.ahead).toBe(2)
    expect(enriched.hasUpstream).toBe(true)
    expect(enriched.ghAvailable).toBe(true)
    expect(enriched.files[0]?.staged).toBe(true)
    expect(enriched.files[0]?.unstaged).toBe(false)
    expect(GitChangedFileEntry.parse(enriched.files[0]).staged).toBe(true)
  })

  it('validates all 7 git workflow RPC params and results', () => {
    expect(Methods['git.stage'].params.parse({ path: '/repo', filePath: 'a.ts' }).filePath).toBe('a.ts')
    expect(Methods['git.stage'].params.parse({ path: '/repo', all: true }).all).toBe(true)
    expect(Methods['git.unstage'].params.parse({ path: '/repo', all: true }).all).toBe(true)
    expect(Methods['git.discard'].params.parse({ path: '/repo', filePath: 'a.ts' }).filePath).toBe('a.ts')
    expect(() => Methods['git.discard'].params.parse({ path: '/repo' })).toThrow()

    expect(
      Methods['git.commit'].params.parse({ path: '/repo', message: 'feat: commit', stageAll: true }).stageAll,
    ).toBe(true)
    expect(() => Methods['git.commit'].params.parse({ path: '/repo', message: '' })).toThrow()

    expect(Methods['git.push'].params.parse({ path: '/repo', setUpstream: true }).setUpstream).toBe(true)
    expect(
      Methods['git.createPr'].params.parse({
        path: '/repo',
        title: 'Add diff review',
        body: 'Summary',
        base: 'main',
        draft: true,
      }).draft,
    ).toBe(true)
    expect(
      Methods['git.applyWorktree'].params.parse({
        sessionId: 'sess_1',
        mode: 'squash',
      }).mode,
    ).toBe('squash')

    const status = {
      path: '/repo',
      isGitRepo: true,
      branch: 'main',
      totalAdditions: 0,
      totalDeletions: 0,
      files: [],
    }
    expect(GitCommitResult.parse({ commitSha: '1a2b3c4', summary: 'feat: commit', status }).commitSha).toBe('1a2b3c4')
    expect(GitPushResult.parse({ branch: 'main', output: 'Everything up-to-date' }).branch).toBe('main')
    expect(GitCreatePrResult.parse({ url: 'https://github.com/org/repo/pull/42', title: 'Add diff review' }).url).toContain('/pull/42')
    expect(
      GitApplyWorktreeResult.parse({
        ok: false,
        branch: 'lework/task',
        baseBranch: 'main',
        conflictFiles: ['src/app.ts'],
        message: '合并存在冲突，已自动中止',
      }).conflictFiles,
    ).toEqual(['src/app.ts'])
  })
})
