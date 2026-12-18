import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { getAutoThumbnailRoots, readWorkspaceFile } from '../src/storage/workspace-fs.ts'

const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64')
let dir: string
beforeEach(() => {
  dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-preview-'))
  vi.stubEnv('HOME', dir)
  vi.stubEnv('LEWORK_HOME', path.join(dir, '.lework'))
})
afterEach(() => {
  vi.unstubAllEnvs()
  fs.rmSync(dir, { recursive: true, force: true })
})

it('keeps all bytes beyond the text cutoff and leaves regular text reads unchanged', () => {
  const data = Buffer.concat([png, Buffer.alloc(300_000)])
  const image = path.join(dir, '手机 1.PNG')
  fs.writeFileSync(image, data)
  expect(readWorkspaceFile(image)).toMatchObject({ truncated: true })
  const result = readWorkspaceFile(image, [], true)
  expect(result.truncated).toBe(false)
  expect(result.content).toBe('')
  expect(result.imageBase64).toBe(data.toString('base64'))
  const note = path.join(dir, 'notes.md')
  fs.writeFileSync(note, '![截图](手机%201.PNG)')
  expect(readWorkspaceFile(note, [], true)).toEqual(readWorkspaceFile(note))
})

it('rejects a disguised document, oversized file and excessive decoded dimensions', () => {
  const file = path.join(dir, 'broken.png')
  fs.writeFileSync(file, '<svg width="20" height="10"></svg>')
  expect(() => readWorkspaceFile(file, [], true)).toThrow(/格式/)
  fs.truncateSync(file, 4 * 1024 * 1024 + 1)
  expect(() => readWorkspaceFile(file, [], true)).toThrow(/4 MB/)
  const large = Buffer.from(png)
  large.writeUInt32BE(8192, 16)
  large.writeUInt32BE(8192, 20)
  fs.writeFileSync(file, large)
  expect(() => readWorkspaceFile(file, [], true)).toThrow(/分辨率/)
})

it('applies credential protection to both the requested and resolved image path', () => {
  fs.mkdirSync(path.join(dir, '.ssh'))
  const key = path.join(dir, '.ssh', 'id_ed25519')
  const alias = path.join(dir, 'alias.png')
  fs.writeFileSync(key, png)
  fs.symlinkSync(key, alias)
  expect(() => readWorkspaceFile(alias, [], true)).toThrow(/credential|secret/i)
  fs.writeFileSync(path.join(dir, '.env.png'), png)
  expect(() => readWorkspaceFile(path.join(dir, '.env.png'), [], true)).toThrow(/credential|secret/i)
})

it('serves auto thumbnails inside trusted roots, rejects outside roots and non-images, and downscales large PNGs', () => {
  const workspaceDir = path.join(dir, 'workspace')
  const outsideDir = path.join(dir, 'outside')
  const desktopDir = path.join(dir, 'Desktop')
  const geminiDir = path.join(dir, '.gemini', 'artifacts')
  fs.mkdirSync(workspaceDir, { recursive: true })
  fs.mkdirSync(outsideDir, { recursive: true })
  fs.mkdirSync(desktopDir, { recursive: true })
  fs.mkdirSync(geminiDir, { recursive: true })

  const insideImg = path.join(workspaceDir, 'chart.png')
  const outsideImg = path.join(outsideDir, 'private.png')
  const desktopImg = path.join(desktopDir, 'shot.png')
  const geminiImg = path.join(geminiDir, 'diagram.png')
  const noteFile = path.join(workspaceDir, 'notes.md')
  fs.writeFileSync(insideImg, png)
  fs.writeFileSync(outsideImg, png)
  fs.writeFileSync(desktopImg, png)
  fs.writeFileSync(geminiImg, png)
  fs.writeFileSync(noteFile, '# secret note')

  // Trusted workspace image works in imageThumbnail mode
  const insideRes = readWorkspaceFile(insideImg, [workspaceDir], {
    imageThumbnail: true,
    allowedThumbnailRoots: [workspaceDir],
  })
  expect(insideRes.truncated).toBe(false)
  expect(insideRes.content).toBe('')
  expect(insideRes.imageBase64).toBe(png.toString('base64'))

  // Image outside trusted auto-thumbnail roots is blocked for auto thumbnails, yet still allowed on manual click
  expect(() =>
    readWorkspaceFile(outsideImg, [workspaceDir], {
      imageThumbnail: true,
      allowedThumbnailRoots: [workspaceDir],
    }),
  ).toThrow(/自动缩略图/)
  expect(readWorkspaceFile(outsideImg, [workspaceDir], { imagePreview: true }).imageBase64).toBe(
    png.toString('base64'),
  )

  // Non-image files are strictly rejected under imageThumbnail mode (never leak text)
  expect(() =>
    readWorkspaceFile(noteFile, [workspaceDir], {
      imageThumbnail: true,
      allowedThumbnailRoots: [workspaceDir],
    }),
  ).toThrow(/仅支持预览图片/)

  // Default trusted roots include workspace, Desktop, and .gemini, while excluding `/` and `$HOME` itself
  const autoRoots = getAutoThumbnailRoots([workspaceDir, '/', dir])
  expect(autoRoots).toContain(fs.realpathSync(workspaceDir))
  expect(autoRoots).toContain(fs.realpathSync(desktopDir))
  expect(autoRoots).toContain(fs.realpathSync(path.join(dir, '.gemini')))
  expect(autoRoots).not.toContain(fs.realpathSync(dir))
  expect(autoRoots).not.toContain(path.parse(fs.realpathSync(dir)).root)

  // Desktop & .gemini images pass default auto-thumbnail roots
  expect(readWorkspaceFile(desktopImg, [workspaceDir], { imageThumbnail: true }).imageBase64).toBe(
    png.toString('base64'),
  )
  expect(readWorkspaceFile(geminiImg, [workspaceDir], { imageThumbnail: true }).imageBase64).toBe(
    png.toString('base64'),
  )

  // High-resolution repo PNG is compressed into a much smaller thumbnail on macOS sips
  const repoArchPng = path.resolve(__dirname, '../../assets/architecture/lework-architecture.zh-CN.png')
  if (process.platform === 'darwin' && fs.existsSync(repoArchPng)) {
    const repoRoot = path.resolve(__dirname, '../..')
    const rawSize = fs.statSync(repoArchPng).size
    const thumbRes = readWorkspaceFile(repoArchPng, [repoRoot], { imageThumbnail: true })
    expect(thumbRes.content).toBe('')
    expect(thumbRes.truncated).toBe(false)
    expect(thumbRes.imageBase64).toBeTruthy()
    const thumbBytes = Buffer.from(thumbRes.imageBase64!, 'base64')
    expect(thumbBytes.length).toBeGreaterThan(1_000)
    expect(thumbBytes.length).toBeLessThan(rawSize / 4)
    // JPEG SOI magic bytes from sips downscale
    expect(thumbBytes[0]).toBe(0xff)
    expect(thumbBytes[1]).toBe(0xd8)
  }
})
