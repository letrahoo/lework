// No model, CLI or user settings. Use the pinned bridge's real event producer so schema drift breaks CI.
import { createInterface } from 'node:readline'
const root = import.meta.resolve('@agentclientprotocol/claude-agent-acp/package.json')
const { ContextCompactionLifecycle } = await import(new URL('dist/context-compaction.js', root))
const { resultEnd } = await import(new URL('dist/result-end.js', root))
const sessionId = 'offline-session'
const send = frame => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', ...frame }) + '\n')
const publish = async params => send({ method: 'session/update', params })
const update = ev => publish({ sessionId, update: ev })
for await (const line of createInterface({ input: process.stdin, crlfDelay: Infinity })) {
  const { id, method } = JSON.parse(line)
  const reply = result => send({ id, result })
  if (method === 'initialize') reply({ protocolVersion: 1, agentCapabilities: { sessionCapabilities: { close: {} } } })
  else if (method === 'session/new') reply({ sessionId })
  else if (method === 'session/prompt') {
    const lifecycle = new ContextCompactionLifecycle(publish, { sessionId, presentation: 'compaction_update' })
    await lifecycle.start('first')
    lifecycle.recordSummary('保留第一条结论')
    await lifecycle.finish('first', 'completed')
    await lifecycle.start('second')
    await lifecycle.heartbeat('second', '保留')
    await lifecycle.heartbeat('second', '第二条结论')
    lifecycle.recordSummary('保留第二条结论')
    await lifecycle.finish('second', 'completed') // no final summary when the chunks were complete
    await update({ sessionUpdate: 'compaction_update', compactionId: 'second', status: 'completed' })
    await update({ sessionUpdate: 'usage_update', used: 50000, size: 1000000, cumulativeUsage: { inputTokens: 100000 } })
    reply({ ...resultEnd({ subtype: 'error_max_turns', is_error: false }), usage: { inputTokens: 17, outputTokens: 3, cachedReadTokens: 5, cachedWriteTokens: 2 } })
  } else if (method === 'session/close') reply({})
  else reply({})
}
