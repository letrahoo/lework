import { describe, expect, it } from 'vitest'
import { Methods, PromptFileAttachment } from '../src/index.ts'

describe('PromptFileAttachment 5 MiB Base64 payload boundary', () => {
  const FIVE_MIB = 5 * 1024 * 1024
  // Exact Base64 character count for 5,242,880 raw bytes: ceil(5,242,880 / 3) * 4 = 6,990,508
  const FIVE_MIB_BASE64_LEN = Math.ceil(FIVE_MIB / 3) * 4

  it('accepts an exact 5 MiB file encoded as Base64 in session.prompt', () => {
    const exactFiveMbBase64 = 'A'.repeat(FIVE_MIB_BASE64_LEN)
    const parsed = Methods['session.prompt'].params.parse({
      sessionId: 'sess_five_mib_boundary',
      text: '',
      files: [
        {
          fileName: 'exact-5mb.pdf',
          mimeType: 'application/pdf',
          dataBase64: exactFiveMbBase64,
          sizeBytes: FIVE_MIB,
        },
      ],
    })
    expect(parsed.files?.[0]?.dataBase64.length).toBe(6_990_508)
    expect(parsed.files?.[0]?.sizeBytes).toBe(FIVE_MIB)
  })

  it('rejects files exceeding 5 MiB sizeBytes or 7,000,000 Base64 chars', () => {
    const tooLargeBytes = PromptFileAttachment.safeParse({
      fileName: 'over-5mb.bin',
      mimeType: 'application/octet-stream',
      dataBase64: 'AAAA',
      sizeBytes: FIVE_MIB + 1,
    })
    expect(tooLargeBytes.success).toBe(false)

    const tooLargeBase64 = PromptFileAttachment.safeParse({
      fileName: 'over-cap.bin',
      mimeType: 'application/octet-stream',
      dataBase64: 'A'.repeat(7_000_001),
      sizeBytes: FIVE_MIB,
    })
    expect(tooLargeBase64.success).toBe(false)
  })
})
