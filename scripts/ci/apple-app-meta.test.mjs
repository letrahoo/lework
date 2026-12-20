import test from 'node:test'
import assert from 'node:assert/strict'
import { resolveAppleAppMeta, selectAppMeta } from '../apple-app-meta.mjs'

test('selectAppMeta extracts numeric Apple App ID and active external TestFlight public link', () => {
  const appsRes = {
    data: [
      { id: '1111111111', attributes: { bundleId: 'com.other.app' } },
      { id: '6741234567', attributes: { bundleId: 'com.letra.lework' } },
    ],
  }
  const betaGroupsRes = {
    data: [
      {
        id: 'bg-internal',
        attributes: {
          isInternalGroup: true,
          publicLinkEnabled: true,
          publicLink: 'https://testflight.apple.com/join/InternalIgnored',
        },
      },
      {
        id: 'bg-disabled',
        attributes: {
          isInternalGroup: false,
          publicLinkEnabled: false,
          publicLink: 'https://testflight.apple.com/join/DisabledLink',
        },
      },
      {
        id: 'bg-external',
        attributes: {
          isInternalGroup: false,
          publicLinkEnabled: true,
          publicLink: 'https://testflight.apple.com/join/AbCd1234',
        },
      },
    ],
  }

  assert.deepEqual(selectAppMeta(appsRes, betaGroupsRes, 'com.letra.lework'), {
    appleAppId: '6741234567',
    testFlightUrl: 'https://testflight.apple.com/join/AbCd1234',
  })
})

test('resolveAppleAppMeta keeps Apple App ID when betaGroups query fails or has no public link', async () => {
  const seen = []
  const meta = await resolveAppleAppMeta(async apiPath => {
    seen.push(apiPath)
    if (apiPath.startsWith('/v1/apps?')) {
      return {
        data: [{ id: '6741234567', attributes: { bundleId: 'com.letra.lework' } }],
      }
    }
    throw new Error('403 Forbidden')
  }, 'com.letra.lework')

  assert.deepEqual(meta, {
    appleAppId: '6741234567',
    testFlightUrl: '',
  })
  assert.equal(seen.length, 2)
})

test('resolveAppleAppMeta returns empty metadata when bundle ID is not registered', async () => {
  const meta = await resolveAppleAppMeta(async () => ({ data: [] }), 'com.example.missing')
  assert.deepEqual(meta, { appleAppId: '', testFlightUrl: '' })
})
