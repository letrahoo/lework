import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

export interface HubRuntimeVersionInfo {
  version: string
  baseVersion: string
  channel: 'release' | 'local'
  latestTag?: string
  gitSha?: string
  commit?: string
  fromManifest?: boolean
}

interface SemverTriple {
  major: number
  minor: number
  patch: number
}

const SEMVER_RE = /^v?(\d+)\.(\d+)\.(\d+)$/

function parseSemver(raw: string | undefined | null): SemverTriple | null {
  const m = String(raw ?? '').trim().match(SEMVER_RE)
  if (!m) return null
  return { major: Number(m[1]), minor: Number(m[2]), patch: Number(m[3]) }
}

function compareSemver(a: SemverTriple, b: SemverTriple): number {
  if (a.major !== b.major) return a.major - b.major
  if (a.minor !== b.minor) return a.minor - b.minor
  return a.patch - b.patch
}

function formatSemver(v: SemverTriple): string {
  return `${v.major}.${v.minor}.${v.patch}`
}

function readHubPackageVersion(): string {
  try {
    const raw = fs.readFileSync(new URL('../package.json', import.meta.url), 'utf8')
    const parsed = JSON.parse(raw) as { version?: unknown }
    if (typeof parsed.version === 'string' && parsed.version.trim().length > 0) {
      return parsed.version.trim()
    }
  } catch {
    // Fallback if package.json cannot be resolved in a stripped runtime bundle
  }
  return '0.7.0'
}

interface ReleaseManifestMetadata {
  version: string
  tag?: string
  commit?: string
}

function readReleaseManifest(bundleRoot: string): ReleaseManifestMetadata | null {
  try {
    const raw = fs.readFileSync(path.join(bundleRoot, 'RELEASE_MANIFEST.json'), 'utf8')
    const parsed = JSON.parse(raw) as Record<string, unknown>
    if (typeof parsed.version !== 'string' || !parsed.version.trim()) return null
    const cleanVer = parsed.version.trim().replace(/^v/i, '')
    const tag = typeof parsed.tag === 'string' && parsed.tag.trim() ? parsed.tag.trim() : undefined
    const commit = typeof parsed.commit === 'string' && parsed.commit.trim() ? parsed.commit.trim() : undefined
    return { version: cleanVer, ...(tag ? { tag } : {}), ...(commit ? { commit } : {}) }
  } catch {
    return null
  }
}

export interface ResolveHubVersionOptions {
  packageVersion?: string
  repoDir?: string
  env?: NodeJS.ProcessEnv
  gitRunner?: (args: string[]) => string
}

export function resolveHubRuntimeVersion(opts: ResolveHubVersionOptions = {}): HubRuntimeVersionInfo {
  const env = opts.env ?? process.env
  const pkgVersion = (opts.packageVersion ?? readHubPackageVersion()).replace(/^v/, '').trim() || '0.7.0'
  const explicit = env.LEWORK_VERSION?.trim().replace(/^v/, '')
  if (explicit) {
    const isDev = explicit.includes('-dev') || env.LEWORK_BUILD_CHANNEL?.trim() === 'local'
    return {
      version: explicit,
      baseVersion: explicit.split(/[-+]/)[0] || pkgVersion,
      channel: isDev ? 'local' : 'release',
    }
  }

  const defaultRepoDir = opts.repoDir ?? path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
  const manifest = readReleaseManifest(defaultRepoDir)
  if (manifest) {
    const isDev = manifest.version.includes('-dev') || env.LEWORK_ENV === 'dev' || env.LEWORK_BUILD_CHANNEL?.trim() === 'local'
    const baseVersion = manifest.version.split(/[-+]/)[0] || pkgVersion
    return {
      version: manifest.version,
      baseVersion,
      channel: isDev ? 'local' : 'release',
      ...(manifest.tag ? { latestTag: manifest.tag } : {}),
      ...(manifest.commit ? { gitSha: manifest.commit.slice(0, 7), commit: manifest.commit } : {}),
      fromManifest: true,
    }
  }
  const runGit =
    opts.gitRunner ??
    ((args: string[]) => {
      try {
        return execFileSync('git', args, {
          cwd: defaultRepoDir,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'ignore'],
        }).trim()
      } catch {
        return ''
      }
    })

  let best = parseSemver(pkgVersion) ?? { major: 0, minor: 7, patch: 0 }
  let latestTag: string | undefined

  const tagsRaw = runGit(['tag', '--merged', 'HEAD', '--list', 'v[0-9]*.[0-9]*.[0-9]*', '--sort=-v:refname'])
  for (const line of tagsRaw.split('\n')) {
    const trimmed = line.trim()
    const parsed = parseSemver(trimmed)
    if (parsed) {
      latestTag = trimmed
      if (compareSemver(parsed, best) > 0) {
        best = parsed
      }
      break
    }
  }

  const headTagsRaw = runGit(['tag', '--points-at', 'HEAD', '--list', 'v[0-9]*.[0-9]*.[0-9]*'])
  const headTag = headTagsRaw
    .split('\n')
    .map(l => l.trim())
    .find(l => parseSemver(l) !== null)

  const shortSha = runGit(['rev-parse', '--short=7', 'HEAD']).trim() || undefined
  const baseVersion = formatSemver(best)
  const forceLocal = env.LEWORK_ENV === 'dev' || env.LEWORK_BUILD_CHANNEL === 'local'
  const isTaggedRelease = Boolean(headTag) && !forceLocal

  if (isTaggedRelease || !shortSha) {
    return {
      version: baseVersion,
      baseVersion,
      channel: isTaggedRelease ? 'release' : 'local',
      ...(latestTag ? { latestTag } : {}),
      ...(shortSha ? { gitSha: shortSha } : {}),
    }
  }

  return {
    version: `${baseVersion}-dev+${shortSha}`,
    baseVersion,
    channel: 'local',
    ...(latestTag ? { latestTag } : {}),
    gitSha: shortSha,
  }
}

export const HUB_VERSION_INFO: HubRuntimeVersionInfo = resolveHubRuntimeVersion()
export const HUB_VERSION: string = HUB_VERSION_INFO.version
export const HUB_BASE_VERSION: string = HUB_VERSION_INFO.baseVersion
export const HUB_BUILD_CHANNEL: 'release' | 'local' = HUB_VERSION_INFO.channel
