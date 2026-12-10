import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import {
  GitHubService,
  extractActionsRunAndJob,
  filterUnifiedDiffByFile,
  normalizeCheckRuns,
  parseGitHubRemoteSlug,
  resetGitHubServiceCacheForTest,
  stripAnsiCodes,
  type CommandExecResult,
  type CommandRunner,
} from '../src/github/github-service.ts'

describe('GitHubService pure helpers', () => {
  it('parses GitHub remote URLs across ssh, https, and aliases while rejecting non-GitHub hosts', () => {
    expect(parseGitHubRemoteSlug('git@github.com:letrahoo/lework.git')).toBe('letrahoo/lework')
    expect(parseGitHubRemoteSlug('https://github.com/letrahoo/lework.git')).toBe('letrahoo/lework')
    expect(parseGitHubRemoteSlug('ssh://git@github.com/letrahoo/lework')).toBe('letrahoo/lework')
    expect(parseGitHubRemoteSlug('git@github-personal:letrahoo/lework.git')).toBe('letrahoo/lework')
    expect(parseGitHubRemoteSlug('git@gitlab.example.com:team/repo.git')).toBeNull()
    expect(parseGitHubRemoteSlug('https://code.byted.org/org/repo.git')).toBeNull()
  })

  it('extracts GitHub Actions runId and jobId from check links', () => {
    expect(
      extractActionsRunAndJob('https://github.com/letrahoo/lework/actions/runs/48475305876/job/148909342517'),
    ).toEqual({ runId: '48475305876', jobId: '148909342517' })
    expect(extractActionsRunAndJob('https://github.com/letrahoo/lework/actions/runs/999')).toEqual({
      runId: '999',
    })
    expect(extractActionsRunAndJob('https://vercel.com/deploy/123')).toEqual({})
  })

  it('normalizes CheckRun and StatusContext items, strips placeholder timestamps, and sorts failures first', () => {
    const { checkRuns, summary } = normalizeCheckRuns([
      {
        __typename: 'CheckRun',
        name: 'Build Android',
        workflowName: 'CI',
        status: 'COMPLETED',
        conclusion: 'SUCCESS',
        detailsUrl: 'https://github.com/o/r/actions/runs/100/job/200',
        startedAt: '2026-12-10T04:53:14Z',
        completedAt: '2026-12-10T05:00:14Z',
      },
      {
        __typename: 'CheckRun',
        name: 'iOS Link',
        workflowName: 'CI',
        status: 'IN_PROGRESS',
        conclusion: '',
        detailsUrl: 'https://github.com/o/r/actions/runs/100/job/201',
        startedAt: '2026-12-10T04:53:16Z',
        completedAt: '0001-01-01T00:00:00Z',
      },
      {
        __typename: 'CheckRun',
        name: 'Hub Tests',
        workflowName: 'CI',
        status: 'COMPLETED',
        conclusion: 'FAILURE',
        detailsUrl: 'https://github.com/o/r/actions/runs/100/job/202',
        startedAt: '2026-12-10T04:53:13Z',
        completedAt: '2026-12-10T04:55:16Z',
      },
      {
        __typename: 'StatusContext',
        context: 'codecov/patch',
        state: 'PENDING',
        targetUrl: 'https://codecov.io/gh/o/r',
      },
    ])

    expect(summary).toEqual({ total: 4, passed: 1, failed: 1, pending: 2, skipped: 0 })
    expect(checkRuns[0]?.name).toBe('Hub Tests')
    expect(checkRuns[0]?.bucket).toBe('fail')
    expect(checkRuns[0]?.runId).toBe('100')
    expect(checkRuns[0]?.jobId).toBe('202')
    const iosCheck = checkRuns.find(c => c.name === 'iOS Link')
    expect(iosCheck?.completedAt).toBeUndefined()
  })

  it('filters multi-file unified diffs to a single requested file and strips ANSI codes', () => {
    const raw = [
      'diff --git a/src/a.ts b/src/a.ts',
      '--- a/src/a.ts',
      '+++ b/src/a.ts',
      '@@ -1 +1 @@',
      '-oldA',
      '+newA',
      'diff --git a/src/b.ts b/src/b.ts',
      '--- a/src/b.ts',
      '+++ b/src/b.ts',
      '@@ -1 +1 @@',
      '-oldB',
      '+newB',
    ].join('\n')

    const filtered = filterUnifiedDiffByFile(raw, 'src/b.ts')
    expect(filtered).toContain('diff --git a/src/b.ts b/src/b.ts')
    expect(filtered).toContain('+newB')
    expect(filtered).not.toContain('src/a.ts')

    expect(stripAnsiCodes('\u001B[31mFAIL\u001B[0m test\r\nline2')).toBe('FAIL test\nline2')
  })
})

describe('GitHubService RPC operations', () => {
  let tmpDir: string

  beforeEach(() => {
    resetGitHubServiceCacheForTest()
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-gh-test-'))
  })

  afterEach(() => {
    resetGitHubServiceCacheForTest()
    fs.rmSync(tmpDir, { recursive: true, force: true })
  })

  function createMockRunner(
    handler: (bin: string, args: string[], stdin?: string) => CommandExecResult,
  ): { runner: CommandRunner; calls: Array<{ bin: string; args: string[]; stdin?: string }> } {
    const calls: Array<{ bin: string; args: string[]; stdin?: string }> = []
    const runner: CommandRunner = async (bin, args, opts) => {
      calls.push({ bin, args, stdin: opts.stdin })
      return handler(bin, args, opts.stdin)
    }
    return { runner, calls }
  }

  it('returns unavailable cleanly for non-GitHub remotes without invoking gh', async () => {
    const { runner, calls } = createMockRunner((bin, args) => {
      if (bin === 'git' && args[0] === 'rev-parse') return { status: 0, stdout: `${tmpDir}\n`, stderr: '' }
      if (bin === 'git' && args[0] === 'branch') return { status: 0, stdout: 'main\n', stderr: '' }
      if (bin === 'git' && args[0] === 'remote') {
        return { status: 0, stdout: 'origin\thttps://code.byted.org/team/app.git (fetch)\n', stderr: '' }
      }
      return { status: 1, stdout: '', stderr: 'unexpected' }
    })

    const svc = new GitHubService({ runner, findGh: () => '/opt/homebrew/bin/gh' })
    const res = await svc.listPullRequests(tmpDir, [tmpDir])
    expect(res.available).toBe(false)
    expect(res.isGitHubRepo).toBe(false)
    expect(calls.some(c => c.bin.includes('gh'))).toBe(false)
  })

  it('lists PRs and identifies currentBranch PR number', async () => {
    const { runner } = createMockRunner((bin, args) => {
      if (bin === 'git' && args[0] === 'rev-parse') return { status: 0, stdout: `${tmpDir}\n`, stderr: '' }
      if (bin === 'git' && args[0] === 'branch') return { status: 0, stdout: 'feat/github-pr\n', stderr: '' }
      if (bin === 'git' && args[0] === 'remote') {
        return { status: 0, stdout: 'origin\tgit@github.com:letrahoo/lework.git (fetch)\n', stderr: '' }
      }
      if (args[0] === 'auth') return { status: 0, stdout: 'Logged in', stderr: '' }
      if (args[0] === 'pr' && args[1] === 'list') {
        return {
          status: 0,
          stderr: '',
          stdout: JSON.stringify([
            {
              number: 105,
              title: 'feat: github pr integration',
              state: 'OPEN',
              isDraft: false,
              url: 'https://github.com/letrahoo/lework/pull/105',
              headRefName: 'feat/github-pr',
              baseRefName: 'main',
              author: { login: 'letrahoo' },
              updatedAt: '2026-12-10T05:00:00Z',
              additions: 300,
              deletions: 20,
              changedFiles: 5,
              reviewDecision: 'APPROVED',
              mergeable: 'MERGEABLE',
              statusCheckRollup: [
                {
                  __typename: 'CheckRun',
                  name: 'CI',
                  status: 'COMPLETED',
                  conclusion: 'SUCCESS',
                },
              ],
            },
          ]),
        }
      }
      return { status: 1, stdout: '', stderr: 'unexpected' }
    })

    const svc = new GitHubService({ runner, findGh: () => '/usr/bin/gh' })
    const list = await svc.listPullRequests(tmpDir, [tmpDir])
    expect(list.available).toBe(true)
    expect(list.repoSlug).toBe('letrahoo/lework')
    expect(list.currentPrNumber).toBe(105)
    expect(list.prs).toHaveLength(1)
    expect(list.prs[0]?.reviewDecision).toBe('approved')
    expect(list.prs[0]?.checks.passed).toBe(1)
  })

  it('loads PR detail with GraphQL review threads and handles mutations safely', async () => {
    const { runner, calls } = createMockRunner((bin, args) => {
      if (bin === 'git' && args[0] === 'rev-parse') return { status: 0, stdout: `${tmpDir}\n`, stderr: '' }
      if (bin === 'git' && args[0] === 'branch') return { status: 0, stdout: 'feat/github-pr\n', stderr: '' }
      if (bin === 'git' && args[0] === 'remote') {
        return { status: 0, stdout: 'origin\thttps://github.com/letrahoo/lework.git (fetch)\n', stderr: '' }
      }
      if (args[0] === 'auth') return { status: 0, stdout: 'ok', stderr: '' }
      if (args[0] === 'pr' && args[1] === 'view') {
        return {
          status: 0,
          stderr: '',
          stdout: JSON.stringify({
            number: 105,
            title: 'feat: github pr integration',
            body: 'Body text',
            state: 'OPEN',
            isDraft: false,
            url: 'https://github.com/letrahoo/lework/pull/105',
            headRefName: 'feat/github-pr',
            baseRefName: 'main',
            author: { login: 'letrahoo' },
            updatedAt: '2026-12-10T05:00:00Z',
            additions: 120,
            deletions: 10,
            changedFiles: 2,
            reviewDecision: 'CHANGES_REQUESTED',
            mergeable: 'MERGEABLE',
            mergeStateStatus: 'BLOCKED',
            statusCheckRollup: [
              {
                __typename: 'CheckRun',
                name: 'Hub Tests',
                workflowName: 'CI',
                status: 'COMPLETED',
                conclusion: 'FAILURE',
                detailsUrl: 'https://github.com/letrahoo/lework/actions/runs/555/job/666',
              },
            ],
            files: [{ path: 'hub/src/a.ts', additions: 120, deletions: 10, changeType: 'MODIFIED' }],
            commits: [{ oid: '1234567890abcdef', messageHeadline: 'init', authors: [{ login: 'letrahoo' }], committedDate: '2026-12-10T04:00:00Z' }],
            reviews: [{ id: 'R1', author: { login: 'alice' }, state: 'CHANGES_REQUESTED', body: 'Fix edge case', submittedAt: '2026-12-10T04:30:00Z' }],
          }),
        }
      }
      if (args[0] === 'api' && args[1] === 'graphql') {
        const q = args.find(a => a.startsWith('query=')) ?? ''
        if (q.includes('reviewThreads')) {
          return {
            status: 0,
            stderr: '',
            stdout: JSON.stringify({
              data: {
                viewer: { login: 'letrahoo' },
                repository: {
                  pullRequest: {
                    reviewThreads: {
                      nodes: [
                        {
                          id: 'PRRT_abc123',
                          path: 'hub/src/a.ts',
                          line: 18,
                          originalLine: 18,
                          diffSide: 'RIGHT',
                          isResolved: false,
                          isOutdated: false,
                          comments: {
                            nodes: [
                              {
                                id: 'PRRC_1',
                                author: { login: 'alice' },
                                body: 'Please guard empty input',
                                createdAt: '2026-12-10T04:30:00Z',
                              },
                            ],
                          },
                        },
                      ],
                    },
                  },
                },
              },
            }),
          }
        }
        return {
          status: 0,
          stderr: '',
          stdout: JSON.stringify({
            data: { addPullRequestReviewThreadReply: { comment: { id: 'PRRC_2', url: 'https://github.com/x' } } },
          }),
        }
      }
      if (args[0] === 'api' && args[1] === '--method') {
        return { status: 0, stdout: '{}', stderr: '' }
      }
      if (args[0] === 'api' && args[1]?.includes('/actions/jobs/')) {
        if (args.includes('--allow-escape-sequences')) {
          return { status: 0, stdout: '\u001B[31mAssertionError: expected 1 to be 2\u001B[0m\n', stderr: '' }
        }
        return {
          status: 0,
          stdout: 'the response contains terminal escape sequences; pass --allow-escape-sequences to output it anyway\n',
          stderr: '',
        }
      }
      if (args[0] === 'run' && args[1] === 'view') {
        return { status: 0, stdout: '\u001B[31mAssertionError: expected 1 to be 2\u001B[0m\n', stderr: '' }
      }
      if (args[0] === 'run' && args[1] === 'rerun') {
        return { status: 0, stdout: '', stderr: '' }
      }
      if (args[0] === 'pr' && args[1] === 'merge') {
        return { status: 0, stdout: '', stderr: '' }
      }
      return { status: 1, stdout: '', stderr: `unexpected ${bin} ${args.join(' ')}` }
    })

    const svc = new GitHubService({ runner, findGh: () => '/usr/bin/gh' })

    const detail = await svc.getPullRequestDetail(tmpDir, [tmpDir], { number: 105 })
    expect(detail.pr?.summary.unresolvedThreadCount).toBe(1)
    expect(detail.pr?.reviewThreads[0]?.path).toBe('hub/src/a.ts')
    expect(detail.pr?.viewerLogin).toBe('letrahoo')
    expect(detail.pr?.commits[0]?.oid).toBe('1234567')

    const logRes = await svc.getCheckRunLog(tmpDir, [tmpDir], { runId: '555', jobId: '666' })
    expect(logRes.log).toBe('AssertionError: expected 1 to be 2')

    const rerunRes = await svc.rerunFailedJobs(tmpDir, [tmpDir], { runId: '555' })
    expect(rerunRes.ok).toBe(true)

    // Ensure @mentions in reply body use -f (not -F) so gh never interprets @file
    const replyRes = await svc.replyToReviewThread(tmpDir, [tmpDir], {
      threadId: 'PRRT_abc123',
      body: '@alice fixed in latest commit',
    })
    expect(replyRes.ok).toBe(true)
    const replyCall = calls.find(c => c.args.some(a => a.includes('@alice fixed')))
    expect(replyCall?.args).toContain('-f')
    expect(replyCall?.args).not.toContain('-F')

    const resolveRes = await svc.setReviewThreadResolved(tmpDir, [tmpDir], {
      threadId: 'PRRT_abc123',
      resolved: true,
    })
    expect(resolveRes.ok).toBe(true)

    const inlineReview = await svc.submitPullRequestReview(tmpDir, [tmpDir], {
      number: 105,
      event: 'comment',
      body: 'Looks mostly good',
      comments: [{ path: 'hub/src/a.ts', line: 18, side: 'RIGHT', body: 'Nice fix' }],
    })
    expect(inlineReview.ok).toBe(true)
    const postReviewCall = calls.find(c => c.args.includes('repos/letrahoo/lework/pulls/105/reviews'))
    expect(postReviewCall?.stdin).toContain('"event":"COMMENT"')

    const mergeRes = await svc.mergePullRequest(tmpDir, [tmpDir], {
      number: 105,
      method: 'squash',
      deleteBranch: true,
    })
    expect(mergeRes.ok).toBe(true)
    const mergeCall = calls.find(c => c.args[0] === 'pr' && c.args[1] === 'merge')
    expect(mergeCall?.args).toEqual(['pr', 'merge', '105', '--squash', '--delete-branch'])
  })
})
