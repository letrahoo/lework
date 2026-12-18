import { expect, it } from 'vitest'
import { Methods } from '../src/index.ts'

it('fs.read keeps image previews and thumbnails opt-in and accepts old text-only payloads', () => {
  const method = Methods['fs.read']
  const path = '/tmp/screen.png'
  const result = { path, content: '', truncated: false }
  expect(method.params.parse({ path })).toEqual({ path })
  expect(method.params.parse({ path, imagePreview: true }).imagePreview).toBe(true)
  expect(method.params.parse({ path, imageThumbnail: true }).imageThumbnail).toBe(true)
  expect(method.params.safeParse({ path, imagePreview: 'true' }).success).toBe(false)
  expect(method.params.safeParse({ path, imageThumbnail: 'true' }).success).toBe(false)
  expect(method.result.parse(result)).toEqual(result)
  expect(method.result.parse({ ...result, imageBase64: 'YWJj' }).imageBase64).toBe('YWJj')
})
