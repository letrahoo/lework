import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import {
  ErrorCode,
  type ArtifactContentResult,
  type ArtifactInfo,
} from '@lework/protocol'
import { HubRpcError } from '../security/path-guard.ts'

const MAX_BROWSER_IMAGE_BYTES = 1536 * 1024
const MAX_CAPTURES_PER_SESSION = 40

const MIME_TO_EXT: Record<string, string> = {
  'image/png': '.png',
  'image/jpeg': '.jpg',
  'image/jpg': '.jpg',
  'image/webp': '.webp',
}

const EXT_TO_MIME: Record<string, string> = {
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
}

const SAFE_FILE_RE = /^capture_[0-9]+_[a-f0-9]{8}\.(png|jpg|jpeg|webp)$/i

function safeSessionDirName(sessionId: string): string {
  const clean = sessionId.trim()
  if (!clean) return 'default'
  return crypto.createHash('sha256').update(clean).digest('hex').slice(0, 32)
}

export function getBrowserArtifactsRoot(dataDir: string): string {
  return path.join(dataDir, 'browser-artifacts')
}

export function getSessionBrowserArtifactsDir(dataDir: string, sessionId: string): string {
  return path.join(getBrowserArtifactsRoot(dataDir), safeSessionDirName(sessionId))
}

export interface SavedBrowserCapture {
  artifactId: string
  fileName: string
  filePath: string
  mimeType: string
  sizeBytes: number
}

export function saveBrowserCaptureImage(
  dataDir: string,
  sessionId: string,
  base64Data: string,
  mimeType: string,
  label?: string,
): SavedBrowserCapture | null {
  const cleanSession = sessionId.trim()
  if (!cleanSession) return null
  const normalizedMime = mimeType.trim().toLowerCase().split(';')[0] ?? 'image/png'
  const ext = MIME_TO_EXT[normalizedMime]
  if (!ext) return null

  const cleanB64 = base64Data.replace(/^data:[^;]+;base64,/i, '').trim()
  if (!cleanB64) return null

  let buf: Buffer
  try {
    buf = Buffer.from(cleanB64, 'base64')
  } catch {
    return null
  }
  if (buf.length === 0 || buf.length > MAX_BROWSER_IMAGE_BYTES) {
    return null
  }

  const dir = getSessionBrowserArtifactsDir(dataDir, cleanSession)
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 })

  const ts = Date.now()
  const rand = crypto.randomBytes(4).toString('hex')
  const fileName = `capture_${ts}_${rand}${ext}`
  const filePath = path.join(dir, fileName)
  fs.writeFileSync(filePath, buf, { mode: 0o600 })

  if (label && label.trim()) {
    const metaPath = `${filePath}.meta.json`
    try {
      fs.writeFileSync(
        metaPath,
        JSON.stringify({ title: label.trim().slice(0, 120), updatedAt: ts }),
        { mode: 0o600 },
      )
    } catch {
      // ignore metadata write failure
    }
  }

  pruneOldCaptures(dir)

  return {
    artifactId: `browser_capture:${fileName}`,
    fileName,
    filePath,
    mimeType: EXT_TO_MIME[ext] ?? normalizedMime,
    sizeBytes: buf.length,
  }
}

function pruneOldCaptures(dir: string): void {
  try {
    const files = fs
      .readdirSync(dir)
      .filter(name => SAFE_FILE_RE.test(name))
      .map(name => {
        const full = path.join(dir, name)
        const st = fs.statSync(full)
        return { name, full, mtimeMs: st.mtimeMs }
      })
      .sort((a, b) => b.mtimeMs - a.mtimeMs)

    for (const old of files.slice(MAX_CAPTURES_PER_SESSION)) {
      try {
        fs.unlinkSync(old.full)
      } catch {
        // ignore
      }
      try {
        fs.unlinkSync(`${old.full}.meta.json`)
      } catch {
        // ignore
      }
    }
  } catch {
    // ignore cleanup error
  }
}

function readCaptureTitle(filePath: string, fileName: string): { title: string; updatedAt?: number } {
  try {
    const raw = fs.readFileSync(`${filePath}.meta.json`, 'utf8')
    const parsed = JSON.parse(raw) as { title?: unknown; updatedAt?: unknown }
    const title = typeof parsed.title === 'string' && parsed.title.trim() ? parsed.title.trim() : undefined
    const updatedAt = typeof parsed.updatedAt === 'number' ? parsed.updatedAt : undefined
    if (title) return { title, updatedAt }
  } catch {
    // fallback below
  }
  return { title: `浏览器截图 · ${fileName}` }
}

export function listBrowserCaptureArtifacts(dataDir: string, sessionId: string): ArtifactInfo[] {
  const dir = getSessionBrowserArtifactsDir(dataDir, sessionId)
  let entries: fs.Dirent[]
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true })
  } catch {
    return []
  }

  const out: ArtifactInfo[] = []
  for (const entry of entries) {
    if (!entry.isFile() || !SAFE_FILE_RE.test(entry.name)) continue
    const ext = path.extname(entry.name).toLowerCase()
    const mimeType = EXT_TO_MIME[ext]
    if (!mimeType) continue
    const full = path.join(dir, entry.name)
    try {
      const st = fs.statSync(full)
      if (!st.isFile() || st.size > MAX_BROWSER_IMAGE_BYTES) continue
      const meta = readCaptureTitle(full, entry.name)
      out.push({
        id: `browser_capture:${entry.name}`,
        sessionId,
        kind: 'image',
        title: meta.title,
        fileName: entry.name,
        mimeType,
        sizeBytes: st.size,
        updatedAt: Math.floor(meta.updatedAt ?? st.mtimeMs),
        source: 'browser_capture',
      })
    } catch {
      // skip unreadable file
    }
  }
  return out.sort((a, b) => b.updatedAt - a.updatedAt)
}

export function readBrowserCaptureArtifact(
  dataDir: string,
  sessionId: string,
  artifactId: string,
): ArtifactContentResult {
  const fileName = artifactId.slice('browser_capture:'.length)
  if (!SAFE_FILE_RE.test(fileName)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, 'Invalid browser capture artifact name.')
  }
  const dir = getSessionBrowserArtifactsDir(dataDir, sessionId)
  let realRoot: string
  try {
    realRoot = fs.realpathSync(dir)
  } catch {
    throw new HubRpcError(ErrorCode.NotFound, 'Browser capture artifact directory not found.')
  }
  const candidate = path.join(realRoot, fileName)
  let realFile: string
  let st: fs.Stats
  try {
    st = fs.statSync(candidate)
    if (!st.isFile()) {
      throw new HubRpcError(ErrorCode.PathNotAllowed, 'Browser capture target is not a file.')
    }
    realFile = fs.realpathSync(candidate)
  } catch (err) {
    if (err instanceof HubRpcError) throw err
    throw new HubRpcError(ErrorCode.NotFound, `Browser capture not found: ${fileName}`)
  }
  if (!realFile.startsWith(realRoot + path.sep)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, 'Browser capture symlink escapes allowed directory.')
  }
  if (st.size > MAX_BROWSER_IMAGE_BYTES) {
    throw new HubRpcError(ErrorCode.InvalidParams, 'Browser capture exceeds 1.5 MB preview limit.')
  }
  const ext = path.extname(fileName).toLowerCase()
  const mimeType = EXT_TO_MIME[ext] ?? 'image/png'
  const meta = readCaptureTitle(realFile, fileName)
  const data = fs.readFileSync(realFile)
  return {
    artifact: {
      id: artifactId,
      sessionId,
      kind: 'image',
      title: meta.title,
      fileName,
      mimeType,
      sizeBytes: st.size,
      updatedAt: Math.floor(meta.updatedAt ?? st.mtimeMs),
      source: 'browser_capture',
    },
    content: data.toString('base64'),
    isBase64: true,
    truncated: false,
  }
}
