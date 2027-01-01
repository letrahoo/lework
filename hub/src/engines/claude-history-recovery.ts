import type { AgentEvent } from '@lework/protocol'

// The Claude ACP bridge returns a flattened gateway diagnostic, not an HTTP error object.
// A generic 400, a permission warning, or a mention of thinking isn't a reason to start over.
export function isClaudeHistoryRejection(message: string | undefined): boolean {
  return /\b400[\s:]+signed or encrypted thinking belongs to another model or origin\b/i.test(message ?? '')
}

export function describeClaudeHistoryRejection(message: string): string {
  return isClaudeHistoryRejection(message)
    ? `当前模型或服务商不接受旧会话的思考记录。下次发送时会带上对话文字继续，原记录保留。\n${message}`
    : message
}

/** Only the last turn counts. Never interpret user/assistant text or tool output as an API error. */
export function needsClaudeHistoryRecovery(engineId: string, events: AgentEvent[]): boolean {
  if (engineId !== 'claude') return false
  for (let i = events.length - 1; i >= 0; --i) {
    const ev = events[i]!
    switch (ev.type) {
      case 'turn.done':
        if (ev.stopReason !== 'error') return false
        if (ev.error) return isClaudeHistoryRejection(ev.error)
        break // Some adapters emit the detail in a preceding error event only.
      case 'error': return isClaudeHistoryRejection(ev.message)
      case 'message.user':
      case 'message.assistant.delta':
      case 'reasoning.delta':
      case 'tool.call': return false
    }
  }
  return false
}
