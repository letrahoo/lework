import { expect, it, vi } from 'vitest'
import { Methods } from '@lework/protocol'
import { isSensitiveReadTarget } from '../src/security/path-guard.ts'
import { AttentionRouter, BACKGROUND_LEASE_MS } from '../src/notifications/attention.ts'
import type { NotificationAlert } from '@lework/protocol'

const alert: NotificationAlert = {
  kind: 'turn_completed', title: '任务已完成', body: '打开查看', id: 'a', urgency: 'normal', hubId: 'h', hubName: 'Hub', deepLink: '', ts: 1,
}
function connection(id: number, reachable = true) {
  return { id, reachable: () => reachable, send: vi.fn(async () => true) }
}
const ios = { kind: 'ios', token: 'aa', environment: 'sandbox' } as const
function setup() {
  let now = 123
  const apns = { environment: 'sandbox', dispose: vi.fn(), send: vi.fn(async (): Promise<{ok:boolean; invalidToken?:boolean}> => ({ ok: true })) } as const
  const active = new Set(['owner', 'phone'])
  const router = new AttentionRouter(apns, kid => active.has(kid), () => now)
  return { router, apns, active, advance: (ms: number) => { now += ms } }
}

it('elects one reachable desktop; only falls back to a phone after desktops leave', async () => {
  const { router, apns } = setup()
  const desktop = connection(1), android = connection(2), stale = connection(4, false)
  router.register(connection(3), 'phone', ios)
  router.register(android, 'owner', { kind: 'android' })
  router.register(desktop, 'owner', { kind: 'desktop' })
  router.register(stale, 'owner', { kind: 'desktop' })
  expect(await router.route(alert)).toBe(true)
  expect(desktop.send).toHaveBeenCalledOnce()
  expect(stale.send).not.toHaveBeenCalled()
  expect(android.send).not.toHaveBeenCalled()
  expect(apns.send).not.toHaveBeenCalled()
  router.disconnected(1)
  expect(await router.route(alert)).toBe(true)
  expect(android.send).toHaveBeenCalledOnce()
  expect(apns.send).not.toHaveBeenCalled()
  router.disconnected(2)
  expect(await router.route(alert)).toBe(true)
  expect(apns.send).toHaveBeenCalledOnce()
})

it('keeps a suspended mobile lease but respects expiry, revocation, explicit disconnect and environment', async () => {
  const { router, apns, advance, active } = setup()
  expect(router.register(connection(1), 'phone', { ...ios, environment: 'production' })).toBe(false)
  expect(await router.route(alert)).toBe(false)
  router.register(connection(1), 'phone', ios)
  router.disconnected(1)
  expect(await router.route(alert)).toBe(true)
  advance(BACKGROUND_LEASE_MS)
  expect(await router.route(alert)).toBe(false)
  router.register(connection(2), 'phone', ios)
  router.disconnected(2)
  router.unregister(3, 'phone', ios.token)
  expect(await router.route(alert)).toBe(false)
  router.register(connection(4), 'phone', ios)
  active.delete('phone')
  expect(await router.route(alert)).toBe(false)
  expect(apns.send).toHaveBeenCalledOnce()
})

it('uses local foreground filtering and switches to APNs on background or socket suspension', async () => {
  const { router, apns } = setup()
  const phone = connection(1)
  router.register(phone, 'phone', { ...ios, foreground: true })
  expect(await router.route(alert)).toBe(true)
  expect(phone.send).toHaveBeenCalledExactlyOnceWith(alert)
  expect(apns.send).not.toHaveBeenCalled()
  router.register(phone, 'phone', { ...ios, foreground: false })
  expect(await router.route(alert)).toBe(true)
  expect(apns.send).toHaveBeenCalledOnce()
  router.register(phone, 'phone', { ...ios, foreground: true })
  router.disconnected(1)
  expect(await router.route(alert)).toBe(true)
  expect(apns.send).toHaveBeenCalledTimes(2)
  expect(phone.send).toHaveBeenCalledOnce()
})

it('replaces tokens on refresh and drops unregistered APNs destinations', async () => {
  const { router, apns } = setup()
  router.register(connection(1), 'phone', ios)
  router.register(connection(1), 'phone', { ...ios, token: 'bb' })
  router.disconnected(1)
  router.register(connection(2), 'phone', { ...ios, token: 'bb' })
  apns.send.mockResolvedValueOnce({ ok: false, invalidToken: true })
  expect(await router.route(alert)).toBe(false)
  expect(await router.route(alert)).toBe(false)
  expect(apns.send).toHaveBeenCalledExactlyOnceWith('bb', alert)
})

it('does not expose provider signing keys through file previews', () => {
  vi.stubEnv('LEWORK_APNS_KEY_PATH', '/tmp/test-apns-key-without-extension')
  try {
    expect(isSensitiveReadTarget('/tmp/test-apns-key-without-extension')).toBe(true)
    expect(isSensitiveReadTarget('/tmp/AuthKey_Test.p8')).toBe(true)
  } finally { vi.unstubAllEnvs() }
})

it('validates registration before dispatch', () => {
  const parse = (p: unknown) => Methods['client.registerAttention'].params.safeParse(p).success
  expect(parse(ios)).toBe(true)
  expect(parse({ ...ios, token: 'aa/ff' })).toBe(false)
  expect(parse({ kind: 'ios' })).toBe(false)
  expect(parse({ ...ios, kind: 'desktop' })).toBe(false)
})
