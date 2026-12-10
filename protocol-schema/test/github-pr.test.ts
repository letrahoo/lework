import { describe, expect, it } from 'vitest'
import {
  GitHubPrDetailResult,
  GitHubPrListResult,
  Methods,
} from '../src/index.ts'

describe('GitHub PR protocol schemas', () => {
  it('validates github.prList params and result', () => {
    expect(
      Methods['github.prList'].params.parse({
        path: '/repo/lework',
        state: 'open',
        limit: 20,
      }),
    ).toEqual({
      path: '/repo/lework',
      state: 'open',
      limit: 20,
    })

    const list = GitHubPrListResult.parse({
      available: true,
      isGitHubRepo: true,
      repoSlug: 'letrahoo/lework',
      currentBranch: 'feat/github-pr-integration',
      currentPrNumber: 104,
      prs: [
        {
          number: 104,
          title: 'feat: integrate GitHub PR review, diff & CI checks',
          state: 'open',
          isDraft: false,
          url: 'https://github.com/letrahoo/lework/pull/104',
          headRefName: 'feat/github-pr-integration',
          baseRefName: 'main',
          author: 'letrahoo',
          updatedAt: '2026-12-10T05:00:00Z',
          additions: 420,
          deletions: 35,
          changedFiles: 8,
          reviewDecision: 'review_required',
          mergeable: 'mergeable',
          checks: {
            total: 4,
            passed: 3,
            failed: 1,
            pending: 0,
            skipped: 0,
          },
          unresolvedThreadCount: 2,
        },
      ],
    })
    expect(list.currentPrNumber).toBe(104)
    expect(list.prs[0]?.checks.failed).toBe(1)
  })

  it('validates github.prDetail result with checks, reviews and inline threads', () => {
    const parsed = GitHubPrDetailResult.parse({
      repoSlug: 'letrahoo/lework',
      currentBranch: 'feat/github-pr-integration',
      pr: {
        summary: {
          number: 104,
          title: 'feat: integrate GitHub PR review, diff & CI checks',
          state: 'open',
          isDraft: false,
          url: 'https://github.com/letrahoo/lework/pull/104',
          headRefName: 'feat/github-pr-integration',
          baseRefName: 'main',
          author: 'letrahoo',
          updatedAt: '2026-12-10T05:00:00Z',
          additions: 120,
          deletions: 10,
          changedFiles: 3,
          reviewDecision: 'changes_requested',
          mergeable: 'mergeable',
          checks: { total: 2, passed: 1, failed: 1, pending: 0, skipped: 0 },
          unresolvedThreadCount: 1,
        },
        body: 'PR description',
        files: [{ path: 'hub/src/github/github-service.ts', additions: 100, deletions: 0, status: 'ADDED' }],
        checkRuns: [
          {
            name: 'Protocol, Hub & Go tsnet (Linux)',
            workflow: 'CI',
            status: 'completed',
            conclusion: 'failure',
            bucket: 'fail',
            link: 'https://github.com/letrahoo/lework/actions/runs/123456/job/789012',
            runId: '123456',
            jobId: '789012',
          },
        ],
        reviews: [
          {
            id: 'PRR_1',
            author: 'reviewer',
            state: 'CHANGES_REQUESTED',
            body: 'Please handle timeout',
            submittedAt: '2026-12-10T05:01:00Z',
          },
        ],
        reviewThreads: [
          {
            id: 'PRRT_1',
            path: 'hub/src/github/github-service.ts',
            line: 42,
            originalLine: 42,
            diffSide: 'RIGHT',
            isResolved: false,
            isOutdated: false,
            comments: [
              {
                id: 'PRRC_1',
                author: 'reviewer',
                body: 'Should guard null stdout here',
                createdAt: '2026-12-10T05:01:00Z',
              },
            ],
          },
        ],
        commits: [
          {
            oid: 'abc1234',
            messageHeadline: 'feat: initial github service',
            author: 'letrahoo',
            committedDate: '2026-12-10T04:59:00Z',
          },
        ],
        canMerge: true,
        viewerLogin: 'letrahoo',
      },
    })
    expect(parsed.pr?.reviewThreads[0]?.id).toBe('PRRT_1')
  })

  it('rejects invalid review and merge params', () => {
    expect(() =>
      Methods['github.prReviewSubmit'].params.parse({
        path: '/repo/lework',
        number: 0,
        event: 'approve',
      }),
    ).toThrow()

    expect(() =>
      Methods['github.prMerge'].params.parse({
        path: '/repo/lework',
        number: 12,
        method: 'fast-forward',
      }),
    ).toThrow()
  })
})
