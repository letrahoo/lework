import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { createRequire } from 'node:module'
import { afterEach, describe, expect, it } from 'vitest'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { mergeWorkspacesPreservingPrimary } from '../src/storage/host-history/common.ts'

const tempDirs: string[] = []

function makeTempDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tempDirs.push(dir)
  return fs.realpathSync(dir)
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

describe('Host session primary cwd stability across discovery, full transcript parse, and restart', () => {
  it('mergeWorkspacesPreservingPrimary keeps explicit home primaryCwd first while retaining extra repos', () => {
    const root = makeTempDir('lework-merge-primary-')
    const home = path.join(root, 'home', 'alice')
    const repoA = path.join(home, 'my-projects', 'app-alpha')
    const repoB = path.join(home, 'my-projects', 'app-beta')
    fs.mkdirSync(repoA, { recursive: true })
    fs.mkdirSync(repoB, { recursive: true })

    expect(mergeWorkspacesPreservingPrimary(home, [repoA, repoB, home], home)).toEqual([
      home,
      repoA,
      repoB,
    ])
    // Root "/" or missing primaryCwd falls back cleanly to specific extras
    expect(mergeWorkspacesPreservingPrimary('/', [repoA, home], home)).toEqual([repoA])
    expect(mergeWorkspacesPreservingPrimary(undefined, [home, repoB], home)).toEqual([repoB])
  })

  it('keeps an AGY $HOME session anchored to $HOME even when middle or tail turns read other repos', () => {
    const root = makeTempDir('lework-agy-cwd-stable-')
    const home = path.join(root, 'home', 'alice')
    const repoA = path.join(home, 'my-projects', 'app-alpha')
    const repoB = path.join(home, 'my-projects', 'app-beta')
    const notesDir = path.join(home, 'notes')
    fs.mkdirSync(repoA, { recursive: true })
    fs.mkdirSync(repoB, { recursive: true })
    fs.mkdirSync(notesDir, { recursive: true })

    const convId = 'agy-home-stable-001'
    const agyRoot = path.join(home, '.gemini', 'antigravity-cli')
    const logsDir = path.join(agyRoot, 'brain', convId, '.system_generated', 'logs')
    fs.mkdirSync(logsDir, { recursive: true })

    const baseTs = Date.now() - 180_000
    const lines: string[] = []
    // First 30 lines: general chat reading ~/notes only (outside my-projects/*)
    for (let i = 0; i < 15; i++) {
      const iso = new Date(baseTs + i * 1000).toISOString()
      lines.push(
        JSON.stringify({
          step_index: i * 2,
          type: 'USER_INPUT',
          status: 'DONE',
          created_at: iso,
          content: `<USER_REQUEST>\n日常记录 ${i}\n</USER_REQUEST>`,
        }),
      )
      lines.push(
        JSON.stringify({
          step_index: i * 2 + 1,
          type: 'PLANNER_RESPONSE',
          status: 'DONE',
          created_at: iso,
          content: `好的 ${i}`,
          tool_calls: [{ name: 'read_file', args: { Path: path.join(notesDir, 'daily.md') } }],
        }),
      )
    }
    // Middle lines (beyond first 25, before last 12): incidental reads of repoA & repoB
    lines.push(
      JSON.stringify({
        step_index: 30,
        type: 'PLANNER_RESPONSE',
        status: 'DONE',
        created_at: new Date(baseTs + 40_000).toISOString(),
        content: '检查项目文件',
        tool_calls: [
          { name: 'read_file', args: { Path: path.join(repoA, 'README.md') } },
          { name: 'read_file', args: { Path: path.join(repoB, 'package.json') } },
        ],
      }),
    )
    // Last 16 lines: back to general chat
    for (let i = 0; i < 8; i++) {
      const iso = new Date(baseTs + 60_000 + i * 1000).toISOString()
      lines.push(
        JSON.stringify({
          step_index: 31 + i * 2,
          type: 'USER_INPUT',
          status: 'DONE',
          created_at: iso,
          content: `<USER_REQUEST>\n继续聊 ${i}\n</USER_REQUEST>`,
        }),
      )
      lines.push(
        JSON.stringify({
          step_index: 32 + i * 2,
          type: 'PLANNER_RESPONSE',
          status: 'DONE',
          created_at: iso,
          content: `收到 ${i}`,
        }),
      )
    }
    fs.writeFileSync(path.join(logsDir, 'transcript.jsonl'), `${lines.join('\n')}\n`, 'utf8')
    fs.writeFileSync(
      path.join(agyRoot, 'history.jsonl'),
      `${JSON.stringify({
        conversationId: convId,
        workspace: home,
        display: '日常记录 0',
        timestamp: baseTs,
      })}\n`,
      'utf8',
    )

    const sid = `host:agy:${convId}`
    const inspector1 = new HostTaskInspector({ homeDir: home })
    const initial = inspector1.discoverHostSessions(true).find(s => s.id === sid)
    expect(initial?.cwd).toBe(home)
    expect(initial?.workspaces?.[0]).toBe(home)

    // Opening full transcript must NOT hijack primary cwd from $HOME to repoA
    const loaded = inspector1.readHostSessionEvents(sid)
    expect(loaded?.session.cwd).toBe(home)
    expect(loaded?.session.workspaces).toEqual([home, repoA, repoB])

    // Subsequent poll on the same Hub keeps primary cwd anchored to $HOME
    const polled = inspector1.discoverHostSessions(true).find(s => s.id === sid)
    expect(polled?.cwd).toBe(home)
    expect(polled?.workspaces).toEqual([home, repoA, repoB])

    // Fresh inspector (simulating Hub restart) still places session under $HOME
    const inspector2 = new HostTaskInspector({ homeDir: home })
    const afterRestart = inspector2.discoverHostSessions(true).find(s => s.id === sid)
    expect(afterRestart?.cwd).toBe(home)
  })

  it('still selects explicit project workspace from conversation_summaries.db over $HOME and keeps it stable', () => {
    const root = makeTempDir('lework-agy-summary-ws-')
    const home = path.join(root, 'home', 'bob')
    const repoA = path.join(home, 'my-projects', 'app-alpha')
    const repoB = path.join(home, 'my-projects', 'app-beta')
    fs.mkdirSync(repoA, { recursive: true })
    fs.mkdirSync(repoB, { recursive: true })

    const convId = 'agy-summary-ws-001'
    const agyRoot = path.join(home, '.gemini', 'antigravity-cli')
    const logsDir = path.join(agyRoot, 'brain', convId, '.system_generated', 'logs')
    fs.mkdirSync(logsDir, { recursive: true })

    const req = createRequire(import.meta.url)
    const { DatabaseSync } = req('node:sqlite') as {
      DatabaseSync: new (p: string) => { exec: (sql: string) => void; close: () => void }
    }
    const db = new DatabaseSync(path.join(agyRoot, 'conversation_summaries.db'))
    db.exec(`
      CREATE TABLE conversation_summaries (
        conversation_id TEXT PRIMARY KEY,
        title TEXT,
        workspace_uris TEXT,
        parent_conversation_id TEXT,
        nesting_depth INTEGER
      );
      INSERT INTO conversation_summaries VALUES (
        '${convId}',
        'Alpha Refactor',
        '${JSON.stringify([`file://${home}`, `file://${repoA}`])}',
        NULL,
        0
      );
    `)
    db.close()

    const iso = new Date(Date.now() - 120_000).toISOString()
    fs.writeFileSync(
      path.join(logsDir, 'transcript.jsonl'),
      [
        JSON.stringify({
          step_index: 0,
          type: 'USER_INPUT',
          status: 'DONE',
          created_at: iso,
          content: '<USER_REQUEST>\n检查依赖\n</USER_REQUEST>',
        }),
        JSON.stringify({
          step_index: 1,
          type: 'PLANNER_RESPONSE',
          status: 'DONE',
          created_at: iso,
          content: '已核对',
          tool_calls: [{ name: 'read_file', args: { Path: path.join(repoB, 'README.md') } }],
        }),
      ].join('\n') + '\n',
      'utf8',
    )

    const sid = `host:agy:${convId}`
    const inspector = new HostTaskInspector({ homeDir: home })
    const discovered = inspector.discoverHostSessions(true).find(s => s.id === sid)
    expect(discovered?.cwd).toBe(repoA)
    expect(discovered?.workspaces).toEqual([repoA, repoB])

    const loaded = inspector.readHostSessionEvents(sid)
    expect(loaded?.session.cwd).toBe(repoA)
    expect(loaded?.session.workspaces).toEqual([repoA, repoB])
  })

  it('keeps a Claude $HOME session anchored to $HOME after full transcript parsing reads another repo', () => {
    const root = makeTempDir('lework-claude-cwd-stable-')
    const home = path.join(root, 'home', 'carol')
    const repoA = path.join(home, 'my-projects', 'service-x')
    fs.mkdirSync(repoA, { recursive: true })

    const projDir = path.join(home, '.claude', 'projects', '-home-carol')
    fs.mkdirSync(projDir, { recursive: true })
    const nativeId = 'claude-home-stable-001'
    const iso = new Date(Date.now() - 120_000).toISOString()
    fs.writeFileSync(
      path.join(projDir, `${nativeId}.jsonl`),
      [
        JSON.stringify({
          type: 'user',
          cwd: home,
          timestamp: iso,
          message: { role: 'user', content: '帮我看看服务配置' },
        }),
        JSON.stringify({
          type: 'assistant',
          cwd: home,
          timestamp: iso,
          message: {
            role: 'assistant',
            content: [
              {
                type: 'tool_use',
                id: 'tu_1',
                name: 'Read',
                input: { file_path: path.join(repoA, 'config.ts') },
              },
            ],
          },
        }),
        JSON.stringify({
          type: 'assistant',
          cwd: home,
          timestamp: iso,
          message: { role: 'assistant', content: [{ type: 'text', text: '配置正常。' }] },
        }),
      ].join('\n') + '\n',
      'utf8',
    )

    const sid = `host:claude:${nativeId}`
    const inspector = new HostTaskInspector({ homeDir: home })
    expect(inspector.discoverHostSessions(true).find(s => s.id === sid)?.cwd).toBe(home)

    const loaded = inspector.readHostSessionEvents(sid)
    expect(loaded?.session.cwd).toBe(home)
    expect(loaded?.session.workspaces).toEqual([home, repoA])
    expect(inspector.discoverHostSessions(true).find(s => s.id === sid)?.cwd).toBe(home)
  })
})
