import { describe, expect, it } from 'vitest'
import {
  HUB_SELF_UPDATE_CAPABILITY,
  HubUpdateApplyParams,
  HubUpdateCheckParams,
  HubUpdateConfigureParams,
  HubUpdateStatus,
  Methods,
  Notifications,
} from '../src/index.ts'

describe('Hub self-update protocol schemas', () => {
  it('defines strict RPC parameter schemas that reject client-supplied URLs or commands', () => {
    expect(HUB_SELF_UPDATE_CAPABILITY).toBe('hub.self-update.v1')
    expect(Methods['hub.update.status']).toBeDefined()
    expect(Methods['hub.update.check']).toBeDefined()
    expect(Methods['hub.update.apply']).toBeDefined()
    expect(Methods['hub.update.cancel']).toBeDefined()
    expect(Methods['hub.update.configure']).toBeDefined()
    expect(Notifications['hub.update.changed']).toBeDefined()

    expect(HubUpdateCheckParams.safeParse({ force: true }).success).toBe(true)
    expect(HubUpdateCheckParams.safeParse({ url: 'https://evil.example/a.tar.gz' }).success).toBe(false)

    expect(HubUpdateApplyParams.safeParse({ mode: 'now' }).success).toBe(true)
    expect(HubUpdateApplyParams.safeParse({ mode: 'on_idle', forceWhenBusy: false }).success).toBe(true)
    expect(HubUpdateApplyParams.safeParse({ mode: 'now', tag: 'v9.9.9' }).success).toBe(false)

    expect(HubUpdateConfigureParams.safeParse({ autoUpdateOnIdle: true }).success).toBe(true)
    expect(HubUpdateConfigureParams.safeParse({ autoUpdateOnIdle: true, feedUrl: 'https://x' }).success).toBe(false)
  })

  it('validates complete HubUpdateStatus payloads', () => {
    const parsed = HubUpdateStatus.parse({
      supported: true,
      runtimeMode: 'managed',
      currentVersion: '0.9.23',
      currentCommit: 'b28e860',
      platform: 'darwin',
      arch: 'arm64',
      autoUpdateOnIdle: true,
      phase: 'downloading',
      hasUpdate: true,
      latestVersion: '0.9.24',
      latestTag: 'v0.9.24',
      assetName: 'lework-hub-v0.9.24-darwin-arm64.tar.gz',
      assetSizeBytes: 12_345_678,
      progressFraction: 0.42,
      busyTaskCount: 1,
      pendingApplyMode: 'on_idle',
      message: '正在下载 v0.9.24…',
    })
    expect(parsed.phase).toBe('downloading')
    expect(parsed.progressFraction).toBe(0.42)
  })
})
