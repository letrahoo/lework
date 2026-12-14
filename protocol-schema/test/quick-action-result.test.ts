import { describe, expect, it } from 'vitest'
import { QuickActionInvokeResult } from '../src/index.ts'

describe('quick action navigation', () => {
  const result = { ok: true, message: '完成' }

  it('preserves legacy receipts and portal references', () => {
    for (const fields of [{}, { url: 'https://example.org' }, { portalId: 'health-dashboard' },
      { portalId: 'thoughts', portalPath: '/t/1234abcd' }]) {
      const input = { ...result, ...fields }
      expect(QuickActionInvokeResult.parse(input)).toEqual(input)
    }
  })

  it.each(['//other', '/..', '/t/./private', 'https://other', '/%2f', '/t?q=1', '/t#section', '/a\\b'])(
    'rejects unsafe path %s', portalPath => {
      expect(QuickActionInvokeResult.safeParse({ ...result, portalId: 'p', portalPath }).success).toBe(false)
    },
  )
})
