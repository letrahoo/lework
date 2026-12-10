import { spawn, type ChildProcess } from 'node:child_process'
import type { Writable } from 'node:stream'
import { resolveTsnetBinaryPath } from '../auth/tsnet-manager.ts'
import { augmentedPathEnv, findExecutable, isExecutableFile } from '../platform/index.ts'

export interface PtySpawnOptions {
  command: string
  args: string[]
  cwd: string
  env?: NodeJS.ProcessEnv
  cols: number
  rows: number
  tsnetBinaryPath?: string | null
  onData: (chunk: Buffer) => void
  onExit: (exitCode?: number, signal?: string) => void
}

export interface PtyProcessHandle {
  readonly pid: number | undefined
  write(data: Buffer): void
  resize(cols: number, rows: number): void
  kill(): void
}

const PYTHON_PTY_BRIDGE_SCRIPT = [
  'import errno, fcntl, json, os, pty, select, signal, struct, subprocess, sys, termios, threading',
  'cwd, cols, rows = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])',
  'cmd = sys.argv[4:]',
  'master, slave = pty.openpty()',
  'fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))',
  'def preexec():',
  '    os.setsid()',
  '    fcntl.ioctl(0, termios.TIOCSCTTY, 0)',
  'proc = subprocess.Popen(cmd, stdin=slave, stdout=slave, stderr=slave, cwd=cwd or None, preexec_fn=preexec, close_fds=True)',
  'os.close(slave)',
  'def ctl_loop():',
  '    try:',
  '        f = os.fdopen(3, "r", encoding="utf-8", errors="ignore")',
  '    except Exception:',
  '        return',
  '    for line in f:',
  '        try:',
  '            m = json.loads(line)',
  '            c, r = int(m.get("cols", 0)), int(m.get("rows", 0))',
  '            if c >= 10 and r >= 4:',
  '                fcntl.ioctl(master, termios.TIOCSWINSZ, struct.pack("HHHH", r, c, 0, 0))',
  '                os.killpg(proc.pid, signal.SIGWINCH)',
  '        except Exception:',
  '            pass',
  'threading.Thread(target=ctl_loop, daemon=True).start()',
  'def in_loop():',
  '    while True:',
  '        try:',
  '            d = os.read(0, 16384)',
  '            if not d: break',
  '            os.write(master, d)',
  '        except Exception:',
  '            break',
  '    try: os.killpg(proc.pid, signal.SIGHUP)',
  '    except Exception: pass',
  'threading.Thread(target=in_loop, daemon=True).start()',
  'def handle_sig(sig, _frame):',
  '    try: os.killpg(proc.pid, signal.SIGHUP)',
  '    except Exception: pass',
  'signal.signal(signal.SIGTERM, handle_sig)',
  'signal.signal(signal.SIGINT, handle_sig)',
  'while True:',
  '    try:',
  '        chunk = os.read(master, 32768)',
  '        if not chunk: break',
  '        os.write(1, chunk)',
  '    except OSError as e:',
  '        if e.errno in (errno.EIO, errno.EBADF): break',
  '        raise',
  'try: os.close(master)',
  'except Exception: pass',
  'sys.exit(proc.wait())',
].join('\n')

function buildTerminalChildEnv(extraEnv?: NodeJS.ProcessEnv): NodeJS.ProcessEnv {
  const base = augmentedPathEnv(process.env)
  const merged: NodeJS.ProcessEnv = {
    ...base,
    ...extraEnv,
    TERM: 'xterm-256color',
    COLORTERM: 'truecolor',
    TERM_PROGRAM: 'Lework',
  }
  // Ensure child shells/CLIs don't inherit outer TMUX/ITERM session markers into a fresh Lework PTY
  delete merged.TMUX
  delete merged.TMUX_PANE
  delete merged.ITERM_SESSION_ID
  return merged
}

export function spawnPtyProcess(opts: PtySpawnOptions): PtyProcessHandle {
  const safeCols = Math.max(10, Math.min(500, Math.trunc(opts.cols) || 100))
  const safeRows = Math.max(4, Math.min(300, Math.trunc(opts.rows) || 28))
  const childEnv = buildTerminalChildEnv(opts.env)

  const tsnetBin =
    opts.tsnetBinaryPath !== undefined ? opts.tsnetBinaryPath : resolveTsnetBinaryPath()

  let launcherBin: string
  let launcherArgs: string[]
  if (tsnetBin && isExecutableFile(tsnetBin)) {
    launcherBin = tsnetBin
    launcherArgs = [
      'pty',
      '--cwd',
      opts.cwd,
      '--cols',
      String(safeCols),
      '--rows',
      String(safeRows),
      '--',
      opts.command,
      ...opts.args,
    ]
  } else {
    const py3 = findExecutable('python3', ['/usr/bin/python3', '/opt/homebrew/bin/python3', '/usr/local/bin/python3'])
    if (!py3) {
      throw new Error(
        'PTY helper binary (lework-tsnet) and python3 fallback are unavailable on this host',
      )
    }
    launcherBin = py3
    launcherArgs = [
      '-u',
      '-c',
      PYTHON_PTY_BRIDGE_SCRIPT,
      opts.cwd,
      String(safeCols),
      String(safeRows),
      opts.command,
      ...opts.args,
    ]
  }

  const child: ChildProcess = spawn(launcherBin, launcherArgs, {
    cwd: opts.cwd,
    env: childEnv,
    stdio: ['pipe', 'pipe', 'pipe', 'pipe'],
  })

  let exited = false
  const emitExitOnce = (code?: number | null, signal?: NodeJS.Signals | null) => {
    if (exited) return
    exited = true
    opts.onExit(
      typeof code === 'number' ? code : undefined,
      typeof signal === 'string' ? signal : undefined,
    )
  }

  child.stdout?.on('data', (chunk: Buffer | string) => {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, 'utf8')
    if (buf.length > 0) {
      opts.onData(buf)
    }
  })

  let stderrTail = ''
  child.stderr?.on('data', (chunk: Buffer | string) => {
    const text = Buffer.isBuffer(chunk) ? chunk.toString('utf8') : chunk
    stderrTail = (stderrTail + text).slice(-1024)
  })

  child.on('error', err => {
    const msg = `\r\n[Lework Terminal Error: ${err.message}]\r\n`
    opts.onData(Buffer.from(msg, 'utf8'))
    emitExitOnce(1, null)
  })

  child.on('exit', (code, signal) => {
    if (code !== 0 && stderrTail.trim()) {
      opts.onData(Buffer.from(`\r\n${stderrTail.trim()}\r\n`, 'utf8'))
    }
    emitExitOnce(code, signal)
  })

  const ctlPipe = (child.stdio[3] as Writable | null | undefined) ?? null

  return {
    get pid() {
      return child.pid
    },
    write(data: Buffer) {
      if (exited || !child.stdin || child.stdin.destroyed) return
      try {
        child.stdin.write(data)
      } catch {
        // ignore write after close
      }
    },
    resize(cols: number, rows: number) {
      if (exited || !ctlPipe || ctlPipe.destroyed) return
      const c = Math.max(10, Math.min(500, Math.trunc(cols) || 100))
      const r = Math.max(4, Math.min(300, Math.trunc(rows) || 28))
      try {
        ctlPipe.write(`${JSON.stringify({ type: 'resize', cols: c, rows: r })}\n`)
      } catch {
        // ignore broken control pipe
      }
    },
    kill() {
      if (exited) return
      try {
        ctlPipe?.end()
      } catch {
        // ignore
      }
      try {
        child.stdin?.end()
      } catch {
        // ignore
      }
      try {
        child.kill('SIGTERM')
      } catch {
        // ignore
      }
    },
  }
}
