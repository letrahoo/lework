#!/usr/bin/env node
/**
 * Ensure an active Apple App Store Distribution (`IOS_APP_STORE`) provisioning profile
 * exists in App Store Connect for the given bundle ID and the `Apple Distribution`
 * certificate currently installed in Keychain, and install it into Xcode's
 * `~/Library/MobileDevice/Provisioning Profiles/` directory.
 *
 * Uses zero external dependencies (Node 22+ built-in `node:crypto` + `fetch`).
 * Prevents ephemeral CI runners from minting orphaned `Apple Development` certificates.
 */
import crypto from 'node:crypto'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'

function parseArgs(argv) {
  const opts = {
    bundleId: process.env.LEWORK_IOS_BUNDLE_ID || 'com.letra.lework',
    apiKey: process.env.APPLE_API_KEY_PATH || '',
    apiKeyId: process.env.APPLE_API_KEY_ID || '',
    apiIssuer: process.env.APPLE_API_ISSUER_ID || '',
    keychain: process.env.LEWORK_IOS_KEYCHAIN || '',
    profileName: '',
  }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--bundle-id') opts.bundleId = argv[++i] || opts.bundleId
    else if (a === '--api-key') opts.apiKey = argv[++i] || ''
    else if (a === '--api-key-id') opts.apiKeyId = argv[++i] || ''
    else if (a === '--api-issuer') opts.apiIssuer = argv[++i] || ''
    else if (a === '--keychain') opts.keychain = argv[++i] || ''
    else if (a === '--profile-name') opts.profileName = argv[++i] || ''
    else throw new Error(`Unknown argument: ${a}`)
  }
  if (!opts.apiKey || !opts.apiKeyId || !opts.apiIssuer) {
    throw new Error('Missing required --api-key, --api-key-id, and --api-issuer')
  }
  if (!opts.profileName) {
    opts.profileName = `Lework App Store (${opts.bundleId})`
  }
  return opts
}

function normalizeSerial(raw) {
  return String(raw || '')
    .replace(/^serial=/i, '')
    .replace(/[^0-9a-f]/gi, '')
    .replace(/^0+/, '')
    .toUpperCase()
}

function getLocalDistributionCertSerials(keychain) {
  const args = ['find-certificate', '-a', '-c', 'Apple Distribution', '-p']
  if (keychain) args.push(keychain)
  let pemBundle = ''
  try {
    pemBundle = execFileSync('security', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] })
  } catch {
    return []
  }
  const pems = pemBundle.match(/-----BEGIN CERTIFICATE-----[\s\S]*?-----END CERTIFICATE-----/g) || []
  const serials = []
  for (const pem of pems) {
    try {
      const out = execFileSync('openssl', ['x509', '-noout', '-serial'], {
        input: pem,
        encoding: 'utf8',
        stdio: ['pipe', 'pipe', 'ignore'],
      })
      const norm = normalizeSerial(out)
      if (norm) serials.push(norm)
    } catch {}
  }
  return serials
}

function createJwt(privateKeyPem, keyId, issuerId) {
  const now = Math.floor(Date.now() / 1000)
  const b64url = s => Buffer.from(s).toString('base64url')
  const header = b64url(JSON.stringify({ alg: 'ES256', kid: keyId, typ: 'JWT' }))
  const payload = b64url(JSON.stringify({ iss: issuerId, iat: now, exp: now + 600, aud: 'appstoreconnect-v1' }))
  const signingInput = `${header}.${payload}`
  const sig = crypto.sign('sha256', Buffer.from(signingInput), {
    key: privateKeyPem,
    dsaEncoding: 'ieee-p1363',
  })
  return `${signingInput}.${sig.toString('base64url')}`
}

async function ascRequest(jwt, method, apiPath, body) {
  const res = await fetch(`https://api.appstoreconnect.apple.com${apiPath}`, {
    method,
    headers: {
      Authorization: `Bearer ${jwt}`,
      ...(body ? { 'Content-Type': 'application/json' } : {}),
    },
    ...(body ? { body: JSON.stringify(body) } : {}),
  })
  const text = await res.text()
  let data = null
  try {
    data = text ? JSON.parse(text) : null
  } catch {}
  if (!res.ok) {
    throw new Error(`App Store Connect ${method} ${apiPath} failed (${res.status}): ${data?.errors?.[0]?.code || 'Request failed'}`)
  }
  return data
}

async function main() {
  const opts = parseArgs(process.argv.slice(2))
  const localSerials = getLocalDistributionCertSerials(opts.keychain)
  if (localSerials.length === 0) {
    throw new Error('No "Apple Distribution" certificate found in Keychain.')
  }

  const privateKeyPem = fs.readFileSync(opts.apiKey, 'utf8')
  const jwt = createJwt(privateKeyPem, opts.apiKeyId, opts.apiIssuer)

  const certsRes = await ascRequest(jwt, 'GET', '/v1/certificates?filter[certificateType]=DISTRIBUTION,IOS_DISTRIBUTION&limit=50')
  const matchingCert = (certsRes.data || []).find(c =>
    localSerials.includes(normalizeSerial(c.attributes?.serialNumber)),
  )
  if (!matchingCert) {
    throw new Error(
      `Installed Apple Distribution cert serial(s) [${localSerials.join(', ')}] not found in App Store Connect.`,
    )
  }

  const bundleRes = await ascRequest(
    jwt,
    'GET',
    `/v1/bundleIds?filter[identifier]=${encodeURIComponent(opts.bundleId)}&limit=20`,
  )
  const bundleRecord = (bundleRes.data || []).find(b => b.attributes?.identifier === opts.bundleId)
  if (!bundleRecord) {
    throw new Error(`Bundle ID "${opts.bundleId}" is not registered in Apple Developer Portal.`)
  }

  if (opts.bundleId !== 'com.letra.lework') throw new Error('Unexpected app id')
  const caps = await ascRequest(jwt, 'GET', `/v1/bundleIds/${bundleRecord.id}/bundleIdCapabilities`)
  if (!caps.data.some(c => c.attributes?.capabilityType === 'HEALTHKIT')) {
    await ascRequest(jwt, 'POST', '/v1/bundleIdCapabilities', { data: {
      type: 'bundleIdCapabilities',
      attributes: { capabilityType: 'HEALTHKIT' },
      relationships: { bundleId: { data: { type: 'bundleIds', id: bundleRecord.id } } },
    } })
  }
  function hasHealth(p) {
    if (!p.attributes?.profileContent) return false
    const xml = Buffer.from(p.attributes.profileContent, 'base64').toString('latin1')
    return xml.includes('<key>com.apple.developer.healthkit</key>') &&
      xml.includes('<key>com.apple.developer.healthkit.background-delivery</key>')
  }
  const profilesRes = await ascRequest(
    jwt,
    'GET',
    '/v1/profiles?filter[profileType]=IOS_APP_STORE&include=bundleId,certificates&limit=50',
  )
  const existingProfiles = profilesRes.data || []

  let selectedProfile = existingProfiles.find(p => {
    if (p.attributes?.profileState !== 'ACTIVE' || !hasHealth(p)) return false
    const pBundleId = p.relationships?.bundleId?.data?.id
    const pCertIds = (p.relationships?.certificates?.data || []).map(c => c.id)
    return pBundleId === bundleRecord.id && pCertIds.includes(matchingCert.id)
  })

  let created = false
  if (!selectedProfile) {
    // Use a new name and preserve all existing profiles.
    opts.profileName = 'Lework HealthKit ' + process.env.GITHUB_RUN_ID + '-' + process.env.GITHUB_RUN_ATTEMPT
    const createRes = await ascRequest(jwt, 'POST', '/v1/profiles', {
      data: {
        type: 'profiles',
        attributes: {
          name: opts.profileName,
          profileType: 'IOS_APP_STORE',
        },
        relationships: {
          bundleId: {
            data: { type: 'bundleIds', id: bundleRecord.id },
          },
          certificates: {
            data: [{ type: 'certificates', id: matchingCert.id }],
          },
        },
      },
    })
    selectedProfile = createRes.data
    if (!hasHealth(selectedProfile)) console.error('Verifying new entitlement set with Xcode')
    created = true
  }

  const uuid = selectedProfile.attributes?.uuid
  const name = selectedProfile.attributes?.name
  const contentB64 = selectedProfile.attributes?.profileContent
  if (!uuid || !name || !contentB64) {
    throw new Error('App Store Connect returned an incomplete provisioning profile payload.')
  }

  const profilesDir = path.join(os.homedir(), 'Library', 'MobileDevice', 'Provisioning Profiles')
  fs.mkdirSync(profilesDir, { recursive: true })
  const destPath = path.join(profilesDir, `${uuid}.mobileprovision`)
  fs.writeFileSync(destPath, Buffer.from(contentB64, 'base64'))
  fs.chmodSync(destPath, 0o600)

  process.stdout.write(
    JSON.stringify({
      uuid,
      name,
      path: destPath,
      certificateId: matchingCert.id,
      certificateName: matchingCert.attributes?.name || '',
      bundleIdResourceId: bundleRecord.id,
      created,
    }) + '\n',
  )
}

main().catch(err => {
  console.error(`Error: ${err.message || err}`)
  process.exit(1)
})
