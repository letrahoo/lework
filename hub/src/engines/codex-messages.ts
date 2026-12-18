import { AssistantMessagePhase, AsyncUserInputQuestion, type AgentEventBody } from '@lework/protocol'

export function codexMessagePhase(value: unknown): AssistantMessagePhase | undefined {
  if (typeof value !== 'string') return undefined
  const parsed = AssistantMessagePhase.safeParse(value)
  return parsed.success ? parsed.data : undefined
}

type AssistantDelta = Extract<AgentEventBody, { type: 'message.assistant.delta' }>

/** Only explicit structured questions are interactive. Async updates can also be plain text. */
export function codexQuestions(value: unknown): AsyncUserInputQuestion[] | undefined {
  if (!Array.isArray(value) || !value.length) return
  const questions: AsyncUserInputQuestion[] = []
  for (const q of value) {
    const parsed = AsyncUserInputQuestion.safeParse({ title: q?.title, options: q?.options ?? undefined })
    if (!parsed.success) return
    questions.push(parsed.data)
  }
  return questions
}

export function questionText(questions: AsyncUserInputQuestion[]): string {
  return questions.map(q => [q.title, ...(q.options ?? []).map(o => '- ' + o)].join('\n')).join('\n\n')
}

interface MessageState {
  text: string
  phase?: AssistantMessagePhase
  completed: boolean
}

/** One turn can stream many agentMessage items, interleaved with tools. */
export class CodexMessageStream {
  private readonly messages = new Map<string, MessageState>()
  private currentId?: string

  constructor(private readonly turnKey: string) {}

  accept(method: string, params: Record<string, unknown>): AssistantDelta | undefined {
    const isDelta = method === 'item/agentMessage/delta'
    const item = params.item as Record<string, unknown> | undefined
    if (!isDelta && item?.type !== 'agentMessage') return

    // Some compatible servers reuse IDs across turns or omit them on deltas.
    const rawId = isDelta ? params.itemId : item?.id
    const nativeKey = typeof rawId === 'string' && rawId ? `${this.turnKey}:${rawId}` : undefined
    let id = nativeKey ?? (method === 'item/started' ? undefined : this.currentId)
    // Legacy deltas may have no ID until the completion snapshot arrives.
    if (method === 'item/completed' && nativeKey && !this.messages.has(nativeKey) &&
        this.currentId?.startsWith(`${this.turnKey}_part`)) {
      id = this.currentId
    }
    id ??= `${this.turnKey}_part${this.messages.size}`
    let message = this.messages.get(id)
    if (message?.completed) return
    if (!message) {
      message = { text: '', completed: false }
      this.messages.set(id, message)
    }
    if (method !== 'item/completed') this.currentId = id
    const previousPhase = message.phase
    message.phase = codexMessagePhase(isDelta ? params.phase : item?.phase) ?? previousPhase
    if (method === 'item/started') return

    const asyncDelivery = method === 'item/completed' && item?.delivery === 'async'
    const questions = asyncDelivery ? codexQuestions(item?.questions) : undefined
    let text = ''
    if (isDelta) {
      if (typeof params.delta !== 'string') return
      text = params.delta
    } else {
      // Completion is a snapshot, not another delta. Recover missing output only
      // if the already streamed text is an exact prefix (including no deltas).
      if (typeof item?.text === 'string' && item.text.startsWith(message.text)) {
        text = item.text.slice(message.text.length)
      }
      if (questions && !text && !message.text) text = questionText(questions)
      message.completed = true
      if (this.currentId === id) this.currentId = undefined
      if (nativeKey && nativeKey !== id) this.messages.set(nativeKey, message)
    }
    // A server may supply the phase only on completion. Update the existing
    // message without repeating its text or creating an empty bubble.
    const phaseChanged = message.text.length > 0 && previousPhase !== message.phase
    message.text = message.completed ? '' : message.text + text
    if (!text && !phaseChanged && !questions) return
    return {
      type: 'message.assistant.delta',
      messageId: id,
      text,
      ...(message.phase && { phase: message.phase }),
      ...(asyncDelivery && { delivery: 'async' }),
      ...(questions && { questions }),
    }
  }
}
