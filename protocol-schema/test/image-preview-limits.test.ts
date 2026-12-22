import { describe, expect, it } from 'vitest'
import { AgentEvent, PromptImageAttachment } from '../src/index.ts'

describe('image preview payload cap alignment', () => {
  it('accepts message.user imagePreviews up to the same 1_000_000 char cap as PromptImageAttachment.dataBase64', () => {
    const maxPayload = 'A'.repeat(1_000_000)

    const attachment = PromptImageAttachment.parse({
      mimeType: 'image/jpeg',
      dataBase64: maxPayload,
      fileName: 'desktop_shot.jpg',
    })
    expect(attachment.thumbnailBase64).toBeUndefined()

    const event = AgentEvent.parse({
      type: 'message.user',
      seq: 1,
      sessionId: 'sess_desktop_img',
      ts: 1_700_000_000_000,
      messageId: 'u_1',
      text: '看看这张桌面截图',
      imageCount: 1,
      imagePreviews: [maxPayload],
    })
    expect(event.type).toBe('message.user')
    if (event.type === 'message.user') {
      expect(event.imagePreviews).toEqual([maxPayload])
    }

    const oversized = AgentEvent.safeParse({
      type: 'message.user',
      seq: 2,
      sessionId: 'sess_desktop_img',
      ts: 1_700_000_000_001,
      messageId: 'u_2',
      text: '超限图',
      imageCount: 1,
      imagePreviews: ['A'.repeat(1_000_001)],
    })
    expect(oversized.success).toBe(false)
  })
})
