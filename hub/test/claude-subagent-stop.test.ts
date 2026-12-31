import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { Methods, type AgentEvent } from '@lework/protocol'
import { ClaudeCodeAdapter } from '../src/engines/claude-adapter.ts'
import { ClaudeSubagentSessions } from '../src/engines/claude-subagent-sessions.ts'
import { SessionManager } from '../src/session-manager.ts'

// No engine, login, network or real user directory: the child speaks the pinned non-AIR ACP v1 wire.
const agent = String.raw`
import fs from 'node:fs'; import readline from 'node:readline';
const log = m => fs.appendFileSync(process.env.WIRE, JSON.stringify(m)+'\n');
const send = x => process.stdout.write(JSON.stringify({jsonrpc:'2.0', ...x})+'\n');
const frame = (sessionId,update) => ({method:'session/update',params:{sessionId,update}});
const event = (owner, update) => send(frame(owner, update));
const child = (root,id,work,attrs={}) => frame(root, {sessionUpdate:'subagent_update',sessionId:id,state:{state:work},...attrs});
const cap = {capabilities:{cancel:{}}};
const root = 'native-root';
const text = (owner,text) => event(owner,{sessionUpdate:'agent_message_chunk',content:{type:'text',text}});
for await (const line of readline.createInterface({input:process.stdin})) {
  const m = JSON.parse(line), p = m.params || {}; log(m);
  if (!m.method) continue;
  if (m.method === 'initialize') send({id:m.id,result:{protocolVersion:1,agentCapabilities:{loadSession:true,sessionCapabilities:{close:{}}}}});
  else if (m.method === 'session/new') send({id:m.id,result:{sessionId:root}});
  else if (m.method === 'session/resume') send({id:m.id,error:{code:-32601,message:'load required'}});
  else if (m.method === 'session/load') {
    // The load reply and a CURRENT child update fit in a single stdout chunk. A stale historical
    // grant cannot become actionable, but the post-reply child (whose parent was replayed) must.
    process.stdout.write([child(root,'past','running',{...cap,title:'past'}), child(root,'ancestor','idle',{title:'ancestor'}),
      {id:m.id,result:{}}, child('ancestor','resumed','running',{...cap,title:'resumed'})]
      .map(x=>JSON.stringify({jsonrpc:'2.0',...x})).join('\n')+'\n');
  } else if (m.method === 'session/prompt') {
    if (p.prompt[0].text === 'hold') continue; // Leave a parent prompt outstanding.
    send(child(root,'first','running',{...cap,title:'first'})); send(child(root,'second','running',{...cap,title:'second'}));
    const delegation={sessionUpdate:'session_message',messageId:'launch',senderSessionId:root,recipientSessionId:'first',content:[{type:'text',text:'assignment'}]};
    event(root,{...delegation,recipientMessageId:'launch'}); event('first',{...delegation,senderMessageId:'launch'});
    text('first','private child output'); text('nobody','unrelated output'); text(root,'root output');
    event('first',{sessionUpdate:'tool_call',toolCallId:'t',title:'Read',kind:'read',status:'in_progress'});
    event('first',{sessionUpdate:'current_mode_update',currentModeId:'plan'});
    event('first',{sessionUpdate:'plan',entries:[{content:'step',status:'completed'}]});
    event('first',{sessionUpdate:'usage_update',used:77,size:1000});
    send(child(root,'first','requires_action'));
    send({id:701,method:'session/request_permission',params:{sessionId:'first',toolCall:{toolCallId:'t', title:'Child approval'},options:[{optionId:'once',kind:'allow_once',name:'Allow'}]}});
    send({id:m.id,result:{stopReason:'end_turn'}});
    // Do not depend on the prompt response and background follow-up sharing a pipe read.
    await new Promise(resolve => setTimeout(resolve,10));
    text('second','still running'); text(root,'parent follow-up');
  } else if (m.method === 'session/cancel') {
    if (p.sessionId === 'first') send({method:'$/cancel_request',params:{requestId:701}});
    const parent = p.sessionId === 'resumed' ? 'ancestor' : root;
    send(child(parent,p.sessionId,'idle',{state:{state:'idle',stopReason:'cancelled'}}));
  } else send({id:m.id,result:{}});
}`

const owner = { role: 'owner' as const, subject: 'owner' }
describe('Claude RFD child control', () => {
  let cwd: string, wire: string, manager: SessionManager, pushed: AgentEvent[]
  beforeEach(() => {
    cwd = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-child-stop-')))
    vi.stubEnv('HOME', cwd); vi.stubEnv('LEWORK_HOME', path.join(cwd, '.lework'))
    wire = path.join(cwd, 'wire.jsonl'); pushed = []
    manager = new SessionManager([cwd], [new ClaudeCodeAdapter({ acpBinary: process.execPath,
      acpArgs: ['--input-type=module','-e', agent], env: { WIRE: wire } })], { onEvent: e => pushed.push(e), onSessionUpdated() {} })
  })
  afterEach(async () => { vi.useRealTimers(); await manager.closeAll(); vi.unstubAllEnvs(); fs.rmSync(cwd, { recursive: true, force: true }) })
  const calls = () => fs.readFileSync(wire,'utf8').trim().split('\n').map(line => JSON.parse(line))
  const cancelled = () => calls().filter(m => m.method === 'session/cancel').map(m => [m.params.sessionId, m.id])

  it('routes nested traffic and approvals to the child, keeps siblings and only cancels the granted native child after the parent turn', async () => {
    const { id } = await manager.createSession({ cwd, engineId:'claude' })
    const foreign = await manager.createSession({ cwd, engineId:'claude' })
    await manager.prompt(id,'delegate')
    const snap = () => manager.subscribeSnapshot(id, -1)
    await vi.waitFor(() => {
      const { events } = snap()
      expect(events.some(e => e.type === 'turn.done')).toBe(true)
      expect(events.some(e => e.type === 'message.assistant.delta' && e.text === 'parent follow-up')).toBe(true)
    }, { timeout: 3_000 })
    const [first, second] = snap().session.subagents!
    expect(first).toMatchObject({ title:'first', state:'waiting_permission', parentId:id })
    expect(second).toMatchObject({ title:'second', state:'running' })
    expect(snap().session.state).toBe('idle'); expect(snap().session.mode).not.toBe('plan')
    expect(snap().events.filter(e => e.type === 'message.assistant.delta').map(e => e.text)).toEqual(['root output','parent follow-up'])
    expect(snap().events.find(e => e.type === 'message.assistant.delta' && e.text === 'parent follow-up')).toMatchObject({delivery:'async'})
    expect(snap().events.some(e => e.type === 'permission.requested' || (e.type === 'tool.call' && e.title === 'Read'))).toBe(false)
    const firstEvents = () => manager.subscribeSnapshot(first!.id,-1).events
    expect(firstEvents().map(e => e.type)).toEqual(['message.user','message.assistant.delta','tool.call','plan.updated','usage','permission.requested'])
    expect(snap().events.some(e => e.type === 'usage' || e.type === 'plan.updated')).toBe(false)
    const permission = firstEvents().find(e => e.type === 'permission.requested')!
    await expect(manager.respondPermission(id, permission.requestId,'once')).rejects.toThrow()
    await expect(manager.respondPermission(second!.id, permission.requestId,'once')).rejects.toThrow()
    const stop = (parent:string,child:string,token:string) => manager.stopSubagent(parent,child,token,owner)
    const token = first!.stopToken!
    for (const target of [id,'native-root',second!.id,'first','missing']) await expect(stop(id,target,token)).rejects.toThrow()
    await expect(stop(foreign.id,first!.id,token)).rejects.toThrow()
    await expect(manager.stopSubagent(id,first!.id,token,{role:'viewer',subject:'owner'})).rejects.toThrow()
    expect(manager.canViewerAccessSession(first!.id,{role:'viewer',subject:'owner'})).toBe(false)
    await expect(manager.cancel(first!.id)).rejects.toThrow()
    await expect(manager.cancel('host:claude-subagent:native-root:agent-first')).rejects.toThrow()
    expect(manager.archiveSession(id,true).subagents?.[0]?.stopToken).toBeUndefined()
    await expect(stop(id,first!.id,token)).rejects.toThrow()
    manager.archiveSession(id,false)
    expect(cancelled()).toEqual([])
    await stop(id,first!.id,token)
    expect(cancelled()).toEqual([['first',undefined]]) // ACP v1 notification, never a request or a parent cancel
    expect(snap().session.subagents?.[0]).toMatchObject({state:'closed',statusText:'已停止'})
    expect(snap().session.subagents?.[0]?.stopToken).toBeUndefined()
    expect(snap().session.subagents?.[1]?.stopToken).toBe(second!.stopToken)
    expect(firstEvents().at(-1)).toMatchObject({type:'permission.resolved',outcome:'cancelled'})
    expect(manager.subscribeSnapshot(second!.id,-1).events).toContainEqual(expect.objectContaining({ text:'still running' }))
    expect(pushed.filter(e => e.type === 'turn.done')).toHaveLength(1)
    await expect(stop(id,first!.id,token)).rejects.toThrow()
    expect(calls()[0].params.clientCapabilities.subagents).toEqual({})
    expect(Methods['session.stopSubagent'].params.safeParse({sessionId:id,subagentId:first!.id}).success).toBe(false)
  })

  it('preserves a running parent turn and its queued message when stopping a child', async () => {
    const { id } = await manager.createSession({ cwd, engineId:'claude', resumeNativeId:'native-root' })
    const child = manager.subscribeSnapshot(id,-1).session.subagents!.find(s => s.title === 'resumed')!
    await manager.prompt(id,'hold')
    await vi.waitFor(() => expect(calls().some(c => c.method === 'session/prompt')).toBe(true))
    await manager.prompt(id,'later')
    const snap = () => manager.subscribeSnapshot(id,-1)
    expect(snap().session.queuedPrompts).toEqual(['later'])
    await manager.stopSubagent(id,child.id,child.stopToken!,owner)
    expect(snap().session).toMatchObject({state:'running',queuedPrompts:['later']})
    expect(snap().events.some(e => e.type === 'turn.done')).toBe(false)
    expect(cancelled()).toEqual([['resumed',undefined]])
  })

  it('never accepts replay-only authority and accepts a nested live grant even in the same stdout chunk as the load response', async () => {
    const {id,subagents} = await manager.createSession({cwd,engineId:'claude',resumeNativeId:'native-root'})
    const past = subagents!.find(s => s.title === 'past')!, resumed = subagents!.find(s => s.title === 'resumed')!
    expect(past.stopToken).toBeUndefined(); expect(resumed.depth).toBe(2)
    await expect(manager.stopSubagent(id,past.id,resumed.stopToken!,owner)).rejects.toThrow()
    await manager.stopSubagent(id,resumed.id,resumed.stopToken!,owner)
    expect(cancelled()).toEqual([['resumed',undefined]])
  })

  it('rotates grants across delegations, revokes on unknown/foreign states and never reports a write, timeout or normal end as stopped', async () => {
    const notify = vi.fn(); const r = new ClaudeSubagentSessions({ sessionId:'hub', cwd, emit(){} }, notify, () => {})
    r.begin(); r.opened('root')
    const update = (id:string,state:string, attributes:Record<string,unknown>={}) => r.update('root',{sessionId:id,state:{state},...attributes})
    update('old-shape','running',{capabilities:{cancel:true}}); update('root','running',{capabilities:{cancel:{}}})
    r.update('foreign',{sessionId:'alien',state:{state:'running'},capabilities:{cancel:{}}})
    expect(r.list()).toHaveLength(1); expect(r.list()[0]!.summary.stopToken).toBeUndefined()
    update('child','running',{capabilities:{cancel:{}}})
    const child = () => r.list()[1]!.summary, old = child().stopToken!
    const first = r.stop(child().id,old)
    await expect(r.stop(child().id,old)).rejects.toThrow()
    update('child','idle',{state:{state:'idle',stopReason:'end_turn'}})
    await expect(first).rejects.toThrow(); update('child','running')
    expect(child().stopToken).not.toBe(old); await expect(r.stop(child().id,old)).rejects.toThrow()
    vi.useFakeTimers(); const timeout = expect(r.stop(child().id,child().stopToken!)).rejects.toThrow('未收到')
    await vi.advanceTimersByTimeAsync(8001); await timeout
    const valid = child().stopToken!; update('child','unknown',{capabilities:null}); update('child','running')
    await expect(r.stop(child().id,valid)).rejects.toThrow(); expect(child().stopToken).toBeUndefined()
    expect(notify.mock.calls).toEqual([['child'],['child']])
  })
})
