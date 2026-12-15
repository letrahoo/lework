import { execFileSync } from 'node:child_process'
import { parseSemver } from '../resolve-version.mjs'

const targets = ['hub', 'lint', 'jvm', 'android', 'ios', 'desktop']
const clients = ['lint', 'jvm', 'android', 'ios', 'desktop']

export function milestone(previous, next) {
  const a = parseSemver(previous)
  const b = parseSemver(next)
  return !a || !b || a.major !== b.major || a.minor !== b.minor
}

function docs(file) {
  return /^(?:[^/]+\.md$|LICENSE$|docs\/|assets\/architecture\/)/.test(file)
}

// Unknown files widen the plan. Never infer a target from a PR name or a UI subdirectory.
function affected(file) {
  if (docs(file)) return []
  if (/^hub\/(?:src\/(?:server\.ts|session-manager\.ts|auth\/|security\/)|test\/fixtures\/tls-it-hub\.ts)/.test(file)) return ['hub', 'jvm']
  if (/^hub\/(?:src|test|bin)\//.test(file) || file === 'scripts/deploy-master-slave.sh') return ['hub']
  if (file.startsWith('app/shared/src/commonMain/kotlin/dev/lework/protocol/')) return targets
  if (file.startsWith('app/shared/src/commonMain/')) return clients
  if (file.startsWith('app/shared/src/commonTest/')) return ['lint', 'jvm', 'android']
  if (file.startsWith('app/shared/src/jvmTest/')) return ['lint', 'jvm']
  if (/^app\/(?:desktopApp\/src|shared\/src\/jvmMain)\//.test(file)) return ['lint', 'jvm', 'desktop']
  if (/^app\/(?:androidApp\/src|shared\/src\/(?:androidMain|androidUnitTest))\//.test(file)) return ['lint', 'android']
  if (file.startsWith('app/shared/src/iosMain/')) return ['lint', 'ios']
  if (file.startsWith('app/iosApp/')) return ['ios']
  return targets
}

export function plan(files, force = false) {
  const selected = new Set(force || !files?.length ? targets : files.flatMap(affected))
  return Object.fromEntries(targets.map(name => [name, selected.has(name)]))
}

// Release eligibility is independent of validation. A workflow change runs full CI
// but does not itself warrant a patch containing identical application binaries.
export function productChange(file) {
  return !docs(file) && !/^(?:\.github\/|scripts\/ci\/|scripts\/update-changelog\.mjs$|(?:hub|protocol-schema)\/test\/|app\/(?:detekt-rules\/|config\/detekt\/|shared\/src\/(?:commonTest|jvmTest|androidUnitTest)\/|androidApp\/src\/(?:test|androidTest)\/)|tsnet-bridge\/.*_test\.go$)/.test(file)
}

export function iosChange(file) {
  if (!productChange(file)) return false
  if (/^(?:hub\/|app\/(?:desktopApp|androidApp)\/|scripts\/(?:deploy-master-slave\.sh|macos-sign-and-notarize\.sh|package-hub-bundle\.mjs|desktop-install\.sh|install-hub-runtime\.sh)$|pnpm-lock\.yaml$|pnpm-workspace\.yaml$|tsconfig\.base\.json$)/.test(file)) return false
  return affected(file).includes('ios')
}

export function git(...args) {
  return execFileSync('git', args, { encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 })
}

export function changedFiles(base, head = 'HEAD', pr = false) {
  if (!base || !head) throw new Error('Missing diff boundary')
  if (!pr) git('merge-base', '--is-ancestor', base, head)
  // Treat renames as delete + add so moving a file between targets tests both.
  return git('diff', '--no-renames', '--name-only', '-z', base + (pr ? '...' : '..') + head, '--')
    .split('\0').filter(Boolean)
}

export function verifyJobs(jobs) {
  if (jobs.changes.result !== 'success') throw new Error('CI scope detection failed')
  const flags = jobs.changes.outputs
  for (const [job, keys] of Object.entries({
    'hub-and-tsnet': ['hub'],
    'kmp-and-android': ['lint', 'jvm', 'android'],
    ios: ['ios'],
    desktop: ['desktop'],
  })) {
    if (keys.some(key => !['true', 'false'].includes(flags[key]))) throw new Error('Incomplete plan for ' + job)
    const expected = keys.some(key => flags[key] === 'true') ? 'success' : 'skipped'
    if (jobs[job]?.result !== expected) throw new Error(job + ' expected ' + expected + ', got ' + jobs[job]?.result)
  }
}
