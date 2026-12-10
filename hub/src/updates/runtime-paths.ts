import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import type { HubRuntimeMode, HubUpdatePhase } from '@lework/protocol'
import { defaultDataDir } from '../platform/index.ts'

export const EXIT_CODE_APPLY_UPDATE = 75

export interface HubRuntimeLayout {
  runtimeDir: string
  releasesDir: string
  stateDir: string
  binDir: string
  currentLink: string
  previousLink: string
  launcherScript: string
  policyFile: string
  statusFile: string
  transactionFile: string
}

export interface HubRuntimeContext {
  runtimeMode: HubRuntimeMode
  supervised: boolean
  supported: boolean
  unsupportedReason?: string
  layout: HubRuntimeLayout
  bundleRoot: string
  manifestVersion?: string
  manifestCommit?: string
}

export interface HubUpdatePolicyRecord {
  autoUpdateOnIdle: boolean
}

export interface HubUpdatePersistedStatus {
  phase?: HubUpdatePhase
  previousVersion?: string
  latestVersion?: string
  latestTag?: string
  lastCheckedAt?: number
  lastUpdatedAt?: number
  message?: string
  error?: string
}

export interface HubUpdateTransaction {
  id: string
  fromTarget: string
  toTarget: string
  fromVersion: string
  toVersion: string
  port: number
  startedAt: number
}

export interface ReleaseManifest {
  schemaVersion?: number
  name?: string
  version: string
  tag?: string
  commit?: string
  platform?: string
  arch?: string
  entrypoint?: string
  launcher?: string
  tsnetBundled?: boolean
  sourceCodeIncluded?: boolean
  builtAt?: string
}

const __dirname = path.dirname(fileURLToPath(import.meta.url))
export const DEFAULT_HUB_BUNDLE_ROOT = path.resolve(__dirname, '../../..')

export function resolveRuntimeLayout(
  runtimeDirOverride?: string,
  env: NodeJS.ProcessEnv = process.env,
): HubRuntimeLayout {
  const runtimeDir = path.resolve(
    runtimeDirOverride?.trim() ||
      env.LEWORK_RUNTIME_DIR?.trim() ||
      path.join(defaultDataDir(), 'runtime'),
  )
  const releasesDir = path.join(runtimeDir, 'releases')
  const stateDir = path.join(runtimeDir, 'state')
  const binDir = path.join(runtimeDir, 'bin')
  return {
    runtimeDir,
    releasesDir,
    stateDir,
    binDir,
    currentLink: path.join(runtimeDir, 'current'),
    previousLink: path.join(runtimeDir, 'previous'),
    launcherScript: path.join(binDir, 'lework-hub-launcher.mjs'),
    policyFile: path.join(stateDir, 'policy.json'),
    statusFile: path.join(stateDir, 'status.json'),
    transactionFile: path.join(stateDir, 'transaction.json'),
  }
}

export function isInsideDir(parentDir: string, candidate: string): boolean {
  const rel = path.relative(path.resolve(parentDir), path.resolve(candidate))
  return rel !== '' && !rel.startsWith('..') && !path.isAbsolute(rel)
}

export function readReleaseManifest(bundleRoot: string): ReleaseManifest | null {
  try {
    const raw = fs.readFileSync(path.join(bundleRoot, 'RELEASE_MANIFEST.json'), 'utf8')
    const parsed = JSON.parse(raw) as Record<string, unknown>
    if (typeof parsed.version !== 'string' || !parsed.version.trim()) return null
    return {
      schemaVersion: typeof parsed.schemaVersion === 'number' ? parsed.schemaVersion : undefined,
      name: typeof parsed.name === 'string' ? parsed.name : undefined,
      version: parsed.version.trim().replace(/^v/i, ''),
      tag: typeof parsed.tag === 'string' ? parsed.tag.trim() : undefined,
      commit: typeof parsed.commit === 'string' ? parsed.commit.trim() : undefined,
      platform: typeof parsed.platform === 'string' ? parsed.platform.trim() : undefined,
      arch: typeof parsed.arch === 'string' ? parsed.arch.trim() : undefined,
      entrypoint: typeof parsed.entrypoint === 'string' ? parsed.entrypoint.trim() : undefined,
      launcher: typeof parsed.launcher === 'string' ? parsed.launcher.trim() : undefined,
      tsnetBundled: typeof parsed.tsnetBundled === 'boolean' ? parsed.tsnetBundled : undefined,
      sourceCodeIncluded: typeof parsed.sourceCodeIncluded === 'boolean' ? parsed.sourceCodeIncluded : undefined,
      builtAt: typeof parsed.builtAt === 'string' ? parsed.builtAt : undefined,
    }
  } catch {
    return null
  }
}

export function detectRuntimeContext(opts?: {
  runtimeDir?: string
  bundleRoot?: string
  env?: NodeJS.ProcessEnv
  platform?: string
}): HubRuntimeContext {
  const env = opts?.env ?? process.env
  const platform = opts?.platform ?? process.platform
  const bundleRoot = path.resolve(opts?.bundleRoot ?? DEFAULT_HUB_BUNDLE_ROOT)
  const layout = resolveRuntimeLayout(opts?.runtimeDir, env)
  const manifest = readReleaseManifest(bundleRoot)
  const supervised = env.LEWORK_HUB_SUPERVISED === '1'
  const isDevPreview =
    env.LEWORK_ENV === 'dev' &&
    !opts?.runtimeDir &&
    !env.LEWORK_RUNTIME_DIR?.trim()

  if (isDevPreview) {
    return {
      runtimeMode: 'dev_preview',
      supervised: false,
      supported: false,
      unsupportedReason: '当前主机运行在 Dev 预览隔离环境，为避免影响本地联调，已关闭远程自动升级。',
      layout,
      bundleRoot,
      manifestVersion: manifest?.version,
      manifestCommit: manifest?.commit,
    }
  }

  let currentReal: string | null = null
  try {
    currentReal = fs.realpathSync(layout.currentLink)
  } catch {
    currentReal = null
  }

  let bundleReal = bundleRoot
  try {
    bundleReal = fs.realpathSync(bundleRoot)
  } catch {
    // ignore
  }

  const runningFromManagedRelease =
    Boolean(manifest) ||
    (currentReal !== null && (currentReal === bundleReal || isInsideDir(layout.releasesDir, bundleReal)))

  if (!runningFromManagedRelease && !supervised) {
    return {
      runtimeMode: 'source',
      supervised: false,
      supported: false,
      unsupportedReason:
        '当前主机以源码目录模式运行，为保护本地代码已禁用远程覆写。在主机执行 lework runtime install 切换为独立运行时后，即可在客户端一键升级。',
      layout,
      bundleRoot,
    }
  }

  if (platform !== 'darwin' && platform !== 'linux') {
    return {
      runtimeMode: 'managed',
      supervised,
      supported: false,
      unsupportedReason: `当前系统（${platform}）暂不支持托管式远程升级。`,
      layout,
      bundleRoot,
      manifestVersion: manifest?.version,
      manifestCommit: manifest?.commit,
    }
  }

  if (!supervised) {
    return {
      runtimeMode: 'managed',
      supervised: false,
      supported: false,
      unsupportedReason:
        '当前主机未使用托管守护入口启动，重启后无法自动切换与回滚。请运行 lework service install --managed 启用完整远程升级。',
      layout,
      bundleRoot,
      manifestVersion: manifest?.version,
      manifestCommit: manifest?.commit,
    }
  }

  if (!currentReal || !fs.existsSync(currentReal)) {
    return {
      runtimeMode: 'managed',
      supervised: true,
      supported: false,
      unsupportedReason: '未检测到有效的运行时版本软链（current），请重新运行 lework runtime install 修复。',
      layout,
      bundleRoot,
      manifestVersion: manifest?.version,
      manifestCommit: manifest?.commit,
    }
  }

  return {
    runtimeMode: 'managed',
    supervised: true,
    supported: true,
    layout,
    bundleRoot,
    manifestVersion: manifest?.version,
    manifestCommit: manifest?.commit,
  }
}

function readJsonRecord(filePath: string): Record<string, unknown> | null {
  try {
    const raw = fs.readFileSync(filePath, 'utf8')
    const parsed = JSON.parse(raw) as unknown
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null
    return parsed as Record<string, unknown>
  } catch {
    return null
  }
}

export function writeJsonAtomic(filePath: string, data: unknown): void {
  const dir = path.dirname(filePath)
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
  const tmp = path.join(dir, `.${path.basename(filePath)}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`)
  try {
    fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { mode: 0o600 })
    fs.chmodSync(tmp, 0o600)
    fs.renameSync(tmp, filePath)
  } finally {
    try {
      fs.rmSync(tmp, { force: true })
    } catch {
      // ignore
    }
  }
}

export function atomicSymlink(targetPath: string, linkPath: string): void {
  const dir = path.dirname(linkPath)
  fs.mkdirSync(dir, { recursive: true, mode: 0o755 })
  const tmp = path.join(dir, `.${path.basename(linkPath)}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`)
  try {
    fs.symlinkSync(targetPath, tmp)
    fs.renameSync(tmp, linkPath)
  } catch (err) {
    try {
      fs.rmSync(tmp, { force: true })
    } catch {
      // ignore
    }
    throw err
  }
}

export function readUpdatePolicy(policyFile: string): HubUpdatePolicyRecord {
  const obj = readJsonRecord(policyFile)
  return {
    autoUpdateOnIdle: obj?.autoUpdateOnIdle === true,
  }
}

export function writeUpdatePolicy(policyFile: string, policy: HubUpdatePolicyRecord): void {
  writeJsonAtomic(policyFile, { autoUpdateOnIdle: Boolean(policy.autoUpdateOnIdle) })
}

export function readPersistedUpdateStatus(statusFile: string): HubUpdatePersistedStatus | null {
  const obj = readJsonRecord(statusFile)
  if (!obj) return null
  return {
    phase: typeof obj.phase === 'string' ? (obj.phase as HubUpdatePhase) : undefined,
    previousVersion: typeof obj.previousVersion === 'string' ? obj.previousVersion : undefined,
    latestVersion: typeof obj.latestVersion === 'string' ? obj.latestVersion : undefined,
    latestTag: typeof obj.latestTag === 'string' ? obj.latestTag : undefined,
    lastCheckedAt: typeof obj.lastCheckedAt === 'number' ? obj.lastCheckedAt : undefined,
    lastUpdatedAt: typeof obj.lastUpdatedAt === 'number' ? obj.lastUpdatedAt : undefined,
    message: typeof obj.message === 'string' ? obj.message : undefined,
    error: typeof obj.error === 'string' ? obj.error : undefined,
  }
}

export function writePersistedUpdateStatus(statusFile: string, patch: HubUpdatePersistedStatus): void {
  const prev = readJsonRecord(statusFile) ?? {}
  const merged: Record<string, unknown> = { ...prev, ...patch }
  for (const [k, v] of Object.entries(merged)) {
    if (v === undefined) delete merged[k]
  }
  writeJsonAtomic(statusFile, merged)
}

export function writeUpdateTransaction(transactionFile: string, tx: HubUpdateTransaction): void {
  writeJsonAtomic(transactionFile, tx)
}

export function readUpdateTransaction(transactionFile: string): HubUpdateTransaction | null {
  const obj = readJsonRecord(transactionFile)
  if (!obj) return null
  if (
    typeof obj.id !== 'string' ||
    typeof obj.fromTarget !== 'string' ||
    typeof obj.toTarget !== 'string' ||
    typeof obj.fromVersion !== 'string' ||
    typeof obj.toVersion !== 'string' ||
    typeof obj.port !== 'number'
  ) {
    return null
  }
  return {
    id: obj.id,
    fromTarget: obj.fromTarget,
    toTarget: obj.toTarget,
    fromVersion: obj.fromVersion,
    toVersion: obj.toVersion,
    port: obj.port,
    startedAt: typeof obj.startedAt === 'number' ? obj.startedAt : Date.now(),
  }
}

export function clearUpdateTransaction(transactionFile: string): void {
  try {
    fs.rmSync(transactionFile, { force: true })
  } catch {
    // ignore
  }
}
