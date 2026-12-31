import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ClaudeCodeAdapter } from '../src/engines/claude-adapter.ts'
import { SessionManager } from '../src/session-manager.ts'
import { Methods } from '@lework/protocol'

// Real v1 wire ordering, deliberately opaque cursor IDs and identical prompt texts. Separate
// reader processes share only the mock native store, so a guessed ID or accidental resume is visible.
const shim = String.raw`
import fs from 'node:fs'; import readline from 'node:readline';
const store = process.env.MOCK_STORE, log = process.env.MOCK_LOG;
for await (const line of readline.createInterface({input:process.stdin})) {
  const req=JSON.parse(line); if (req.method === undefined) continue;
  const {method,params:p,id}=req; fs.appendFileSync(log, JSON.stringify({method,p})+'\n');
  const db=JSON.parse(fs.readFileSync(store,'utf8')), sid=p.sessionId;
  const wire = x => process.stdout.write(JSON.stringify({jsonrpc:'2.0',...x})+'\n');
  const update=(u,sessionId=sid)=>wire({method:'session/update',params:{sessionId,update:u}});
  const cursor=(id,anchor,owner=sid,caps={fork:{}})=>update({sessionUpdate:'cursor_update',cursorId:id,capabilities:caps,anchor},owner);
  if(method==='initialize') wire({id,result:{protocolVersion:1,agentCapabilities:{sessionCapabilities:{fork:{},close:{},resume:{}}},_meta:{sessionRead:{supported:true}}}});
  else if(method==='session/new') { const sessionId='root'+Object.keys(db.sessions).length; db.sessions[sessionId]=[]; fs.writeFileSync(store,JSON.stringify(db)); wire({id,result:{sessionId}}) }
  else if(method==='session/prompt') {
    const turns=db.sessions[sid], n=turns.length, prev=turns.findLast(t=>t.output), text=p.prompt.at(-1).text;
    const point='opaque-'+sid+'-'+n, messageId='native-'+sid+'-'+n, output=n!==1;
    const after={position:'after',type:'agent_message',messageId:prev?.answer};
    if(prev) { cursor('wrong-child',after,'other'); cursor(point,after) }
    const answer='answer-'+sid+'-'+n;
    if(output) update({sessionUpdate:'agent_message_chunk',messageId:answer,content:{type:'text',text:'response-'+n}});
    // A no-output turn has a DIFFERENT end cursor attached to the SAME preceding entity.
    cursor('end-'+sid+'-'+n,output?{...after,messageId:answer}:after);
    turns.push({messageId,point,text,output,answer}); fs.writeFileSync(store,JSON.stringify(db)); wire({id,result:{stopReason:'end_turn'}});
  } else if(method==='_session/read') {
    for(const [i,t] of db.sessions[sid].entries()) if(i>0) {
      const a={position:'before',type:'user_message',messageId:t.messageId};
      cursor(t.point,a); cursor('not-a-fork',a,sid,{read:{}}); cursor('wrong-child',a,'other'); cursor('not-before',{...a,position:'after'});
    }
    wire({id,result:{}});
  } else if(method==='session/fork') {
    const turns=db.sessions[sid], n=turns.findIndex(t=>t.point===p.cursorId);
    if(n<=0 || db.reject) { wire({id,error:{code:-32602,message:'session/fork unavailable for that cursor'}}); continue }
    const sessionId='child'+Object.keys(db.sessions).length; db.sessions[sessionId]=turns.slice(0,n); fs.writeFileSync(store,JSON.stringify(db)); wire({id,result:{sessionId}});
  } else wire({id,result:method==='session/resume'?{sessionId:sid}:{}});
}`

describe('fork strictly before a Claude message', () => {
  let root: string, cwd: string, store: string, log: string, sm: SessionManager
  beforeEach(() => {
    root = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-cursor-')); cwd = fs.realpathSync(root)
    vi.stubEnv('HOME', cwd); vi.stubEnv('LEWORK_HOME', path.join(cwd, '.lework'))
    store = path.join(cwd, 'native.json'); log = path.join(cwd, 'wire.jsonl')
    fs.writeFileSync(store, JSON.stringify({ sessions: {} })); fs.writeFileSync(path.join(cwd, 'work.txt'), 'unsaved project work')
    sm = new SessionManager([cwd], [new ClaudeCodeAdapter({ acpBinary: process.execPath,
      acpArgs: ['--input-type=module', '-e', shim], env: { MOCK_STORE: store, MOCK_LOG: log } })], { onEvent() {}, onSessionUpdated() {} })
  })
  afterEach(async () => { await sm.closeAll(); vi.unstubAllEnvs(); fs.rmSync(root, { recursive: true, force: true }) })
  function calls() { return fs.readFileSync(log, 'utf8').trim().split('\n').map(s => JSON.parse(s) as {method: string; p: Record<string, unknown>}) }

  it('uses the selected native point rather than the end/child/text, and leaves the source and files intact', async () => {
    const parent = await sm.createSession({ engineId: 'claude', cwd })
    const ids: string[] = []
    for (const text of ['identical', 'identical', 'identical', 'later']) {
      const { turnId } = await sm.prompt(parent.id, text); ids.push(`u_${turnId}`)
      await vi.waitFor(() => expect(sm.subscribeSnapshot(parent.id, -1).session.state).toBe('idle'))
    }
    const before = sm.subscribeSnapshot(parent.id, -1).events
    expect(await sm.listForkPoints(parent.id)).toEqual(ids.slice(1))
    const at = async (id: string) => sm.forkSessionDetailed({ sessionId: parent.id, beforeMessageId: id })
    await expect(at(ids[0]!)).rejects.toThrow(); await expect(at('foreign-message')).rejects.toThrow()
    await expect(sm.forkSessionDetailed({sessionId: parent.id, beforeMessageId: ids[2], strategy:'memory'})).rejects.toThrow()
    await expect(sm.forkSessionDetailed({sessionId: parent.id, beforeMessageId: ids[2]}, {allowedWorkspaceRoots:[]})).rejects.toThrow()
    const child = await at(ids[2]!)
    expect(child.strategy).toBe('native'); expect(child.session.cwd).toBe(cwd)
    const prefix = before.slice(0, before.findIndex(e => e.type === 'message.user' && e.messageId === ids[2]))
    expect(sm.subscribeSnapshot(child.session.id,-1).events).toEqual(prefix.map(e => ({...e, sessionId:child.session.id})))
    expect(sm.subscribeSnapshot(parent.id,-1).events).toEqual(before)
    expect(calls().filter(c => c.method === 'session/fork').map(c => c.p.cursorId)).toEqual(['opaque-root0-2'])
    const db = JSON.parse(fs.readFileSync(store,'utf8'))
    expect(db.sessions.root0).toHaveLength(4); expect(db.sessions.child1).toHaveLength(2)
    expect(fs.readFileSync(path.join(cwd,'work.txt'),'utf8')).toBe('unsaved project work')
    // Replayed native IDs have the same before semantics without any live turn correlation.
    const replay = await sm.createSession({ engineId: 'claude', cwd, resumeNativeId:'root0', seedEvents: db.sessions.root0.map((t:{messageId:string;text:string},seq:number) => ({sessionId:'stored',seq,ts:1,type:'message.user',messageId:t.messageId,text:t.text})) })
    expect(await sm.listForkPoints(replay.id)).toEqual(['native-root0-1','native-root0-2','native-root0-3'])
    // Upstream rejects an explicitly anchored fork: never try a whole-session fork or a new memory session.
    db.reject = true; fs.writeFileSync(store,JSON.stringify(db))
    await expect(at(ids[1]!)).rejects.toThrow()
    expect(calls().filter(c => c.method === 'session/fork').map(c => c.p.cursorId)).toEqual(['opaque-root0-2','opaque-root0-1'])
    expect(calls().filter(c => c.method === 'session/new')).toHaveLength(1)
    expect(calls().filter(c => c.method === 'initialize').every(c => c.p.protocolVersion === 1 && !!(c.p.clientCapabilities as {session:{cursors?:unknown}}).session.cursors)).toBe(true)
    expect(Methods['session.forkAt'].params.safeParse({sessionId:parent.id}).success).toBe(false)
  })
})
