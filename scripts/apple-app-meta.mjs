#!/usr/bin/env node
/**
 * Resolve App Store Connect metadata for an iOS bundle ID:
 *   - `appleAppId`: numeric Apple App ID (`apps.data[].id`)
 *   - `testFlightUrl`: active external TestFlight public join URL (`https://testflight.apple.com/join/...`) if enabled
 *
 * Uses zero external dependencies (Node 22+ built-in `node:crypto` + `fetch`).
 */
import fs from 'node:fs'
import { pathToFileURL } from 'node:url'
import { ascRequest, createJwt } from './app-store-connect.mjs'

const APPLE_APP_ID_RE = /^[1-9]\d{5,19}$/
const TESTFLIGHT_PUBLIC_LINK_RE = /^https:\/\/testflight\.apple\.com\/join\/[A-Za-z0-9_-]+$/

function parseArgs(argv) {
  const opts = {
    bundleId: process.env.LEWORK_IOS_BUNDLE_ID || 'com.letra.lework',
    apiKey: process.env.APPLE_API_KEY_PATH || '',
    apiKeyId: process.env.APPLE_API_KEY_ID || '',
    apiIssuer: process.env.APPLE_API_ISSUER_ID || '',
  }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--bundle-id') opts.bundleId = argv[++i] || opts.bundleId
    else if (a === '--api-key') opts.apiKey = argv[++i] || ''
    else if (a === '--api-key-id') opts.apiKeyId = argv[++i] || ''
    else if (a === '--api-issuer') opts.apiIssuer = argv[++i] || ''
    else throw new Error(`Unknown argument: ${a}`)
  }
  if (!opts.apiKey || !opts.apiKeyId || !opts.apiIssuer) {
    throw new Error('Missing required --api-key, --api-key-id, and --api-issuer')
  }
  return opts
}

export function selectAppMeta(appsResponse, betaGroupsResponse, bundleId) {
  const apps = Array.isArray(appsResponse?.data) ? appsResponse.data : []
  const app = apps.find(a => a?.attributes?.bundleId === bundleId)
  const rawId = app?.id != null ? String(app.id).trim() : ''
  const appleAppId = APPLE_APP_ID_RE.test(rawId) ? rawId : ''

  const groups = Array.isArray(betaGroupsResponse?.data) ? betaGroupsResponse.data : []
  let testFlightUrl = ''
  for (const group of groups) {
    const attrs = group?.attributes || {}
    if (attrs.isInternalGroup === true) continue
    if (attrs.publicLinkEnabled !== true) continue
    const link = typeof attrs.publicLink === 'string' ? attrs.publicLink.trim() : ''
    if (TESTFLIGHT_PUBLIC_LINK_RE.test(link)) {
      testFlightUrl = link
      break
    }
  }
  return { appleAppId, testFlightUrl }
}

export async function resolveAppleAppMeta(get, bundleId) {
  const appsRes = await get(`/v1/apps?filter[bundleId]=${encodeURIComponent(bundleId)}&limit=20`)
  const apps = Array.isArray(appsRes?.data) ? appsRes.data : []
  const app = apps.find(a => a?.attributes?.bundleId === bundleId)
  if (!app?.id) {
    return { appleAppId: '', testFlightUrl: '' }
  }
  let betaGroupsRes = null
  try {
    betaGroupsRes = await get(`/v1/apps/${encodeURIComponent(String(app.id))}/betaGroups?limit=50`)
  } catch {
    betaGroupsRes = null
  }
  return selectAppMeta(appsRes, betaGroupsRes, bundleId)
}

async function main() {
  const opts = parseArgs(process.argv.slice(2))
  const privateKeyPem = fs.readFileSync(opts.apiKey, 'utf8')
  const jwt = createJwt(privateKeyPem, opts.apiKeyId, opts.apiIssuer)
  const meta = await resolveAppleAppMeta(apiPath => ascRequest(jwt, 'GET', apiPath), opts.bundleId)
  process.stdout.write(JSON.stringify(meta) + '\n')
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  main().catch(err => {
    console.error(`Error: ${err.message || err}`)
    process.exit(1)
  })
}
