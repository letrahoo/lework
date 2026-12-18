import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { confirmBuild, internalStatus } from './testflight-status.mjs'

const version = '0.12.8'
const build = '202612180751'
const apps = { data: [{ id: '42', attributes: { bundleId: 'com.letra.lework' } }] }

function response(processingState = 'VALID', internalBuildState = 'IN_BETA_TESTING') {
  const release = { type: 'preReleaseVersions', id: 'release' }
  const detail = { type: 'buildBetaDetails', id: 'detail' }
  return {
    data: [{
      attributes: { version: build, processingState },
      relationships: { preReleaseVersion: { data: release }, buildBetaDetail: { data: detail } },
    }],
    included: [
      { type: 'buildBetaDetails', id: 'other', attributes: { internalBuildState: 'IN_BETA_TESTING' } },
      { ...release, attributes: { version } },
      { ...detail, attributes: { internalBuildState } },
    ],
  }
}

test('internal testing requires the matching app version, build, processing state and beta detail', () => {
  const status = r => internalStatus(r, version, build)
  assert.equal(status(response()), 'ready')
  assert.notEqual(status(response('PROCESSING')), 'ready')
  assert.notEqual(status(response('VALID', 'READY_FOR_BETA_TESTING')), 'ready')
  const incomplete = response()
  delete incomplete.data[0].relationships.buildBetaDetail
  assert.notEqual(status(incomplete), 'ready')
  assert.notEqual(internalStatus(response(), version, '202612180750'), 'ready')
  assert.throws(() => internalStatus(response(), '0.12.9', build), /Unexpected version/)
  for (const state of ['FAILED', 'INVALID']) assert.throws(() => status(response(state)), /processing failed/)
})

test('confirmation tolerates indexing delay and temporary Apple failures without another upload', async () => {
  const replies = [429, apps, { data: [] }, 503, response('PROCESSING'), response()]
  const waits = []
  await confirmBuild(async path => {
    if (replies.length > 4) assert.equal(path, '/v1/apps?filter[bundleId]=com.letra.lework')
    else assert.equal(path, '/v1/builds?filter[app]=42&filter[version]=' + build + '&include=buildBetaDetail,preReleaseVersion')
    const reply = replies.shift()
    if (typeof reply === 'number') throw Object.assign(new Error(), { status: reply })
    return reply
  }, version, build, ms => waits.push(ms))
  assert.deepEqual(waits, Array(4).fill(20000))
  assert.equal(replies.length, 0)
})

test('invalid input, missing app and permission failures stop the check', async () => {
  await assert.rejects(confirmBuild(assert.fail, version, 'bad'), /Invalid TestFlight/)
  await assert.rejects(confirmBuild(() => ({ data: [] }), version, build), /not found/)
  await assert.rejects(confirmBuild(path => {
    if (path.startsWith('/v1/apps')) return apps
    throw Object.assign(new Error('denied'), { status: 403 })
  }, version, build, assert.fail), /denied/)
})

test('iOS toolchain check rejects old or malformed SDKs before any compilation', () => {
  const script = fileURLToPath(new URL('./ios-sdk.sh', import.meta.url))
  const check = sdk => execFileSync('bash', ['-c', `
    xcodebuild() { echo Xcode; }
    xcrun() { echo "$SDK"; }
    xcode-select() { echo /Test/Developer; }
    source "$1"
  `, 'test', script], { env: { ...process.env, SDK: sdk, GITHUB_ENV: '/dev/null' }, stdio: 'pipe' })
  for (const sdk of ['18.5', '25', '', 'unknown']) assert.throws(() => check(sdk))
  for (const sdk of ['26', '26.2', '27.0.1']) check(sdk)
})
