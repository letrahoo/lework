import crypto from 'node:crypto'

export function createJwt(privateKeyPem, keyId, issuerId) {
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

export async function ascRequest(jwt, method, apiPath, body) {
  const res = await fetch(`https://api.appstoreconnect.apple.com${apiPath}`, {
    method,
    redirect: 'error',
    signal: AbortSignal.timeout(30000),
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
    const error = new Error(`App Store Connect ${method} ${apiPath} failed (${res.status}): ${data?.errors?.[0]?.code || res.statusText}`)
    error.status = res.status
    throw error
  }
  return data
}
