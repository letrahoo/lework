import { execFileSync } from 'node:child_process'
import { appendFileSync, readFileSync } from 'node:fs'
import { inferBump, resolveNext } from '../resolve-version.mjs'
import { changedFiles, git, milestone, plan, productChange, verifyJobs } from './scope.mjs'

const env = process.env
const event = JSON.parse(readFileSync(env.GITHUB_EVENT_PATH, 'utf8'))
const manual = env.GITHUB_EVENT_NAME === 'workflow_dispatch'

function output(values) {
  for (const [key, value] of Object.entries(values)) {
    appendFileSync(env.GITHUB_OUTPUT, key + '=' + value + '\n')
  }
}

function summary(message) {
  console.log(message)
  appendFileSync(env.GITHUB_STEP_SUMMARY, message + '\n')
}

// The main workflow contains both verification and publication. Ignore cancelled,
// failed and pending runs, including a push displaced by a later merge.
function previousMain() {
  const runs = execFileSync('gh', [
    'api', 'repos/{owner}/{repo}/actions/workflows/release.yml/runs?branch=main&event=push&status=success&per_page=10',
    '--jq', '.workflow_runs[].head_sha',
  ], { encoding: 'utf8' })
  return runs.trim().split('\n').find(sha => /^[0-9a-f]{40}$/.test(sha) && sha !== env.GITHUB_SHA)
}

function checks() {
  const pr = event.pull_request
  let files
  let reason = 'changed paths'
  if (manual || env.GITHUB_EVENT_NAME === 'schedule' || env.FORCE_FULL === 'true') {
    reason = 'manual, scheduled or milestone'
  } else if (pr?.labels.some(label => label.name === 'ci:full')) {
    reason = 'ci:full'
  } else {
    try {
      const next = resolveNext({})
      const base = pr ? pr.base.sha : env.VERIFIED_BASE
      const head = pr ? pr.head.sha : env.GITHUB_SHA
      if (!base || !head) throw new Error('No verified baseline')
      const messages = git('log', '--format=%B', base + '..' + head)
      if (milestone(next.latestTag, next.version) || inferBump([pr?.title, pr?.body, messages].join('\n')) !== 'patch') {
        reason = 'version boundary or breaking change'
      } else {
        files = changedFiles(base, head, Boolean(pr))
        reason = files.length ? files.length + ' paths from ' + base.slice(0, 10) : 'empty diff'
      }
    } catch (err) {
      console.warn('Cannot reliably scope changes. Running all checks.', err.message)
      reason = 'unavailable history'
    }
  }
  const predicted = plan(files)
  const selected = plan(files, env.CI_SHADOW === 'true')
  const enabled = flags => Object.keys(flags).filter(key => flags[key]).join(', ') || 'metadata only'
  summary('### CI scope — ' + reason + '\n\nPredicted — ' + enabled(predicted) + '\n\nRunning — ' + enabled(selected))
  output(selected)
}

function release() {
  const next = resolveNext({
    bump: manual ? env.BUMP : 'auto',
    explicitVersion: manual ? env.VERSION : '',
    force: manual,
  })
  const full = manual || milestone(next.latestTag, next.version)
  let verifiedBase = ''
  if (!full) {
    try {
      const previous = previousMain()
      if (previous) {
        git('merge-base', '--is-ancestor', previous, 'HEAD')
        verifiedBase = previous
      }
    } catch (err) {
      console.warn('No verified main baseline. Running full CI.', err.message)
    }
  }
  let publish = next.shouldRelease
  if (publish && !full) {
    // Use the entire unpublished interval, even when the last push was cancelled.
    // A git error here must stop publication rather than guess a release version.
    publish = changedFiles(next.latestTag).some(productChange)
    // Don't turn a previous [skip release] into a release on the next docs-only push.
    if (publish && verifiedBase) publish = changedFiles(verifiedBase).some(productChange)
  }
  summary('### ' + next.tag + ' — ' + (publish ? next.strategy : next.skipReason || 'no product changes'))
  output({
    should_release: publish,
    verified_base: verifiedBase,
    force_full: full,
    version: next.version,
    tag: next.tag,
    android_version_code: next.androidVersionCode,
    desktop_package_version: next.desktopPackageVersion,
  })
}

if (process.argv[2] === 'gate') verifyJobs(JSON.parse(env.RESULTS))
else if (process.argv[2] === 'release') release()
else checks()
