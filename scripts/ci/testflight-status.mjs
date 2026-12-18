import { appendFileSync } from 'node:fs'
import { setTimeout as sleep } from 'node:timers/promises'
import { pathToFileURL } from 'node:url'
import { ascRequest, createJwt } from '../app-store-connect.mjs'

const bundleId = 'com.letra.lework'

export function internalStatus(response, version, build) {
  const item = response.data.find(b => b.attributes.version === build)
  if (!item) return 'Waiting for Apple to register the build'
  const processing = item.attributes.processingState
  if (['FAILED', 'INVALID'].includes(processing)) throw new Error('Apple processing failed: ' + processing)

  // Match related objects by ID, never infer readiness from a different build.
  const related = key => {
    const ref = item.relationships?.[key]?.data
    if (!ref) return
    return response.included?.find(row => row.type === ref.type && row.id === ref.id)?.attributes
  }
  const actualVersion = related('preReleaseVersion')?.version
  if (actualVersion && actualVersion !== version) throw new Error('Unexpected version: ' + actualVersion)
  const internal = related('buildBetaDetail')?.internalBuildState
  if (actualVersion === version && processing === 'VALID' && internal === 'IN_BETA_TESTING') return 'ready'
  return [processing, actualVersion, internal].filter(Boolean).join(' / ')
}

export async function confirmBuild(get, version, build, wait = sleep) {
  if (!/^\d+\.\d+\.\d+$/.test(version) || !/^\d{12}$/.test(build)) throw new Error('Invalid TestFlight version or build')
  let path
  for (let attempt = 0; attempt < 60; attempt++) {
    if (attempt) await wait(20000)
    let response
    try {
      if (!path) {
        const apps = await get('/v1/apps?filter[bundleId]=' + bundleId)
        const app = apps.data.find(a => a.attributes.bundleId === bundleId)
        if (!app) throw new Error('App Store Connect app not found: ' + bundleId)
        path = `/v1/builds?filter[app]=${app.id}&filter[version]=${build}&include=buildBetaDetail,preReleaseVersion`
      }
      response = await get(path)
    } catch (error) {
      const retryable = error.status === 429 || error.status >= 500 || error.name === 'TimeoutError' || error.cause?.code
      if (!retryable) throw error
      console.warn('Retrying App Store Connect status request:', error.status || error.name)
      continue
    }
    const status = internalStatus(response, version, build)
    console.log(`TestFlight v${version} (${build}): ${status}`)
    if (status === 'ready') return
  }
  throw new Error('Internal testing not confirmed. Check App Store Connect and retry only the confirmation job.')
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { APPLE_API_KEY_B64, APPLE_API_KEY_ID, APPLE_API_ISSUER_ID, LEWORK_IOS_VERSION: version, LEWORK_IOS_BUILD_VERSION: build } = process.env
  const key = Buffer.from(APPLE_API_KEY_B64, 'base64')
  // The processing window can outlast the JWT.
  await confirmBuild(path => ascRequest(createJwt(key, APPLE_API_KEY_ID, APPLE_API_ISSUER_ID), 'GET', path), version, build)
  appendFileSync(process.env.GITHUB_STEP_SUMMARY, `### TestFlight v${version} (${build}) — VALID / IN_BETA_TESTING\n`)
}
