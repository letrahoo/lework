import { execFile, spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { imageSize } from 'image-size'
import {
  ErrorCode,
  type CheckpointInfo,
  type FsEntry,
  type GitApplyWorktreeMode,
  type GitApplyWorktreeResult,
  type HostDirBrowseResult,
  type HostDirEntry,
  type SessionWorktreeInfo,
} from '@lework/protocol'
import { defaultDataDir } from '../platform/index.ts'
import { createCachedImageThumbnailBase64 } from './attachment-store.ts'
import {
  HubRpcError,
  assertNotSensitive,
  assertNotSensitiveReadTarget,
  isSensitivePath,
  resolveAllowedWorkspacePath,
} from '../security/path-guard.ts'

const MAX_READ_BYTES = 256 * 1024
const MAX_IMAGE_BYTES = 4 * 1024 * 1024
const MAX_IMAGE_PIXELS = 16_000_000
const PREVIEW_IMAGE_EXTS = new Set(['.png', '.jpg', '.jpeg', '.gif', '.webp'])
const MAX_DIFF_BYTES = 96 * 1024
const MAX_DIR_ENTRIES = 120
const MAX_CHANGED_FILES = 150
const MAX_INDEXED_FILES = 4_000
const SKIP_WALK_DIRS = new Set([
  '.git',
  'node_modules',
  '.gradle',
  '.kotlin',
  'build',
  'dist',
  'DerivedData',
  '.next',
  'target',
  '__pycache__',
  '.venv',
])

export function searchWorkspaceFiles(
  dirPath: string,
  workspaceRoots: string[],
  opts: { query?: string; limit?: number; jailRoots?: string[] } = {},
): { path: string; files: string[] } {
  const realDir = resolveAllowedWorkspacePath(dirPath, workspaceRoots)
  const maxOut = Math.min(Math.max(opts.limit ?? 50, 1), 200)
  const rawQuery = (opts.query ?? '').trim().replace(/^@+/, '').toLowerCase()

  let gitEnv: NodeJS.ProcessEnv | undefined
  if (opts.jailRoots && opts.jailRoots.length > 0) {
    const ceilings = new Set<string>()
    for (const root of opts.jailRoots) {
      try {
        ceilings.add(path.dirname(fs.realpathSync(root)))
      } catch {
        // ignore missing root
      }
    }
    if (ceilings.size > 0) {
      gitEnv = { ...process.env, GIT_CEILING_DIRECTORIES: [...ceilings].join(path.delimiter) }
    }
  }

  let candidates: string[] = []
  const gitRes = spawnSync(
    'git',
    ['ls-files', '--cached', '--others', '--exclude-standard'],
    {
      cwd: realDir,
      ...(gitEnv ? { env: gitEnv } : {}),
      encoding: 'utf8',
      timeout: 3_000,
      maxBuffer: 4 * 1024 * 1024,
    },
  )

  if (gitRes.status === 0 && gitRes.stdout) {
    for (const line of gitRes.stdout.split('\n')) {
      const rel = line.trim()
      if (!rel) continue
      const full = path.join(realDir, rel)
      if (isSensitivePath(full)) continue
      try {
        const realTarget = fs.realpathSync(full)
        if (!realTarget.startsWith(realDir + path.sep) || isSensitivePath(realTarget)) continue
      } catch {
        continue
      }
      candidates.push(rel)
      if (candidates.length >= MAX_INDEXED_FILES) break
    }
  } else {
    // Bounded BFS walk fallback for non-git workspaces
    const queue: string[] = ['']
    while (queue.length > 0 && candidates.length < MAX_INDEXED_FILES) {
      const relDir = queue.shift()!
      const absDir = relDir ? path.join(realDir, relDir) : realDir
      let entries: fs.Dirent[]
      try {
        entries = fs.readdirSync(absDir, { withFileTypes: true })
      } catch {
        continue
      }
      for (const d of entries) {
        if (d.name === '.DS_Store' || SKIP_WALK_DIRS.has(d.name) || d.isSymbolicLink()) continue
        const relPath = relDir ? `${relDir}/${d.name}` : d.name
        const absPath = path.join(realDir, relPath)
        if (isSensitivePath(absPath)) continue
        if (d.isDirectory()) {
          if (relPath.split('/').length <= 6) queue.push(relPath)
        } else if (d.isFile()) {
          candidates.push(relPath)
          if (candidates.length >= MAX_INDEXED_FILES) break
        }
      }
    }
  }

  if (!rawQuery) {
    candidates.sort((a, b) => a.length - b.length || a.localeCompare(b))
    return { path: realDir, files: candidates.slice(0, maxOut) }
  }

  const scored: { rel: string; score: number }[] = []
  for (const rel of candidates) {
    const lower = rel.toLowerCase()
    const base = path.posix.basename(lower)
    let score = -1
    if (base === rawQuery) score = 0
    else if (base.startsWith(rawQuery)) score = 1
    else if (lower.startsWith(rawQuery)) score = 2
    else if (base.includes(rawQuery)) score = 3
    else if (lower.includes(rawQuery)) score = 4
    if (score >= 0) {
      scored.push({ rel, score })
    }
  }

  scored.sort((a, b) => a.score - b.score || a.rel.length - b.rel.length || a.rel.localeCompare(b.rel))
  return { path: realDir, files: scored.slice(0, maxOut).map(s => s.rel) }
}

export function listWorkspaceDirectory(dirPath: string, workspaceRoots: string[]): {
  path: string
  entries: FsEntry[]
} {
  const realDir = resolveAllowedWorkspacePath(dirPath, workspaceRoots)
  const rawEntries = fs.readdirSync(realDir, { withFileTypes: true })
  const entries: FsEntry[] = []

  for (const d of rawEntries) {
    if (d.name === '.git' || d.name === 'node_modules' || d.name === '.DS_Store') continue
    const fullPath = path.join(realDir, d.name)
    if (isSensitivePath(fullPath)) continue
    try {
      const realEntry = fs.realpathSync(fullPath)
      if (isSensitivePath(realEntry)) continue
      const st = fs.statSync(realEntry)
      const parentCheck = st.isDirectory() ? realEntry : path.dirname(realEntry)
      resolveAllowedWorkspacePath(parentCheck, workspaceRoots)
      entries.push({
        name: d.name,
        path: fullPath,
        isDirectory: st.isDirectory(),
        size: st.isDirectory() ? 0 : st.size,
      })
    } catch {
      // skip broken or out-of-workspace symlinks
    }
    if (entries.length >= MAX_DIR_ENTRIES) break
  }

  entries.sort((a, b) => {
    if (a.isDirectory !== b.isDirectory) return a.isDirectory ? -1 : 1
    return a.name.localeCompare(b.name)
  })

  return { path: realDir, entries }
}

const DISALLOWED_MKDIR_NAMES = new Set(['node_modules', '__pycache__'])

/**
 * Safely creates a single subdirectory directly inside `parentPath` (strictly jailed inside
 * `allowedRoots`). Rejects traversal segments, hidden dotfiles, path separators, and sensitive names.
 */
export function createWorkspaceSubdirectory(
  parentPath: string,
  rawName: string,
  allowedRoots: string[],
): { path: string; entry: FsEntry } {
  const realParent = resolveAllowedWorkspacePath(parentPath, allowedRoots)
  const name = typeof rawName === 'string' ? rawName.trim() : ''
  if (
    !name ||
    name.length > 120 ||
    name === '.' ||
    name === '..' ||
    name.startsWith('.') ||
    name.includes('/') ||
    name.includes('\\') ||
    name.includes('\0') ||
    /[\r\n]/.test(name) ||
    DISALLOWED_MKDIR_NAMES.has(name)
  ) {
    throw new HubRpcError(ErrorCode.InvalidParams, '文件夹名称不合法，不能包含路径分隔符、隐藏前缀或特殊字符。')
  }
  const target = path.join(realParent, name)
  assertNotSensitive(target)
  if (fs.existsSync(target)) {
    throw new HubRpcError(ErrorCode.Conflict, `文件夹「${name}」已存在。`)
  }
  try {
    fs.mkdirSync(target, { recursive: false })
  } catch (err) {
    const code = (err as NodeJS.ErrnoException)?.code
    if (code === 'EEXIST') {
      throw new HubRpcError(ErrorCode.Conflict, `文件夹「${name}」已存在。`)
    }
    throw new HubRpcError(
      ErrorCode.Internal,
      `创建文件夹失败：${err instanceof Error ? err.message : String(err)}`,
    )
  }
  const realTarget = resolveAllowedWorkspacePath(target, allowedRoots)
  return {
    path: realTarget,
    entry: {
      name,
      path: realTarget,
      isDirectory: true,
      size: 0,
    },
  }
}

/**
 * Returns the read-only root allowlist for `fs.read`.
 * Includes all configured workspace roots plus safe user knowledge directories
 * such as `~/.agent-memory` (Concept Memory cards & dashboards) when present,
 * without adding them to workspace pickers or directory browsing.
 * `assertNotSensitive` still applies to every symlink-resolved target.
 */
export function getReadableFileRoots(workspaceRoots: string[]): string[] {
  const roots = [...workspaceRoots]
  const agentMemoryDir = path.join(os.homedir(), '.agent-memory')
  try {
    if (fs.statSync(agentMemoryDir).isDirectory()) {
      roots.push(agentMemoryDir)
    }
  } catch {
    // ~/.agent-memory does not exist on this host
  }
  return [...new Set(roots)]
}

/**
 * Trusted directories eligible for automatic inline Markdown image thumbnails (`imageThumbnail: true`).
 * Includes active workspaces/projects/session cwds, OS temp directories, standard agent artifact
 * directories, and standard user media/screenshot folders — never filesystem root or `$HOME` itself.
 * Every target still goes through `assertNotSensitiveReadTarget` and image header validation.
 */
export function getAutoThumbnailRoots(workspaceRoots: string[]): string[] {
  const home = os.homedir()
  let realHome = path.resolve(home)
  try {
    realHome = fs.realpathSync(home)
  } catch {
    // keep resolved home
  }

  const candidates: string[] = [
    ...getReadableFileRoots(workspaceRoots),
    os.tmpdir(),
    ...(process.platform !== 'win32' ? ['/tmp'] : []),
    path.join(home, '.gemini'),
    path.join(home, '.claude'),
    path.join(home, '.codex'),
    path.join(home, '.agents'),
    path.join(home, 'Desktop'),
    path.join(home, 'Pictures'),
    path.join(home, 'Downloads'),
  ]

  const out: string[] = []
  for (const dir of candidates) {
    if (!dir) continue
    try {
      const realDir = fs.realpathSync(dir)
      if (!fs.statSync(realDir).isDirectory()) continue
      if (isFilesystemRootDir(realDir) || realDir === realHome) continue
      out.push(realDir)
    } catch {
      // directory does not exist on this host
    }
  }
  return [...new Set(out)]
}

function isPathWithinRoots(realPath: string, roots: string[]): boolean {
  for (const root of roots) {
    if (!root) continue
    let realRoot: string
    try {
      realRoot = fs.realpathSync(root)
    } catch {
      continue
    }
    const prefix = realRoot.endsWith(path.sep) ? realRoot : `${realRoot}${path.sep}`
    if (realPath === realRoot || realPath.startsWith(prefix)) {
      return true
    }
  }
  return false
}

function expandHomeShortcut(filePath: string, homeDir = os.homedir()): string {
  if (filePath === '~') return homeDir
  if (filePath.startsWith('~/') || filePath.startsWith('~\\')) {
    return path.join(homeDir, filePath.slice(2))
  }
  return filePath
}

export function isGitDirectory(dirPath: string): boolean {
  try {
    return fs.existsSync(path.join(dirPath, '.git'))
  } catch {
    return false
  }
}

function isFilesystemRootDir(dirPath: string): boolean {
  const resolved = path.resolve(dirPath)
  return path.parse(resolved).root === resolved
}

/**
 * Validates and canonicalizes a host directory selected by the user to register as a project.
 * Rejects relative paths, `..` traversal, filesystem roots, non-directories, and sensitive vaults.
 */
export function resolveAddableProjectDirectory(
  rawPath: string,
  homeDir = os.homedir(),
): { realPath: string; isGitRepo: boolean } {
  const trimmed = typeof rawPath === 'string' ? rawPath.trim() : ''
  if (!trimmed || trimmed.includes('\0')) {
    throw new HubRpcError(ErrorCode.InvalidParams, '请提供有效的目录路径。')
  }
  const expanded = expandHomeShortcut(trimmed, homeDir)
  if (!path.isAbsolute(expanded)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '目录路径必须是绝对路径（或以 ~ 开头）。')
  }
  const segments = expanded.split(/[/\\]+/)
  if (segments.includes('..')) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '目录路径不允许包含 ".." 上级跳转。')
  }
  let realPath: string
  try {
    const st = fs.statSync(expanded)
    if (!st.isDirectory()) {
      throw new HubRpcError(ErrorCode.InvalidParams, `目标路径不是目录：${expanded}`)
    }
    realPath = fs.realpathSync(expanded)
  } catch (err) {
    if (err instanceof HubRpcError) throw err
    throw new HubRpcError(ErrorCode.NotFound, `主机上不存在该目录：${expanded}`)
  }
  if (isFilesystemRootDir(realPath)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '不能将系统根目录 "/" 添加为项目目录。')
  }
  let realHome = homeDir
  try {
    realHome = fs.realpathSync(homeDir)
  } catch {
    realHome = path.resolve(homeDir)
  }
  if (realPath === realHome || realPath === path.resolve(homeDir)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '不能直接将用户主目录添加为项目，请选择其中的具体子目录。')
  }
  assertNotSensitive(realPath)
  return { realPath, isGitRepo: isGitDirectory(realPath) }
}

const MAX_HOST_BROWSE_DIRS = 200
const SKIP_BROWSE_DIR_NAMES = new Set(['node_modules', '__pycache__', '.git', '.DS_Store'])

interface HostDirectoryOptions {
  homeDir?: string
  workspaceRoots?: string[]
  projects?: string[]
  jailRoots?: string[]
}

/** Browsing is allowed more broadly than writing. Never infer write access from a successful listing. */
function projectCreationScope(parentPath: string, opts: HostDirectoryOptions) {
  const hidden = (p: string) => p.split(/[/\\]+/).some(part => part.startsWith('.') || SKIP_BROWSE_DIR_NAMES.has(part))
  if (opts.jailRoots || !path.isAbsolute(parentPath) || hidden(parentPath)) return
  let realParent: string
  try {
    realParent = fs.realpathSync(parentPath)
    if (hidden(realParent) || isFilesystemRootDir(realParent) || isSensitivePath(realParent)) return
    fs.accessSync(realParent, fs.constants.R_OK | fs.constants.W_OK | fs.constants.X_OK)
  } catch {
    return
  }
  const seen = new Set<string>()
  for (const dir of [opts.homeDir ?? os.homedir(), ...(opts.workspaceRoots ?? []), ...(opts.projects ?? [])]) {
    if (!path.isAbsolute(dir) || seen.has(dir)) continue
    seen.add(dir)
    try {
      const root = fs.realpathSync(dir)
      if (isFilesystemRootDir(root)) continue
      const allowed = resolveAllowedWorkspacePath(realParent, [root])
      return { realParent: allowed, roots: [root] }
    } catch { /* stale or non-matching root */ }
  }
  return
}

/** Creates one child without registering or publishing a project; the picker confirms that separately. */
export function createHostDirectory(parentPath: string, name: string, opts: HostDirectoryOptions): HostDirBrowseResult {
  const scope = projectCreationScope(parentPath, opts)
  if (!scope) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '此位置不能新建目录，请选择可写的主目录或项目目录。')
  }
  const created = createWorkspaceSubdirectory(scope.realParent, name, scope.roots)
  return browseHostDirectories(created.path, opts)
}

/**
 * Lists subdirectories on the Hub host so remote clients (Desktop connecting to a cloud devbox,
 * or iOS/Android) can pick a directory to register as a project without needing SSH.
 * Never returns files or file contents, and strictly filters sensitive credential directories.
 */
export function browseHostDirectories(
  requestedPath: string | undefined,
  opts: HostDirectoryOptions = {},
): HostDirBrowseResult {
  const realJailRoots: string[] = []
  if (opts.jailRoots && opts.jailRoots.length > 0) {
    for (const root of opts.jailRoots) {
      try {
        const real = fs.realpathSync(root)
        if (fs.statSync(real).isDirectory() && !isSensitivePath(real) && !realJailRoots.includes(real)) {
          realJailRoots.push(real)
        }
      } catch {
        // ignore unavailable jail root
      }
    }
    if (realJailRoots.length === 0) {
      throw new HubRpcError(ErrorCode.PathNotAllowed, '当前身份没有可用的工作区根目录。')
    }
  }
  const jailed = realJailRoots.length > 0

  const rawHome = jailed ? realJailRoots[0]! : (opts.homeDir ?? os.homedir())
  let homePath = rawHome
  try {
    homePath = fs.realpathSync(rawHome)
  } catch {
    homePath = path.resolve(rawHome)
  }

  const rawInput = typeof requestedPath === 'string' ? requestedPath.trim() : ''
  const expanded = rawInput ? expandHomeShortcut(rawInput, homePath) : homePath
  if (expanded.includes('\0') || !path.isAbsolute(expanded)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '目录路径必须是绝对路径（或以 ~ 开头）。')
  }
  const segments = expanded.split(/[/\\]+/)
  if (segments.includes('..')) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '目录路径不允许包含 ".." 上级跳转。')
  }

  let realDir: string
  if (jailed) {
    realDir = resolveAllowedWorkspacePath(expanded, realJailRoots)
  } else {
    try {
      const st = fs.statSync(expanded)
      if (!st.isDirectory()) {
        throw new HubRpcError(ErrorCode.InvalidParams, `目标路径不是目录：${expanded}`)
      }
      realDir = fs.realpathSync(expanded)
    } catch (err) {
      if (err instanceof HubRpcError) throw err
      throw new HubRpcError(ErrorCode.NotFound, `主机上不存在该目录：${expanded}`)
    }
    assertNotSensitive(realDir)
  }

  let rawEntries: fs.Dirent[]
  try {
    rawEntries = fs.readdirSync(realDir, { withFileTypes: true })
  } catch {
    throw new HubRpcError(ErrorCode.PathNotAllowed, `无权限读取目录：${realDir}`)
  }

  const entries: HostDirEntry[] = []
  for (const d of rawEntries) {
    if (d.name.startsWith('.') || SKIP_BROWSE_DIR_NAMES.has(d.name)) continue
    const fullPath = path.join(realDir, d.name)
    if (isSensitivePath(fullPath)) continue
    try {
      const realEntry = fs.realpathSync(fullPath)
      if (isSensitivePath(realEntry)) continue
      if (jailed && !isPathWithinRoots(realEntry, realJailRoots)) continue
      const st = fs.statSync(realEntry)
      if (!st.isDirectory()) continue
      entries.push({
        name: d.name,
        path: realEntry,
        ...(isGitDirectory(realEntry) ? { isGitRepo: true } : {}),
      })
    } catch {
      // ignore broken symlinks or inaccessible directories
    }
    if (entries.length >= MAX_HOST_BROWSE_DIRS) break
  }

  entries.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }))

  let parentPath: string | undefined
  const candidateParent = path.dirname(realDir)
  if (candidateParent && candidateParent !== realDir && !isSensitivePath(candidateParent)) {
    if (!jailed || isPathWithinRoots(candidateParent, realJailRoots)) {
      parentPath = candidateParent
    }
  }

  const quickPaths: HostDirEntry[] = []
  const seenQuick = new Set<string>()
  const pushQuick = (name: string, candidate: string) => {
    try {
      const real = fs.realpathSync(candidate)
      if (seenQuick.has(real) || isSensitivePath(real)) return
      if (!fs.statSync(real).isDirectory()) return
      seenQuick.add(real)
      quickPaths.push({
        name,
        path: real,
        ...(isGitDirectory(real) ? { isGitRepo: true } : {}),
      })
    } catch {
      // ignore missing quick path
    }
  }
  if (jailed) {
    for (const root of realJailRoots) {
      pushQuick(path.basename(root) || root, root)
    }
  } else {
    pushQuick('~', homePath)
    for (const root of opts.workspaceRoots ?? []) {
      pushQuick(path.basename(root) || root, root)
    }
  }

  return {
    path: realDir,
    ...(parentPath ? { parentPath } : {}),
    homePath,
    ...(isGitDirectory(realDir) ? { isGitRepo: true } : {}),
    ...(quickPaths.length > 0 ? { quickPaths } : {}),
    entries,
    ...(projectCreationScope(realDir, opts) ? { canCreateDirectory: true } : {}),
  }
}

/**
 * Reads a bounded UTF-8 preview, or a complete raster image when the client opts in.
 *
 * File preview is intentionally NOT restricted to configured `workspaceRoots`, so
 * clickable file links anywhere on the host (other repositories, `/tmp`, dotfiles,
 * `~/.claude/plans`, `~/.gemini/skills`, `~/.agent-memory`, etc.) can be previewed freely.
 * Hard credential/secret files remain blocked via `assertNotSensitiveReadTarget`.
 */
export interface ReadWorkspaceFileOptions {
  imagePreview?: boolean
  imageThumbnail?: boolean
  allowedThumbnailRoots?: string[]
  /** When true (required for non-owner scoped viewers), strictly confine all reads inside `workspaceRoots` after symlink resolution. */
  enforceRootJail?: boolean
}

export function readWorkspaceFile(
  filePath: string,
  workspaceRoots: string[] = [],
  options: boolean | ReadWorkspaceFileOptions = false,
): {
  path: string
  content: string
  truncated: boolean
  imageBase64?: string
} {
  const opts: ReadWorkspaceFileOptions =
    typeof options === 'boolean' ? { imagePreview: options } : options
  const rawInput = typeof filePath === 'string' ? filePath.trim() : ''
  if (opts.enforceRootJail && (rawInput === '~' || rawInput.startsWith('~/') || rawInput.startsWith('~\\'))) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '文件路径超出允许访问的工作区目录范围。')
  }
  const expandedPath = rawInput ? expandHomeShortcut(rawInput) : ''
  if (!expandedPath || !path.isAbsolute(expandedPath) || expandedPath.includes('\0')) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, 'Invalid file path.')
  }
  if (opts.enforceRootJail && expandedPath.split(/[/\\]+/).includes('..')) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '文件路径不允许包含 ".." 上级跳转。')
  }
  const normalizedPath = path.resolve(expandedPath)
  assertNotSensitiveReadTarget(normalizedPath)

  let realFile: string
  try {
    realFile = fs.realpathSync(normalizedPath)
    assertNotSensitiveReadTarget(realFile)
    if (opts.enforceRootJail) {
      assertNotSensitive(realFile)
      if (workspaceRoots.length === 0 || !isPathWithinRoots(realFile, workspaceRoots)) {
        throw new HubRpcError(ErrorCode.PathNotAllowed, '文件路径超出允许访问的工作区目录范围。')
      }
    }
    const st = fs.statSync(realFile)
    if (!st.isFile()) {
      throw new HubRpcError(ErrorCode.InvalidParams, 'Target path is not a regular file.')
    }
    const ext = path.extname(normalizedPath).toLowerCase()
    const isImageExt = PREVIEW_IMAGE_EXTS.has(ext)
    if (opts.imageThumbnail) {
      if (!isImageExt) {
        throw new HubRpcError(ErrorCode.InvalidParams, '仅支持预览图片文件。')
      }
      const allowedRoots = opts.enforceRootJail
        ? workspaceRoots
        : (opts.allowedThumbnailRoots ?? getAutoThumbnailRoots(workspaceRoots))
      if (!isPathWithinRoots(realFile, allowedRoots)) {
        throw new HubRpcError(ErrorCode.PathNotAllowed, '图片不在自动缩略图预览目录范围内，请点击手动预览。')
      }
    }
    const fd = fs.openSync(realFile, 'r')
    try {
      if (opts.imageThumbnail) {
        const { bytes, type, width, height } = readValidatedImageBytes(fd)
        const imageBase64 = createCachedImageThumbnailBase64(bytes, `${realFile}\0${st.mtimeMs}`, {
          extHint: `.${type}`,
          width,
          height,
        })
        return imageBase64
          ? { path: realFile, content: '', truncated: false, imageBase64 }
          : { path: realFile, content: '', truncated: false }
      }
      if (opts.imagePreview && isImageExt) {
        const imageBase64 = readPreviewImage(fd)
        return { path: realFile, content: '', truncated: false, imageBase64 }
      }
      const len = Math.min(st.size, MAX_READ_BYTES)
      const buf = Buffer.alloc(len)
      fs.readSync(fd, buf, 0, len, 0)
      return {
        path: realFile,
        content: buf.toString('utf8'),
        truncated: st.size > MAX_READ_BYTES,
      }
    } finally {
      fs.closeSync(fd)
    }
  } catch (err) {
    if (err instanceof HubRpcError) throw err
    throw new HubRpcError(ErrorCode.NotFound, `Unable to read file: ${filePath}`)
  }
}

// Keep the path checks and the open descriptor shared with text reads. Never
// send a partial image or interpret a renamed document as an image.
function readValidatedImageBytes(fd: number): {
  bytes: Buffer
  type: string
  width: number
  height: number
} {
  const { size } = fs.fstatSync(fd)
  if (size > MAX_IMAGE_BYTES) {
    throw new HubRpcError(ErrorCode.InvalidParams, '图片超过 4 MB，请压缩后再预览。')
  }
  const bytes = Buffer.alloc(size)
  let offset = 0
  while (offset < size) {
    const n = fs.readSync(fd, bytes, offset, size - offset, offset)
    if (!n) throw new HubRpcError(ErrorCode.InvalidParams, '图片读取不完整，请重试。')
    offset += n
  }
  const invalid = new HubRpcError(ErrorCode.InvalidParams, '图片已损坏或格式不受支持。')
  let info: ReturnType<typeof imageSize>
  try {
    info = imageSize(bytes)
  } catch {
    throw invalid
  }
  const { type, width, height } = info
  if (!type || !['png', 'jpg', 'jpeg', 'gif', 'webp'].includes(type) || !width || !height) throw invalid
  if (width * height > MAX_IMAGE_PIXELS || Math.max(width, height) > 16_384) {
    throw new HubRpcError(ErrorCode.InvalidParams, '图片分辨率过高，请缩小尺寸后再预览。')
  }
  return { bytes, type, width, height }
}

function readPreviewImage(fd: number): string {
  return readValidatedImageBytes(fd).bytes.toString('base64')
}

export type GitChangeKind = 'modified' | 'added' | 'deleted' | 'renamed' | 'untracked'

export interface GitChangedFile {
  path: string
  status: GitChangeKind
  additions: number
  deletions: number
  staged?: boolean
  unstaged?: boolean
}

export interface WorkspaceGitStatus {
  path: string
  isGitRepo: boolean
  branch?: string
  headSha?: string
  totalAdditions: number
  totalDeletions: number
  files: GitChangedFile[]
  ahead?: number
  behind?: number
  hasUpstream?: boolean
  ghAvailable?: boolean
}

const GH_CACHE_TTL_MS = 60_000
let ghAvailabilityCache: { pathEnv: string; available: boolean; expiresAt: number } | null = null
let ghRefreshInFlight = false

export function resetGhAvailabilityCacheForTest(): void {
  ghAvailabilityCache = null
  ghRefreshInFlight = false
}

function findExecutableInPath(binName: string, pathEnv: string): string | null {
  if (!pathEnv) return null
  const isWin = process.platform === 'win32'
  const exts = isWin ? ['.exe', '.cmd', '.bat', ''] : ['']
  for (const dir of pathEnv.split(path.delimiter)) {
    const trimmed = dir.trim()
    if (!trimmed) continue
    for (const ext of exts) {
      const candidate = path.join(trimmed, binName + ext)
      try {
        fs.accessSync(candidate, isWin ? fs.constants.F_OK : fs.constants.X_OK)
        if (fs.statSync(candidate).isFile()) return candidate
      } catch {
        // not here
      }
    }
  }
  return null
}

function checkGhAvailable(): boolean {
  const pathEnv = process.env.PATH ?? ''
  const now = Date.now()
  const cached = ghAvailabilityCache
  if (cached && cached.pathEnv === pathEnv) {
    if (now < cached.expiresAt) {
      return cached.available
    }
    // Stale-while-revalidate asynchronously so `git.status` never blocks on cache refresh.
    const bin = findExecutableInPath('gh', pathEnv)
    if (!bin) {
      ghAvailabilityCache = { pathEnv, available: false, expiresAt: now + GH_CACHE_TTL_MS }
      return false
    }
    if (!ghRefreshInFlight) {
      ghRefreshInFlight = true
      execFile(
        bin,
        ['auth', 'status'],
        { timeout: 2_000, env: { ...process.env, GH_PROMPT_DISABLED: '1' } },
        err => {
          ghRefreshInFlight = false
          ghAvailabilityCache = {
            pathEnv,
            available: !err,
            expiresAt: Date.now() + GH_CACHE_TTL_MS,
          }
        },
      )
    }
    return cached.available
  }

  const bin = findExecutableInPath('gh', pathEnv)
  if (!bin) {
    ghAvailabilityCache = { pathEnv, available: false, expiresAt: now + GH_CACHE_TTL_MS }
    return false
  }
  const res = spawnSync(bin, ['auth', 'status'], {
    encoding: 'utf8',
    timeout: 1_200,
    env: { ...process.env, GH_PROMPT_DISABLED: '1' },
  })
  const available = res.status === 0
  ghAvailabilityCache = { pathEnv, available, expiresAt: now + GH_CACHE_TTL_MS }
  return available
}

function parsePorcelainPath(rawPath: string): { path: string; origPath?: string } {
  const unquote = (s: string): string => {
    const t = s.trim()
    if (t.startsWith('"') && t.endsWith('"')) {
      try {
        return JSON.parse(t) as string
      } catch {
        return t.slice(1, -1)
      }
    }
    return t
  }
  const arrowIdx = rawPath.indexOf(' -> ')
  if (arrowIdx >= 0) {
    const origPath = unquote(rawPath.slice(0, arrowIdx))
    const nextPath = unquote(rawPath.slice(arrowIdx + 4))
    return { path: nextPath, origPath }
  }
  return { path: unquote(rawPath) }
}

function parseNumstatIntoMap(stdout: string, statsByPath: Map<string, { add: number; del: number }>): void {
  for (const line of stdout.split('\n')) {
    if (!line.trim()) continue
    const parts = line.split('\t')
    if (parts.length < 3) continue
    const add = Number.parseInt(parts[0] ?? '0', 10)
    const del = Number.parseInt(parts[1] ?? '0', 10)
    const relPath = parts.slice(2).join('\t').trim()
    if (!relPath) continue
    const prev = statsByPath.get(relPath)
    statsByPath.set(relPath, {
      add: (prev?.add ?? 0) + (Number.isFinite(add) ? add : 0),
      del: (prev?.del ?? 0) + (Number.isFinite(del) ? del : 0),
    })
  }
}

function buildJailedGitEnv(jailRoots?: string[]): NodeJS.ProcessEnv | undefined {
  if (!jailRoots || jailRoots.length === 0) return undefined
  const ceilings = new Set<string>()
  for (const root of jailRoots) {
    try {
      ceilings.add(path.dirname(fs.realpathSync(root)))
    } catch {
      // ignore missing root
    }
  }
  if (ceilings.size === 0) return undefined
  return { ...process.env, GIT_CEILING_DIRECTORIES: [...ceilings].join(path.delimiter) }
}

export function inspectWorkspaceGitStatus(
  dirPath: string,
  workspaceRoots: string[],
  opts: { jailRoots?: string[] } = {},
): WorkspaceGitStatus {
  const realDir = resolveAllowedWorkspacePath(dirPath, workspaceRoots)
  const gitEnv = buildJailedGitEnv(opts.jailRoots)
  const isJailed = Boolean(opts.jailRoots && opts.jailRoots.length > 0)
  const inside = spawnSync('git', ['rev-parse', '--is-inside-work-tree'], {
    cwd: realDir,
    ...(gitEnv ? { env: gitEnv } : {}),
    encoding: 'utf8',
    timeout: 3_000,
  })
  if (inside.status !== 0 || inside.stdout.trim() !== 'true') {
    return { path: realDir, isGitRepo: false, totalAdditions: 0, totalDeletions: 0, files: [] }
  }

  const branchRes = spawnSync('git', ['branch', '--show-current'], {
    cwd: realDir,
    ...(gitEnv ? { env: gitEnv } : {}),
    encoding: 'utf8',
    timeout: 3_000,
  })
  const headRes = spawnSync('git', ['rev-parse', '--short', 'HEAD'], {
    cwd: realDir,
    ...(gitEnv ? { env: gitEnv } : {}),
    encoding: 'utf8',
    timeout: 3_000,
  })
  const hasHead = headRes.status === 0 && Boolean(headRes.stdout.trim())
  const headSha = hasHead ? headRes.stdout.trim() : undefined
  const branch = branchRes.status === 0 && branchRes.stdout.trim() ? branchRes.stdout.trim() : headSha

  // Best-effort upstream ahead/behind tracking (non-blocking local rev-list only)
  let hasUpstream = false
  let ahead = 0
  let behind = 0
  if (hasHead) {
    const revListRes = spawnSync('git', ['rev-list', '--left-right', '--count', '@{u}...HEAD'], {
      cwd: realDir,
      ...(gitEnv ? { env: gitEnv } : {}),
      encoding: 'utf8',
      timeout: 2_500,
    })
    if (revListRes.status === 0 && revListRes.stdout.trim()) {
      const [behindRaw, aheadRaw] = revListRes.stdout.trim().split(/\s+/)
      const parsedBehind = Number.parseInt(behindRaw ?? '0', 10)
      const parsedAhead = Number.parseInt(aheadRaw ?? '0', 10)
      hasUpstream = true
      behind = Number.isFinite(parsedBehind) && parsedBehind >= 0 ? parsedBehind : 0
      ahead = Number.isFinite(parsedAhead) && parsedAhead >= 0 ? parsedAhead : 0
    }
  }

  // Parse numstat against HEAD (or index + worktree on unborn branch)
  const statsByPath = new Map<string, { add: number; del: number }>()
  if (hasHead) {
    const numstatRes = spawnSync('git', ['diff', 'HEAD', '--numstat'], {
      cwd: realDir,
      ...(gitEnv ? { env: gitEnv } : {}),
      encoding: 'utf8',
      timeout: 5_000,
      maxBuffer: 2 * 1024 * 1024,
    })
    if (numstatRes.status === 0 && numstatRes.stdout) {
      parseNumstatIntoMap(numstatRes.stdout, statsByPath)
    }
  } else {
    for (const args of [['diff', '--cached', '--numstat'], ['diff', '--numstat']]) {
      const numstatRes = spawnSync('git', args, {
        cwd: realDir,
        ...(gitEnv ? { env: gitEnv } : {}),
        encoding: 'utf8',
        timeout: 5_000,
        maxBuffer: 2 * 1024 * 1024,
      })
      if (numstatRes.status === 0 && numstatRes.stdout) {
        parseNumstatIntoMap(numstatRes.stdout, statsByPath)
      }
    }
  }

  const statusRes = spawnSync('git', ['status', '--porcelain=v1', '-uall'], {
    cwd: realDir,
    ...(gitEnv ? { env: gitEnv } : {}),
    encoding: 'utf8',
    timeout: 5_000,
    maxBuffer: 2 * 1024 * 1024,
  })
  const files: GitChangedFile[] = []
  let totalAdditions = 0
  let totalDeletions = 0

  if (statusRes.status === 0 && statusRes.stdout) {
    for (const rawLine of statusRes.stdout.split('\n')) {
      if (rawLine.length < 4) continue
      const xy = rawLine.slice(0, 2)
      if (xy === '!!') continue
      const parsed = parsePorcelainPath(rawLine.slice(3))
      const rel = parsed.path
      if (!rel || rel.split(/[/\\]+/).includes('..')) continue
      const absCandidate = path.resolve(realDir, rel)
      if (isSensitivePath(absCandidate)) continue

      const x = xy[0] ?? ' '
      const y = xy[1] ?? ' '
      const isUntracked = xy === '??'
      const isUnmerged = x === 'U' || y === 'U' || xy === 'AA' || xy === 'DD'
      const staged = !isUntracked && !isUnmerged && x !== ' ' && x !== '?'
      const unstaged = isUntracked || isUnmerged || (y !== ' ' && y !== '?')

      const kind: GitChangeKind =
        isUntracked
          ? 'untracked'
          : xy.includes('R')
            ? 'renamed'
            : xy.includes('D')
              ? 'deleted'
              : xy.includes('A')
                ? 'added'
                : 'modified'

      let st = statsByPath.get(rel)
      if (!st && kind === 'untracked') {
        try {
          const fstat = fs.statSync(absCandidate)
          if (fstat.isFile() && fstat.size <= MAX_READ_BYTES) {
            const lineCount = fs.readFileSync(absCandidate, 'utf8').split('\n').length
            st = { add: lineCount, del: 0 }
          }
        } catch {
          // ignore
        }
      }
      const additions = st?.add ?? 0
      const deletions = st?.del ?? 0
      totalAdditions += additions
      totalDeletions += deletions
      files.push({ path: rel, status: kind, additions, deletions, staged, unstaged })
      if (files.length >= MAX_CHANGED_FILES) break
    }
  }

  return {
    path: realDir,
    isGitRepo: true,
    branch: branch || undefined,
    headSha,
    totalAdditions,
    totalDeletions,
    files,
    ahead,
    behind,
    hasUpstream,
    ghAvailable: isJailed ? false : checkGhAvailable(),
  }
}

export function readWorkspaceGitDiff(
  dirPath: string,
  workspaceRoots: string[],
  opts: { filePath?: string; baseCommitSha?: string; jailRoots?: string[] } = {},
): {
  path: string
  filePath?: string
  diff: string
  truncated: boolean
} {
  const realDir = resolveAllowedWorkspacePath(dirPath, workspaceRoots)
  const gitEnv = buildJailedGitEnv(opts.jailRoots)
  const relFile = opts.filePath?.trim()
  if (relFile) {
    if (path.isAbsolute(relFile) || relFile.split(/[/\\]+/).includes('..')) {
      throw new HubRpcError(ErrorCode.PathNotAllowed, 'Invalid relative file path.')
    }
    const resolvedTarget = path.resolve(realDir, relFile)
    if (resolvedTarget !== realDir && !resolvedTarget.startsWith(realDir + path.sep)) {
      throw new HubRpcError(ErrorCode.PathNotAllowed, 'File path escapes workspace.')
    }
    assertNotSensitive(resolvedTarget)
    try {
      const lst = fs.lstatSync(resolvedTarget)
      if (lst.isSymbolicLink()) {
        const realTarget = fs.realpathSync(resolvedTarget)
        resolveAllowedWorkspacePath(path.dirname(realTarget), workspaceRoots)
        assertNotSensitive(realTarget)
      }
    } catch (err) {
      if (err instanceof HubRpcError) throw err
    }
  }

  const baseRef =
    opts.baseCommitSha && /^[0-9a-f]{7,40}$/i.test(opts.baseCommitSha)
      ? opts.baseCommitSha
      : undefined
  const headCheck = spawnSync('git', ['rev-parse', '--verify', 'HEAD'], {
    cwd: realDir,
    ...(gitEnv ? { env: gitEnv } : {}),
    encoding: 'utf8',
    timeout: 3_000,
  })
  const targetRef = baseRef ?? (headCheck.status === 0 ? 'HEAD' : undefined)

  const diffArgs = ['diff', '--no-color', '--unified=3']
  if (targetRef) diffArgs.push(targetRef)
  if (relFile) diffArgs.push('--', relFile)

  const diffRes = spawnSync('git', diffArgs, {
    cwd: realDir,
    ...(gitEnv ? { env: gitEnv } : {}),
    encoding: 'utf8',
    timeout: 6_000,
    maxBuffer: 4 * 1024 * 1024,
  })
  let rawDiff = diffRes.status === 0 ? diffRes.stdout : ''

  // If a specific untracked file was requested, `git diff HEAD -- <file>` is empty; synthesize its `+` preview.
  if (!rawDiff.trim() && relFile) {
    const absFile = path.resolve(realDir, relFile)
    try {
      const lst = fs.lstatSync(absFile)
      if (lst.isSymbolicLink()) {
        throw new HubRpcError(ErrorCode.PathNotAllowed, 'Symlink diff preview outside git index is blocked.')
      }
      if (lst.isFile()) {
        assertNotSensitive(absFile)
        const realFile = fs.realpathSync(absFile)
        resolveAllowedWorkspacePath(path.dirname(realFile), workspaceRoots)
        assertNotSensitive(realFile)
        const readLen = Math.min(lst.size, MAX_READ_BYTES)
        const fd = fs.openSync(realFile, 'r')
        try {
          const buf = Buffer.alloc(readLen)
          fs.readSync(fd, buf, 0, readLen, 0)
          const lines = buf.toString('utf8').split('\n')
          rawDiff = [
            `--- /dev/null`,
            `+++ b/${relFile}`,
            `@@ -0,0 +1,${lines.length} @@`,
            ...lines.map(l => `+${l}`),
          ].join('\n')
        } finally {
          fs.closeSync(fd)
        }
      }
    } catch (err) {
      if (err instanceof HubRpcError) throw err
    }
  }

  // Filter out any sensitive hunks when viewing whole-workspace diff (`relFile` omitted)
  if (!relFile && rawDiff) {
    const filteredChunks: string[] = []
    for (const chunk of rawDiff.split(/^(?=diff --git )/m)) {
      if (!chunk.trim()) continue
      const m = chunk.match(/^diff --git a\/(.+?) b\/(.+)$/m)
      const bPath = m?.[2]?.trim()
      if (bPath && isSensitivePath(path.resolve(realDir, bPath))) {
        continue
      }
      filteredChunks.push(chunk)
    }
    rawDiff = filteredChunks.join('')
  }

  const truncated = Buffer.byteLength(rawDiff, 'utf8') > MAX_DIFF_BYTES
  const sliced = truncated ? Buffer.from(rawDiff, 'utf8').subarray(0, MAX_DIFF_BYTES).toString('utf8') : rawDiff
  return {
    path: realDir,
    filePath: relFile,
    diff: sliced,
    truncated,
  }
}

interface StoredCheckpointEntry extends CheckpointInfo {
  cwd: string
}

export class CheckpointManager {
  private readonly storePath: string
  private entries: StoredCheckpointEntry[] = []

  constructor(storePath = path.join(defaultDataDir(), 'checkpoints.json')) {
    this.storePath = storePath
    this.load()
  }

  list(sessionId: string, cwd?: string): CheckpointInfo[] {
    const normCwd = cwd ? safeRealpath(cwd) : undefined
    return this.entries
      .filter(e => e.sessionId === sessionId || (normCwd !== undefined && e.cwd === normCwd))
      .slice(0, 30)
      .map(({ cwd: _cwd, ...rest }) => rest)
  }

  create(
    sessionId: string,
    cwd: string,
    label?: string,
    opts: { deduplicateUnchanged?: boolean } = {},
  ): CheckpointInfo {
    const realCwd = safeRealpath(cwd)
    const sha = captureWorkingTreeCommit(realCwd, label ?? `lework-${sessionId}`)
    if (!sha) {
      throw new HubRpcError(ErrorCode.InvalidParams, '当前目录不是 Git 仓库，无法创建快照检查点')
    }

    if (opts.deduplicateUnchanged) {
      const latest = this.entries.find(e => e.cwd === realCwd)
      if (latest && isSameGitTree(realCwd, latest.commitSha, sha)) {
        const { cwd: _c, ...info } = latest
        return info
      }
    }

    const info: CheckpointInfo = {
      id: `ckpt_${crypto.randomBytes(5).toString('hex')}`,
      sessionId,
      label: label?.trim() || `手动快照 (${sha.slice(0, 8)})`,
      commitSha: sha,
      createdAt: Date.now(),
    }
    this.entries.unshift({ ...info, cwd: realCwd })
    if (this.entries.length > 200) {
      this.entries = this.entries.slice(0, 200)
    }
    this.save()
    return info
  }

  restore(sessionId: string, cwd: string, checkpointId: string): void {
    const realCwd = safeRealpath(cwd)
    const found = this.entries.find(
      c => c.id === checkpointId && (c.sessionId === sessionId || c.cwd === realCwd),
    )
    if (!found) {
      throw new HubRpcError(ErrorCode.NotFound, `Checkpoint "${checkpointId}" not found`)
    }
    if (!/^[0-9a-f]{7,40}$/i.test(found.commitSha)) {
      throw new HubRpcError(ErrorCode.InvalidParams, '检查点缺少有效的 Git 快照哈希，无法回退')
    }

    // Safety net: automatically snapshot current working tree before overwriting tracked files,
    // so an accidental rollback can itself be undone in one tap.
    const currentSha = captureWorkingTreeCommit(realCwd, `lework-pre-restore-${sessionId}`)
    if (currentSha && !isSameGitTree(realCwd, currentSha, found.commitSha)) {
      this.create(sessionId, realCwd, `回退前自动备份 (${currentSha.slice(0, 8)})`, {
        deduplicateUnchanged: true,
      })
    }

    const res = spawnSync('git', ['checkout', found.commitSha, '--', '.'], {
      cwd: realCwd,
      encoding: 'utf8',
      timeout: 6_000,
    })
    if (res.status !== 0) {
      throw new HubRpcError(
        ErrorCode.Internal,
        `回退检查点失败: ${(res.stderr || res.stdout || '').trim().slice(0, 180)}`,
      )
    }
  }

  private load(): void {
    try {
      if (!fs.existsSync(this.storePath)) return
      const parsed = JSON.parse(fs.readFileSync(this.storePath, 'utf8')) as {
        checkpoints?: StoredCheckpointEntry[]
      }
      if (Array.isArray(parsed.checkpoints)) {
        this.entries = parsed.checkpoints
      }
    } catch {
      this.entries = []
    }
  }

  private save(): void {
    try {
      fs.mkdirSync(path.dirname(this.storePath), { recursive: true, mode: 0o700 })
      fs.writeFileSync(
        this.storePath,
        JSON.stringify({ checkpoints: this.entries }, null, 2) + '\n',
        { encoding: 'utf8', mode: 0o600 },
      )
      fs.chmodSync(this.storePath, 0o600)
    } catch {
      // ignore in read-only test env
    }
  }
}

function safeRealpath(p: string): string {
  try {
    return fs.realpathSync(p)
  } catch {
    return path.resolve(p)
  }
}

/**
 * Creates a commit object capturing current tracked working-tree + index state without mutating
 * the working tree (`git stash create`), falling back to `HEAD` when the working tree is clean.
 */
function captureWorkingTreeCommit(cwd: string, message: string): string | null {
  const stashRes = spawnSync('git', ['stash', 'create', message], {
    cwd,
    encoding: 'utf8',
    timeout: 5_000,
  })
  const stashSha = stashRes.status === 0 ? stashRes.stdout.trim() : ''
  if (/^[0-9a-f]{7,40}$/i.test(stashSha)) {
    return stashSha.slice(0, 12)
  }
  const headRes = spawnSync('git', ['rev-parse', '--short=12', 'HEAD'], {
    cwd,
    encoding: 'utf8',
    timeout: 3_000,
  })
  const headSha = headRes.status === 0 ? headRes.stdout.trim() : ''
  return /^[0-9a-f]{7,40}$/i.test(headSha) ? headSha : null
}

function isSameGitTree(cwd: string, shaA: string, shaB: string): boolean {
  if (shaA === shaB) return true
  const treeA = spawnSync('git', ['rev-parse', `${shaA}^{tree}`], { cwd, encoding: 'utf8', timeout: 2_500 })
  const treeB = spawnSync('git', ['rev-parse', `${shaB}^{tree}`], { cwd, encoding: 'utf8', timeout: 2_500 })
  return (
    treeA.status === 0 &&
    treeB.status === 0 &&
    Boolean(treeA.stdout.trim()) &&
    treeA.stdout.trim() === treeB.stdout.trim()
  )
}

/**
 * Returns the managed worktree root directory (`$LEWORK_WORKTREES_DIR`, default `~/.lework-worktrees`),
 * physically separate from `~/.lework` credentials so `path-guard` keeps secrets isolated.
 */
export function getManagedWorktreesRoot(): string {
  const custom = process.env.LEWORK_WORKTREES_DIR?.trim()
  const target = custom ? path.resolve(custom) : path.join(os.homedir(), '.lework-worktrees')
  try {
    fs.mkdirSync(target, { recursive: true, mode: 0o755 })
    return fs.realpathSync(target)
  } catch {
    return target
  }
}

export function normalizeWorktreeBranch(rawBranch: string | undefined, shortId: string): string {
  const trimmed = (rawBranch ?? '').trim()
  let candidate: string
  if (!trimmed) {
    const now = new Date()
    const mm = String(now.getMonth() + 1).padStart(2, '0')
    const dd = String(now.getDate()).padStart(2, '0')
    const cleanShort = shortId.toLowerCase().replace(/[^a-z0-9]/g, '').slice(0, 6) || 'task'
    candidate = `lework/${mm}${dd}-${cleanShort}`
  } else {
    const cleaned = trimmed
      .replace(/\s+/g, '-')
      .replace(/[^A-Za-z0-9._/-]/g, '-')
      .replace(/\/+/g, '/')
      .replace(/^[-./]+|[-./]+$/g, '')
      .slice(0, 72)
    if (!cleaned) {
      throw new HubRpcError(ErrorCode.InvalidParams, '分支名称格式无效')
    }
    candidate = cleaned.includes('/') ? cleaned : `lework/${cleaned}`
  }

  const check = spawnSync('git', ['check-ref-format', '--branch', candidate], {
    encoding: 'utf8',
    timeout: 2_500,
  })
  if (check.status !== 0) {
    throw new HubRpcError(ErrorCode.InvalidParams, `分支名称不合法: ${candidate}`)
  }
  return check.stdout.trim() || candidate
}

function runGitWithLockRetry(cwd: string, args: string[], timeoutMs = 15_000) {
  let res = spawnSync('git', args, { cwd, encoding: 'utf8', timeout: timeoutMs })
  for (let attempt = 0; attempt < 3 && res.status !== 0; attempt++) {
    const errText = `${res.stderr ?? ''}\n${res.stdout ?? ''}`
    if (!/Unable to create .*\.lock|Another git process seems to be running/i.test(errText)) {
      break
    }
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 120 * (attempt + 1))
    res = spawnSync('git', args, { cwd, encoding: 'utf8', timeout: timeoutMs })
  }
  return res
}

const LEFTOVER_ONLY_DIRS = new Set(['node_modules', '.next', 'dist', 'build', '.gradle', '.kotlin'])

export function isManagedWorktreePath(candidatePath: string): boolean {
  if (!candidatePath || !path.isAbsolute(candidatePath) || path.resolve(candidatePath) !== candidatePath) {
    return false
  }
  const root = getManagedWorktreesRoot()
  const parentDir = path.dirname(candidatePath)
  let realParent: string
  try {
    realParent = fs.existsSync(parentDir) ? fs.realpathSync(parentDir) : path.resolve(parentDir)
  } catch {
    return false
  }
  const normalizedCandidate = path.join(realParent, path.basename(candidatePath))
  const rel = path.relative(root, normalizedCandidate)
  if (!rel || path.isAbsolute(rel)) return false
  const parts = rel.split(path.sep)
  return parts.length === 2 && parts.every(seg => seg.length > 0 && seg !== '.' && seg !== '..')
}

export function restoreSessionWorktreeIfNeeded(
  worktree: SessionWorktreeInfo,
  desiredCwd?: string,
): {
  sessionCwd: string
  worktree: SessionWorktreeInfo
  restored: boolean
} {
  const wtPath = path.resolve(worktree.worktreePath)
  const gitMarker = path.join(wtPath, '.git')
  if (fs.existsSync(gitMarker)) {
    const resolvedWt = safeRealpath(wtPath)
    const resolvedCwd =
      desiredCwd && fs.existsSync(desiredCwd) ? safeRealpath(desiredCwd) : resolvedWt
    return {
      sessionCwd: resolvedCwd,
      worktree: { ...worktree, worktreePath: resolvedWt, cleanedUp: false },
      restored: false,
    }
  }

  if (!isManagedWorktreePath(wtPath)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '非受管分支工作区目录，已拒绝自动重建')
  }
  if (!worktree.baseRepoPath || !fs.existsSync(worktree.baseRepoPath)) {
    throw new HubRpcError(ErrorCode.NotFound, `主仓库目录不存在，无法恢复分支工作区: ${worktree.baseRepoPath}`)
  }
  const baseRepoPath = safeRealpath(worktree.baseRepoPath)
  assertNotSensitive(baseRepoPath)

  // Clear leftover build/cache-only directories (e.g. orphan node_modules) before re-attaching worktree
  if (fs.existsSync(wtPath)) {
    const entries = fs.readdirSync(wtPath)
    const onlyLeftovers = entries.every(name => LEFTOVER_ONLY_DIRS.has(name))
    if (!onlyLeftovers && entries.length > 0) {
      throw new HubRpcError(
        ErrorCode.Conflict,
        `目标分支工作区目录非空且无 Git 元数据，已阻止覆盖: ${wtPath}`,
      )
    }
    for (const entry of entries) {
      fs.rmSync(path.join(wtPath, entry), { recursive: true, force: true })
    }
  } else {
    fs.mkdirSync(path.dirname(wtPath), { recursive: true, mode: 0o755 })
  }

  runGitWithLockRetry(baseRepoPath, ['worktree', 'prune'], 3_000)

  const branch = worktree.branch
  const hasLocalBranch =
    spawnSync('git', ['show-ref', '--verify', '--quiet', `refs/heads/${branch}`], {
      cwd: baseRepoPath,
      timeout: 2_500,
    }).status === 0
  const hasRemoteBranch =
    !hasLocalBranch &&
    spawnSync('git', ['show-ref', '--verify', '--quiet', `refs/remotes/origin/${branch}`], {
      cwd: baseRepoPath,
      timeout: 2_500,
    }).status === 0

  const addArgs = hasLocalBranch
    ? ['worktree', 'add', wtPath, branch]
    : hasRemoteBranch
      ? ['worktree', 'add', '-b', branch, wtPath, `origin/${branch}`]
      : ['worktree', 'add', '-b', branch, wtPath, 'HEAD']

  const addRes = runGitWithLockRetry(baseRepoPath, addArgs, 15_000)
  if (addRes.status !== 0) {
    const detail = (addRes.stderr || addRes.stdout || '').trim().split('\n')[0] ?? 'git worktree add failed'
    throw new HubRpcError(ErrorCode.InvalidParams, `无法恢复独立分支工作区 (${branch}): ${detail}`)
  }

  const realWtPath = safeRealpath(wtPath)
  let sessionCwd = realWtPath
  if (desiredCwd) {
    const rel = path.relative(worktree.worktreePath, desiredCwd)
    if (rel && !rel.startsWith('..') && !path.isAbsolute(rel)) {
      const subCandidate = path.join(realWtPath, rel)
      if (fs.existsSync(subCandidate)) {
        sessionCwd = safeRealpath(subCandidate)
      }
    }
  }

  return {
    sessionCwd,
    worktree: {
      ...worktree,
      baseRepoPath,
      worktreePath: realWtPath,
      cleanedUp: false,
    },
    restored: true,
  }
}

export function createSessionWorktree(opts: {
  cwd: string
  workspaceRoots: string[]
  requestedBranch?: string
  shortId: string
}): {
  sessionCwd: string
  worktree: SessionWorktreeInfo
} {
  const realCwd = resolveAllowedWorkspacePath(opts.cwd, opts.workspaceRoots)
  const topRes = spawnSync('git', ['rev-parse', '--show-toplevel'], {
    cwd: realCwd,
    encoding: 'utf8',
    timeout: 3_000,
  })
  if (topRes.status !== 0 || !topRes.stdout.trim()) {
    throw new HubRpcError(
      ErrorCode.InvalidParams,
      '所选目录不是 Git 仓库，无法开启独立分支工作区',
    )
  }
  const baseRepoPath = safeRealpath(topRes.stdout.trim())
  assertNotSensitive(baseRepoPath)

  const headRes = spawnSync('git', ['rev-parse', '--verify', 'HEAD'], {
    cwd: baseRepoPath,
    encoding: 'utf8',
    timeout: 3_000,
  })
  if (headRes.status !== 0 || !headRes.stdout.trim()) {
    throw new HubRpcError(
      ErrorCode.InvalidParams,
      '该 Git 仓库尚无初始提交（HEAD），请先完成首次提交后再开启独立分支工作区',
    )
  }
  const baseCommitSha = headRes.stdout.trim().slice(0, 12)

  const baseBranchRes = spawnSync('git', ['branch', '--show-current'], {
    cwd: baseRepoPath,
    encoding: 'utf8',
    timeout: 3_000,
  })
  const baseBranch = baseBranchRes.status === 0 && baseBranchRes.stdout.trim()
    ? baseBranchRes.stdout.trim()
    : undefined

  const branch = normalizeWorktreeBranch(opts.requestedBranch, opts.shortId)
  const repoSlug =
    path.basename(baseRepoPath).replace(/[^A-Za-z0-9._-]+/g, '-').replace(/^-|-$/g, '') || 'repo'
  const repoHash = crypto.createHash('sha256').update(baseRepoPath).digest('hex').slice(0, 6)
  const branchDirSlug =
    branch.replace(/[^A-Za-z0-9._-]+/g, '-').replace(/-+/g, '-').replace(/^-|-$/g, '') || opts.shortId

  const worktreesRoot = getManagedWorktreesRoot()
  const repoContainer = path.join(worktreesRoot, `${repoSlug}-${repoHash}`)
  fs.mkdirSync(repoContainer, { recursive: true, mode: 0o755 })

  let worktreePath = path.join(repoContainer, branchDirSlug)
  if (fs.existsSync(worktreePath)) {
    worktreePath = path.join(repoContainer, `${branchDirSlug}-${opts.shortId.slice(0, 4)}`)
  }

  // Prune stale git worktree metadata before creating a new checkout
  runGitWithLockRetry(baseRepoPath, ['worktree', 'prune'], 3_000)

  const branchExists =
    spawnSync('git', ['show-ref', '--verify', '--quiet', `refs/heads/${branch}`], {
      cwd: baseRepoPath,
      timeout: 2_500,
    }).status === 0

  const addArgs = branchExists
    ? ['worktree', 'add', worktreePath, branch]
    : ['worktree', 'add', '-b', branch, worktreePath, 'HEAD']

  const addRes = runGitWithLockRetry(baseRepoPath, addArgs, 15_000)
  if (addRes.status !== 0) {
    const detail = (addRes.stderr || addRes.stdout || '').trim().split('\n')[0] ?? 'git worktree add failed'
    throw new HubRpcError(
      ErrorCode.InvalidParams,
      `无法创建独立分支工作区 (${branch}): ${detail}`,
    )
  }

  const realWorktreePath = safeRealpath(worktreePath)
  const relSubDir = path.relative(baseRepoPath, realCwd)
  const candidateSessionCwd =
    relSubDir && !relSubDir.startsWith('..') && !path.isAbsolute(relSubDir)
      ? path.join(realWorktreePath, relSubDir)
      : realWorktreePath
  const sessionCwd = fs.existsSync(candidateSessionCwd) ? safeRealpath(candidateSessionCwd) : realWorktreePath

  return {
    sessionCwd,
    worktree: {
      baseRepoPath,
      worktreePath: realWorktreePath,
      branch,
      ...(baseBranch ? { baseBranch } : {}),
      baseCommitSha,
      cleanedUp: false,
    },
  }
}

export function cleanupSessionWorktree(worktree: SessionWorktreeInfo): {
  cleanedUp: boolean
  dirty: boolean
  branchRemoved: boolean
} {
  if (!worktree.worktreePath || !fs.existsSync(worktree.worktreePath)) {
    if (worktree.baseRepoPath && fs.existsSync(worktree.baseRepoPath)) {
      spawnSync('git', ['worktree', 'prune'], {
        cwd: worktree.baseRepoPath,
        encoding: 'utf8',
        timeout: 3_000,
      })
    }
    return { cleanedUp: true, dirty: false, branchRemoved: false }
  }

  const statusRes = spawnSync('git', ['status', '--porcelain=v1', '-uall'], {
    cwd: worktree.worktreePath,
    encoding: 'utf8',
    timeout: 5_000,
  })
  if (statusRes.status !== 0 || statusRes.stdout.trim().length > 0) {
    // Protect uncommitted / untracked work unconditionally
    return { cleanedUp: false, dirty: true, branchRemoved: false }
  }

  const curHeadRes = spawnSync('git', ['rev-parse', '--short=12', 'HEAD'], {
    cwd: worktree.worktreePath,
    encoding: 'utf8',
    timeout: 3_000,
  })
  const curHeadSha = curHeadRes.status === 0 ? curHeadRes.stdout.trim() : ''

  const removeRes = runGitWithLockRetry(worktree.baseRepoPath, ['worktree', 'remove', worktree.worktreePath], 10_000)
  if (removeRes.status !== 0 && fs.existsSync(worktree.worktreePath)) {
    return { cleanedUp: false, dirty: false, branchRemoved: false }
  }

  let branchRemoved = false
  // Only delete the branch ref if zero new commits were made since the worktree was branched
  if (
    worktree.branch &&
    worktree.baseCommitSha &&
    curHeadSha &&
    curHeadSha.startsWith(worktree.baseCommitSha.slice(0, 7))
  ) {
    const delBranch = spawnSync('git', ['branch', '-d', worktree.branch], {
      cwd: worktree.baseRepoPath,
      encoding: 'utf8',
      timeout: 3_000,
    })
    branchRemoved = delBranch.status === 0
  }

  return { cleanedUp: true, dirty: false, branchRemoved }
}

// ---------------------------------------------------------------------------
// Git Workflow Mutations (Stage, Unstage, Discard, Commit, Push, PR, Merge)
// ---------------------------------------------------------------------------

function resolveGitWorkDir(
  dirPath: string,
  workspaceRoots: string[],
): { realDir: string; gitCwd: string } {
  const realDir = resolveAllowedWorkspacePath(dirPath, workspaceRoots)
  assertNotSensitive(realDir)
  const topRes = spawnSync('git', ['rev-parse', '--show-toplevel'], {
    cwd: realDir,
    encoding: 'utf8',
    timeout: 3_000,
  })
  if (topRes.status !== 0 || !topRes.stdout.trim()) {
    throw new HubRpcError(ErrorCode.InvalidParams, '当前目录不是 Git 仓库')
  }
  const repoRoot = safeRealpath(topRes.stdout.trim())
  assertNotSensitive(repoRoot)
  let gitCwd = realDir
  try {
    gitCwd = resolveAllowedWorkspacePath(repoRoot, workspaceRoots)
  } catch {
    gitCwd = realDir
  }
  return { realDir, gitCwd }
}

function validateRelativeRepoFile(
  gitCwd: string,
  rawFilePath: string,
  workspaceRoots: string[],
): { relPath: string; absPath: string } {
  const rel = typeof rawFilePath === 'string' ? rawFilePath.trim() : ''
  if (!rel || rel.includes('\0') || path.isAbsolute(rel) || rel.split(/[/\\]+/).includes('..')) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '无效的相对文件路径')
  }
  const normalizedPosix = rel.replace(/\\/g, '/').replace(/^\/+/, '')
  if (!normalizedPosix || normalizedPosix === '.git' || normalizedPosix.startsWith('.git/')) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '禁止操作 .git 内部目录')
  }
  const absPath = path.resolve(gitCwd, normalizedPosix)
  if (absPath === gitCwd || !absPath.startsWith(gitCwd + path.sep)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '文件路径超出仓库根目录范围')
  }
  assertNotSensitive(absPath)
  try {
    const lst = fs.lstatSync(absPath)
    if (lst.isSymbolicLink()) {
      try {
        const realTarget = fs.realpathSync(absPath)
        resolveAllowedWorkspacePath(path.dirname(realTarget), workspaceRoots)
        assertNotSensitive(realTarget)
      } catch (err) {
        if (err instanceof HubRpcError) throw err
      }
    }
  } catch (err) {
    if (err instanceof HubRpcError) throw err
  }
  return { relPath: normalizedPosix, absPath }
}

function firstGitErrorLine(res: { stderr?: string | null; stdout?: string | null }, fallback: string): string {
  const raw = `${res.stderr ?? ''}\n${res.stdout ?? ''}`.trim()
  const first = raw.split('\n').find(line => line.trim().length > 0)?.trim()
  return (first || fallback).slice(0, 240)
}

function hasGitHead(gitCwd: string): boolean {
  const res = spawnSync('git', ['rev-parse', '--verify', 'HEAD'], {
    cwd: gitCwd,
    encoding: 'utf8',
    timeout: 3_000,
  })
  return res.status === 0
}

export function stageWorkspaceFiles(
  dirPath: string,
  workspaceRoots: string[],
  opts: { filePath?: string; all?: boolean },
): { status: WorkspaceGitStatus } {
  const { gitCwd } = resolveGitWorkDir(dirPath, workspaceRoots)

  if (opts.all) {
    const statusRes = spawnSync('git', ['status', '--porcelain=v1', '-uall'], {
      cwd: gitCwd,
      encoding: 'utf8',
      timeout: 5_000,
      maxBuffer: 2 * 1024 * 1024,
    })
    const safePaths: string[] = []
    let hasSensitive = false
    if (statusRes.status === 0 && statusRes.stdout) {
      for (const rawLine of statusRes.stdout.split('\n')) {
        if (rawLine.length < 4) continue
        const xy = rawLine.slice(0, 2)
        if (xy === '!!') continue
        const parsed = parsePorcelainPath(rawLine.slice(3))
        const candidates = [parsed.path, parsed.origPath].filter((p): p is string => Boolean(p))
        for (const candidate of candidates) {
          if (candidate.split(/[/\\]+/).includes('..')) {
            hasSensitive = true
            continue
          }
          const abs = path.resolve(gitCwd, candidate)
          if (isSensitivePath(abs)) {
            hasSensitive = true
            continue
          }
          safePaths.push(candidate)
        }
      }
    }
    if (!hasSensitive) {
      const res = runGitWithLockRetry(gitCwd, ['add', '-A'], 10_000)
      if (res.status !== 0) {
        throw new HubRpcError(ErrorCode.InvalidParams, `暂存全部改动失败: ${firstGitErrorLine(res, 'git add failed')}`)
      }
    } else {
      const uniquePaths = [...new Set(safePaths)]
      for (let i = 0; i < uniquePaths.length; i += 100) {
        const chunk = uniquePaths.slice(i, i + 100)
        const res = runGitWithLockRetry(gitCwd, ['add', '-A', '--', ...chunk], 10_000)
        if (res.status !== 0) {
          throw new HubRpcError(ErrorCode.InvalidParams, `暂存改动失败: ${firstGitErrorLine(res, 'git add failed')}`)
        }
      }
    }
  } else if (opts.filePath) {
    const { relPath } = validateRelativeRepoFile(gitCwd, opts.filePath, workspaceRoots)
    const res = runGitWithLockRetry(gitCwd, ['add', '-A', '--', relPath], 10_000)
    if (res.status !== 0) {
      throw new HubRpcError(ErrorCode.InvalidParams, `暂存文件失败: ${firstGitErrorLine(res, 'git add failed')}`)
    }
  } else {
    throw new HubRpcError(ErrorCode.InvalidParams, '请指定要暂存的文件或选择暂存全部')
  }

  return { status: inspectWorkspaceGitStatus(dirPath, workspaceRoots) }
}

export function unstageWorkspaceFiles(
  dirPath: string,
  workspaceRoots: string[],
  opts: { filePath?: string; all?: boolean },
): { status: WorkspaceGitStatus } {
  const { gitCwd } = resolveGitWorkDir(dirPath, workspaceRoots)
  const headExists = hasGitHead(gitCwd)

  if (opts.all) {
    const args = headExists
      ? ['reset', '-q', 'HEAD', '--']
      : ['rm', '--cached', '-r', '-q', '--ignore-unmatch', '--', '.']
    const res = runGitWithLockRetry(gitCwd, args, 10_000)
    if (res.status !== 0) {
      throw new HubRpcError(ErrorCode.InvalidParams, `取消全部暂存失败: ${firstGitErrorLine(res, 'git reset failed')}`)
    }
  } else if (opts.filePath) {
    const { relPath } = validateRelativeRepoFile(gitCwd, opts.filePath, workspaceRoots)
    const args = headExists
      ? ['reset', '-q', 'HEAD', '--', relPath]
      : ['rm', '--cached', '-q', '--ignore-unmatch', '--', relPath]
    const res = runGitWithLockRetry(gitCwd, args, 10_000)
    if (res.status !== 0) {
      throw new HubRpcError(ErrorCode.InvalidParams, `取消暂存文件失败: ${firstGitErrorLine(res, 'git reset failed')}`)
    }
  } else {
    throw new HubRpcError(ErrorCode.InvalidParams, '请指定要取消暂存的文件或选择全部取消暂存')
  }

  return { status: inspectWorkspaceGitStatus(dirPath, workspaceRoots) }
}

export function discardWorkspaceFile(
  dirPath: string,
  workspaceRoots: string[],
  filePath: string,
): { status: WorkspaceGitStatus } {
  const { gitCwd } = resolveGitWorkDir(dirPath, workspaceRoots)
  const { relPath, absPath } = validateRelativeRepoFile(gitCwd, filePath, workspaceRoots)

  const statusRes = spawnSync('git', ['status', '--porcelain=v1', '-uall'], {
    cwd: gitCwd,
    encoding: 'utf8',
    timeout: 5_000,
    maxBuffer: 2 * 1024 * 1024,
  })
  let matchedXy: string | null = null
  let matchedOrigPath: string | undefined
  if (statusRes.status === 0 && statusRes.stdout) {
    for (const rawLine of statusRes.stdout.split('\n')) {
      if (rawLine.length < 4) continue
      const xy = rawLine.slice(0, 2)
      const parsed = parsePorcelainPath(rawLine.slice(3))
      if (parsed.path === relPath) {
        matchedXy = xy
        matchedOrigPath = parsed.origPath
        break
      }
    }
  }

  if (matchedXy?.includes('R') && matchedOrigPath) {
    const { relPath: origRel } = validateRelativeRepoFile(gitCwd, matchedOrigPath, workspaceRoots)
    const resetRes = runGitWithLockRetry(gitCwd, ['reset', '-q', 'HEAD', '--', origRel, relPath], 10_000)
    if (resetRes.status !== 0) {
      throw new HubRpcError(ErrorCode.InvalidParams, `放弃重命名改动失败: ${firstGitErrorLine(resetRes, 'git reset failed')}`)
    }
    const checkoutOrig = runGitWithLockRetry(gitCwd, ['checkout', 'HEAD', '--', origRel], 10_000)
    if (checkoutOrig.status !== 0) {
      throw new HubRpcError(ErrorCode.InvalidParams, `恢复原文件失败: ${firstGitErrorLine(checkoutOrig, 'git checkout failed')}`)
    }
    if (relPath !== origRel) {
      try {
        const lst = fs.lstatSync(absPath)
        if (lst.isDirectory() && !lst.isSymbolicLink()) {
          fs.rmSync(absPath, { recursive: true, force: true })
        } else {
          fs.unlinkSync(absPath)
        }
      } catch {
        // already removed
      }
    }
    return { status: inspectWorkspaceGitStatus(dirPath, workspaceRoots) }
  }

  if (matchedXy === '??') {
    assertNotSensitive(absPath)
    try {
      const lst = fs.lstatSync(absPath)
      if (lst.isDirectory() && !lst.isSymbolicLink()) {
        fs.rmSync(absPath, { recursive: true, force: true })
      } else {
        fs.unlinkSync(absPath)
      }
    } catch (err) {
      throw new HubRpcError(
        ErrorCode.InvalidParams,
        `删除未跟踪文件失败: ${err instanceof Error ? err.message : String(err)}`,
      )
    }
    return { status: inspectWorkspaceGitStatus(dirPath, workspaceRoots) }
  }

  const headExists = hasGitHead(gitCwd)
  const inHead =
    headExists &&
    spawnSync('git', ['cat-file', '-e', `HEAD:${relPath}`], {
      cwd: gitCwd,
      encoding: 'utf8',
      timeout: 3_000,
    }).status === 0

  if (inHead) {
    const res = runGitWithLockRetry(gitCwd, ['checkout', 'HEAD', '--', relPath], 10_000)
    if (res.status !== 0) {
      throw new HubRpcError(ErrorCode.InvalidParams, `放弃文件修改失败: ${firstGitErrorLine(res, 'git checkout failed')}`)
    }
  } else {
    const rmRes = runGitWithLockRetry(gitCwd, ['rm', '-f', '--ignore-unmatch', '--', relPath], 10_000)
    if (rmRes.status !== 0) {
      const rmCached = runGitWithLockRetry(gitCwd, ['rm', '-f', '--cached', '--ignore-unmatch', '--', relPath], 10_000)
      if (rmCached.status !== 0) {
        throw new HubRpcError(ErrorCode.InvalidParams, `移除新增文件失败: ${firstGitErrorLine(rmCached, 'git rm failed')}`)
      }
    }
    try {
      const lst = fs.lstatSync(absPath)
      if (lst.isDirectory() && !lst.isSymbolicLink()) {
        fs.rmSync(absPath, { recursive: true, force: true })
      } else {
        fs.unlinkSync(absPath)
      }
    } catch {
      // already deleted by git rm -f
    }
  }

  return { status: inspectWorkspaceGitStatus(dirPath, workspaceRoots) }
}

export function commitWorkspaceChanges(
  dirPath: string,
  workspaceRoots: string[],
  opts: { message: string; stageAll?: boolean },
): { commitSha: string; summary: string; status: WorkspaceGitStatus } {
  const { gitCwd } = resolveGitWorkDir(dirPath, workspaceRoots)
  const message = opts.message.trim()
  if (!message) {
    throw new HubRpcError(ErrorCode.InvalidParams, '提交说明不能为空')
  }

  if (opts.stageAll) {
    stageWorkspaceFiles(dirPath, workspaceRoots, { all: true })
  }

  const stagedCheck = spawnSync('git', ['diff', '--cached', '--name-only'], {
    cwd: gitCwd,
    encoding: 'utf8',
    timeout: 5_000,
  })
  if (stagedCheck.status !== 0 || !stagedCheck.stdout.trim()) {
    throw new HubRpcError(ErrorCode.InvalidParams, '当前没有已暂存的改动可提交')
  }

  const commitRes = runGitWithLockRetry(gitCwd, ['commit', '-m', message], 20_000)
  if (commitRes.status !== 0) {
    throw new HubRpcError(ErrorCode.InvalidParams, `提交失败: ${firstGitErrorLine(commitRes, 'git commit failed')}`)
  }

  const shaRes = spawnSync('git', ['rev-parse', '--short', 'HEAD'], {
    cwd: gitCwd,
    encoding: 'utf8',
    timeout: 3_000,
  })
  const summaryRes = spawnSync('git', ['log', '-1', '--pretty=%s'], {
    cwd: gitCwd,
    encoding: 'utf8',
    timeout: 3_000,
  })
  const commitSha = shaRes.status === 0 ? shaRes.stdout.trim() : ''
  const summary = summaryRes.status === 0 && summaryRes.stdout.trim() ? summaryRes.stdout.trim() : message.split('\n')[0] ?? message

  return {
    commitSha,
    summary,
    status: inspectWorkspaceGitStatus(dirPath, workspaceRoots),
  }
}

export function pushWorkspaceBranch(
  dirPath: string,
  workspaceRoots: string[],
  opts: { setUpstream?: boolean } = {},
): { branch: string; output: string } {
  const { gitCwd } = resolveGitWorkDir(dirPath, workspaceRoots)
  const branchRes = spawnSync('git', ['branch', '--show-current'], {
    cwd: gitCwd,
    encoding: 'utf8',
    timeout: 3_000,
  })
  const branch = branchRes.status === 0 ? branchRes.stdout.trim() : ''
  if (!branch) {
    throw new HubRpcError(ErrorCode.InvalidParams, '当前处于游离 HEAD 状态，无法直接推送分支')
  }

  const upstreamRes = spawnSync('git', ['rev-parse', '--abbrev-ref', '--symbolic-full-name', '@{u}'], {
    cwd: gitCwd,
    encoding: 'utf8',
    timeout: 3_000,
  })
  const hasUpstream = upstreamRes.status === 0 && Boolean(upstreamRes.stdout.trim())
  const pushArgs = !hasUpstream || opts.setUpstream ? ['push', '-u', 'origin', branch] : ['push']

  const pushRes = spawnSync('git', pushArgs, {
    cwd: gitCwd,
    encoding: 'utf8',
    timeout: 30_000,
    maxBuffer: 2 * 1024 * 1024,
    env: { ...process.env, GIT_TERMINAL_PROMPT: '0' },
  })
  if (pushRes.status !== 0) {
    throw new HubRpcError(ErrorCode.InvalidParams, `推送分支失败: ${firstGitErrorLine(pushRes, 'git push failed')}`)
  }

  const combined = `${pushRes.stdout ?? ''}\n${pushRes.stderr ?? ''}`.trim().slice(0, 2_000)
  return { branch, output: combined || `已推送分支 ${branch}` }
}

export function createWorkspacePullRequest(
  dirPath: string,
  workspaceRoots: string[],
  opts: { title: string; body?: string; base?: string; draft?: boolean },
): { url: string; title: string } {
  const { gitCwd } = resolveGitWorkDir(dirPath, workspaceRoots)
  const title = opts.title.trim()
  if (!title) {
    throw new HubRpcError(ErrorCode.InvalidParams, 'PR 标题不能为空')
  }
  if (!checkGhAvailable()) {
    throw new HubRpcError(ErrorCode.InvalidParams, '主机未安装或未登录 GitHub CLI (gh)，无法创建 PR')
  }

  const ghBin = findExecutableInPath('gh', process.env.PATH ?? '') ?? 'gh'
  const args = ['pr', 'create', '--title', title, '--body', opts.body ?? '']
  if (opts.base?.trim()) {
    const base = opts.base.trim()
    if (base.startsWith('-') || !/^[A-Za-z0-9._/-]+$/.test(base)) {
      throw new HubRpcError(ErrorCode.InvalidParams, `目标基线分支名称不合法: ${base}`)
    }
    args.push('--base', base)
  }
  if (opts.draft) {
    args.push('--draft')
  }

  const res = spawnSync(ghBin, args, {
    cwd: gitCwd,
    encoding: 'utf8',
    timeout: 30_000,
    maxBuffer: 2 * 1024 * 1024,
    env: { ...process.env, GH_PROMPT_DISABLED: '1' },
  })
  if (res.status !== 0) {
    throw new HubRpcError(ErrorCode.InvalidParams, `创建 PR 失败: ${firstGitErrorLine(res, 'gh pr create failed')}`)
  }

  const rawOut = `${res.stdout ?? ''}\n${res.stderr ?? ''}`.trim()
  const urlMatch = rawOut.match(/https?:\/\/\S+/)
  const url = urlMatch ? urlMatch[0] : (res.stdout ?? '').trim()
  if (!url) {
    throw new HubRpcError(ErrorCode.Internal, 'PR 已创建但未返回链接')
  }
  return { url, title }
}

export function applySessionWorktreeToBase(
  worktree: SessionWorktreeInfo,
  workspaceRoots: string[],
  mode: GitApplyWorktreeMode = 'merge',
): GitApplyWorktreeResult {
  if (!worktree.baseRepoPath || !worktree.branch) {
    throw new HubRpcError(ErrorCode.InvalidParams, '该会话缺少有效的独立分支工作区元数据')
  }
  if (worktree.worktreePath && !isManagedWorktreePath(path.resolve(worktree.worktreePath))) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '非受管独立分支工作区，已拒绝自动合并')
  }
  const baseRepo = resolveAllowedWorkspacePath(worktree.baseRepoPath, workspaceRoots)
  assertNotSensitive(baseRepo)

  const branch = worktree.branch.trim()
  const branchValid = spawnSync('git', ['check-ref-format', '--branch', branch], {
    cwd: baseRepo,
    encoding: 'utf8',
    timeout: 2_500,
  })
  if (branchValid.status !== 0) {
    throw new HubRpcError(ErrorCode.InvalidParams, `独立分支名称不合法: ${branch}`)
  }

  const curBaseRes = spawnSync('git', ['branch', '--show-current'], {
    cwd: baseRepo,
    encoding: 'utf8',
    timeout: 3_000,
  })
  const curBaseBranch = curBaseRes.status === 0 ? curBaseRes.stdout.trim() : ''
  const expectedBaseBranch = worktree.baseBranch?.trim() || curBaseBranch || 'main'

  // 1. Check whether the worktree itself has uncommitted changes
  if (worktree.worktreePath && fs.existsSync(worktree.worktreePath)) {
    const wtStatus = spawnSync('git', ['status', '--porcelain=v1', '-uall'], {
      cwd: worktree.worktreePath,
      encoding: 'utf8',
      timeout: 5_000,
    })
    if (wtStatus.status === 0 && wtStatus.stdout.trim().length > 0) {
      return {
        ok: false,
        branch,
        baseBranch: expectedBaseBranch,
        message: '独立分支工作区存在未提交改动，请先在当前分支提交后再合并回主分支',
      }
    }
  }

  // 2. Verify base repo is on a branch matching the expected base branch
  if (!curBaseBranch) {
    return {
      ok: false,
      branch,
      baseBranch: expectedBaseBranch,
      message: '主仓库当前处于游离 HEAD 状态，请先切回目标分支后再合并',
    }
  }
  if (worktree.baseBranch && curBaseBranch !== worktree.baseBranch) {
    return {
      ok: false,
      branch,
      baseBranch: worktree.baseBranch,
      message: `主仓库当前位于分支「${curBaseBranch}」，与基线分支「${worktree.baseBranch}」不一致，请先切换主仓库分支后再合并`,
    }
  }

  // 3. Verify base repo working tree & index are completely clean
  const baseStatus = spawnSync('git', ['status', '--porcelain=v1', '-uall'], {
    cwd: baseRepo,
    encoding: 'utf8',
    timeout: 5_000,
  })
  if (baseStatus.status !== 0 || baseStatus.stdout.trim().length > 0) {
    return {
      ok: false,
      branch,
      baseBranch: curBaseBranch,
      message: '主仓库存在未提交的改动，请先提交或清理主仓库后再合并独立分支',
    }
  }

  // 4. Verify worktree branch has commits ahead of base branch
  const aheadRes = spawnSync('git', ['rev-list', '--count', `${curBaseBranch}..${branch}`], {
    cwd: baseRepo,
    encoding: 'utf8',
    timeout: 5_000,
  })
  if (aheadRes.status !== 0) {
    return {
      ok: false,
      branch,
      baseBranch: curBaseBranch,
      message: `无法找到独立分支「${branch}」的提交记录`,
    }
  }
  const aheadCount = Number.parseInt(aheadRes.stdout.trim(), 10)
  if (!Number.isFinite(aheadCount) || aheadCount <= 0) {
    return {
      ok: false,
      branch,
      baseBranch: curBaseBranch,
      message: `独立分支「${branch}」暂无领先于「${curBaseBranch}」的新提交，无需合并`,
    }
  }

  // 5. Execute merge (or squash merge + commit) with immediate rollback on any conflict
  const abortAndCollectConflicts = (): string[] => {
    const conflictsRes = spawnSync('git', ['diff', '--name-only', '--diff-filter=U'], {
      cwd: baseRepo,
      encoding: 'utf8',
      timeout: 3_000,
    })
    const conflictFiles =
      conflictsRes.status === 0
        ? conflictsRes.stdout
            .split('\n')
            .map(l => l.trim())
            .filter(Boolean)
        : []

    if (mode === 'merge') {
      const abortRes = runGitWithLockRetry(baseRepo, ['merge', '--abort'], 10_000)
      if (abortRes.status !== 0) {
        runGitWithLockRetry(baseRepo, ['reset', '--merge'], 10_000)
      }
    } else {
      runGitWithLockRetry(baseRepo, ['reset', '--merge'], 10_000)
    }
    // Guarantee baseRepo returns to clean HEAD state (verified clean right before merge)
    const afterCheck = spawnSync('git', ['status', '--porcelain=v1'], {
      cwd: baseRepo,
      encoding: 'utf8',
      timeout: 3_000,
    })
    if (afterCheck.status === 0 && afterCheck.stdout.trim().length > 0) {
      runGitWithLockRetry(baseRepo, ['reset', '--hard', 'HEAD'], 10_000)
    }
    return conflictFiles
  }

  if (mode === 'squash') {
    const squashRes = runGitWithLockRetry(baseRepo, ['merge', '--squash', branch], 20_000)
    if (squashRes.status !== 0) {
      const conflictFiles = abortAndCollectConflicts()
      const detail =
        conflictFiles.length > 0
          ? `合并存在 ${conflictFiles.length} 个冲突文件，已自动中止以保护主仓库`
          : `压缩合并失败，已自动恢复主仓库：${firstGitErrorLine(squashRes, 'merge conflict')}`
      return {
        ok: false,
        branch,
        baseBranch: curBaseBranch,
        ...(conflictFiles.length > 0 ? { conflictFiles } : {}),
        message: detail,
      }
    }
    const commitRes = runGitWithLockRetry(
      baseRepo,
      ['commit', '-m', `Merge branch '${branch}' (squashed)`],
      20_000,
    )
    if (commitRes.status !== 0) {
      runGitWithLockRetry(baseRepo, ['reset', '--hard', 'HEAD'], 10_000)
      return {
        ok: false,
        branch,
        baseBranch: curBaseBranch,
        message: `压缩合并提交失败，已自动恢复主仓库：${firstGitErrorLine(commitRes, 'git commit failed')}`,
      }
    }
  } else {
    const mergeRes = runGitWithLockRetry(baseRepo, ['merge', '--no-edit', branch], 20_000)
    if (mergeRes.status !== 0) {
      const conflictFiles = abortAndCollectConflicts()
      const detail =
        conflictFiles.length > 0
          ? `合并存在 ${conflictFiles.length} 个冲突文件，已自动中止以保护主仓库`
          : `合并失败，已自动中止以保护主仓库：${firstGitErrorLine(mergeRes, 'merge conflict')}`
      return {
        ok: false,
        branch,
        baseBranch: curBaseBranch,
        ...(conflictFiles.length > 0 ? { conflictFiles } : {}),
        message: detail,
      }
    }
  }

  const shaRes = spawnSync('git', ['rev-parse', '--short', 'HEAD'], {
    cwd: baseRepo,
    encoding: 'utf8',
    timeout: 3_000,
  })
  const mergedCommitSha = shaRes.status === 0 && shaRes.stdout.trim() ? shaRes.stdout.trim() : undefined
  return {
    ok: true,
    branch,
    baseBranch: curBaseBranch,
    ...(mergedCommitSha ? { mergedCommitSha } : {}),
    message: mergedCommitSha
      ? `已将独立分支「${branch}」合并至「${curBaseBranch}」(${mergedCommitSha})`
      : `已将独立分支「${branch}」合并至「${curBaseBranch}」`,
  }
}
