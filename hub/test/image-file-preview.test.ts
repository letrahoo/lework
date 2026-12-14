import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { readWorkspaceFile } from '../src/storage/workspace-fs.ts'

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
