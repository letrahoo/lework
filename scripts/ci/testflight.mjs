import { execFileSync } from 'node:child_process'
import { appendFileSync, readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import { computeIosBuildVersion } from '../resolve-version.mjs'
import { changedFiles, git, iosChange } from './scope.mjs'

function api(path) {
  const route = 'repos/' + process.env.GITHUB_REPOSITORY + '/actions/' + path
  return JSON.parse(execFileSync('gh', ['api', route], { encoding: 'utf8', maxBuffer: 8 * 1024 * 1024 }))
}

export function publishedVersion(jobs) {
  const publish = jobs.find(job => job.name === 'Publish GitHub Release' && job.conclusion === 'success')
  if (!publish) return null
  const step = publish.steps.find(step => step.conclusion === 'success' && step.name.startsWith('Publish v'))
  const match = step?.name.match(/^Publish v(\d+\.\d+\.\d+) \((full|patch)\)$/)
  if (!match) throw new Error('Missing published version or scope')
  return { version: match[1], full: match[2] === 'full' }
}

// workflow_run.head_sha of the downstream workflow can be newer than the
// uploaded commit. Only the successful upload step records its real source.
export function uploadedSha(jobs) {
  for (const job of jobs) {
    for (const step of job.steps ?? []) {
      const sha = step.name.match(/^Upload TestFlight ([0-9a-f]{40})$/)?.[1]
      if (sha && step.conclusion === 'success') return sha
    }
  }
}

function lastUploaded() {
  const runs = api('workflows/testflight.yml/runs?event=workflow_run&status=success&per_page=20')
  for (const run of runs.workflow_runs) {
    const sha = uploadedSha(api('runs/' + run.id + '/jobs').jobs)
    if (sha) return sha
  }
}

function main() {
  const run = JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8')).workflow_run
  const published = publishedVersion(api('runs/' + run.id + '/jobs').jobs)
  if (!published) return console.log('No publication in this run.')
  const { version, full } = published
  if (git('rev-parse', 'HEAD').trim() !== run.head_sha ||
      git('rev-parse', 'v' + version + '^{commit}').trim() !== run.head_sha) {
    throw new Error('Release tag and verified SHA do not match')
  }
  if (!full) {
    try {
      const base = lastUploaded()
      if (base && !changedFiles(base).some(iosChange)) {
        return console.log('No iOS product changes since successful upload ' + base)
      }
    } catch (err) {
      console.warn('Upload history unavailable. Building iOS.', err.message)
    }
  }
  appendFileSync(process.env.GITHUB_OUTPUT, [
    'upload=true', 'version=' + version, 'build=' + computeIosBuildVersion(), '',
  ].join('\n'))
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) main()
