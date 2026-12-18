import { Buffer } from 'node:buffer'
import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import {
  ErrorCode,
  type TerminalLaunchMode,
  type TerminalOpenParams,
  type TerminalOpenResult,
  type TerminalResizeParams,
  type TerminalSessionInfo,
  type TerminalTargetKind,
  type TerminalWriteParams,
} from '@lework/protocol'
import { buildCodexLaunchArgs } from '../engines/codex-adapter.ts'
import { findExecutable, isExecutableFile } from '../platform/index.ts'
import { mergeSessionEnv } from '../registry/provider-adapters.ts'
import { HubRpcError, resolveAllowedWorkspacePath } from '../security/path-guard.ts'
import { getManagedWorktreesRoot } from '../storage/workspace-fs.ts'
import { spawnPtyProcess, type PtyProcessHandle } from './pty-process.ts'

const MAX_ACTIVE_TERMINALS = 24
const MAX_REPLAY_BYTES = 128 * 1024

export interface PreparedSessionTerminalContext {
  sessionId: string
  hostAliasId?: string
  engineId: string
  nativeId?: string
  title: string
  cwd: string
  isBusy: boolean
  providerId?: string
  extraEnv?: NodeJS.ProcessEnv
  liveTmux?: {
    paneId: string
    socketPath?: string
  } | null
}

export interface TerminalSessionBridge {
  getWorkspaceRoots(): string[]
  prepareSessionTerminalContext(
    sessionId: string,
    opts: { releaseIdleHandle: boolean },
  ): Promise<PreparedSessionTerminalContext>
}

export interface TerminalManagerCallbacks {
  onOutput: (terminalId: string, seq: number, dataBase64: string) => void
  onExited: (terminalId: string, exitCode?: number, signal?: string) => void
}

export interface TerminalManagerOptions {
  tsnetBinaryPath?: string | null
  shellBinary?: string
  engineBinaries?: Partial<Record<string, string>>
}

interface ManagedTerminal {
  info: TerminalSessionInfo
  hostAliasId?: string
  handle: PtyProcessHandle
  seq: number
  replayChunks: Buffer[]
  replayBytes: number
}

function resolveInteractiveShell(override?: string): { bin: string; args: string[] } {
  if (override && isExecutableFile(override)) {
    return { bin: override, args: [] }
  }
  const envShell = process.env.SHELL?.trim()
  if (envShell && isExecutableFile(envShell)) {
    const base = path.basename(envShell)
    const loginArgs = base === 'zsh' || base === 'bash' || base === 'fish' ? ['-l'] : []
    return { bin: envShell, args: loginArgs }
  }
  const candidates =
    process.platform === 'darwin'
      ? ['/bin/zsh', '/bin/bash', '/bin/sh']
      : ['/bin/bash', '/usr/bin/zsh', '/bin/zsh', '/bin/sh']
  for (const c of candidates) {
    if (isExecutableFile(c)) {
      const base = path.basename(c)
      return { bin: c, args: base === 'zsh' || base === 'bash' ? ['-l'] : [] }
    }
  }
  return { bin: '/bin/sh', args: [] }
}

function engineDisplayLabel(engineId: string): string {
  switch (engineId) {
    case 'claude':
      return 'Claude Code'
    case 'agy':
      return 'AGY'
    case 'codex':
      return 'Codex'
    case 'pi':
      return 'Pi'
    case 'dsh':
      return 'DSH'
    default:
      return engineId
  }
}

export class TerminalManager {
  private readonly terminals = new Map<string, ManagedTerminal>()

  constructor(
    private readonly sessionBridge: TerminalSessionBridge,
    private readonly callbacks: TerminalManagerCallbacks,
    private readonly opts: TerminalManagerOptions = {},
  ) {}

  hasRunningEngineTerminalForSession(sessionId: string): boolean {
    if (!sessionId) return false
    for (const item of this.terminals.values()) {
      if (!item.info.running) continue
      if (item.info.targetKind !== 'engine_cli') continue
      if (item.info.sessionId === sessionId || item.hostAliasId === sessionId) {
        return true
      }
    }
    return false
  }

  list(sessionId?: string): TerminalSessionInfo[] {
    const cleanSid = sessionId?.trim()
    const out: TerminalSessionInfo[] = []
    for (const item of this.terminals.values()) {
      if (cleanSid && item.info.sessionId !== cleanSid && item.hostAliasId !== cleanSid) {
        continue
      }
      out.push({ ...item.info })
    }
    return out.sort((a, b) => a.createdAt - b.createdAt)
  }

  async open(params: TerminalOpenParams): Promise<TerminalOpenResult> {
    const mode: TerminalLaunchMode = params.mode ?? 'auto'
    const cols = Math.max(10, Math.min(500, params.cols ?? 100))
    const rows = Math.max(4, Math.min(300, params.rows ?? 28))
    const reuseExisting = params.reuseExisting ?? mode !== 'shell'
    const sessionId = params.sessionId?.trim() || undefined

    // 1. Check reusable running terminal for this session before spawning another process
    if (sessionId && reuseExisting) {
      const existing = this.findReusableTerminal(sessionId, mode)
      if (existing) {
        if (existing.info.cols !== cols || existing.info.rows !== rows) {
          existing.info.cols = cols
          existing.info.rows = rows
          existing.handle.resize(cols, rows)
        }
        return this.toOpenResult(existing)
      }
    }

    this.pruneExitedIfAtCapacity()
    const runningCount = [...this.terminals.values()].filter(t => t.info.running).length
    if (runningCount >= MAX_ACTIVE_TERMINALS) {
      throw new HubRpcError(
        ErrorCode.Conflict,
        `当前活跃终端标签页已达上限（${MAX_ACTIVE_TERMINALS} 个），请先关闭不再使用的终端。`,
      )
    }

    let resolvedCwd: string
    let targetKind: TerminalTargetKind = 'shell'
    let engineId: string | undefined
    let hostAliasId: string | undefined
    let title: string
    let command: string
    let args: string[]
    let commandPreview: string
    let childEnv: NodeJS.ProcessEnv | undefined
    let engineBusyFallback = false

    if (sessionId) {
      const wantEngine = mode === 'auto' || mode === 'engine'
      const ctx = await this.sessionBridge.prepareSessionTerminalContext(sessionId, {
        releaseIdleHandle: false,
      })
      resolvedCwd = ctx.cwd
      engineId = ctx.engineId
      hostAliasId = ctx.hostAliasId
      const folderName = path.basename(resolvedCwd) || 'workspace'

      const tmuxBin = wantEngine && ctx.liveTmux ? findExecutable('tmux') : null
      if (wantEngine && ctx.liveTmux && tmuxBin) {
        targetKind = 'tmux_attach'
        command = tmuxBin
        args = ctx.liveTmux.socketPath
          ? ['-u', '-S', ctx.liveTmux.socketPath, 'attach-session', '-t', ctx.liveTmux.paneId]
          : ['-u', 'attach-session', '-t', ctx.liveTmux.paneId]
        commandPreview = [path.basename(command), ...args].join(' ')
        title = `${engineDisplayLabel(ctx.engineId)} · ${folderName}`
      } else if (wantEngine) {
        if (ctx.isBusy) {
          if (mode === 'engine') {
            throw new HubRpcError(
              ErrorCode.Conflict,
              '当前对话正在生成回复或等待审批，请等待本轮结束后再切入引擎交互终端。',
            )
          }
          engineBusyFallback = true
          const sh = resolveInteractiveShell(this.opts.shellBinary)
          targetKind = 'shell'
          command = sh.bin
          args = sh.args
          commandPreview = path.basename(sh.bin)
          title = `${path.basename(sh.bin)} · ${folderName}`
        } else {
          const cliSpec = this.resolveEngineCliCommand(ctx)
          if (cliSpec) {
            // Release any idle headless ACP/app-server handle right before spawning interactive CLI TUI
            await this.sessionBridge.prepareSessionTerminalContext(sessionId, {
              releaseIdleHandle: true,
            })
            targetKind = 'engine_cli'
            command = cliSpec.command
            args = cliSpec.args
            commandPreview = cliSpec.preview
            childEnv = cliSpec.env
            title = `${engineDisplayLabel(ctx.engineId)} · ${folderName}`
          } else if (mode === 'engine') {
            const hasPiCli =
              ctx.engineId === 'pi' &&
              Boolean(
                (this.opts.engineBinaries?.pi && isExecutableFile(this.opts.engineBinaries.pi)) ||
                  findExecutable('pi'),
              )
            const reason =
              ctx.engineId === 'echo' || (ctx.engineId === 'pi' && !hasPiCli)
                ? `${engineDisplayLabel(ctx.engineId)} 为内嵌引擎，无独立命令行交互界面，请直接使用工作区 Shell。`
                : !ctx.nativeId
                  ? '当前会话尚未产生可续连的原生记录，请先发送一条消息或使用工作区 Shell。'
                  : `主机未检测到可执行命令 ${ctx.engineId}`
            throw new HubRpcError(ErrorCode.EngineUnavailable, reason)
          } else {
            const sh = resolveInteractiveShell(this.opts.shellBinary)
            targetKind = 'shell'
            command = sh.bin
            args = sh.args
            commandPreview = path.basename(sh.bin)
            title = `${path.basename(sh.bin)} · ${folderName}`
          }
        }
      } else {
        const sh = resolveInteractiveShell(this.opts.shellBinary)
        targetKind = 'shell'
        command = sh.bin
        args = sh.args
        commandPreview = path.basename(sh.bin)
        title = `${path.basename(sh.bin)} · ${folderName}`
        childEnv = ctx.extraEnv ? mergeSessionEnv(process.env, ctx.extraEnv) : undefined
      }
    } else {
      resolvedCwd = this.resolveWorkspaceCwd(params.cwd)
      const folderName = path.basename(resolvedCwd) || 'workspace'
      const sh = resolveInteractiveShell(this.opts.shellBinary)
      targetKind = 'shell'
      command = sh.bin
      args = sh.args
      commandPreview = path.basename(sh.bin)
      title = `${path.basename(sh.bin)} · ${folderName}`
    }

    const terminalId = `term_${crypto.randomBytes(6).toString('hex')}`
    const createdAt = Date.now()
    const info: TerminalSessionInfo = {
      terminalId,
      ...(sessionId ? { sessionId } : {}),
      ...(engineId ? { engineId } : {}),
      targetKind,
      title,
      cwd: resolvedCwd,
      commandPreview,
      cols,
      rows,
      running: true,
      ...(engineBusyFallback ? { engineBusyFallback: true } : {}),
      createdAt,
    }

    const entry: ManagedTerminal = {
      info,
      hostAliasId,
      handle: null as unknown as PtyProcessHandle,
      seq: 0,
      replayChunks: [],
      replayBytes: 0,
    }
    this.terminals.set(terminalId, entry)

    try {
      entry.handle = spawnPtyProcess({
        command,
        args,
        cwd: resolvedCwd,
        env: childEnv,
        cols,
        rows,
        tsnetBinaryPath: this.opts.tsnetBinaryPath,
        onData: chunk => this.handleOutput(entry, chunk),
        onExit: (exitCode, signal) => this.handleExit(entry, exitCode, signal),
      })
    } catch (err) {
      this.terminals.delete(terminalId)
      throw new HubRpcError(
        ErrorCode.Internal,
        `启动终端失败：${err instanceof Error ? err.message : String(err)}`,
      )
    }

    return this.toOpenResult(entry)
  }

  write(params: TerminalWriteParams): void {
    const entry = this.terminals.get(params.terminalId)
    if (!entry) {
      throw new HubRpcError(ErrorCode.NotFound, `终端会话 "${params.terminalId}" 不存在或已关闭`)
    }
    if (!entry.info.running) return
    const payload = params.isBase64
      ? Buffer.from(params.data, 'base64')
      : Buffer.from(params.data, 'utf8')
    if (payload.length > 0) {
      entry.handle.write(payload)
    }
  }

  resize(params: TerminalResizeParams): void {
    const entry = this.terminals.get(params.terminalId)
    if (!entry) {
      throw new HubRpcError(ErrorCode.NotFound, `终端会话 "${params.terminalId}" 不存在或已关闭`)
    }
    entry.info.cols = params.cols
    entry.info.rows = params.rows
    if (entry.info.running) {
      entry.handle.resize(params.cols, params.rows)
    }
  }

  close(terminalId: string): void {
    const entry = this.terminals.get(terminalId)
    if (!entry) return
    this.terminals.delete(terminalId)
    entry.info.running = false
    entry.handle.kill()
  }

  closeAll(): void {
    for (const entry of this.terminals.values()) {
      entry.info.running = false
      entry.handle.kill()
    }
    this.terminals.clear()
  }

  private findReusableTerminal(
    sessionId: string,
    mode: TerminalLaunchMode,
  ): ManagedTerminal | undefined {
    for (const item of this.terminals.values()) {
      if (!item.info.running) continue
      const matchesSession = item.info.sessionId === sessionId || item.hostAliasId === sessionId
      if (!matchesSession) continue
      if (mode === 'engine') {
        if (item.info.targetKind === 'engine_cli' || item.info.targetKind === 'tmux_attach') {
          return item
        }
      } else if (mode === 'shell') {
        if (item.info.targetKind === 'shell') {
          return item
        }
      } else {
        // 'auto': prefer an already-running engine/tmux terminal first, else any non-fallback shell
        if (item.info.targetKind === 'engine_cli' || item.info.targetKind === 'tmux_attach') {
          return item
        }
      }
    }
    if (mode === 'auto') {
      for (const item of this.terminals.values()) {
        if (!item.info.running) continue
        if (item.info.sessionId === sessionId || item.hostAliasId === sessionId) {
          if (!item.info.engineBusyFallback) return item
        }
      }
    }
    return undefined
  }

  private resolveEngineCliCommand(ctx: PreparedSessionTerminalContext): {
    command: string
    args: string[]
    preview: string
    env?: NodeJS.ProcessEnv
  } | null {
    const nativeId = ctx.nativeId?.trim()
    if (!nativeId || !/^[A-Za-z0-9_.:-]{2,160}$/.test(nativeId)) {
      return null
    }
    if (ctx.engineId === 'claude') {
      const override = this.opts.engineBinaries?.claude
      const bin = override && isExecutableFile(override) ? override : findExecutable('claude')
      if (!bin) return null
      const args = ['--resume', nativeId]
      return {
        command: bin,
        args,
        preview: `claude --resume ${nativeId}`,
        env: ctx.extraEnv ? mergeSessionEnv(process.env, ctx.extraEnv) : undefined,
      }
    }
    if (ctx.engineId === 'agy') {
      const override = this.opts.engineBinaries?.agy
      const bin = override && isExecutableFile(override) ? override : findExecutable('agy')
      if (!bin) return null
      const args = ['--conversation', nativeId]
      return {
        command: bin,
        args,
        preview: `agy --conversation ${nativeId}`,
      }
    }
    if (ctx.engineId === 'codex') {
      const override = this.opts.engineBinaries?.codex
      const bin = override && isExecutableFile(override) ? override : findExecutable('codex')
      if (!bin) return null
      const proxyFlags = buildCodexLaunchArgs([], {
        providerId: ctx.providerId,
        env: ctx.extraEnv,
      })
      const args = [...proxyFlags, 'resume', nativeId]
      return {
        command: bin,
        args,
        preview: `codex resume ${nativeId}`,
        env: ctx.extraEnv ? mergeSessionEnv(process.env, ctx.extraEnv) : undefined,
      }
    }
    if (ctx.engineId === 'pi') {
      const override = this.opts.engineBinaries?.pi
      const bin = override && isExecutableFile(override) ? override : findExecutable('pi')
      if (!bin) return null
      const args = ['--session', nativeId]
      return {
        command: bin,
        args,
        preview: `pi --session ${nativeId}`,
        env: ctx.extraEnv ? mergeSessionEnv(process.env, ctx.extraEnv) : undefined,
      }
    }
    return null
  }

  private resolveWorkspaceCwd(requestedCwd?: string): string {
    const allowedRoots = [
      ...new Set([...this.sessionBridge.getWorkspaceRoots(), getManagedWorktreesRoot()]),
    ]
    const raw = requestedCwd?.trim()
    if (raw) {
      return resolveAllowedWorkspacePath(raw, allowedRoots)
    }
    for (const root of allowedRoots) {
      try {
        if (fs.existsSync(root) && fs.statSync(root).isDirectory()) {
          return resolveAllowedWorkspacePath(root, allowedRoots)
        }
      } catch {
        // try next
      }
    }
    throw new HubRpcError(ErrorCode.PathNotAllowed, '当前主机未配置可用的工作区目录')
  }

  private handleOutput(entry: ManagedTerminal, chunk: Buffer): void {
    entry.seq += 1
    entry.replayChunks.push(chunk)
    entry.replayBytes += chunk.length
    while (entry.replayBytes > MAX_REPLAY_BYTES && entry.replayChunks.length > 1) {
      const dropped = entry.replayChunks.shift()
      if (dropped) entry.replayBytes -= dropped.length
    }
    if (entry.replayBytes > MAX_REPLAY_BYTES && entry.replayChunks.length === 1) {
      const tail = entry.replayChunks[0]!.subarray(entry.replayBytes - MAX_REPLAY_BYTES)
      entry.replayChunks[0] = tail
      entry.replayBytes = tail.length
    }
    this.callbacks.onOutput(entry.info.terminalId, entry.seq, chunk.toString('base64'))
  }

  private handleExit(entry: ManagedTerminal, exitCode?: number, signal?: string): void {
    entry.info.running = false
    if (typeof exitCode === 'number') {
      entry.info.exitCode = exitCode
    }
    this.callbacks.onExited(entry.info.terminalId, exitCode, signal)
  }

  private toOpenResult(entry: ManagedTerminal): TerminalOpenResult {
    const replayBuf =
      entry.replayChunks.length > 0 ? Buffer.concat(entry.replayChunks) : undefined
    return {
      terminal: { ...entry.info },
      ...(replayBuf && replayBuf.length > 0
        ? { replayDataBase64: replayBuf.toString('base64') }
        : {}),
      replaySeq: entry.seq,
    }
  }

  private pruneExitedIfAtCapacity(): void {
    if (this.terminals.size < MAX_ACTIVE_TERMINALS) return
    for (const [id, item] of this.terminals) {
      if (!item.info.running) {
        this.terminals.delete(id)
      }
    }
  }
}
