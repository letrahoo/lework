import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import type { AgentEvent, AgentEventBody } from '@lework/protocol'
import { AgyEngineAdapter, parseElicitationQuestions } from '../src/engines/agy-adapter.ts'
import { parseAgyTranscript } from '../src/storage/host-history/agy-history.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import {
  TerminalBridge,
  TerminalApprovalError,
  parseTerminalAskQuestionPrompt,
  type TerminalCommandRunner,
} from '../src/storage/terminal-bridge.ts'

const tmpDirs: string[] = []
function mkTmpDir(prefix = 'lework-askq-'): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

let prevHome: string | undefined
let prevLeworkHome: string | undefined

beforeEach(() => {
  prevHome = process.env.HOME
  prevLeworkHome = process.env.LEWORK_HOME
  const fakeHome = mkTmpDir('lework-askq-home-')
  process.env.HOME = fakeHome
  process.env.LEWORK_HOME = path.join(fakeHome, '.lework')
})

afterEach(() => {
  if (prevHome === undefined) delete process.env.HOME
  else process.env.HOME = prevHome
  if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
  else process.env.LEWORK_HOME = prevLeworkHome
  while (tmpDirs.length > 0) {
    fs.rmSync(tmpDirs.pop()!, { recursive: true, force: true })
  }
})

function createMockMultiSelectAgyAcp(dir: string): string {
  const binPath = path.join(dir, 'mock-agy-askq.mjs')
  fs.writeFileSync(
    binPath,
    `#!/usr/bin/env node
import readline from 'node:readline'

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
let nextOutId = 200
const waiters = new Map()
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
const callClient = (method, params) => new Promise((resolve, reject) => {
  const id = nextOutId++
  waiters.set(id, { resolve, reject })
  send({ jsonrpc: '2.0', id, method, params })
})

rl.on('line', async line => {
  const trimmed = line.trim()
  if (!trimmed) return
  const msg = JSON.parse(trimmed)
  if (msg.id !== undefined && ('result' in msg || 'error' in msg)) {
    const w = waiters.get(msg.id)
    if (w) {
      waiters.delete(msg.id)
      if (msg.error) w.reject(new Error(msg.error.message || 'err'))
      else w.resolve(msg.result)
    }
    return
  }
  const { id, method } = msg
  if (method === 'initialize') {
    send({ jsonrpc: '2.0', id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true } } })
    return
  }
  if (method === 'session/new') {
    send({ jsonrpc: '2.0', id, result: { sessionId: 'acp-askq-1' } })
    return
  }
  if (method === 'session/set_model' || method === 'session/set_mode' || method === 'session/set_config_option' || method === 'session/close') {
    send({ jsonrpc: '2.0', id, result: {} })
    return
  }
  if (method === 'session/prompt') {
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'acp-askq-1',
        update: {
          sessionUpdate: 'tool_call',
          toolCallId: 'tc_ask_1',
          title: 'Ask question',
          kind: 'other',
          status: 'in_progress',
          rawInput: {
            questions: [
              {
                question: '需要同步优化哪些端？',
                is_multi_select: true,
                options: ['(Recommended) iOS', 'Android', 'Desktop'],
              },
            ],
          },
        },
      },
    })
    const res = await callClient('elicitation/create', {
      sessionId: 'acp-askq-1',
      toolCallId: 'tc_ask_1',
      mode: 'form',
      message: '请选择目标平台',
      requestedSchema: {
        type: 'object',
        properties: {
          q0: {
            type: 'array',
            title: '需要同步优化哪些端？',
            minItems: 2,
            items: {
              anyOf: [
                { const: 'ios', title: '(Recommended) iOS' },
                { const: 'android', title: 'Android' },
                { const: 'desktop', title: 'Desktop' },
              ],
            },
          },
          q0_other: { type: 'string', title: 'Other' },
        },
      },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'acp-askq-1',
        update: {
          sessionUpdate: 'tool_call_update',
          toolCallId: 'tc_ask_1',
          status: 'completed',
          rawOutput: JSON.stringify(res),
        },
      },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'acp-askq-1',
        update: {
          sessionUpdate: 'agent_message_chunk',
          content: { type: 'text', text: 'RESULT=' + JSON.stringify(res) },
        },
      },
    })
    send({ jsonrpc: '2.0', id, result: { stopReason: 'end_turn' } })
  }
})
`,
    { mode: 0o755 },
  )
  return binPath
}

describe('AGY ACP ask_question normalization & multi-select elicitation', () => {
  it('sorts qN keys numerically in parseElicitationQuestions (q10 after q2)', () => {
    const parsed = parseElicitationQuestions({
      requestedSchema: {
        properties: {
          q1: { type: 'string', title: '第一题', oneOf: [{ const: 'a', title: 'A' }] },
          q10: { type: 'string', title: '第十题', oneOf: [{ const: 'j', title: 'J' }] },
          q2: { type: 'string', title: '第二题', oneOf: [{ const: 'b', title: 'B' }] },
          q2_other: { type: 'string', title: 'Other' },
        },
      },
    })
    expect(parsed.map(q => q.fieldKey)).toEqual(['q1', 'q2', 'q10'])
    expect(parsed[1]?.otherFieldKey).toBe('q2_other')
  })

  it('normalizes "Ask question" tool title to "Question", emits multiSelect=true, enforces minItems before clearing pending map, and submits combined optionIds + customInput', async () => {
    const dir = mkTmpDir()
    const bin = createMockMultiSelectAgyAcp(dir)
    const emitted: AgentEventBody[] = []
    let validationErr = ''

    const adapter = new AgyEngineAdapter({ binary: bin, transport: 'acp' })
    const sess = await adapter.openSession({
      sessionId: 'sess_agy_multi',
      cwd: dir,
      emit: ev => {
        emitted.push(ev)
        if (ev.type === 'permission.requested' && ev.interactionKind === 'question') {
          // First attempt with only 1 option violates minItems=2 -> must reject WITHOUT dropping pending state
          void sess
            .respondPermission(ev.requestId, ev.options[0]!.id, undefined, [ev.options[0]!.id])
            .catch(async err => {
              validationErr = err instanceof Error ? err.message : String(err)
              await sess.respondPermission(
                ev.requestId,
                ev.options[0]!.id,
                '同时补齐快捷键',
                [ev.options[0]!.id, ev.options[2]!.id],
              )
            })
        }
      },
    })

    await sess.prompt('turn_multi', 'ask')
    await sess.close()

    const toolCall = emitted.find(e => e.type === 'tool.call')
    expect(toolCall).toMatchObject({
      type: 'tool.call',
      toolCallId: 'tc_ask_1',
      title: 'Question',
    })

    const permEv = emitted.find(e => e.type === 'permission.requested')
    expect(permEv).toMatchObject({
      type: 'permission.requested',
      toolCallId: 'tc_ask_1',
      interactionKind: 'question',
      allowCustomInput: true,
      multiSelect: true,
    })

    expect(validationErr).toContain('至少需要选择或输入 2 项')

    const reply = emitted
      .filter((e): e is Extract<AgentEventBody, { type: 'message.assistant.delta' }> => e.type === 'message.assistant.delta')
      .map(e => e.text)
      .join('')
    expect(reply).toContain('"action":"accept"')
    expect(reply).toContain('"q0":["ios","desktop"]')
    expect(reply).toContain('"q0_other":"同时补齐快捷键"')
  })
})

describe('Host terminal native AGY ask_question detection, delivery & fallback', () => {
  it('extracts pendingAskQuestion from transcript.jsonl without truncating long Chinese options and clears it once answered', () => {
    const dir = mkTmpDir('lework-agy-transcript-')
    const filePath = path.join(dir, 'transcript.jsonl')
    const longOpt1 = `(Recommended) 顶栏右上角快捷图标弹出独立底部面板（分组卡片展示），并在新对话空白首页保留高频快捷入口 ${'详情说明'.repeat(120)}`
    const longOpt2 = `保留抽屉内折叠列表，同时在输入框工具栏增加直达按钮 ${'补充细节'.repeat(120)}`
    const openLines = [
      JSON.stringify({
        type: 'USER_INPUT',
        step_index: 1,
        created_at: '2026-12-10T12:00:00.000Z',
        content: '<USER_REQUEST>\n优化手机端入口\n</USER_REQUEST>',
      }),
      JSON.stringify({
        type: 'PLANNER_RESPONSE',
        step_index: 2,
        created_at: '2026-12-10T12:00:05.000Z',
        tool_calls: [
          {
            id: 'call_askq_99',
            name: 'default_api:ask_question',
            args: {
              questions: [
                {
                  question: '手机端「服务与快捷入口」的呈现位置希望怎么优化？',
                  is_multi_select: false,
                  options: [longOpt1, longOpt2],
                },
              ],
            },
          },
        ],
      }),
    ]
    fs.writeFileSync(filePath, openLines.join('\n') + '\n', 'utf8')

    const openParsed = parseAgyTranscript('host:agy:conv_long', filePath)
    expect(openParsed.pendingAskQuestion).toBeDefined()
    expect(openParsed.pendingAskQuestion?.toolCallId).toBe('call_askq_99')
    expect(openParsed.pendingAskQuestion?.questions).toHaveLength(1)
    expect(openParsed.pendingAskQuestion?.questions[0]?.options).toEqual([longOpt1, longOpt2])
    const toolEv = openParsed.events.find(e => e.type === 'tool.call')
    expect(toolEv?.type === 'tool.call' && toolEv.title).toBe('Question')
    // Must remain valid JSON despite exceeding the generic 1600-char cap
    expect(() => JSON.parse(toolEv?.type === 'tool.call' ? toolEv.input ?? '' : '')).not.toThrow()

    // Once TOOL_RESPONSE arrives, pendingAskQuestion clears
    fs.appendFileSync(
      filePath,
      JSON.stringify({
        type: 'TOOL_RESPONSE',
        step_index: 3,
        created_at: '2026-12-10T12:00:20.000Z',
        content: 'Selected: 1',
      }) + '\n',
      'utf8',
    )
    const closedParsed = parseAgyTranscript('host:agy:conv_long', filePath)
    expect(closedParsed.pendingAskQuestion).toBeUndefined()
  })

  it('detects wrapped CJK single-select and multi-select AGY TUI question prompts and ignores stale idle prompts', () => {
    const pendingSingle = {
      toolCallId: 'tc_ui_1',
      questions: [
        {
          question: '手机端「服务与快捷入口」的呈现位置希望怎么优化？',
          isMultiSelect: false,
          options: [
            '(Recommended) 顶栏右上角快捷图标弹出独立底部面板',
            '保留抽屉内独立分组卡片',
          ],
        },
        {
          question: '是否需要同步优化桌面端入口？',
          isMultiSelect: true,
          options: ['需要同步优化桌面端', '仅调整移动端', '附带快捷键支持'],
        },
      ],
    }

    // Q1 wrapped across narrow terminal columns
    const screenQ1 = [
      '╭──────────────────────────────────────────────╮',
      '│ 1/2 手机端「服务与快捷入口」的呈现位置        │',
      '│ 希望怎么优化？                                │',
      '│ ❯ 1. (Recommended) 顶栏右上角快捷图标弹出独立 │',
      '│      底部面板                                 │',
      '│   2. 保留抽屉内独立分组卡片                    │',
      '│   3. Other...                                 │',
      '│ Enter select · Esc skip                       │',
      '╰──────────────────────────────────────────────╯',
    ]
    const det1 = parseTerminalAskQuestionPrompt('conv-1', screenQ1, pendingSingle)
    expect(det1).toBeDefined()
    expect(det1?.requestId).toMatch(/^tty_perm_askq_/)
    expect(det1?.interactionKind).toBe('question')
    expect(det1?.allowCustomInput).toBe(true)
    expect(det1?.multiSelect).toBe(false)
    expect(det1?.title).toBe('请确认问题 (1/2)：手机端「服务与快捷入口」的呈现位置希望怎么优化？')
    expect(det1?.options.map(o => o.id)).toEqual(['tty_askq_opt:0', 'tty_askq_opt:1'])
    expect(det1?.askQuestionMeta?.questionIndex).toBe(0)
    expect(det1?.askQuestionMeta?.cursorIndex).toBe(0)

    // Q2 multi-select with option 1 already checked and cursor on option 2
    const screenQ2 = [
      '2/2 是否需要同步优化桌面端入口？',
      '  [x] 1. 需要同步优化桌面端',
      '❯ [ ] 2. 仅调整移动端',
      '  [ ] 3. 附带快捷键支持',
      '  [ ] 4. Other',
      'Space toggle · Enter submit · Esc cancel',
    ]
    const det2 = parseTerminalAskQuestionPrompt('conv-1', screenQ2, pendingSingle)
    expect(det2?.multiSelect).toBe(true)
    expect(det2?.askQuestionMeta?.questionIndex).toBe(1)
    expect(det2?.askQuestionMeta?.cursorIndex).toBe(1)
    expect(det2?.askQuestionMeta?.checkedIndices).toEqual([0])

    // Idle empty shell/composer screen with no menu affordances must NOT match
    const idleScreen = ['Done!', '❯ ']
    expect(parseTerminalAskQuestionPrompt('conv-1', idleScreen, pendingSingle)).toBeUndefined()
  })

  it('delivers tmux navigation, Space toggles, and write-in keys for host AGY ask_question and blocks chat injection while open', async () => {
    const fakeHome = mkTmpDir('lework-tb-home-')
    const convId = 'conv-live-askq-1234'
    const pending = {
      toolCallId: 'tc_live_1',
      questions: [
        {
          question: '选择需要启用的检查项',
          isMultiSelect: true,
          options: ['TypeScript 类型检查', 'Hub 单元测试', 'KMP 桌面编译'],
        },
      ],
    }

    let screenLines = [
      '选择需要启用的检查项',
      '❯ [x] 1. TypeScript 类型检查',
      '  [ ] 2. Hub 单元测试',
      '  [ ] 3. KMP 桌面编译',
      '  [ ] 4. Other',
      'Space toggle · Enter submit',
    ]
    const sentKeyCalls: string[][] = []

    const runner: TerminalCommandRunner = async (bin, args) => {
      if (bin === 'tmux' && args.includes('list-panes')) {
        return '%9\t/dev/ttys009\t0\n'
      }
      if (bin === 'ps') {
        return `4242 ttys009 agy --conversation ${convId}\n`
      }
      if (bin === 'lsof') {
        return ''
      }
      if (bin === 'tmux' && args.includes('capture-pane')) {
        return screenLines.join('\n')
      }
      if (bin === 'tmux' && args.includes('send-keys')) {
        sentKeyCalls.push(args)
        // Once final Enter arrives after writing custom input, clear screen to simulate dismissed dialog
        if (args[args.length - 1] === 'Enter' && sentKeyCalls.some(c => c.includes('额外跑安卓构建'))) {
          screenLines = ['⣷ Running checks...']
        }
        return ''
      }
      return ''
    }

    const bridge = new TerminalBridge({
      homeDir: fakeHome,
      runCommand: runner,
      isPidAlive: pid => pid === 4242,
      selfPid: 99999,
      tmuxBin: 'tmux',
      it2Bin: null,
      lsofBin: 'lsof',
    })

    const inspected = await bridge.inspectSessionTerminal({
      nativeId: convId,
      engineId: 'agy',
      pendingAskQuestion: pending,
    })
    expect(inspected?.targetReachable).toBe(true)
    const prompt = inspected?.pendingPermission
    expect(prompt?.requestId).toMatch(/^tty_perm_askq_/)
    expect(prompt?.multiSelect).toBe(true)

    // Raw prompt injection must be blocked while ask_question is open
    await expect(
      bridge.sendPromptToSession(
        { nativeId: convId, engineId: 'agy', pendingAskQuestion: pending },
        'hello while waiting',
      ),
    ).rejects.toThrow(TerminalApprovalError)

    // Submit option 0 (already checked -> should NOT untoggle!), option 2 (needs 2x Down + Space), + custom write-in
    const ok = await bridge.sendPermissionKeystroke(
      { nativeId: convId, engineId: 'agy', pendingAskQuestion: pending },
      'tty_askq_opt:0',
      prompt!.requestId,
      '额外跑安卓构建',
      ['tty_askq_opt:0', 'tty_askq_opt:2'],
    )
    expect(ok).toBe(true)

    const keys = sentKeyCalls.map(c => c[c.length - 1])
    // Cursor starts at 0 -> skips 0 (already checked) -> moves Down, Down to 2 -> Space -> moves Down to 3 (Other) -> Enter -> literal text -> Enter
    expect(keys).toEqual(['Down', 'Down', 'Space', 'Down', 'Enter', '额外跑安卓构建', 'Enter'])
  })

  it('untoggles previously checked multi-select options omitted from optionIds when delivering terminal decision', async () => {
    const fakeHome = mkTmpDir('lework-tb-untoggle-')
    const convId = 'conv-live-askq-untoggle'
    const pending = {
      toolCallId: 'tc_untoggle_1',
      questions: [
        {
          question: '需要保留哪些目标？',
          isMultiSelect: true,
          options: ['iOS', 'Android', 'Desktop'],
        },
      ],
    }

    let screenLines = [
      '需要保留哪些目标？',
      '  ☑ 1. iOS',
      '❯ ☐ 2. Android',
      '  ☑ 3. Desktop',
      '  ☐ 4. Other',
      'Space toggle · Enter submit',
    ]
    const sentKeyCalls: string[][] = []

    const runner: TerminalCommandRunner = async (bin, args) => {
      if (bin === 'tmux' && args.includes('list-panes')) return '%10\t/dev/ttys010\t0\n'
      if (bin === 'ps') return `4343 ttys010 agy --conversation ${convId}\n`
      if (bin === 'lsof') return ''
      if (bin === 'tmux' && args.includes('capture-pane')) return screenLines.join('\n')
      if (bin === 'tmux' && args.includes('send-keys')) {
        sentKeyCalls.push(args)
        if (args[args.length - 1] === 'Enter') {
          screenLines = ['⣷ Applying...']
        }
        return ''
      }
      return ''
    }

    const bridge = new TerminalBridge({
      homeDir: fakeHome,
      runCommand: runner,
      isPidAlive: pid => pid === 4343,
      selfPid: 99999,
      tmuxBin: 'tmux',
      it2Bin: null,
      lsofBin: 'lsof',
    })

    const inspected = await bridge.inspectSessionTerminal({
      nativeId: convId,
      engineId: 'agy',
      pendingAskQuestion: pending,
    })
    const prompt = inspected?.pendingPermission
    expect(prompt?.askQuestionMeta?.cursorIndex).toBe(1)
    expect(prompt?.askQuestionMeta?.checkedIndices).toEqual([0, 2])

    // User deselects 0 (iOS), selects 1 (Android), and keeps 2 (Desktop) checked
    const ok = await bridge.sendPermissionKeystroke(
      { nativeId: convId, engineId: 'agy', pendingAskQuestion: pending },
      'tty_askq_opt:1',
      prompt!.requestId,
      undefined,
      ['tty_askq_opt:1', 'tty_askq_opt:2'],
    )
    expect(ok).toBe(true)

    const keys = sentKeyCalls.map(c => c[c.length - 1])
    // Cursor starts at 1 -> Up to 0 -> Space (uncheck iOS) -> Down to 1 -> Space (check Android) -> Enter
    expect(keys).toEqual(['Up', 'Space', 'Down', 'Space', 'Enter'])
  })

  it('does not falsely mark a reachable AGY terminal session idle while pendingAskQuestion is still open', async () => {
    const fakeHome = mkTmpDir('lework-host-askq-not-idle-')
    const convId = 'conv-askq-stay-active'
    const logDir = path.join(fakeHome, '.gemini', 'antigravity-cli', 'brain', convId, '.system_generated', 'logs')
    fs.mkdirSync(logDir, { recursive: true })
    const transcriptFile = path.join(logDir, 'transcript.jsonl')
    const oldIso = new Date(Date.now() - 30_000).toISOString()
    fs.writeFileSync(
      transcriptFile,
      [
        JSON.stringify({
          type: 'USER_INPUT',
          step_index: 1,
          created_at: oldIso,
          content: '<USER_REQUEST>\n帮我决定方案\n</USER_REQUEST>',
        }),
        JSON.stringify({
          type: 'PLANNER_RESPONSE',
          step_index: 2,
          created_at: oldIso,
          tool_calls: [
            {
              id: 'tc_stay_active',
              name: 'default_api:ask_question',
              args: {
                questions: [
                  {
                    question: '选择发布通道',
                    is_multi_select: false,
                    options: ['Beta', 'Stable'],
                  },
                ],
              },
            },
          ],
        }),
      ].join('\n') + '\n',
      'utf8',
    )
    // Backdate file mtime beyond AGY_TERMINAL_IDLE_FILE_MS (8s)
    const staleDate = new Date(Date.now() - 20_000)
    fs.utimesSync(transcriptFile, staleDate, staleDate)

    const runner: TerminalCommandRunner = async (bin, args) => {
      if (bin === 'tmux' && args.includes('list-panes')) return '%11\t/dev/ttys011\t0\n'
      if (bin === 'ps' && args.includes('pid=,tty=,command=')) {
        return `6666 ttys011 agy --conversation ${convId}\n`
      }
      if (bin === 'lsof') return ''
      // Simulate scrolled/minimal pane where neither spinner nor TUI menu is currently parsed
      if (bin === 'tmux' && args.includes('capture-pane')) return 'waiting for input...\n'
      return ''
    }

    const updatedStates: string[] = []
    const bridge = new TerminalBridge({
      homeDir: fakeHome,
      runCommand: runner,
      isPidAlive: pid => pid === 6666,
      selfPid: 99999,
      tmuxBin: 'tmux',
      it2Bin: null,
      lsofBin: 'lsof',
    })
    const inspector = new HostTaskInspector({
      homeDir: fakeHome,
      terminalBridge: bridge,
      callbacks: {
        onEvents: () => undefined,
        onSessionUpdated: meta => updatedStates.push(meta.state),
      },
    })

    inspector.discoverHostSessions(true)
    const sid = `host:agy:${convId}`
    inspector.retainWatch(sid)

    // Poll 3 consecutive times (exceeding consecutiveIdleTerminalPolls >= 2 threshold)
    await inspector.syncTerminalNow(sid)
    await inspector.syncTerminalNow(sid)
    await inspector.syncTerminalNow(sid)

    expect(updatedStates).not.toContain('idle')
    expect(inspector.getHostSession(sid)?.meta.state).toBe('running')

    inspector.stopAllWatches()
  })

  it('surfaces read-only unmanaged question banner ONLY when a live AGY process locks the conversation, not for closed history', async () => {
    const fakeHome = mkTmpDir('lework-host-unmanaged-')
    const convId = 'conv-unmanaged-askq'
    const logDir = path.join(fakeHome, '.gemini', 'antigravity-cli', 'brain', convId, '.system_generated', 'logs')
    fs.mkdirSync(logDir, { recursive: true })
    fs.writeFileSync(
      path.join(logDir, 'transcript.jsonl'),
      [
        JSON.stringify({
          type: 'USER_INPUT',
          step_index: 1,
          created_at: new Date().toISOString(),
          content: '<USER_REQUEST>\n帮我看方案\n</USER_REQUEST>',
        }),
        JSON.stringify({
          type: 'PLANNER_RESPONSE',
          step_index: 2,
          created_at: new Date().toISOString(),
          tool_calls: [
            {
              id: 'tc_unmanaged_1',
              name: 'default_api:ask_question',
              args: {
                questions: [
                  {
                    question: '要优先保留哪种布局？',
                    is_multi_select: false,
                    options: ['(Recommended) 底部弹出面板', '侧边抽屉折叠'],
                  },
                ],
              },
            },
          ],
        }),
      ].join('\n') + '\n',
      'utf8',
    )

    let agyProcessAlive = false
    const runner: TerminalCommandRunner = async (bin, args) => {
      if (bin === 'tmux' && args.includes('list-panes')) return ''
      if (bin === 'ps' && args.includes('pid=,tty=,command=')) {
        return agyProcessAlive ? `5555 ttys012 agy --conversation ${convId}\n` : ''
      }
      if (bin === 'ps' && args.includes('ppid=,command=')) {
        return '1 /Applications/Ghostty.app/Contents/MacOS/ghostty\n'
      }
      return ''
    }

    const emitted: AgentEvent[] = []
    const bridge = new TerminalBridge({
      homeDir: fakeHome,
      runCommand: runner,
      isPidAlive: pid => agyProcessAlive && pid === 5555,
      selfPid: 99999,
      tmuxBin: 'tmux',
      it2Bin: null,
      lsofBin: 'lsof',
    })
    const inspector = new HostTaskInspector({
      homeDir: fakeHome,
      terminalBridge: bridge,
      callbacks: {
        onEvents: evs => emitted.push(...evs),
        onSessionUpdated: () => undefined,
      },
    })

    inspector.discoverHostSessions(true)
    const sid = `host:agy:${convId}`
    inspector.retainWatch(sid)

    // 1. Closed historical session (no live AGY process): must NOT emit ghost question banner!
    await inspector.syncTerminalNow(sid)
    expect(emitted.some(e => e.type === 'permission.requested')).toBe(false)

    // 2. Live AGY process running in Ghostty (unreachable terminal): emits read-only unmanaged question banner!
    agyProcessAlive = true
    await inspector.syncTerminalNow(sid)
    const permEv = emitted.find(
      (e): e is Extract<AgentEvent, { type: 'permission.requested' }> => e.type === 'permission.requested',
    )
    expect(permEv).toBeDefined()
    expect(permEv?.requestId).toMatch(/^tty_perm_unmanaged_askq_/)
    expect(permEv?.interactionKind).toBe('question')
    expect(permEv?.options).toEqual([])
    expect(permEv?.allowCustomInput).toBe(false)
    expect(permEv?.title).toContain('要优先保留哪种布局？')
    expect(permEv?.title).toContain('Ghostty')

    inspector.stopAllWatches()
  })
})
