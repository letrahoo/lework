import type { AutomationRunStatus } from '@lework/protocol'
import { incompleteTurnMessage } from '../engines/turn-outcome.ts'

export const NO_ACTION_SENTINEL = 'LEWORK_NO_ACTION'

const NO_ACTION_LINE_REGEX = /^\s*(?:`{1,3})?(?:LEWORK_NO_ACTION|NO_REPLY)(?:`{1,3})?\s*$/i

export function buildAutomationDispatchPrompt(rawPrompt: string, smartTriage: boolean): string {
  const clean = rawPrompt.trim()
  if (!smartTriage) return clean
  return [
    clean,
    '',
    '---',
    '[Lework 定时任务结果约定]',
    `请先认真完成以上任务。如果你确认本次检查没有任何异常、没有需要人工关注的发现、也没有产生需要审阅的代码变更，请在最终回复的最后单独一行输出 \`${NO_ACTION_SENTINEL}\`（前面可附一句极简说明）；如果有任何值得关注的发现、风险、待办建议或代码改动，请直接清晰汇报，不要输出该标记。`,
  ].join('\n')
}

export interface AutomationOutcomeInput {
  smartTriage: boolean
  assistantText: string
  changedFilesCount: number
  stopReason?: string
  error?: string
  timedOut?: boolean
  cancelled?: boolean
}

export interface AutomationOutcomeClassification {
  status: AutomationRunStatus
  needsReview: boolean
  summary: string
}

export function hasNoActionSentinel(text: string): boolean {
  const lines = text
    .split(/\r?\n/)
    .map(l => l.trim())
    .filter(Boolean)
  if (lines.length === 0) return false
  // Check last 2 non-empty lines so trailing punctuation or closing remark doesn't break detection
  const tail = lines.slice(-2)
  return tail.some(line => NO_ACTION_LINE_REGEX.test(line))
}

export function stripNoActionSentinel(text: string): string {
  return text
    .split(/\r?\n/)
    .filter(line => !NO_ACTION_LINE_REGEX.test(line))
    .join('\n')
    .trim()
}

export function extractRunSummary(text: string, fallback: string): string {
  const cleaned = stripNoActionSentinel(text)
    .replace(/```[\s\S]*?```/g, ' ')
    .split(/\r?\n/)
    .map(line =>
      line
        .replace(/^#+\s*/, '')
        .replace(/^[-*•]\s*/, '')
        .replace(/\*\*([^*]+)\*\*/g, '$1')
        .replace(/`([^`]+)`/g, '$1')
        .trim(),
    )
    .filter(Boolean)

  if (cleaned.length === 0) return fallback
  const joined = cleaned.slice(0, 2).join(' · ')
  return joined.length > 220 ? `${joined.slice(0, 219)}…` : joined
}

export function classifyAutomationRunOutcome(
  input: AutomationOutcomeInput,
): AutomationOutcomeClassification {
  if (input.cancelled) {
    return {
      status: 'cancelled',
      needsReview: false,
      summary: '该次定时运行已手动停止',
    }
  }
  if (input.timedOut) {
    return {
      status: 'timed_out',
      needsReview: true,
      summary: input.error?.trim() || '执行超过预设时长，已自动中止',
    }
  }
  if (input.stopReason === 'error' || Boolean(input.error?.trim())) {
    return {
      status: 'failed',
      needsReview: true,
      summary: (input.error?.trim() || '执行异常中断').slice(0, 220),
    }
  }

  const incomplete = incompleteTurnMessage(input.stopReason)
  if (incomplete) return { status: 'needs_attention', needsReview: true, summary: incomplete }

  const changed = Math.max(0, input.changedFilesCount)
  if (input.smartTriage) {
    // Code modifications MUST always surface to the user regardless of sentinel output.
    if (changed > 0) {
      const baseSummary = extractRunSummary(
        input.assistantText,
        `已完成修改，涉及 ${changed} 个文件`,
      )
      return {
        status: 'needs_attention',
        needsReview: true,
        summary: baseSummary,
      }
    }
    if (hasNoActionSentinel(input.assistantText)) {
      return {
        status: 'no_action',
        needsReview: false,
        summary: extractRunSummary(input.assistantText, '本次检查无异常，无需人工处理'),
      }
    }
    return {
      status: 'needs_attention',
      needsReview: true,
      summary: extractRunSummary(input.assistantText, '执行完成，请查看本次任务汇报'),
    }
  }

  return {
    status: 'succeeded',
    needsReview: true,
    summary: extractRunSummary(
      input.assistantText,
      changed > 0 ? `执行完成，产生 ${changed} 个文件变更` : '定时任务已执行完成',
    ),
  }
}
