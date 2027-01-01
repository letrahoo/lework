import type { AgentEventBody } from '@lework/protocol'

/** Window occupancy is a gauge, never a billable token delta. Zero after a reset is meaningful. */
export function readClaudeContextGauge(update: Record<string, unknown>): { contextTokens: number; contextWindow: number } | undefined {
  const { used, size } = update
  if (typeof used !== 'number' || !Number.isSafeInteger(used) || used < 0 ||
      typeof size !== 'number' || !Number.isSafeInteger(size) || size <= 0 || size > 2_147_483_647) return
  return { contextTokens: Math.min(used, size), contextWindow: size }
}

const SUMMARY_LIMIT = 48 * 1024
function textBlocks(value: unknown): string {
  if (typeof value === 'string') return value.slice(0, SUMMARY_LIMIT) // older bridge fixtures
  let text = ''
  for (const block of Array.isArray(value) ? value : [value]) {
    if (block?.type !== 'text' || typeof block.text !== 'string') continue
    text += block.text.slice(0, SUMMARY_LIMIT - text.length)
    if (text.length === SUMMARY_LIMIT) break
  }
  return text
}

type CompactState = { summary: string; terminal?: 'completed' | 'failed'; output?: string }

/** Per-turn ACP entities. Buffer chunks until completion: tool.update replaces output rather than appending. */
export class ClaudeCompactionEvents {
  private readonly entries = new Map<string, CompactState>()

  clear(): void { this.entries.clear() }

  accept(update: Record<string, unknown>, kind: string, fallbackId: string, emit: (ev: AgentEventBody) => void): void {
    const rawId = update.compactionId ?? update.id
    const id = `compact_${typeof rawId === 'string' && rawId ? rawId : fallbackId}`
    let entry = this.entries.get(id)
    if (!entry) {
      entry = { summary: '' }
      this.entries.set(id, entry)
      emit({ type: 'tool.call', toolCallId: id, title: 'Compact', kind: 'think', status: 'in_progress' })
    }
    if (kind === 'compaction_summary_chunk') {
      if (!entry.terminal && entry.summary.length < SUMMARY_LIMIT) {
        entry.summary += textBlocks(update.content).slice(0, SUMMARY_LIMIT - entry.summary.length)
      }
      return
    }
    const summary = textBlocks(update.summary).trim()
    if (summary) entry.summary = summary
    const status = update.status === 'completed' ? 'completed' :
      update.status === 'cancelled' || update.status === 'failed' ? 'failed' : undefined
    if (!status || (entry.terminal && status !== entry.terminal)) return
    const output = status === 'completed' ? entry.summary.trim() || '已完成上下文压缩' :
      update.status === 'cancelled' ? '已取消上下文压缩' :
      typeof update.error === 'string' && update.error.trim() ? update.error.trim().slice(0, 4096) : '上下文压缩未完成'
    if (entry.terminal === status && (entry.output === output || (!summary && !update.error))) return
    entry.terminal = status
    entry.output = output
    emit({ type: 'tool.update', toolCallId: id, title: 'Compact', status, output })
  }
}
