import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import type { AgentEvent, SessionMeta } from '@lework/protocol'
import zlib from 'node:zlib'
import { SessionManager } from '../src/session-manager.ts'
import { HostTaskInspector, overlayHostCancelledMarks } from '../src/storage/host-history.ts'
import { parseAgyTranscript } from '../src/storage/host-history/agy-history.ts'
import { parseClaudeTranscript } from '../src/storage/host-history/claude-history.ts'
import { parseCodexTranscript } from '../src/storage/host-history/codex-history.ts'
import { parseDshTranscript } from '../src/storage/host-history/dsh-history.ts'
import { SessionMetadataStore } from '../src/storage/session-metadata.ts'
import { TerminalBridge } from '../src/storage/terminal-bridge.ts'

describe('Explicit cancelled turn events & persistence', () => {
  const tempDirs: string[] = []
  const origLeworkHome = process.env.LEWORK_HOME

  function makeTmpDir(): string {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-cancel-ui-'))
    tempDirs.push(dir)
    return dir
  }

  afterEach(() => {
    if (origLeworkHome === undefined) {
      delete process.env.LEWORK_HOME
    } else {
      process.env.LEWORK_HOME = origLeworkHome
    }
    for (const d of tempDirs.splice(0)) {
      fs.rmSync(d, { recursive: true, force: true })
    }
  })

  it('Claude host parser emits exactly one turn.done(cancelled) even for paired interrupt records, and preserves multiple cancelled turns', () => {
    const dir = makeTmpDir()
    const file = path.join(dir, 'claude-cancel.jsonl')
    fs.writeFileSync(
      file,
      [
        JSON.stringify({
          type: 'user',
          uuid: 'u1',
          timestamp: '2026-12-07T08:00:00.000Z',
          message: { role: 'user', content: '帮我发版到生产环境' },
        }),
        JSON.stringify({
          type: 'assistant',
          uuid: 'a1',
          timestamp: '2026-12-07T08:00:05.000Z',
          message: {
            id: 'msg_1',
            role: 'assistant',
            stop_reason: 'tool_use',
            content: [{ type: 'tool_use', id: 'tc_1', name: 'Bash', input: { command: 'deploy.sh' } }],
          },
        }),
        // Claude Code often writes BOTH a tool_result interrupt AND a standalone user text interrupt
        JSON.stringify({
          type: 'user',
          uuid: 'int_1a',
          timestamp: '2026-12-07T08:00:10.000Z',
          message: {
            role: 'user',
            content: [
              {
                type: 'tool_result',
                tool_use_id: 'tc_1',
                is_error: true,
                content: '[Request interrupted by user for tool use]',
              },
            ],
          },
        }),
        JSON.stringify({
          type: 'user',
          uuid: 'int_1b',
          timestamp: '2026-12-07T08:00:10.200Z',
          message: {
            role: 'user',
            content: [{ type: 'text', text: '[Request interrupted by user]' }],
          },
        }),
        // Later Turn 2 is also cancelled
        JSON.stringify({
          type: 'user',
          uuid: 'u2',
          timestamp: '2026-12-07T08:10:00.000Z',
          message: { role: 'user', content: '改为先跑单测' },
        }),
        JSON.stringify({
          type: 'user',
          uuid: 'int_2',
          timestamp: '2026-12-07T08:10:08.000Z',
          message: { role: 'user', content: '[Request interrupted by user]' },
        }),
      ].join('\n') + '\n',
    )

    const parsed = parseClaudeTranscript('host:claude:c1', file)
    expect(parsed.isRunning).toBe(false)
    const cancelEvents = parsed.events.filter(
      (e): e is Extract<AgentEvent, { type: 'turn.done' }> =>
        e.type === 'turn.done' && e.stopReason === 'cancelled',
    )
    expect(cancelEvents).toHaveLength(2)
    expect(cancelEvents[0]!.ts).toBe(Date.parse('2026-12-07T08:00:10.000Z'))
    expect(cancelEvents[1]!.ts).toBe(Date.parse('2026-12-07T08:10:08.000Z'))

    // Chronological order: Turn 1 user -> tool -> tool.update -> cancel #1 -> Turn 2 user -> cancel #2
    const u2Idx = parsed.events.findIndex(e => e.type === 'message.user' && e.text === '改为先跑单测')
    const c1Idx = parsed.events.indexOf(cancelEvents[0]!)
    const c2Idx = parsed.events.indexOf(cancelEvents[1]!)
    expect(c1Idx).toBeLessThan(u2Idx)
    expect(c2Idx).toBeGreaterThan(u2Idx)
  })

  it('Codex, AGY, and DSH host parsers emit deduped turn.done(cancelled) events on aborted/cancelled turns', () => {
    const dir = makeTmpDir()

    // 1. Codex: interrupted turn_aborted emits cancelled; error turn_aborted does NOT emit cancelled
    const codexFile = path.join(dir, 'codex.jsonl')
    fs.writeFileSync(
      codexFile,
      [
        JSON.stringify({
          timestamp: '2026-12-07T08:00:00.000Z',
          type: 'response_item',
          payload: { type: 'message', id: 'u1', role: 'user', content: [{ type: 'input_text', text: '重构模块' }] },
        }),
        JSON.stringify({
          timestamp: '2026-12-07T08:00:05.000Z',
          type: 'event_msg',
          payload: { type: 'turn_aborted', reason: 'interrupted' },
        }),
        JSON.stringify({
          timestamp: '2026-12-07T08:00:06.000Z',
          type: 'event_msg',
          payload: { type: 'turn_aborted', reason: 'interrupted' },
        }),
        JSON.stringify({
          timestamp: '2026-12-07T08:01:00.000Z',
          type: 'response_item',
          payload: { type: 'message', id: 'u2', role: 'user', content: [{ type: 'input_text', text: '再试一次' }] },
        }),
        JSON.stringify({
          timestamp: '2026-12-07T08:01:05.000Z',
          type: 'event_msg',
          payload: { type: 'turn_aborted', reason: 'error' },
        }),
      ].join('\n') + '\n',
    )
    const codexParsed = parseCodexTranscript('host:codex:x1', codexFile)
    const codexCancels = codexParsed.events.filter(
      e => e.type === 'turn.done' && e.stopReason === 'cancelled',
    )
    expect(codexCancels).toHaveLength(1)

    // 2. AGY: consecutive CANCELLED planner + tool steps collapse into ONE turn.done(cancelled)
    const agyFile = path.join(dir, 'agy.jsonl')
    fs.writeFileSync(
      agyFile,
      [
        JSON.stringify({
          step_index: 0,
          type: 'USER_INPUT',
          created_at: '2026-12-07T08:00:00Z',
          content: '<USER_REQUEST>\n执行迁移脚本\n</USER_REQUEST>',
        }),
        JSON.stringify({
          step_index: 1,
          type: 'PLANNER_RESPONSE',
          status: 'CANCELLED',
          created_at: '2026-12-07T08:00:04Z',
          content: '准备开始…',
        }),
        JSON.stringify({
          step_index: 2,
          type: 'TOOL_RESPONSE',
          status: 'CANCELLED',
          created_at: '2026-12-07T08:00:05Z',
          content: '',
        }),
      ].join('\n') + '\n',
    )
    const agyParsed = parseAgyTranscript('host:agy:a1', agyFile)
    const agyCancels = agyParsed.events.filter(
      e => e.type === 'turn.done' && e.stopReason === 'cancelled',
    )
    expect(agyCancels).toHaveLength(1)

    // 3. DSH: turn/end with reason.kind = cancelled closes open tools & emits turn.done(cancelled)
    const dshFile = path.join(dir, 'session.v4.jsonl.zstd')
    const dshLines = [
      JSON.stringify({ type: 'session', id: 'd1', cwd: dir, createdAt: 1_730_000_000_000 }),
      JSON.stringify({ type: 'turn/start', time: 1_730_000_001_000 }),
      JSON.stringify({
        type: 'user/message',
        seq: 1,
        time: 1_730_000_001_000,
        data: { id: 'u1', source: { kind: 'user' }, content: [{ type: 'text', text: '跑全量回归' }] },
      }),
      JSON.stringify({
        type: 'tool/call',
        seq: 2,
        time: 1_730_000_002_000,
        data: { callId: 'tc_d1', name: 'Bash', arguments: '{"command":"pnpm test"}' },
      }),
      JSON.stringify({
        type: 'turn/end',
        seq: 3,
        time: 1_730_000_005_000,
        data: { reason: { kind: 'cancelled' } },
      }),
    ].join('\n') + '\n'
    fs.writeFileSync(dshFile, zlib.zstdCompressSync(Buffer.from(dshLines, 'utf8')))
    const dshParsed = parseDshTranscript('host:dsh:d1', dshFile)
    expect(dshParsed.isRunning).toBe(false)
    expect(
      dshParsed.events.some(
        e => e.type === 'tool.update' && e.toolCallId === 'tc_d1' && e.status === 'failed',
      ),
    ).toBe(true)
    expect(
      dshParsed.events.filter(e => e.type === 'turn.done' && e.stopReason === 'cancelled'),
    ).toHaveLength(1)
  })

  it('persists live host:agy cancel mark across Hub restarts, preserves monotonic seq, and dedupes later native cancel records', async () => {
    const home = makeTmpDir()
    const wsDir = path.join(home, 'work', 'demo')
    fs.mkdirSync(wsDir, { recursive: true })
    const metaPath = path.join(home, 'session-meta.json')
    const convId = '11223344-5566-4777-8888-99aabbccddee'
    const logsDir = path.join(home, '.gemini', 'antigravity-cli', 'brain', convId, '.system_generated', 'logs')
    fs.mkdirSync(logsDir, { recursive: true })
    const tpFile = path.join(logsDir, 'transcript.jsonl')

    const nowIso = new Date().toISOString().replace(/\.\d{3}Z$/, 'Z')
    fs.writeFileSync(
      tpFile,
      [
        JSON.stringify({
          step_index: 0,
          type: 'USER_INPUT',
          created_at: nowIso,
          content: '<USER_REQUEST>\n删除旧分支并部署\n</USER_REQUEST>',
        }),
        JSON.stringify({
          step_index: 1,
          type: 'PLANNER_RESPONSE',
          status: 'RUNNING',
          created_at: nowIso,
          tool_calls: [{ id: 'tc_deploy', name: 'run_command', args: { CommandLine: 'deploy.sh' } }],
        }),
      ].join('\n') + '\n',
    )

    const mockBridge = new TerminalBridge({
      homeDir: home,
      tmuxBin: '/opt/homebrew/bin/tmux',
      it2Bin: null,
      tmuxSocketPaths: ['/private/tmp/tmux-501/default'],
      isPidAlive: pid => pid === 51001,
      runCommand: async (bin, args) => {
        if (bin.endsWith('tmux') && args.includes('list-panes')) return '%9|/dev/ttys030|0\n'
        if (bin === 'ps' && args[0] === '-axo') return '51001 ttys030 agy -c\n'
        if (bin === 'lsof' || bin.endsWith('/lsof')) {
          return `p51001\nfcwd\nn${wsDir}\nf9\nn${home}/.gemini/antigravity-cli/presence/${convId}.lock\n`
        }
        if (bin.endsWith('tmux') && args.includes('capture-pane')) {
          return '⣷ Running...\n> \nesc to cancel\n'
        }
        return ''
      },
    })

    const emitted: AgentEvent[] = []
    const store1 = new SessionMetadataStore(metaPath)
    const inspector1 = new HostTaskInspector({
      homeDir: home,
      terminalBridge: mockBridge,
      callbacks: {
        onEvents: evs => emitted.push(...evs),
        onSessionUpdated: () => {},
      },
    })
    inspector1.setMetaStore(store1)

    const sid = `host:agy:${convId}`
    inspector1.retainWatch(sid)

    // Cancel live session: immediately emits turn.done(cancelled) and persists mark to session-meta.json
    const ok = await inspector1.cancelLiveHostSession(sid)
    expect(ok).toBe(true)
    const liveCancel = emitted.find(e => e.type === 'turn.done' && e.stopReason === 'cancelled')
    expect(liveCancel).toBeDefined()
    expect(liveCancel!.seq).toBe(2)

    // Even if AGY later flushes a CANCELLED TOOL_RESPONSE + a new Turn 2 user prompt:
    // seq stays monotonic, native duplicate cancel is deduped, and Turn 1's cancel stays right before Turn 2!
    fs.appendFileSync(
      tpFile,
      [
        JSON.stringify({
          step_index: 2,
          type: 'TOOL_RESPONSE',
          status: 'CANCELLED',
          created_at: nowIso,
          content: 'Command terminated by user',
        }),
        JSON.stringify({
          step_index: 3,
          type: 'USER_INPUT',
          created_at: nowIso,
          content: '<USER_REQUEST>\n改做只读检查\n</USER_REQUEST>',
        }),
      ].join('\n') + '\n',
    )

    inspector1.releaseWatch(sid)
    inspector1.stopAllWatches()

    // Simulate full Hub restart with fresh SessionMetadataStore + HostTaskInspector
    const store2 = new SessionMetadataStore(metaPath)
    const inspector2 = new HostTaskInspector({ homeDir: home })
    inspector2.setMetaStore(store2)

    const reloaded = inspector2.readHostSessionEvents(sid)
    expect(reloaded).not.toBeNull()
    const cancelsAfterRestart = reloaded!.events.filter(
      e => e.type === 'turn.done' && e.stopReason === 'cancelled',
    )
    expect(cancelsAfterRestart).toHaveLength(1)
    expect(cancelsAfterRestart[0]!.seq).toBe(2)

    const seqs = reloaded!.events.map(e => e.seq)
    expect(seqs).toEqual(seqs.map((_, i) => i))

    const turn2Idx = reloaded!.events.findIndex(
      e => e.type === 'message.user' && e.text === '改做只读检查',
    )
    expect(turn2Idx).toBeGreaterThan(2)

    // Direct unit check for overlayHostCancelledMarks dedup
    const rawWithNative: AgentEvent[] = [
      { seq: 0, sessionId: sid, ts: 100, type: 'message.user', messageId: 'u0', text: 'hi' },
      { seq: 1, sessionId: sid, ts: 200, type: 'turn.done', turnId: 'native', stopReason: 'cancelled' },
    ]
    const overlaid = overlayHostCancelledMarks(sid, rawWithNative, [
      { afterRawCount: 1, ts: 150, turnId: 'host_cancel_150' },
    ])
    expect(overlaid.filter(e => e.type === 'turn.done')).toHaveLength(1)
  })

  it('SessionManager.cancel guarantees one turn.done(cancelled), closes open tools, and suppresses late abort errors', async () => {
    const tmp = makeTmpDir()
    const wsDir = path.join(tmp, 'ws')
    const leworkHome = path.join(tmp, 'lework-home')
    fs.mkdirSync(wsDir, { recursive: true })
    fs.mkdirSync(leworkHome, { recursive: true })
    process.env.LEWORK_HOME = leworkHome

    let emitFn: ((body: any) => void) | null = null
    let releaseTurn: (() => void) | null = null
    const events: AgentEvent[] = []
    const updates: SessionMeta[] = []

    const sm = new SessionManager(
      [wsDir],
      [
        {
          id: 'codex',
          displayName: 'Codex',
          kind: 'cli',
          probe: async () => ({ installed: true, ready: true }),
          capabilities: () => ({
            permissions: true,
            images: true,
            modelSwitch: true,
            modes: true,
            history: true,
            cancel: true,
          }),
          openSession: async init => {
            emitFn = init.emit
            return {
              sessionId: init.sessionId,
              cwd: init.cwd,
              prompt: async turnId => {
                init.emit({ type: 'session.state', state: 'running' })
                init.emit({
                  type: 'tool.call',
                  toolCallId: 'tc_open',
                  title: 'Bash',
                  kind: 'execute',
                  status: 'in_progress',
                  input: 'npm run deploy',
                })
                await new Promise<void>(r => {
                  releaseTurn = r
                })
                // Simulate a misbehaving adapter emitting a late error + end_turn during cancel teardown
                init.emit({ type: 'error', message: 'aborted by signal' })
                init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
              },
              cancel: async () => {
                setTimeout(() => releaseTurn?.(), 15)
              },
              respondPermission: async () => {},
              close: async () => releaseTurn?.(),
            }
          },
        },
      ],
      {
        onEvent: ev => events.push(ev),
        onSessionUpdated: m => updates.push(m),
      },
    )

    const sess = await sm.createSession({ engineId: 'codex', cwd: wsDir })
    await sm.prompt(sess.id, '执行部署任务')
    await sm.cancel(sess.id)

    // Wait for delayed late teardown events from the adapter
    await new Promise(r => setTimeout(r, 60))

    const snap = sm.subscribeSnapshot(sess.id, -1)
    const cancelDones = snap.events.filter(
      e => e.type === 'turn.done' && e.stopReason === 'cancelled',
    )
    expect(cancelDones).toHaveLength(1)
    // No bogus end_turn or error leaked after cancel
    expect(snap.events.filter(e => e.type === 'turn.done')).toHaveLength(1)
    expect(snap.events.filter(e => e.type === 'error')).toHaveLength(0)
    // Open tool was closed cleanly as failed ('已停止')
    expect(
      snap.events.some(
        e =>
          e.type === 'tool.update' &&
          e.toolCallId === 'tc_open' &&
          e.status === 'failed' &&
          e.output === '已停止',
      ),
    ).toBe(true)
    expect(emitFn).not.toBeNull()
    expect(updates.at(-1)?.state).toBe('idle')

    await sm.closeAll()
  })
})
