import { generateKeyPairSync, verify } from 'node:crypto'
import { EventEmitter } from 'node:events'
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import http2, { type ClientHttp2Session, type OutgoingHttpHeaders } from 'node:http2'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest'
import { createApnsProvider } from '../src/notifications/apns.js'

const dir = mkdtempSync(join(tmpdir(), 'lework-apns-'))
const { privateKey, publicKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
const env = {
  LEWORK_APNS_KEY_PATH: join(dir, 'generated.p8'), LEWORK_APNS_KEY_ID: 'K123456789',
  LEWORK_APNS_TEAM_ID: 'T123456789', LEWORK_APNS_TOPIC: 'org.example.lework', LEWORK_APNS_ENVIRONMENT: 'sandbox',
}
const token = '01ab'.repeat(16)
beforeAll(() => writeFileSync(env.LEWORK_APNS_KEY_PATH, privateKey.export({ type: 'pkcs8', format: 'pem' }), { mode: 0o600 }))
afterEach(() => { vi.restoreAllMocks(); vi.useRealTimers() })
afterAll(() => rmSync(dir, { recursive: true, force: true }))

function mockApple(status: number, response = '') {
  const bodies: string[] = []
  const headers: OutgoingHttpHeaders[] = []
  const request = (input: OutgoingHttpHeaders) => {
    headers.push(input)
    const stream = Object.assign(new EventEmitter(), {
      setEncoding: vi.fn(),
      end(body: string) {
        bodies.push(body)
        stream.emit('response', { ':status': status, location: 'https://invalid.example' })
        stream.emit('data', response)
        stream.emit('end')
        stream.emit('close')
      },
    })
    return stream
  }
  const session = Object.assign(new EventEmitter(), { setTimeout: vi.fn(), destroy: vi.fn(), request })
  const connect = vi.spyOn(http2, 'connect').mockReturnValue(session as unknown as ClientHttp2Session)
  return { connect, bodies, headers, session }
}

describe('self-hosted APNs provider', () => {
  it.each([
    ['sandbox', 'https://api.sandbox.push.apple.com'], ['production', 'https://api.push.apple.com'],
  ])('sends generic-only alerts over HTTP/2 to the fixed %s origin', async (environment, origin) => {
    const { connect, bodies, headers, session } = mockApple(200)
    const provider = createApnsProvider({ ...env, LEWORK_APNS_ENVIRONMENT: environment, LEWORK_APNS_URL: 'https://invalid.example' })!
    const privatePayload = { kind: 'approval_needed' as const, title: 'secret title', body: 'private prompt', deepLink: 'private path' }
    expect(await provider.send(token, privatePayload)).toEqual({ ok: true })
    expect(connect).toHaveBeenCalledWith(origin, { rejectUnauthorized: true })
    expect(headers[0]).toMatchObject({ ':method': 'POST', ':path': `/3/device/${token}`, 'apns-topic': env.LEWORK_APNS_TOPIC, 'apns-push-type': 'alert' })
    expect(JSON.parse(bodies[0]!)).toEqual({ aps: { alert: { title: 'Lework', body: '有一项操作等待你确认。' }, sound: 'default' } })
    provider.dispose()
    expect(session.destroy).toHaveBeenCalledOnce()
  })

  it('signs a verifiable ES256 bearer and reuses it until rotation', async () => {
    vi.useFakeTimers()
    const now = 1_800_000_000
    vi.setSystemTime(now * 1000)
    const { connect, headers } = mockApple(200)
    const provider = createApnsProvider(env)!
    await provider.send(token, { kind: 'test' })
    const jwt = String(headers[0]!.authorization).split(' ')[1]!
    const [header, claims, signature] = jwt.split('.')
    expect(JSON.parse(Buffer.from(header!, 'base64url').toString())).toEqual({ alg: 'ES256', kid: env.LEWORK_APNS_KEY_ID })
    expect(JSON.parse(Buffer.from(claims!, 'base64url').toString())).toEqual({ iss: env.LEWORK_APNS_TEAM_ID, iat: now })
    expect(verify('sha256', Buffer.from(`${header}.${claims}`), { key: publicKey, dsaEncoding: 'ieee-p1363' }, Buffer.from(signature!, 'base64url'))).toBe(true)
    vi.setSystemTime((now + 10) * 1000)
    await provider.send(token, { kind: 'turn_completed' })
    expect(headers[1]!.authorization).toBe(headers[0]!.authorization)
    vi.setSystemTime((now + 3000) * 1000)
    await provider.send(token, { kind: 'turn_failed' })
    expect(headers[2]!.authorization).not.toBe(headers[0]!.authorization)
    expect(connect).toHaveBeenCalledOnce()
  })

  it.each([
    [410, '{"reason":"Unregistered"}', true], [410, 'malformed', false], [403, 'secret value', false],
    [400, '{"reason":"BadDeviceToken"}', false], [302, '', false], [429, '', false], [503, '', false],
  ])('does not follow redirects or leak/over-interpret APNs failures: %s %s', async (status, response, invalid) => {
    const { connect, headers } = mockApple(status, response)
    const provider = createApnsProvider(env)!
    expect(await provider.send(token, { kind: 'test' })).toEqual({
      ok: false, error: `APNs HTTP ${status}`, ...(invalid ? { invalidToken: true } : {}),
    })
    expect(connect).toHaveBeenCalledOnce()
    expect(headers).toHaveLength(1)
  })

  it('bounds a stalled HTTP/2 stream without exposing transport details or revoking the token', async () => {
    vi.useFakeTimers()
    const stream = Object.assign(new EventEmitter(), {
      setEncoding: vi.fn(), end: vi.fn(),
      destroy() { stream.emit('error', new Error(`failed on /3/device/${token}`)); stream.emit('close') },
    })
    const session = Object.assign(new EventEmitter(), { setTimeout: vi.fn(), request: () => stream })
    vi.spyOn(http2, 'connect').mockReturnValue(session as unknown as ClientHttp2Session)
    const pending = createApnsProvider(env)!.send(token, { kind: 'test' })
    await vi.advanceTimersByTimeAsync(8_000)
    expect(await pending).toEqual({ ok: false, error: 'APNs unavailable' })
  })

  it('rejects invalid environment, credentials and token before connecting', async () => {
    const { connect } = mockApple(200)
    expect(createApnsProvider({})).toBeUndefined()
    for (const override of [
      { LEWORK_APNS_ENVIRONMENT: 'https://invalid.example' }, { LEWORK_APNS_TOPIC: 'example\r\nheader' },
      { LEWORK_APNS_KEY_ID: '' }, { LEWORK_APNS_KEY_PATH: join(dir, 'missing') },
    ]) expect(createApnsProvider({ ...env, ...override })).toBeUndefined()
    const provider = createApnsProvider(env)!
    for (const device of ['', '../dev', 'abc', token + '/path']) {
      expect(await provider.send(device, { kind: 'test' })).toMatchObject({ ok: false })
    }
    expect(connect).not.toHaveBeenCalled()
  })
})
