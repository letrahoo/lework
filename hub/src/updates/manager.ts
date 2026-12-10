import { execFile, spawn } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'
import { promisify } from 'node:util'
import {
  ErrorCode,
  type HubUpdateApplyMode,
  type HubUpdatePhase,
  type HubUpdateStatus,
} from '@lework/protocol'
import { HubRpcError } from '../security/path-guard.ts'
import { HUB_VERSION, HUB_VERSION_INFO } from '../version.ts'
import { DEFAULT_IDLE_QUIET_MS, IdleUpdateGate } from './idle-gate.ts'
import {
  atomicSymlink,
  detectRuntimeContext,
  isInsideDir,
  readPersistedUpdateStatus,
  readReleaseManifest,
  readUpdatePolicy,
  writePersistedUpdateStatus,
  writeUpdatePolicy,
  writeUpdateTransaction,
  type HubRuntimeContext,
} from './runtime-paths.ts'

const execFileAsync = promisify(execFile)

export const LEWORK_GITHUB_REPO = 'letrahoo/lework'
export const LEWORK_RELEASES_API_URL = `https://api.github.com/repos/${LEWORK_GITHUB_REPO}/releases/latest`
export const LEWORK_RELEASES_LATEST_WEB_URL = `https://github.com/${LEWORK_GITHUB_REPO}/releases/latest`

const TRUSTED_GITHUB_HOSTS = new Set([
  'github.com',
  'api.github.com',
  'objects.githubusercontent.com',
  'release-assets.githubusercontent.com',
])

const MAX_ARCHIVE_BYTES = 256 * 1024 * 1024
const MAX_REDIRECTS = 6
const CHECK_CACHE_TTL_MS = 5 * 60 * 1000
const AUTO_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000
const DEFAULT_IDLE_POLL_MS = 5_000
const PROGRESS_BROADCAST_INTERVAL_MS = 200
const SEMVER_RE = /(?<![0-9.])v?(\d+)\.(\d+)\.(\d+)(?![0-9.])/
const SHA256_HEX_RE = /^[0-9a-f]{64}$/

export interface SemVer {
  major: number
  minor: number
  patch: number
}

export interface HubReleaseAsset {
  name: string
  downloadUrl: string
  sizeBytes?: number
  sha256?: string
}

export interface HubReleaseCandidate {
  version: string
  tagName: string
  title: string
  htmlUrl: string
  publishedAt?: string
  releaseNotes?: string
  asset: HubReleaseAsset | null
  checksumsUrl?: string
}

export function parseSemVer(raw: string | undefined | null): SemVer | null {
  const m = String(raw ?? '').trim().match(SEMVER_RE)
  if (!m) return null
  return { major: Number(m[1]), minor: Number(m[2]), patch: Number(m[3]) }
}

export function compareSemVer(a: SemVer, b: SemVer): number {
  if (a.major !== b.major) return a.major - b.major
  if (a.minor !== b.minor) return a.minor - b.minor
  return a.patch - b.patch
}

export function isTrustedGitHubUrl(rawUrl: string | undefined | null): boolean {
  const clean = String(rawUrl ?? '').trim()
  if (!clean.toLowerCase().startsWith('https://')) return false
  try {
    const parsed = new URL(clean)
    if (parsed.protocol !== 'https:') return false
    if (parsed.username || parsed.password) return false
    return TRUSTED_GITHUB_HOSTS.has(parsed.hostname.toLowerCase())
  } catch {
    return false
  }
}

export function normalizeSha256(raw: string | undefined | null): string | undefined {
  const clean = String(raw ?? '')
    .trim()
    .replace(/^sha256:/i, '')
    .trim()
    .toLowerCase()
  return SHA256_HEX_RE.test(clean) ? clean : undefined
}

export function parseSha256Sums(content: string, targetFileName: string): string | undefined {
  const needle = targetFileName.trim()
  if (!needle) return undefined
  for (const rawLine of content.split(/\r?\n/)) {
    const line = rawLine.trim()
    if (!line || line.startsWith('#')) continue
    const match = line.match(/^([0-9a-fA-F]{64})\s+\*?(.+)$/)
    if (!match) continue
    const digest = normalizeSha256(match[1])
    const fileName = path.posix.basename(match[2]!.trim().replace(/\\/g, '/'))
    if (digest && fileName === needle) return digest
  }
  return undefined
}

export function expectedHubArchiveName(tagName: string, platform: string, arch: string): string {
  const normalizedTag = tagName.startsWith('v') ? tagName : `v${tagName}`
  return `lework-hub-${normalizedTag}-${platform}-${arch}.tar.gz`
}

export function parseGitHubReleaseJson(
  jsonBody: string,
  platform: string,
  arch: string,
): HubReleaseCandidate | null {
  let root: Record<string, unknown>
  try {
    const parsed = JSON.parse(jsonBody) as unknown
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null
    root = parsed as Record<string, unknown>
  } catch {
    return null
  }
  if (root.draft === true || root.prerelease === true) return null
  const rawTag = typeof root.tag_name === 'string' ? root.tag_name.trim() : ''
  const sv = parseSemVer(rawTag)
  if (!sv) return null
  const version = `${sv.major}.${sv.minor}.${sv.patch}`
  const tagName = `v${version}`
  const htmlUrl =
    typeof root.html_url === 'string' && isTrustedGitHubUrl(root.html_url)
      ? root.html_url.trim()
      : `https://github.com/${LEWORK_GITHUB_REPO}/releases/tag/${tagName}`
  const title = typeof root.name === 'string' && root.name.trim() ? root.name.trim() : `Lework ${tagName}`
  const publishedAt =
    typeof root.published_at === 'string' && root.published_at.trim() ? root.published_at.trim() : undefined
  const releaseNotes = typeof root.body === 'string' ? root.body.trim() : undefined

  const expectedName = expectedHubArchiveName(tagName, platform, arch).toLowerCase()
  const assetsRaw = Array.isArray(root.assets) ? root.assets : []
  let matchedAsset: HubReleaseAsset | null = null
  let checksumsUrl: string | undefined

  for (const item of assetsRaw) {
    if (!item || typeof item !== 'object') continue
    const obj = item as Record<string, unknown>
    const name = typeof obj.name === 'string' ? obj.name.trim() : ''
    const downloadUrl = typeof obj.browser_download_url === 'string' ? obj.browser_download_url.trim() : ''
    if (!name || !isTrustedGitHubUrl(downloadUrl)) continue
    if (name.toLowerCase() === 'sha256sums.txt') {
      checksumsUrl = downloadUrl
      continue
    }
    if (name.toLowerCase() === expectedName) {
      const sizeBytes = typeof obj.size === 'number' && obj.size >= 0 ? Math.floor(obj.size) : undefined
      const sha256 = normalizeSha256(typeof obj.digest === 'string' ? obj.digest : undefined)
      matchedAsset = { name, downloadUrl, ...(sizeBytes !== undefined ? { sizeBytes } : {}), ...(sha256 ? { sha256 } : {}) }
    }
  }

  return {
    version,
    tagName,
    title,
    htmlUrl,
    publishedAt,
    releaseNotes,
    asset: matchedAsset,
    checksumsUrl,
  }
}

export function parseGitHubRedirectTag(
  finalUrl: string,
  platform: string,
  arch: string,
): HubReleaseCandidate | null {
  if (!isTrustedGitHubUrl(finalUrl)) return null
  const match = finalUrl.match(/\/releases\/tag\/(v?\d+\.\d+\.\d+)(?:[/?#]|$)/)
  if (!match) return null
  const sv = parseSemVer(match[1])
  if (!sv) return null
  const version = `${sv.major}.${sv.minor}.${sv.patch}`
  const tagName = `v${version}`
  const archiveName = expectedHubArchiveName(tagName, platform, arch)
  const baseDownload = `https://github.com/${LEWORK_GITHUB_REPO}/releases/download/${tagName}`
  return {
    version,
    tagName,
    title: `Lework ${tagName}`,
    htmlUrl: `https://github.com/${LEWORK_GITHUB_REPO}/releases/tag/${tagName}`,
    asset: {
      name: archiveName,
      downloadUrl: `${baseDownload}/${archiveName}`,
    },
    checksumsUrl: `${baseDownload}/SHA256SUMS.txt`,
  }
}

function httpsGetTrustedText(
  urlStr: string,
  headers: Record<string, string>,
  signal?: AbortSignal,
  maxBytes = 2 * 1024 * 1024,
  redirectDepth = 0,
): Promise<{ statusCode: number; finalUrl: string; body: string }> {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(new Error('操作已取消'))
      return
    }
    if (!isTrustedGitHubUrl(urlStr)) {
      reject(new Error(`拒绝访问不受信任的更新地址：${urlStr}`))
      return
    }
    if (redirectDepth > MAX_REDIRECTS) {
      reject(new Error('更新地址重定向次数过多'))
      return
    }
    const req = https.request(
      urlStr,
      {
        method: 'GET',
        headers: {
          'user-agent': `lework-hub/${HUB_VERSION}`,
          ...headers,
        },
        timeout: 15_000,
      },
      res => {
        const status = res.statusCode ?? 0
        if (status >= 300 && status < 400 && res.headers.location) {
          res.resume()
          const nextUrl = new URL(res.headers.location, urlStr).toString()
          void httpsGetTrustedText(nextUrl, headers, signal, maxBytes, redirectDepth + 1).then(resolve, reject)
          return
        }
        let buf = ''
        let total = 0
        res.setEncoding('utf8')
        res.on('data', chunk => {
          total += Buffer.byteLength(chunk)
          if (total > maxBytes) {
            req.destroy()
            reject(new Error('更新元数据响应体过大'))
            return
          }
          buf += chunk
        })
        res.on('end', () => resolve({ statusCode: status, finalUrl: urlStr, body: buf }))
      },
    )
    const onAbort = () => {
      req.destroy()
      reject(new Error('操作已取消'))
    }
    signal?.addEventListener('abort', onAbort, { once: true })
    req.on('error', err => {
      signal?.removeEventListener('abort', onAbort)
      reject(err)
    })
    req.on('timeout', () => {
      req.destroy()
      signal?.removeEventListener('abort', onAbort)
      reject(new Error('请求 GitHub 发布信息超时'))
    })
    req.on('close', () => signal?.removeEventListener('abort', onAbort))
    req.end()
  })
}

function httpsDownloadTrustedFile(
  urlStr: string,
  destFile: string,
  onProgress: (downloadedBytes: number, totalBytes: number | undefined) => void,
  signal?: AbortSignal,
  redirectDepth = 0,
): Promise<{ sha256: string; bytesWritten: number }> {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(new Error('已取消下载'))
      return
    }
    if (!isTrustedGitHubUrl(urlStr)) {
      reject(new Error(`拒绝从不受信任的地址下载安装包：${urlStr}`))
      return
    }
    if (redirectDepth > MAX_REDIRECTS) {
      reject(new Error('下载重定向次数过多'))
      return
    }

    const req = https.request(
      urlStr,
      {
        method: 'GET',
        headers: {
          'user-agent': `lework-hub/${HUB_VERSION}`,
          accept: 'application/octet-stream',
        },
        timeout: 30_000,
      },
      res => {
        const status = res.statusCode ?? 0
        if (status >= 300 && status < 400 && res.headers.location) {
          res.resume()
          const nextUrl = new URL(res.headers.location, urlStr).toString()
          void httpsDownloadTrustedFile(nextUrl, destFile, onProgress, signal, redirectDepth + 1).then(resolve, reject)
          return
        }
        if (status !== 200) {
          res.resume()
          reject(new Error(`下载安装包失败（HTTP ${status}）`))
          return
        }
        const totalHeader = Number(res.headers['content-length'] ?? 0)
        const totalBytes = Number.isFinite(totalHeader) && totalHeader > 0 ? totalHeader : undefined
        if (totalBytes && totalBytes > MAX_ARCHIVE_BYTES) {
          res.resume()
          reject(new Error('安装包体积超出安全限制'))
          return
        }

        const hash = crypto.createHash('sha256')
        const out = fs.createWriteStream(destFile, { mode: 0o600 })
        let bytesWritten = 0
        let settled = false

        const fail = (err: Error) => {
          if (settled) return
          settled = true
          res.destroy()
          out.destroy()
          try {
            fs.rmSync(destFile, { force: true })
          } catch {
            // ignore
          }
          reject(err)
        }

        const onAbort = () => fail(new Error('已取消下载'))
        signal?.addEventListener('abort', onAbort, { once: true })

        res.on('data', (chunk: Buffer) => {
          bytesWritten += chunk.length
          if (bytesWritten > MAX_ARCHIVE_BYTES) {
            fail(new Error('安装包体积超出安全限制'))
            return
          }
          hash.update(chunk)
          onProgress(bytesWritten, totalBytes)
        })
        res.on('error', err => fail(err))
        out.on('error', err => fail(err))
        out.on('finish', () => {
          signal?.removeEventListener('abort', onAbort)
          if (settled) return
          settled = true
          resolve({ sha256: hash.digest('hex'), bytesWritten })
        })
        res.pipe(out)
      },
    )

    const onAbortReq = () => {
      req.destroy()
      reject(new Error('已取消下载'))
    }
    signal?.addEventListener('abort', onAbortReq, { once: true })
    req.on('error', err => {
      signal?.removeEventListener('abort', onAbortReq)
      reject(err)
    })
    req.on('timeout', () => {
      req.destroy()
      signal?.removeEventListener('abort', onAbortReq)
      reject(new Error('下载安装包超时'))
    })
    req.end()
  })
}

export async function validateTarEntries(archivePath: string): Promise<string[]> {
  const { stdout } = await execFileAsync('tar', ['-tzf', archivePath], {
    encoding: 'utf8',
    maxBuffer: 16 * 1024 * 1024,
  })
  const entries = stdout
    .split(/\r?\n/)
    .map(l => l.trim())
    .filter(Boolean)
  if (entries.length === 0) {
    throw new Error('安装包为空，拒绝安装。')
  }
  for (const entry of entries) {
    const normalized = entry.replace(/\\/g, '/')
    if (normalized.startsWith('/') || normalized.startsWith('..') || normalized.split('/').includes('..')) {
      throw new Error(`安装包包含非法路径（${entry}），已拒绝解压。`)
    }
  }
  return entries
}

export async function extractAndVerifyHubBundle(opts: {
  archivePath: string
  releasesDir: string
  expectedVersion: string
  platform: string
  arch: string
  skipSmokeTest?: boolean
}): Promise<string> {
  const { archivePath, releasesDir, expectedVersion, platform, arch, skipSmokeTest } = opts
  await validateTarEntries(archivePath)

  fs.mkdirSync(releasesDir, { recursive: true, mode: 0o755 })
  const stageParent = path.join(releasesDir, `.staging-${expectedVersion}-${crypto.randomBytes(4).toString('hex')}`)
  fs.mkdirSync(stageParent, { recursive: true, mode: 0o755 })

  try {
    await execFileAsync('tar', ['-xzf', archivePath, '-C', stageParent], {
      encoding: 'utf8',
      maxBuffer: 8 * 1024 * 1024,
    })

    // Locate extracted root (archive wraps everything under a single top-level dir, or directly contains manifest)
    let extractedRoot = stageParent
    if (!fs.existsSync(path.join(stageParent, 'RELEASE_MANIFEST.json'))) {
      const children = fs
        .readdirSync(stageParent, { withFileTypes: true })
        .filter(e => e.isDirectory() && !e.name.startsWith('.'))
      if (children.length === 1) {
        extractedRoot = path.join(stageParent, children[0]!.name)
      }
    }

    const manifest = readReleaseManifest(extractedRoot)
    if (!manifest) {
      throw new Error('安装包缺少有效的 RELEASE_MANIFEST.json 清单。')
    }
    const cleanExpected = expectedVersion.replace(/^v/i, '')
    if (manifest.version !== cleanExpected) {
      throw new Error(`安装包版本不匹配：预期 v${cleanExpected}，实际 v${manifest.version}。`)
    }
    if (manifest.platform && manifest.platform !== platform) {
      throw new Error(`安装包平台不匹配：预期 ${platform}，实际 ${manifest.platform}。`)
    }
    if (manifest.arch && manifest.arch !== arch) {
      throw new Error(`安装包架构不匹配：预期 ${arch}，实际 ${manifest.arch}。`)
    }

    const distCli = path.join(extractedRoot, 'hub', 'dist', 'cli.js')
    const binHub = path.join(extractedRoot, 'hub', 'bin', 'hub.js')
    if (!fs.existsSync(distCli) || !fs.existsSync(binHub)) {
      throw new Error('安装包缺少编译后的 Hub 启动入口（hub/dist/cli.js）。')
    }

    if (!skipSmokeTest) {
      const smoke = await new Promise<{ code: number | null; stdout: string; stderr: string }>((resolve, reject) => {
        const child = spawn(process.execPath, [binHub, '--version'], {
          cwd: extractedRoot,
          env: {
            ...process.env,
            LEWORK_HOME: path.join(stageParent, '.smoke-home'),
          },
          stdio: ['ignore', 'pipe', 'pipe'],
        })
        let stdout = ''
        let stderr = ''
        const timer = setTimeout(() => {
          child.kill('SIGKILL')
          reject(new Error('新版本预检超时'))
        }, 10_000)
        child.stdout?.on('data', c => (stdout += String(c)))
        child.stderr?.on('data', c => (stderr += String(c)))
        child.on('error', err => {
          clearTimeout(timer)
          reject(err)
        })
        child.on('exit', code => {
          clearTimeout(timer)
          resolve({ code, stdout, stderr })
        })
      })
      if (smoke.code !== 0) {
        throw new Error(`新版本启动预检失败：${(smoke.stderr || smoke.stdout || `exit ${smoke.code}`).trim().slice(0, 200)}`)
      }
    }

    const finalDirName = `v${cleanExpected}`
    const finalDir = path.join(releasesDir, finalDirName)
    if (!isInsideDir(releasesDir, finalDir)) {
      throw new Error('目标版本目录路径无效')
    }
    if (fs.existsSync(finalDir)) {
      // Do not overwrite an already-active current dir; add suffix if same version reinstalled.
      const altDir = path.join(releasesDir, `v${cleanExpected}-${Date.now()}`)
      fs.renameSync(extractedRoot, altDir)
      return altDir
    }
    fs.renameSync(extractedRoot, finalDir)
    return finalDir
  } finally {
    fs.rmSync(stageParent, { recursive: true, force: true })
  }
}

export interface HubUpdateManagerOptions {
  currentVersion?: string
  currentCommit?: string
  platform?: string
  arch?: string
  runtimeContext?: HubRuntimeContext
  idleGate?: IdleUpdateGate
  getPort?: () => number
  getBusyTaskCount?: () => number
  onStatusChanged?: (status: HubUpdateStatus) => void
  onTriggerRestart?: () => Promise<void> | void
  /** Test/override hooks */
  fetchLatestRelease?: (platform: string, arch: string, signal?: AbortSignal) => Promise<HubReleaseCandidate | null>
  fetchChecksums?: (url: string, signal?: AbortSignal) => Promise<string>
  downloadAsset?: (
    url: string,
    destFile: string,
    onProgress: (downloadedBytes: number, totalBytes: number | undefined) => void,
    signal?: AbortSignal,
  ) => Promise<{ sha256: string; bytesWritten: number }>
  extractAndVerify?: typeof extractAndVerifyHubBundle
  idleQuietMs?: number
  idlePollMs?: number
  autoCheckIntervalMs?: number
  skipSmokeTest?: boolean
}

export class HubUpdateManager {
  private readonly currentVersion: string
  private readonly currentCommit: string | undefined
  private readonly platform: string
  private readonly arch: string
  private readonly runtime: HubRuntimeContext
  private readonly idleGate: IdleUpdateGate
  private readonly getPort: () => number
  private readonly getBusyTaskCount: () => number
  private readonly onStatusChanged: (status: HubUpdateStatus) => void
  private readonly onTriggerRestart: () => Promise<void> | void
  private readonly fetchLatestReleaseFn: (
    platform: string,
    arch: string,
    signal?: AbortSignal,
  ) => Promise<HubReleaseCandidate | null>
  private readonly fetchChecksumsFn: (url: string, signal?: AbortSignal) => Promise<string>
  private readonly downloadAssetFn: (
    url: string,
    destFile: string,
    onProgress: (downloadedBytes: number, totalBytes: number | undefined) => void,
    signal?: AbortSignal,
  ) => Promise<{ sha256: string; bytesWritten: number }>
  private readonly extractAndVerifyFn: typeof extractAndVerifyHubBundle
  private readonly idleQuietMs: number
  private readonly idlePollMs: number
  private readonly autoCheckIntervalMs: number
  private readonly skipSmokeTest: boolean

  private autoUpdateOnIdle = false
  private phase: HubUpdatePhase = 'idle'
  private latestRelease: HubReleaseCandidate | null = null
  private stagedReleaseDir: string | null = null
  private stagedVersion: string | null = null
  private pendingApplyMode: HubUpdateApplyMode | undefined
  private progressFraction: number | undefined
  private message: string | undefined
  private error: string | undefined
  private previousVersion: string | undefined
  private lastCheckedAt: number | undefined
  private lastUpdatedAt: number | undefined

  private activeAbort: AbortController | null = null
  private activeApplyPromise: Promise<void> | null = null
  private idlePollTimer: NodeJS.Timeout | null = null
  private autoCheckTimer: NodeJS.Timeout | null = null
  private lastProgressEmitMs = 0
  private stopped = false

  constructor(opts: HubUpdateManagerOptions = {}) {
    this.platform = opts.platform ?? process.platform
    this.arch = opts.arch ?? process.arch
    this.runtime = opts.runtimeContext ?? detectRuntimeContext({ platform: this.platform })
    this.currentVersion = (opts.currentVersion ?? this.runtime.manifestVersion ?? HUB_VERSION).replace(/^v/i, '')
    this.currentCommit = opts.currentCommit ?? this.runtime.manifestCommit ?? HUB_VERSION_INFO.gitSha
    this.idleGate = opts.idleGate ?? new IdleUpdateGate()
    this.getPort = opts.getPort ?? (() => 64450)
    this.getBusyTaskCount = opts.getBusyTaskCount ?? (() => 0)
    this.onStatusChanged = opts.onStatusChanged ?? (() => {})
    this.onTriggerRestart = opts.onTriggerRestart ?? (() => {})
    this.fetchLatestReleaseFn = opts.fetchLatestRelease ?? defaultFetchLatestRelease
    this.fetchChecksumsFn = opts.fetchChecksums ?? defaultFetchChecksums
    this.downloadAssetFn = opts.downloadAsset ?? httpsDownloadTrustedFile
    this.extractAndVerifyFn = opts.extractAndVerify ?? extractAndVerifyHubBundle
    this.idleQuietMs = opts.idleQuietMs ?? DEFAULT_IDLE_QUIET_MS
    this.idlePollMs = opts.idlePollMs ?? DEFAULT_IDLE_POLL_MS
    this.autoCheckIntervalMs = opts.autoCheckIntervalMs ?? AUTO_CHECK_INTERVAL_MS
    this.skipSmokeTest = opts.skipSmokeTest ?? false

    this.loadPersistedState()
  }

  private loadPersistedState(): void {
    if (this.runtime.runtimeMode !== 'managed') return
    try {
      const policy = readUpdatePolicy(this.runtime.layout.policyFile)
      this.autoUpdateOnIdle = policy.autoUpdateOnIdle
    } catch {
      this.autoUpdateOnIdle = false
    }
    try {
      const persisted = readPersistedUpdateStatus(this.runtime.layout.statusFile)
      if (persisted) {
        this.previousVersion = persisted.previousVersion
        this.lastCheckedAt = persisted.lastCheckedAt
        this.lastUpdatedAt = persisted.lastUpdatedAt
        if (persisted.phase === 'rolled_back' || persisted.phase === 'up_to_date' || persisted.phase === 'failed') {
          this.phase = persisted.phase
          this.message = persisted.message
          this.error = persisted.error
        }
      }
    } catch {
      // ignore corrupted status file
    }
  }

  start(): void {
    this.stopped = false
    this.syncAutoCheckTimer()
  }

  stop(): void {
    this.stopped = true
    this.clearIdleWatcher()
    if (this.autoCheckTimer) {
      clearInterval(this.autoCheckTimer)
      this.autoCheckTimer = null
    }
    this.activeAbort?.abort()
    this.activeAbort = null
  }

  private syncAutoCheckTimer(): void {
    if (this.autoCheckTimer) {
      clearInterval(this.autoCheckTimer)
      this.autoCheckTimer = null
    }
    if (!this.stopped && this.runtime.supported && this.autoUpdateOnIdle) {
      this.autoCheckTimer = setInterval(() => {
        void this.runBackgroundAutoUpdateTick()
      }, this.autoCheckIntervalMs)
      this.autoCheckTimer.unref()
    }
  }

  private async runBackgroundAutoUpdateTick(): Promise<void> {
    if (this.stopped || !this.runtime.supported || !this.autoUpdateOnIdle) return
    if (this.isUpdateInFlight()) return
    try {
      const status = await this.checkForUpdates({ force: true })
      if (status.hasUpdate && this.autoUpdateOnIdle && !this.isUpdateInFlight()) {
        await this.applyUpdate({ mode: 'on_idle' })
      }
    } catch {
      // background checks are non-fatal
    }
  }

  private hasNewerRelease(candidate: HubReleaseCandidate | null): boolean {
    if (!candidate) return false
    const cur = parseSemVer(this.currentVersion)
    const next = parseSemVer(candidate.version)
    if (!cur || !next) return false
    return compareSemVer(next, cur) > 0
  }

  private isUpdateInFlight(): boolean {
    return (
      this.phase === 'downloading' ||
      this.phase === 'verifying' ||
      this.phase === 'staging' ||
      this.phase === 'waiting_idle' ||
      this.phase === 'restarting'
    )
  }

  getStatus(): HubUpdateStatus {
    const busyTaskCount = Math.max(0, this.getBusyTaskCount())
    const hasUpdate = this.hasNewerRelease(this.latestRelease)
    return {
      supported: this.runtime.supported,
      runtimeMode: this.runtime.runtimeMode,
      currentVersion: this.currentVersion,
      ...(this.currentCommit ? { currentCommit: this.currentCommit } : {}),
      platform: this.platform,
      arch: this.arch,
      autoUpdateOnIdle: this.autoUpdateOnIdle,
      phase: this.phase,
      hasUpdate,
      ...(this.latestRelease ? { latestVersion: this.latestRelease.version, latestTag: this.latestRelease.tagName } : {}),
      ...(this.latestRelease?.releaseNotes ? { releaseNotes: this.latestRelease.releaseNotes.slice(0, 6000) } : {}),
      ...(this.latestRelease?.htmlUrl ? { releaseUrl: this.latestRelease.htmlUrl } : {}),
      ...(this.latestRelease?.publishedAt ? { publishedAt: this.latestRelease.publishedAt } : {}),
      ...(this.latestRelease?.asset?.name ? { assetName: this.latestRelease.asset.name } : {}),
      ...(this.latestRelease?.asset?.sizeBytes !== undefined ? { assetSizeBytes: this.latestRelease.asset.sizeBytes } : {}),
      ...(this.progressFraction !== undefined ? { progressFraction: this.progressFraction } : {}),
      busyTaskCount,
      ...(this.pendingApplyMode ? { pendingApplyMode: this.pendingApplyMode } : {}),
      ...(this.message ? { message: this.message } : {}),
      ...(this.error ? { error: this.error } : {}),
      ...(this.runtime.unsupportedReason ? { unsupportedReason: this.runtime.unsupportedReason } : {}),
      ...(this.previousVersion ? { previousVersion: this.previousVersion } : {}),
      ...(this.lastCheckedAt !== undefined ? { lastCheckedAt: this.lastCheckedAt } : {}),
      ...(this.lastUpdatedAt !== undefined ? { lastUpdatedAt: this.lastUpdatedAt } : {}),
    }
  }

  private emitStatus(persist = false): HubUpdateStatus {
    const snap = this.getStatus()
    if (persist && this.runtime.runtimeMode === 'managed') {
      try {
        writePersistedUpdateStatus(this.runtime.layout.statusFile, {
          phase: snap.phase,
          previousVersion: snap.previousVersion,
          latestVersion: snap.latestVersion,
          latestTag: snap.latestTag,
          lastCheckedAt: snap.lastCheckedAt,
          lastUpdatedAt: snap.lastUpdatedAt,
          message: snap.message,
          error: snap.error,
        })
      } catch {
        // non-fatal
      }
    }
    try {
      this.onStatusChanged(snap)
    } catch {
      // ignore subscriber errors
    }
    return snap
  }

  async checkForUpdates(opts?: { force?: boolean }): Promise<HubUpdateStatus> {
    if (this.isUpdateInFlight()) {
      return this.getStatus()
    }
    const force = opts?.force === true
    if (!force && this.latestRelease && this.lastCheckedAt && Date.now() - this.lastCheckedAt < CHECK_CACHE_TTL_MS) {
      return this.getStatus()
    }

    this.phase = 'checking'
    this.error = undefined
    this.message = '正在检查 Lework Hub 新版本…'
    this.progressFraction = undefined
    this.emitStatus(false)

    try {
      const release = await this.fetchLatestReleaseFn(this.platform, this.arch)
      this.lastCheckedAt = Date.now()
      if (!release) {
        this.phase = 'failed'
        this.error = '未能解析 GitHub 最新发布信息，请稍后重试。'
        this.message = '检查更新失败'
        return this.emitStatus(true)
      }
      this.latestRelease = release
      if (this.hasNewerRelease(release)) {
        this.phase = 'available'
        this.error = undefined
        this.message = release.asset
          ? `发现新版本 ${release.tagName}`
          : `发现新版本 ${release.tagName}（当前平台 ${this.platform}/${this.arch} 暂无预构建运行包）`
      } else {
        this.phase = 'up_to_date'
        this.error = undefined
        this.message = `当前已是最新版本（v${this.currentVersion}）`
      }
      return this.emitStatus(true)
    } catch (err) {
      this.lastCheckedAt = Date.now()
      this.phase = 'failed'
      this.error = err instanceof Error ? err.message : '检查更新失败，请确认主机网络可访问 GitHub。'
      this.message = '检查更新失败'
      return this.emitStatus(true)
    }
  }

  async applyUpdate(opts?: { mode?: HubUpdateApplyMode; forceWhenBusy?: boolean }): Promise<HubUpdateStatus> {
    if (!this.runtime.supported) {
      throw new HubRpcError(
        ErrorCode.Conflict,
        this.runtime.unsupportedReason ?? '当前主机暂不支持远程自升级。',
      )
    }

    const mode: HubUpdateApplyMode = opts?.mode ?? 'now'
    const forceWhenBusy = opts?.forceWhenBusy === true

    if (this.phase === 'restarting') {
      return this.getStatus()
    }

    // Allow upgrading a waiting_idle task to immediate restart when user clicks "立即升级".
    if (this.phase === 'waiting_idle' && mode === 'now') {
      const busy = this.getBusyTaskCount()
      if (busy > 0 && !forceWhenBusy) {
        throw new HubRpcError(
          ErrorCode.Conflict,
          `当前有 ${busy} 个运行中或排队任务，可保持「等空闲后自动升级」或确认强制立即升级。`,
        )
      }
      this.clearIdleWatcher()
      this.pendingApplyMode = 'now'
      if (this.stagedReleaseDir && this.stagedVersion) {
        await this.commitStagedRelease(this.stagedReleaseDir, this.stagedVersion)
        return this.getStatus()
      }
    }

    if (this.isUpdateInFlight()) {
      return this.getStatus()
    }

    if (!this.latestRelease || !this.hasNewerRelease(this.latestRelease)) {
      await this.checkForUpdates({ force: true })
    }

    const candidate = this.latestRelease
    if (!candidate || !this.hasNewerRelease(candidate)) {
      this.phase = 'up_to_date'
      this.message = `当前已是最新版本（v${this.currentVersion}）`
      this.error = undefined
      return this.emitStatus(true)
    }

    if (!candidate.asset) {
      throw new HubRpcError(
        ErrorCode.Conflict,
        `发布版本 ${candidate.tagName} 未包含适用于 ${this.platform}/${this.arch} 的服务端运行包。`,
      )
    }

    const busyCount = this.getBusyTaskCount()
    if (mode === 'now' && busyCount > 0 && !forceWhenBusy) {
      throw new HubRpcError(
        ErrorCode.Conflict,
        `当前有 ${busyCount} 个正在运行或排队的任务，建议选择「等空闲后自动升级」，或确认强制立即升级。`,
      )
    }

    this.pendingApplyMode = mode
    this.error = undefined
    this.progressFraction = 0
    this.phase = 'downloading'
    this.message = `正在下载 ${candidate.tagName} 运行包…`
    const initialSnap = this.emitStatus(true)

    const abort = new AbortController()
    this.activeAbort = abort

    this.activeApplyPromise = this.runDownloadStageAndMaybeCommit(candidate, mode, forceWhenBusy, abort.signal).finally(
      () => {
        if (this.activeAbort === abort) {
          this.activeAbort = null
        }
        this.activeApplyPromise = null
      },
    )

    return initialSnap
  }

  cancelUpdate(): HubUpdateStatus {
    if (this.phase === 'restarting' || this.idleGate.fenceActive) {
      throw new HubRpcError(ErrorCode.Conflict, '主机已进入重启切换阶段，无法取消。')
    }
    this.clearIdleWatcher()
    if (this.activeAbort) {
      this.activeAbort.abort()
      this.activeAbort = null
    }
    this.pendingApplyMode = undefined
    this.progressFraction = undefined
    this.error = undefined
    this.phase = this.hasNewerRelease(this.latestRelease) ? 'available' : 'idle'
    this.message = '已取消本次主机升级'
    return this.emitStatus(true)
  }

  configure(opts: { autoUpdateOnIdle: boolean }): HubUpdateStatus {
    if (!this.runtime.supported) {
      throw new HubRpcError(
        ErrorCode.Conflict,
        this.runtime.unsupportedReason ?? '当前主机暂不支持自动更新策略配置。',
      )
    }
    if (this.phase === 'restarting' || this.idleGate.fenceActive) {
      throw new HubRpcError(ErrorCode.Conflict, '主机正在升级重启，请稍后再试。')
    }
    this.autoUpdateOnIdle = Boolean(opts.autoUpdateOnIdle)
    writeUpdatePolicy(this.runtime.layout.policyFile, { autoUpdateOnIdle: this.autoUpdateOnIdle })
    this.syncAutoCheckTimer()
    this.message = this.autoUpdateOnIdle ? '已开启空闲时自动更新主机' : '已关闭空闲时自动更新主机'
    return this.emitStatus(true)
  }

  private clearIdleWatcher(): void {
    if (this.idlePollTimer) {
      clearInterval(this.idlePollTimer)
      this.idlePollTimer = null
    }
  }

  private async runDownloadStageAndMaybeCommit(
    candidate: HubReleaseCandidate,
    mode: HubUpdateApplyMode,
    forceWhenBusy: boolean,
    signal: AbortSignal,
  ): Promise<void> {
    const asset = candidate.asset!
    const tmpArchive = path.join(
      os.tmpdir(),
      `lework-hub-dl-${candidate.version}-${crypto.randomBytes(4).toString('hex')}.tar.gz`,
    )

    try {
      // 1. Download archive from trusted GitHub host with live progress broadcasts
      const downloaded = await this.downloadAssetFn(
        asset.downloadUrl,
        tmpArchive,
        (doneBytes, totalBytes) => {
          const total = totalBytes ?? asset.sizeBytes
          if (total && total > 0) {
            this.progressFraction = Math.min(0.85, Math.max(0.01, (doneBytes / total) * 0.85))
          }
          const now = Date.now()
          if (now - this.lastProgressEmitMs >= PROGRESS_BROADCAST_INTERVAL_MS) {
            this.lastProgressEmitMs = now
            this.emitStatus(false)
          }
        },
        signal,
      )
      if (signal.aborted || this.stopped) return

      // 2. Verify SHA-256 digest strictly against asset.sha256 or SHA256SUMS.txt
      this.phase = 'verifying'
      this.progressFraction = 0.88
      this.message = `正在校验 ${candidate.tagName} 完整性（SHA-256）…`
      this.emitStatus(false)

      let expectedSha = asset.sha256
      if (!expectedSha && candidate.checksumsUrl) {
        const sumsText = await this.fetchChecksumsFn(candidate.checksumsUrl, signal)
        expectedSha = parseSha256Sums(sumsText, asset.name)
      }
      if (!expectedSha) {
        throw new Error(`未找到 ${asset.name} 的 SHA-256 校验摘要，为确保安全已中止安装。`)
      }
      if (downloaded.sha256 !== expectedSha) {
        throw new Error(
          `安装包 SHA-256 校验不匹配（预期 ${expectedSha.slice(0, 12)}…，实际 ${downloaded.sha256.slice(0, 12)}…），已中止安装。`,
        )
      }
      if (signal.aborted || this.stopped) return

      // 3. Extract & pre-flight verify into ~/.lework/runtime/releases/v<ver>
      this.phase = 'staging'
      this.progressFraction = 0.94
      this.message = `正在解压并预检 ${candidate.tagName}…`
      this.emitStatus(false)

      const stagedDir = await this.extractAndVerifyFn({
        archivePath: tmpArchive,
        releasesDir: this.runtime.layout.releasesDir,
        expectedVersion: candidate.version,
        platform: this.platform,
        arch: this.arch,
        skipSmokeTest: this.skipSmokeTest,
      })
      if (signal.aborted || this.stopped) return

      this.stagedReleaseDir = stagedDir
      this.stagedVersion = candidate.version

      // 4. Decide whether to commit immediately or wait for idle drain
      const busyNow = this.getBusyTaskCount()
      if (mode === 'on_idle' || (busyNow > 0 && !forceWhenBusy)) {
        this.phase = 'waiting_idle'
        this.progressFraction = 1
        this.message =
          busyNow > 0
            ? `${candidate.tagName} 已就绪，等待当前 ${busyNow} 个任务空闲后自动重启升级`
            : `${candidate.tagName} 已就绪，等待静默确认后自动重启升级`
        this.emitStatus(true)
        this.startIdleCommitWatcher(stagedDir, candidate.version)
        return
      }

      await this.commitStagedRelease(stagedDir, candidate.version)
    } catch (err) {
      if (signal.aborted || this.stopped) return
      this.phase = 'failed'
      this.pendingApplyMode = undefined
      this.progressFraction = undefined
      this.error = err instanceof Error ? err.message : String(err)
      this.message = '主机升级失败'
      this.emitStatus(true)
    } finally {
      try {
        fs.rmSync(tmpArchive, { force: true })
      } catch {
        // ignore
      }
    }
  }

  private startIdleCommitWatcher(stagedDir: string, targetVersion: string): void {
    this.clearIdleWatcher()
    const tick = () => {
      if (this.stopped || this.phase !== 'waiting_idle') {
        this.clearIdleWatcher()
        return
      }
      const busy = this.getBusyTaskCount()
      if (busy === 0 && this.idleGate.isQuiet(this.idleQuietMs)) {
        this.clearIdleWatcher()
        void this.commitStagedRelease(stagedDir, targetVersion)
      }
    }
    this.idlePollTimer = setInterval(tick, this.idlePollMs)
    this.idlePollTimer.unref()
    // Also evaluate immediately in case host is already idle and quiet.
    tick()
  }

  private async commitStagedRelease(stagedDir: string, targetVersion: string): Promise<void> {
    if (!this.idleGate.enterFence()) return
    try {
      let fromTarget = ''
      try {
        fromTarget = fs.realpathSync(this.runtime.layout.currentLink)
      } catch {
        fromTarget = this.runtime.bundleRoot
      }

      writeUpdateTransaction(this.runtime.layout.transactionFile, {
        id: crypto.randomUUID(),
        fromTarget,
        toTarget: stagedDir,
        fromVersion: this.currentVersion,
        toVersion: targetVersion,
        port: this.getPort(),
        startedAt: Date.now(),
      })

      this.phase = 'restarting'
      this.progressFraction = 1
      this.error = undefined
      this.message = `正在重启主机并切换至 v${targetVersion}，连接将自动恢复…`
      this.emitStatus(true)

      await this.onTriggerRestart()
    } catch (err) {
      this.idleGate.releaseFence()
      this.phase = 'failed'
      this.pendingApplyMode = undefined
      this.progressFraction = undefined
      this.error = err instanceof Error ? err.message : '触发重启切换失败'
      this.message = '主机升级失败'
      this.emitStatus(true)
    }
  }
}

export async function defaultFetchLatestRelease(
  platform: string,
  arch: string,
  signal?: AbortSignal,
): Promise<HubReleaseCandidate | null> {
  try {
    const apiRes = await httpsGetTrustedText(
      LEWORK_RELEASES_API_URL,
      { accept: 'application/vnd.github+json', 'x-github-api-version': '2022-11-28' },
      signal,
    )
    if (apiRes.statusCode === 200) {
      const parsed = parseGitHubReleaseJson(apiRes.body, platform, arch)
      if (parsed) return parsed
    }
  } catch {
    // Fall back to GitHub web redirect when GitHub REST API is rate-limited
  }

  const webRes = await httpsGetTrustedText(LEWORK_RELEASES_LATEST_WEB_URL, { accept: 'text/html' }, signal)
  return parseGitHubRedirectTag(webRes.finalUrl, platform, arch)
}

export async function defaultFetchChecksums(url: string, signal?: AbortSignal): Promise<string> {
  const res = await httpsGetTrustedText(url, { accept: 'text/plain' }, signal)
  if (res.statusCode !== 200) {
    throw new Error(`下载校验文件 SHA256SUMS.txt 失败（HTTP ${res.statusCode}）`)
  }
  return res.body
}

/**
 * Installs a prebuilt Hub `.tar.gz` bundle into `~/.lework/runtime/` (used by `lework runtime install`).
 * Zero git / source code dependency.
 */
export async function installHubBundleIntoRuntime(opts: {
  archivePath: string
  runtimeDir: string
  expectedVersion?: string
  expectedSha256?: string
  platform?: string
  arch?: string
  skipSmokeTest?: boolean
}): Promise<{ version: string; releaseDir: string; launcherScript: string }> {
  const platform = opts.platform ?? process.platform
  const arch = opts.arch ?? process.arch
  const runtimeDir = path.resolve(opts.runtimeDir)
  const releasesDir = path.join(runtimeDir, 'releases')
  const binDir = path.join(runtimeDir, 'bin')
  const stateDir = path.join(runtimeDir, 'state')
  const currentLink = path.join(runtimeDir, 'current')
  const previousLink = path.join(runtimeDir, 'previous')

  if (opts.expectedSha256) {
    const actual = crypto.createHash('sha256').update(fs.readFileSync(opts.archivePath)).digest('hex')
    const want = normalizeSha256(opts.expectedSha256)
    if (!want || actual !== want) {
      throw new Error(`安装包 SHA-256 校验失败（预期 ${want ?? opts.expectedSha256}，实际 ${actual}）`)
    }
  }

  await validateTarEntries(opts.archivePath)
  fs.mkdirSync(releasesDir, { recursive: true, mode: 0o755 })
  fs.mkdirSync(binDir, { recursive: true, mode: 0o755 })
  fs.mkdirSync(stateDir, { recursive: true, mode: 0o700 })

  const stageParent = path.join(releasesDir, `.install-${crypto.randomBytes(4).toString('hex')}`)
  fs.mkdirSync(stageParent, { recursive: true, mode: 0o755 })

  try {
    await execFileAsync('tar', ['-xzf', opts.archivePath, '-C', stageParent], {
      encoding: 'utf8',
      maxBuffer: 8 * 1024 * 1024,
    })

    let extractedRoot = stageParent
    if (!fs.existsSync(path.join(stageParent, 'RELEASE_MANIFEST.json'))) {
      const children = fs
        .readdirSync(stageParent, { withFileTypes: true })
        .filter(e => e.isDirectory() && !e.name.startsWith('.'))
      if (children.length === 1) {
        extractedRoot = path.join(stageParent, children[0]!.name)
      }
    }

    const manifest = readReleaseManifest(extractedRoot)
    if (!manifest) {
      throw new Error('安装包缺少有效的 RELEASE_MANIFEST.json 清单。')
    }
    const cleanVer = manifest.version
    if (opts.expectedVersion && cleanVer !== opts.expectedVersion.replace(/^v/i, '')) {
      throw new Error(`安装包版本不匹配：预期 ${opts.expectedVersion}，实际 ${cleanVer}`)
    }
    if (manifest.platform && manifest.platform !== platform) {
      throw new Error(`安装包平台不匹配：预期 ${platform}，实际 ${manifest.platform}`)
    }
    if (manifest.arch && manifest.arch !== arch) {
      throw new Error(`安装包架构不匹配：预期 ${arch}，实际 ${manifest.arch}`)
    }

    const distCli = path.join(extractedRoot, 'hub', 'dist', 'cli.js')
    const binHub = path.join(extractedRoot, 'hub', 'bin', 'hub.js')
    if (!fs.existsSync(distCli) || !fs.existsSync(binHub)) {
      throw new Error('安装包缺少编译后的 Hub 入口（hub/dist/cli.js）。')
    }

    if (!opts.skipSmokeTest) {
      const { code, stderr, stdout } = await new Promise<{ code: number | null; stdout: string; stderr: string }>(
        (resolve, reject) => {
          const child = spawn(process.execPath, [binHub, '--version'], {
            cwd: extractedRoot,
            env: { ...process.env, LEWORK_HOME: path.join(stageParent, '.smoke-home') },
            stdio: ['ignore', 'pipe', 'pipe'],
          })
          let out = ''
          let err = ''
          child.stdout?.on('data', c => (out += String(c)))
          child.stderr?.on('data', c => (err += String(c)))
          child.on('error', reject)
          child.on('exit', c => resolve({ code: c, stdout: out, stderr: err }))
        },
      )
      if (code !== 0) {
        throw new Error(`运行时预检失败：${(stderr || stdout || `exit ${code}`).trim()}`)
      }
    }

    let previousTarget: string | null = null
    try {
      previousTarget = fs.realpathSync(currentLink)
    } catch {
      previousTarget = null
    }

    let finalDir = path.join(releasesDir, `v${cleanVer}`)
    if (fs.existsSync(finalDir)) {
      finalDir = path.join(releasesDir, `v${cleanVer}-${Date.now()}`)
    }
    fs.renameSync(extractedRoot, finalDir)

    const bundledLauncher = path.join(finalDir, 'bin', 'lework-hub-launcher.mjs')
    const launcherScript = path.join(binDir, 'lework-hub-launcher.mjs')
    if (fs.existsSync(bundledLauncher)) {
      const tmpLauncher = `${launcherScript}.${process.pid}.tmp`
      fs.copyFileSync(bundledLauncher, tmpLauncher)
      fs.chmodSync(tmpLauncher, 0o755)
      fs.renameSync(tmpLauncher, launcherScript)
    }

    if (previousTarget && fs.existsSync(previousTarget) && previousTarget !== finalDir) {
      atomicSymlink(previousTarget, previousLink)
    }
    atomicSymlink(finalDir, currentLink)

    writePersistedUpdateStatus(path.join(stateDir, 'status.json'), {
      phase: 'up_to_date',
      latestVersion: cleanVer,
      latestTag: `v${cleanVer}`,
      lastUpdatedAt: Date.now(),
      message: `已安装独立运行时 v${cleanVer}`,
      error: undefined,
    })

    return { version: cleanVer, releaseDir: finalDir, launcherScript }
  } finally {
    fs.rmSync(stageParent, { recursive: true, force: true })
  }
}
