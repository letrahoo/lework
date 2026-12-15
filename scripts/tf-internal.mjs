import crypto from 'node:crypto'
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
    method, redirect: "error", signal: AbortSignal.timeout(30000),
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

const { APPLE_API_KEY_B64, APPLE_API_KEY_ID, APPLE_API_ISSUER_ID, BUILD } = process.env
if (!/^\d{12}$/.test(BUILD)) throw Error('Invalid build')
function api(path, body) {
  const jwt = createJwt(Buffer.from(APPLE_API_KEY_B64, 'base64'), APPLE_API_KEY_ID, APPLE_API_ISSUER_ID)
  return ascRequest(jwt, body ? 'POST' : 'GET', '/v1/' + path, body)
}
const apps = await api('apps?filter[bundleId]=com.letra.lework')
const app = apps.data.find(a => a.attributes.bundleId === 'com.letra.lework')
if (!app) throw Error('App not found')
if (process.argv[2] === '--check-previous') {
  const previous = await api('builds?filter[app]=' + app.id + '&filter[version]=' + BUILD)
  if (previous.data.some(v => v.attributes.version === BUILD)) throw Error('Previous build exists. Check Apple status before proceeding.')
  console.log('Previous build absent on Apple', BUILD)
  process.exit(0)
}
let assigned = false
for (let i = 0; i < 60; i++) {
  if (i > 0) await new Promise(r => setTimeout(r, 20000))
  const response = await api('builds?filter[app]=' + app.id + '&filter[version]=' + BUILD + '&include=buildBetaDetail,preReleaseVersion')
  const b = response.data.find(v => v.attributes.version === BUILD)
  if (!b) continue
  const version = response.included?.find(o => o.type === 'preReleaseVersions')?.attributes?.version
  const state = response.included?.find(o => o.type === 'buildBetaDetails')?.attributes?.internalBuildState
  const processing = b.attributes.processingState
  console.log('HealthKit build', version, BUILD, processing, state)
  if (version && version !== '0.11.12') throw Error('Unexpected version')
  if (['INVALID','FAILED'].includes(processing)) throw Error('Apple processing failed')
  if (processing !== 'VALID') continue
  if (state === 'IN_BETA_TESTING') {
    console.log('Internal testing available', version, BUILD)
    process.exit(0)
  }
  if (state === 'READY_FOR_BETA_TESTING' && !assigned && i >= 3) {
    const groups = (await api('apps/' + app.id + '/betaGroups?limit=100')).data.filter(g => g.attributes.isInternalGroup)
    if (groups.length === 1 && !groups[0].attributes.hasAccessToAllBuilds) {
      await api('betaGroups/' + groups[0].id + '/relationships/builds', {data:[{type:'builds', id:b.id}]})
      console.log('Assigned to the existing internal group')
      assigned = true
    } else if (groups.length !== 1) {
      console.log('Existing internal group count', groups.length)
      break
    }
  }
}
throw Error('Check Apple internal availability before distributing. Do not re-upload automatically.')
