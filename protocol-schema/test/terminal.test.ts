import { describe, expect, it } from 'vitest'
import {
  Methods,
  Notifications,
  TERMINAL_CAPABILITY,
  TerminalLaunchMode,
  TerminalTargetKind,
} from '../src/index.ts'

describe('integrated terminal protocol schemas', () => {
  it('validates terminal.open request and response contracts', () => {
    expect(TERMINAL_CAPABILITY).toBe('terminal.v1')
    expect(TerminalLaunchMode.options).toEqual(['auto', 'engine', 'shell'])
    expect(TerminalTargetKind.options).toEqual(['engine_cli', 'tmux_attach', 'shell'])

    const req = Methods['terminal.open'].params.parse({
      sessionId: 'host:agy:conv-123',
      mode: 'auto',
      cols: 120,
      rows: 32,
      reuseExisting: true,
    })
    expect(req.cols).toBe(120)
    expect(req.mode).toBe('auto')

    const res = Methods['terminal.open'].result.parse({
      terminal: {
        terminalId: 'term_abc123',
        sessionId: 'host:agy:conv-123',
        engineId: 'agy',
        targetKind: 'engine_cli',
        title: 'AGY · lework',
        cwd: '/Users/dev/lework',
        commandPreview: 'agy --conversation conv-123',
        cols: 120,
        rows: 32,
        running: true,
        createdAt: 1_760_000_000_000,
      },
      replayDataBase64: 'SGVsbG8gdGVybWluYWw=',
      replaySeq: 1,
    })
    expect(res.terminal.targetKind).toBe('engine_cli')
    expect(res.replaySeq).toBe(1)
  })

  it('validates terminal.write, terminal.resize, terminal.close and notifications', () => {
    expect(
      Methods['terminal.write'].params.parse({
        terminalId: 'term_1',
        data: 'git status\r',
      }),
    ).toEqual({ terminalId: 'term_1', data: 'git status\r' })

    expect(
      Methods['terminal.resize'].params.parse({
        terminalId: 'term_1',
        cols: 140,
        rows: 40,
      }),
    ).toEqual({ terminalId: 'term_1', cols: 140, rows: 40 })

    expect(
      Notifications['terminal.output'].parse({
        terminalId: 'term_1',
        seq: 42,
        dataBase64: 'ZWZmb3J0',
      }).seq,
    ).toBe(42)

    expect(
      Notifications['terminal.exited'].parse({
        terminalId: 'term_1',
        exitCode: 0,
      }).exitCode,
    ).toBe(0)
  })
})
