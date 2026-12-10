import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import type { HubInfo } from '@lework/protocol'
import { computeNextCronRunAt, computeNextScheduleRunAt } from '../src/automation/cron.ts'
import { AutomationManager } from '../src/automation/scheduler.ts'

const tempDirs: string[] = []

function makeTempDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tempDirs.push(dir)
  return dir
}

afterEach(() => {
  while (tempDirs.length > 0) {
    fs.rmSync(tempDirs.pop()!, { recursive: true, force: true })
  }
})

describe('Multi-host cross-timezone automation conversion on Hub', () => {
  it('converts client local Asia/Shanghai cron schedules accurately on a remote UTC host', () => {
    // 2026-12-10 01:00:00Z == 2026-12-10 09:00:00 Asia/Shanghai
    const afterMs = Date.parse('2026-12-10T01:00:00Z')

    // User sets "09:30" in their local Asia/Shanghai timezone -> fires at 01:30:00Z
    const sameDayUtc = computeNextCronRunAt('30 9 * * *', afterMs, 'Asia/Shanghai')
    expect(sameDayUtc).toBe(Date.parse('2026-12-10T01:30:00Z'))

    // User sets "Monday 02:00" in Asia/Shanghai -> fires Sunday 18:00:00Z (previous UTC day & weekday!)
    const sundayAfternoonUtc = Date.parse('2026-12-06T17:00:00Z') // Mon 01:00 Asia/Shanghai
    const crossDayUtc = computeNextCronRunAt('0 2 * * 1', sundayAfternoonUtc, 'Asia/Shanghai')
    expect(crossDayUtc).toBe(Date.parse('2026-12-06T18:00:00Z'))

    // User in America/Los_Angeles sets "22:00" on Dec 10 -> fires Dec 11 06:00:00Z
    const laBefore = Date.parse('2026-12-11T05:00:00Z') // Dec 10 21:00 PST
    const laNextUtc = computeNextCronRunAt('0 22 * * *', laBefore, 'America/Los_Angeles')
    expect(laNextUtc).toBe(Date.parse('2026-12-11T06:00:00Z'))
  })

  it('persists client timezone and fires AutomationManager at the exact converted UTC instant', async () => {
    const dataDir = makeTempDir('lework-auto-tz-data-')
    const workspaceDir = makeTempDir('lework-auto-tz-ws-')
    let clockMs = Date.parse('2026-12-10T01:20:00Z') // 09:20 Asia/Shanghai

    const prompted: string[] = []
    const hubInfo: HubInfo = {
      id: 'hub_devbox_utc',
      name: 'devbox',
      role: 'standalone',
      platform: 'linux',
      version: '0.10.14',
    }

    const mgr = new AutomationManager({
      workspaceRoots: () => [workspaceDir],
      getHubInfo: () => hubInfo,
      dataDir,
      nowFn: () => clockMs,
      sessionBridge: {
        async listEngines() {
          return [
            {
              id: 'claude',
              displayName: 'Claude Code',
              kind: 'cli',
              status: { installed: true, ready: true, authStatus: 'authenticated' },
              capabilities: {
                permissions: true,
                images: false,
                modelSwitch: true,
                modes: true,
                history: true,
                cancel: true,
              },
              models: [],
            },
          ]
        },
        getSessionMeta() {
          return undefined
        },
        async createSession(opts) {
          return {
            id: 'sess_tz_1',
            engineId: opts.engineId,
            cwd: opts.cwd,
            title: opts.title ?? '定时',
            state: 'idle',
            mode: opts.mode ?? 'auto',
            createdAt: clockMs,
            updatedAt: clockMs,
            messageCount: 0,
            lastSeq: 0,
          }
        },
        async prompt(_sessionId, text) {
          prompted.push(text)
          return { turnId: 'turn_1' }
        },
        async cancel() {},
        async respondPermission() {},
      },
    })

    const { automation } = mgr.upsert({
      name: '北京时间 09:30 巡检',
      prompt: '检查服务状态',
      schedule: {
        kind: 'recurring',
        cron: '30 9 * * *',
        timezone: 'Asia/Shanghai',
      },
      cwd: workspaceDir,
    })

    expect(automation.schedule.timezone).toBe('Asia/Shanghai')
    expect(automation.nextRunAt).toBe(Date.parse('2026-12-10T01:30:00Z'))

    // 1 minute before due -> does not fire
    clockMs = Date.parse('2026-12-10T01:29:00Z')
    mgr.tick(clockMs)
    expect(prompted).toHaveLength(0)

    // Exact converted UTC instant (01:30Z == 09:30 Asia/Shanghai) -> fires!
    clockMs = Date.parse('2026-12-10T01:30:05Z')
    mgr.tick(clockMs)
    await new Promise(resolve => setTimeout(resolve, 40))
    expect(prompted).toHaveLength(1)

    // One-shot schedule uses exact UTC epoch timestamp regardless of host timezone
    const onceEpoch = Date.parse('2026-12-10T14:00:00Z') // 22:00 Asia/Shanghai
    expect(
      computeNextScheduleRunAt(
        { kind: 'once', runAt: onceEpoch, timezone: 'Asia/Shanghai' },
        Date.parse('2026-12-10T13:00:00Z'),
      ),
    ).toBe(onceEpoch)

    await mgr.stop()
  })
})
