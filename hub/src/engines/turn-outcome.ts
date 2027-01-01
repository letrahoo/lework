/** These stops are terminal, but do not mean the task was successfully completed. */
export function incompleteTurnMessage(reason: string | undefined): string | undefined {
  switch (reason) {
    case 'max_turn_requests': return '已达到本轮执行上限，任务尚未完成。'
    case 'max_tokens': return '回复已达到长度上限，内容可能不完整。'
    case 'refusal': return '引擎未执行本次请求。'
    default: return undefined
  }
}
