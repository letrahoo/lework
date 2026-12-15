import assert from 'node:assert/strict'
import { test } from 'node:test'
import { inferBump } from '../resolve-version.mjs'
import { iosChange, milestone, plan, productChange, verifyJobs } from './scope.mjs'
import { publishedVersion, uploadedSha } from './testflight.mjs'

const enabled = files => Object.entries(plan(files)).filter(([, value]) => value).map(([target]) => target)
const full = ['hub', 'lint', 'jvm', 'android', 'ios', 'desktop']
const source = 'app/shared/src/'
const common = source + 'commonMain/kotlin/dev/lework/'

for (const [file, expected] of [
  ['docs/overview.png', []],
  ['CHANGELOG.zh-CN.md', []],
  ['hub/src/engines/codex-adapter.ts', ['hub']],
  ['hub/src/security/tls.ts', ['hub', 'jvm']],
  ['hub/src/server.ts', ['hub', 'jvm']],
  ['hub/test/fixtures/tls-it-hub.ts', ['hub', 'jvm']],
  ['app/iosApp/iosApp/NativeBridges.swift', ['ios']],
  [source + 'iosMain/Platform.kt', ['lint', 'ios']],
  [source + 'androidMain/Platform.kt', ['lint', 'android']],
  ['app/androidApp/src/main/AndroidManifest.xml', ['lint', 'android']],
  ['app/desktopApp/src/native/bridge.m', ['lint', 'jvm', 'desktop']],
  [source + 'jvmMain/Platform.kt', ['lint', 'jvm', 'desktop']],
  [source + 'jvmTest/Test.kt', ['lint', 'jvm']],
  [source + 'commonTest/Test.kt', ['lint', 'jvm', 'android']],
  [common + 'ui/desktop/DesktopSidebar.kt', full.slice(1)],
  [common + 'protocol/ProtocolModels.kt', full],
  ['protocol-schema/schema/protocol.schema.json', full],
  ['tsnet-bridge/go.sum', full],
  ['scripts/build-tsnet.sh', full],
  ['app/gradle.properties', full],
  ['pnpm-lock.yaml', full],
  ['.github/workflows/ci.yml', full],
  ['unknown/file.md', full],
]) test('scope ' + file, () => assert.deepEqual(enabled([file]), expected))

test('union, fallback and explicit override', () => {
  assert.deepEqual(enabled(['LICENSE', 'hub/test/test.ts', source + 'iosMain/X.kt']), ['hub', 'lint', 'ios'])
  assert.deepEqual(enabled([]), full)
  assert.deepEqual(enabled(undefined), full)
  assert.deepEqual(plan(['README.md'], true), plan([]))
})

test('version boundaries and existing release signals', () => {
  assert.equal(milestone('v0.11.3', '0.11.4'), false)
  for (const next of ['0.12.0', '1.0.0', 'invalid']) assert.equal(milestone('v0.11.3', next), true)
  assert.equal(milestone('', '0.1.0'), true)
  for (const msg of ['[major]', 'feat(api)!: update', 'fix!: update', 'fix\nBREAKING CHANGE: v2']) {
    assert.equal(inferBump(msg), 'major')
  }
  assert.equal(inferBump('feat: a [minor]'), 'minor')
  assert.equal(inferBump('feat: normal'), 'patch')
})

test('test, automation and documentation changes do not ship a patch', () => {
  for (const file of ['docs/plan.md', '.github/actions/tsnet/action.yml', 'scripts/ci/plan.mjs', 'hub/test/file.ts',
    'protocol-schema/test/x.ts', source + 'jvmTest/Example.kt', 'tsnet-bridge/internal/mesh/mesh_test.go']) {
    assert.equal(productChange(file), false, file)
    assert.equal(iosChange(file), false, file)
  }
  for (const file of ['hub/src/server.ts', source + 'jvmMain/A.kt', source + 'androidMain/X.kt']) {
    assert.equal(productChange(file), true, file)
    assert.equal(iosChange(file), false, file)
  }
  for (const file of [common + 'ui/App.kt', 'app/iosApp/project.yml', 'protocol-schema/src/index.ts',
    'scripts/ios-install.sh', 'app/gradle/libs.versions.toml', 'tsnet-bridge/ios/bridge.go', 'new-module/file']) {
    assert.equal(iosChange(file), true, file)
  }
})

test('gate accepts only explicitly skipped jobs and complete successful checks', () => {
  const jobs = {
    changes: { result: 'success', outputs: { hub: 'true', jvm: 'true', lint: 'false', android: 'false', ios: 'false', desktop: 'false' } },
    'hub-and-tsnet': { result: 'success' }, 'kmp-and-android': { result: 'success' },
    ios: { result: 'skipped' }, desktop: { result: 'skipped' },
  }
  verifyJobs(jobs)
  for (const result of ['cancelled', 'skipped', 'failure']) {
    for (const name of ['changes', 'kmp-and-android', 'hub-and-tsnet']) {
      assert.throws(() => verifyJobs({ ...jobs, [name]: { ...jobs[name], result } }))
    }
  }
  assert.throws(() => verifyJobs({ ...jobs, ios: { result: 'failure' } }))
  delete jobs.changes.outputs.ios
  assert.throws(() => verifyJobs(jobs))
})

test('TestFlight follows the actual publication and only a completed upload advances the baseline', () => {
  const publish = { name: 'Publish GitHub Release', conclusion: 'success', steps: [{ name: 'Publish v0.12.0 (full)', conclusion: 'success' }] }
  assert.deepEqual(publishedVersion([publish]), { version: '0.12.0', full: true })
  assert.equal(publishedVersion([{ ...publish, conclusion: 'skipped' }]), null)
  assert.throws(() => publishedVersion([{ ...publish, steps: [] }]))
  const sha = 'a'.repeat(40)
  const uploaded = conclusion => uploadedSha([{ steps: [{ name: 'Upload TestFlight ' + sha, conclusion }] }])
  assert.equal(uploaded('success'), sha)
  for (const status of ['skipped', 'failure', 'cancelled']) assert.equal(uploaded(status), undefined)
})
