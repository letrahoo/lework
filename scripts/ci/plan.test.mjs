import { strict as assert } from 'node:assert'
import { execFileSync } from 'node:child_process'
import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'

// Exercise the same CLI, git boundaries and GITHUB_OUTPUT contract as Actions.
// All commits, including a cross-platform rename, are confined to this fixture.
test('PR, cancellation, release and TestFlight end to end', t => {
  const cwd = mkdtempSync(join(tmpdir(), 'lework-scope-'))
  t.after(() => rmSync(cwd, { recursive: true, force: true }))
  const git = (...args) => execFileSync('git', args, { cwd, encoding: 'utf8' }).trim()
  const write = (file, data) => writeFileSync(join(cwd, file), data)
  const commit = title => {
    git('add', 'app', 'hub', 'package.json', 'docs')
    git('commit', '-qm', title)
    return git('rev-parse', 'HEAD')
  }
  for (const path of ['scripts/ci', 'app/shared/src/jvmMain', 'app/shared/src/iosMain', 'hub/src', 'docs']) {
    mkdirSync(join(cwd, path), { recursive: true })
  }
  for (const file of ['../resolve-version.mjs', 'scope.mjs', 'plan.mjs', 'testflight.mjs']) {
    copyFileSync(new URL(file, import.meta.url), join(cwd, 'scripts/ci', file))
  }
  git('init', '-q')
  git('config', 'user.email', 'ci@example.invalid')
  git('config', 'user.name', 'CI')
  git('config', 'commit.gpgSign', 'false')
  git('config', 'tag.gpgSign', 'false')
  write('package.json', '{"version":"0.11.0"}')
  write('app/shared/src/jvmMain/Original.kt', 'example')
  const initial = commit('base')
  const call = (mode, name, event, extra = {}) => {
    write('event', JSON.stringify(event))
    write('out', '')
    execFileSync(process.execPath, [mode === 'ios' ? 'scripts/ci/testflight.mjs' : 'scripts/ci/plan.mjs', mode], {
      cwd, env: {
        PATH: cwd + ':' + process.env.PATH, GITHUB_REPOSITORY: 'example/lework', GITHUB_EVENT_NAME: name,
        GITHUB_EVENT_PATH: 'event', GITHUB_OUTPUT: 'out', GITHUB_STEP_SUMMARY: 'summary', GITHUB_SHA: git('rev-parse', 'HEAD'),
        ...extra,
      },
    })
    return Object.fromEntries(readFileSync(join(cwd, 'out'), 'utf8').trim().split('\n').filter(Boolean).map(l => l.split('=')))
  }
  const pr = (base, labels = [], extra) => call('checks', 'pull_request', {
    pull_request: { base: { sha: base }, head: { sha: git('rev-parse', 'HEAD') }, labels },
  }, extra)
  const all = { hub: 'true', lint: 'true', jvm: 'true', android: 'true', ios: 'true', desktop: 'true' }
  assert.deepEqual(pr(initial), all)
  git('tag', 'v0.11.0')
  write('docs/a.md', 'docs')
  const docs = commit('docs only')
  const mockMain = sha => writeFileSync(join(cwd, 'gh'), '#!/bin/sh\necho ' + sha + '\n', { mode: 0o755 })
  mockMain(initial)
  assert.ok(Object.values(pr(initial)).every(v => v === 'false'))
  assert.equal(call('release', 'push', {}).should_release, 'false')
  assert.equal(call('release', 'workflow_dispatch', {}, { BUMP: 'minor' }).version, '0.12.0')
  assert.deepEqual(pr(initial, [{ name: 'ci:full' }]), all)
  assert.deepEqual(pr(initial, [], { CI_SHADOW: 'true' }), all)
  assert.deepEqual(call('checks', 'schedule', {}), all)
  write('hub/src/new.ts', 'example')
  const hub = commit('new engine')
  assert.equal(pr(docs).hub, 'true')
  assert.equal(pr(docs).ios, 'false')
  assert.equal(call('release', 'push', {}).should_release, 'true')
  git('mv', 'app/shared/src/jvmMain/Original.kt', 'app/shared/src/iosMain/line\nbreak.kt')
  const moved = commit('move file')
  assert.deepEqual(pr(hub), { ...all, hub: 'false', android: 'false' })
  mockMain(docs)
  const pending = call('release', 'push', {})
  assert.equal(pending.verified_base, docs)
  assert.deepEqual(call('checks', 'push', { before: hub }, { VERIFIED_BASE: pending.verified_base }), { ...all, android: 'false' })
  assert.deepEqual(call('checks', 'push', { before: hub }), all)
  git('tag', 'v0.11.1')
  const releaseJob = { name: 'Publish GitHub Release', conclusion: 'success',
    steps: [{ name: 'Publish v0.11.1 (patch)', conclusion: 'success' }] }
  const ios = (source, status) => {
    const previous = { steps: [{ name: 'Upload TestFlight ' + source, conclusion: status }] }
    write('gh', [
      '#!/bin/sh', 'case "$2" in',
      '  */runs/25/jobs) echo \'' + JSON.stringify({ jobs: [releaseJob] }) + '\' ;;',
      '  */runs/10/jobs) echo \'' + JSON.stringify({ jobs: [previous] }) + '\' ;;',
      '  *) echo \'{"workflow_runs":[{"id":10}]}\' ;;', 'esac',
    ].join('\n'))
    return call('ios', 'workflow_run', { workflow_run: { id: 25, head_sha: moved } })
  }
  assert.equal(ios(moved, 'success').upload, undefined)
  assert.equal(ios(moved, 'skipped').upload, 'true')
  assert.equal(ios(hub, 'success').upload, 'true')
  write('hub/src/new.ts', 'deliberately not published')
  const held = commit('change [skip release]')
  mockMain(moved)
  assert.equal(call('release', 'push', {}).should_release, 'false')
  mockMain(held)
  write('docs/note.md', 'documentation')
  commit('docs')
  assert.equal(call('release', 'push', {}).should_release, 'false')
  write('docs/x.md', 'milestone')
  commit('feat: milestone [minor]')
  assert.deepEqual(pr(moved), all)
  assert.equal(call('release', 'push', {}).force_full, 'true')
})

test('checksums require exactly six nonempty assets for the requested release', t => {
  const cwd = mkdtempSync(join(tmpdir(), 'lework-assets-'))
  t.after(() => rmSync(cwd, { recursive: true, force: true }))
  const verify = () => execFileSync('bash', [fileURLToPath(new URL('./release-assets.sh', import.meta.url)), 'v0.12.0'], {
    cwd, encoding: 'utf8', stdio: 'pipe',
  })
  const apk = join(cwd, 'lework-v0.12.0-android-release.apk')
  const debug = join(cwd, 'lework-v0.12.0-android-debug.apk')
  const dmg = join(cwd, 'Lework-v0.12.0-macos-arm64.dmg')
  for (const platform of ['darwin-arm64', 'darwin-x64', 'linux-arm64', 'linux-x64']) {
    writeFileSync(join(cwd, 'lework-hub-v0.12.0-' + platform + '.tar.gz'), platform)
  }
  writeFileSync(dmg, 'dmg')
  assert.throws(verify)
  writeFileSync(apk, '')
  assert.throws(verify)
  writeFileSync(apk, 'apk')
  assert.equal(verify().trim().split('\n').length, 6)
  writeFileSync(debug, 'debug')
  assert.throws(verify)
  rmSync(apk)
  assert.match(verify(), /android-debug.apk/)
  rmSync(dmg)
  writeFileSync(join(cwd, 'Lework-v0.11.0-macos-arm64.dmg'), 'wrong release')
  assert.throws(verify)
})
