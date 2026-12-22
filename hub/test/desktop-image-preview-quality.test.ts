import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import zlib from 'node:zlib'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import type { AgentEvent, SessionMeta } from '@lework/protocol'
import { iosStreamEvent, iosStreamPage } from '../src/ios-stream.ts'
import { sliceSessionWindow } from '../src/session-manager.ts'
import {
  buildTerminalImagePrompt,
  parseStagedImagePromptHeader,
  persistentAttachmentsBaseDir,
  removeSessionAttachments,
  safeAttachmentSessionKey,
  stagePromptImagesForSession,
} from '../src/storage/attachment-store.ts'
import { parseAgyTranscript } from '../src/storage/host-history/agy-history.ts'
import { parseClaudeTranscript } from '../src/storage/host-history/claude-history.ts'
import { parseCodexTranscript } from '../src/storage/host-history/codex-history.ts'

const HAS_MACOS_SIPS = process.platform === 'darwin' && fs.existsSync('/usr/bin/sips')

function crc32(buf: Buffer): number {
  let c = 0xffffffff
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i]!
    for (let k = 0; k < 8; k++) {
      c = (c >>> 1) ^ (0xedb88320 & -(c & 1))
    }
  }
  return (c ^ 0xffffffff) >>> 0
}

function makePngChunk(type: string, data: Buffer): Buffer {
  const lenBuf = Buffer.alloc(4)
  lenBuf.writeUInt32BE(data.length, 0)
  const typeBuf = Buffer.from(type, 'ascii')
  const crcBuf = Buffer.alloc(4)
  crcBuf.writeUInt32BE(crc32(Buffer.concat([typeBuf, data])), 0)
  return Buffer.concat([lenBuf, typeBuf, data, crcBuf])
}

/**
 * Generates a valid RGB PNG whose raw byte size sits cleanly between the old 210KB/260KB preview cap
 * and the AI-bound 700KB / 1,000,000-char Base64 cap (default 450x340 -> ~460KB raw / ~613KB base64).
 */
function generateMidSizedValidPng(width = 450, height = 340): Buffer {
  const ihdr = Buffer.alloc(13)
  ihdr.writeUInt32BE(width, 0)
  ihdr.writeUInt32BE(height, 4)
  ihdr[8] = 8
  ihdr[9] = 2
  const stride = 1 + width * 3
  const raw = Buffer.alloc(stride * height)
  for (let y = 0; y < height; y++) {
    const rowStart = y * stride
    raw[rowStart] = 0
    for (let x = 0; x < width; x++) {
      const px = rowStart + 1 + x * 3
      raw[px] = (x * 255) / width
      raw[px + 1] = (y * 255) / height
      raw[px + 2] = ((x >> 3) ^ (y >> 3)) & 1 ? 200 : 40
    }
  }
  const compressed = zlib.deflateSync(raw, { level: 0 })
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    makePngChunk('IHDR', ihdr),
    makePngChunk('IDAT', compressed),
    makePngChunk('IEND', Buffer.alloc(0)),
  ])
}

describe('Desktop AI-grade image preview parity & iOS frame protection', () => {
  const tempDirs: string[] = []
  const stagedSids: string[] = []
  let prevLeworkHome: string | undefined

  function makeTempDir(prefix: string): string {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
    tempDirs.push(dir)
    return dir
  }

  beforeEach(() => {
    prevLeworkHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = makeTempDir('lework-desktop-preview-')
  })

  afterEach(() => {
    for (const sid of stagedSids.splice(0)) {
      removeSessionAttachments(sid)
    }
    if (prevLeworkHome === undefined) {
      delete process.env.LEWORK_HOME
    } else {
      process.env.LEWORK_HOME = prevLeworkHome
    }
    for (const dir of tempDirs.splice(0)) {
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('reuses full AI-grade desktop image for live preview and history reload without redundant .thumb.b64', () => {
    const png = generateMidSizedValidPng()
    const b64 = png.toString('base64')
    expect(png.length).toBeGreaterThan(300_000)
    expect(png.length).toBeLessThan(700_000)
    expect(b64.length).toBeGreaterThan(400_000)
    expect(b64.length).toBeLessThan(1_000_000)

    const sid = 'host:agy:desktop_parity_test'
    stagedSids.push(sid)
    const staged = stagePromptImagesForSession(sid, 'turn_dp1', [
      {
        mimeType: 'image/png',
        dataBase64: b64,
        fileName: 'crisp_ui.png',
      },
    ])

    expect(staged).toHaveLength(1)
    expect(staged[0]!.previewBase64).toBe(b64)

    const persistDir = path.join(persistentAttachmentsBaseDir(), safeAttachmentSessionKey(sid))
    expect(fs.existsSync(path.join(persistDir, 'turn_dp1_1.png'))).toBe(true)
    expect(fs.existsSync(path.join(persistDir, 'turn_dp1_1.thumb.b64'))).toBe(false)

    // Reloading via staged header (even after /tmp sweep) restores the exact full AI-grade PNG
    fs.rmSync(staged[0]!.stagedPath, { force: true })
    const prompt = buildTerminalImagePrompt(staged, '核对高清截图')
    const parsed = parseStagedImagePromptHeader(prompt, true)
    expect(parsed.imageCount).toBe(1)
    expect(parsed.imagePreviews).toEqual([b64])
    expect(fs.existsSync(staged[0]!.stagedPath)).toBe(true)
  })

  it('preserves AI-grade (<=1MB base64) previews across AGY, Claude, and Codex history reloads', () => {
    const png = generateMidSizedValidPng()
    const b64 = png.toString('base64')
    const fakeHome = makeTempDir('lework-hist-parity-')

    // 1. AGY native .user_uploaded image
    const convId = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'
    const uploadDir = path.join(fakeHome, '.gemini', 'antigravity-cli', 'brain', convId, '.user_uploaded')
    const logsDir = path.join(fakeHome, '.gemini', 'antigravity-cli', 'brain', convId, '.system_generated', 'logs')
    fs.mkdirSync(uploadDir, { recursive: true })
    fs.mkdirSync(logsDir, { recursive: true })
    const uploadedPath = path.join(uploadDir, 'shot.png')
    fs.writeFileSync(uploadedPath, png)
    const agyTranscript = path.join(logsDir, 'transcript.jsonl')
    fs.writeFileSync(
      agyTranscript,
      JSON.stringify({
        step_index: 0,
        type: 'USER_INPUT',
        created_at: '2026-12-22T10:00:00Z',
        content: '<USER_REQUEST>\nAGY 清晰图\n</USER_REQUEST>',
        media: [{ mime_type: 'image/png', uri: uploadedPath }],
      }) + '\n',
    )
    const agyUser = parseAgyTranscript(`host:agy:${convId}`, agyTranscript).events.find(
      e => e.type === 'message.user',
    )
    expect(agyUser?.type === 'message.user' && agyUser.imagePreviews).toEqual([b64])

    // 2. Claude inline base64 image
    const claudeFile = path.join(fakeHome, 'claude.jsonl')
    fs.writeFileSync(
      claudeFile,
      JSON.stringify({
        type: 'user',
        uuid: 'u_cl_1',
        timestamp: '2026-12-22T10:01:00Z',
        message: {
          role: 'user',
          content: [
            { type: 'image', source: { type: 'base64', media_type: 'image/png', data: b64 } },
            { type: 'text', text: 'Claude 清晰图' },
          ],
        },
      }) + '\n',
    )
    const claudeUser = parseClaudeTranscript('host:claude:c1', claudeFile).events.find(
      e => e.type === 'message.user',
    )
    expect(claudeUser?.type === 'message.user' && claudeUser.imagePreviews).toEqual([b64])

    // 3. Codex inline input_image
    const codexFile = path.join(fakeHome, 'codex.jsonl')
    fs.writeFileSync(
      codexFile,
      JSON.stringify({
        timestamp: '2026-12-22T10:02:00Z',
        type: 'response_item',
        payload: {
          type: 'message',
          id: 'u_cx_1',
          role: 'user',
          content: [
            { type: 'input_text', text: 'Codex 清晰图' },
            { type: 'input_image', image_url: `data:image/png;base64,${b64}` },
          ],
        },
      }) + '\n',
    )
    const codexUser = parseCodexTranscript('host:codex:x1', codexFile).events.find(
      e => e.type === 'message.user',
    )
    expect(codexUser?.type === 'message.user' && codexUser.imagePreviews).toEqual([b64])
  })

  it('downscales oversized desktop multi-image turns for iOS instead of dropping previews or exceeding 1 MiB', () => {
    const png1 = generateMidSizedValidPng(460, 350)
    const png2 = generateMidSizedValidPng(460, 348)
    const b64_1 = png1.toString('base64')
    const b64_2 = png2.toString('base64')
    expect(b64_1.length + b64_2.length).toBeGreaterThan(1_024 * 1_024)

    const session = { id: 'sess_ios_multi', lastSeq: 1 } as SessionMeta
    const userEvent: AgentEvent = {
      type: 'message.user',
      sessionId: session.id,
      seq: 0,
      ts: 1,
      messageId: 'u_0',
      text: '桌面发的两张高清图',
      imageCount: 2,
      imagePreviews: [b64_1, b64_2],
    }
    const assistantEvent: AgentEvent = {
      type: 'message.assistant.delta',
      sessionId: session.id,
      seq: 1,
      ts: 2,
      messageId: 'a_1',
      text: '我看到了两张截图。',
    }

    const shrunkEvent = iosStreamEvent(userEvent)
    expect(Buffer.byteLength(JSON.stringify(shrunkEvent))).toBeLessThan(1_024 * 1_024)

    const snap = sliceSessionWindow(session, [userEvent, assistantEvent], -1, 0)
    const page = iosStreamPage(snap)
    expect(Buffer.byteLength(JSON.stringify({ jsonrpc: '2.0', id: 1, result: page }))).toBeLessThan(
      1_024 * 1_024,
    )
    // Both the user turn and assistant reply stay together on the initial iOS page!
    expect(page.events).toHaveLength(2)
    expect(page.events[0]!.type).toBe('message.user')

    if (HAS_MACOS_SIPS) {
      expect(shrunkEvent.type).toBe('message.user')
      if (shrunkEvent.type === 'message.user') {
        expect(shrunkEvent.imagePreviews).toHaveLength(2)
        for (const thumb of shrunkEvent.imagePreviews!) {
          const decoded = Buffer.from(thumb, 'base64')
          expect(decoded[0]).toBe(0xff)
          expect(decoded[1]).toBe(0xd8)
        }
      }
      const pageUser = page.events[0]!
      if (pageUser.type === 'message.user') {
        expect(pageUser.imagePreviews).toHaveLength(2)
      }
    }
  })
})
