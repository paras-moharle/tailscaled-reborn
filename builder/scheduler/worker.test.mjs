import {test} from 'node:test'
import assert from 'node:assert/strict'
import worker,{daily,installation} from './worker.mjs'

const day=86400000, start=Date.UTC(2026,0,1), id='a'.repeat(64)
function fixture() {
  const store=new Map()
  const env={STATE:{get:async k=>JSON.parse(store.get(k)||'null'),put:async(k,v)=>store.set(k,v)}}
  const f={env,tag:'v1.106.7',calls:[],runs:[],enabled:true,asset:true,expiry:start+20*day}
  const login=async()=> 'disposable'
  async function send(url,options) {
    assert.equal(options.redirect,'error')
    const path=new URL(url).pathname
    const ok=data=>Response.json(data)
    if(!url.includes('api.github.com/repos/paras-moharle/'))assert.equal(options.headers.Authorization,undefined)
    if(path.endsWith('/latest'))return ok({draft:false,prerelease:false,tag_name:f.tag})
    if(path.endsWith('floor.json'))return ok({Digest:id,Bytes:123,Upstream:'1.106.7',Timestamp:1,Snapshot:1,Targets:1,
      Root:btoa(JSON.stringify({signed:{expires:new Date(start+365*day)}}))})
    if(path.includes('/metadata/'))return ok({signed:{version:1,expires:new Date(f.expiry),meta:{'snapshot.json':{version:f.snapshot??1},'targets.json':{version:1}},targets:{'tailscaled-arm64':{length:123,hashes:{sha256:id}}}}})
    if(path.includes('/releases/tags/'))return ok({immutable:true,assets:f.asset?[{name:'tailscaled-arm64',digest:'sha256:'+id,state:'uploaded',size:123}]:[]})
    if(path.endsWith('engine-dispatch.yml'))return ok({state:f.enabled?'active':'disabled_manually'})
    if(path.endsWith('tailscaled-reborn'))return ok({default_branch:'main'})
    if(path.endsWith('builder/release.json'))return ok({engine:{Version:f.pin||'1.104.7'}})
    if(path.includes('matching-refs'))return ok(f.receipt?[{object:{type:'tag',sha:'a'.repeat(40)},ref:'refs/tags/qualified/engine-'+f.tag+'-r'+(f.revision||1)}]:[])
    if(path.includes('/git/tags/'))return ok({object:{type:'commit',sha:'b'.repeat(40)},tag:'qualified/engine-'+f.tag+'-r'+(f.revision||1),message:'Host qualification run 1 artifact sha256:'+id})
    if(path.endsWith('/actions/runs/1/artifacts'))return ok({artifacts:[{
      name:'engine-'+f.tag+'-r'+(f.revision||1),digest:'sha256:'+(f.digest||id),expired:!!f.expired,
      workflow_run:{id:1,head_sha:'b'.repeat(40),head_branch:'main'}}]})
    if(path.endsWith('/artifacts'))return ok({artifacts:f.artifacts||[]})
    if(path.includes('/actions/runs/'))return new Response(null,{status:404})
    if(path.endsWith('/runs'))return ok({workflow_runs:f.runs})
    if(path.endsWith('/engine-dispatch.yml/dispatches')){
      assert.equal(options.method,'POST')
      assert.deepEqual(JSON.parse(options.body),{ref:'main',inputs:{tag:f.tag}})
      f.calls.push(f.tag)
      return ok({workflow_run_id:f.calls.length})
    }
    throw Error('unknown')
  }
  f.store=store
  f.send=send
  f.tick=(n=0,auth=login)=>daily(env,start+n*day,send,auth)
  return f
}
test('inactive repository for 100 days, unchanged upstream, new release and duplicate trigger',async()=>{
  const f=fixture()
  f.tag='v1.104.7'
  for(let d=0;d<100;d++)assert.deepEqual(await f.tick(d),[])
  f.tag='v1.106.7'
  assert.deepEqual(await f.tick(100),[])
  assert.deepEqual(await f.tick(100),[])
  f.receipt=true
  assert.deepEqual(await f.tick(101),[])
  assert.equal(f.calls.length,1)
})
test('lost dispatch, persistent failure, retry cap and new release',async()=>{
  const f=fixture()
  await f.tick()
  assert.match(String(await f.tick(1)),/missing/)
  f.runs=[{id:2,status:'completed',conclusion:'failure',display_title:'Qualify '+f.tag}]
  assert.match(String(await f.tick(2)),/failed.*exhausted/)
  assert.equal(f.calls.length,2)
  f.tag='v1.106.8'
  await f.tick(95)
  assert.equal(f.calls.length,3)
})
test('expired credential and disabled workflow do not dispatch',async()=>{
  const f=fixture()
  assert.match(String(await f.tick(0,async()=>{throw Error('http-401')})),/credentials request-error/)
  f.enabled=false
  assert.match(String(await f.tick(1)),/workflow-disabled/)
  assert.equal(f.calls.length,0)
})
test('expiry independent of release, renewal, missing asset and lag',async()=>{
  const f=fixture()
  f.env.MONITOR_FEED='enabled'
  assert.match(String(await f.tick(22)),/renew timestamp.*renew snapshot.*renew targets/)
  f.expiry=start+49*day
  assert.deepEqual(await f.tick(23),[])
  f.asset=false
  assert.match(String(await f.tick(24)),/asset-unavailable/)
  f.asset=true
  f.tag='v1.106.8'
  assert.match(String(await f.tick(25)),/behind/)
})
test('short-lived App token for exactly one repository using disposable RSA',async()=>{
  const pair=await crypto.subtle.generateKey({name:'RSASSA-PKCS1-v1_5',modulusLength:2048,publicExponent:new Uint8Array([1,0,1]),hash:'SHA-256'},true,['sign','verify'])
  const env={CLIENT_ID:'dummy',INSTALLATION_ID:'4',APP_PKCS8_BASE64:Buffer.from(await crypto.subtle.exportKey('pkcs8',pair.privateKey)).toString('base64')}
  const send=async(url,opts)=>{
    assert.equal(url,'https://api.github.com/app/installations/4/access_tokens')
    assert.deepEqual(JSON.parse(opts.body),{repositories:['tailscaled-reborn'],permissions:{actions:'write',contents:'read'}})
    const [h,p,s]=opts.headers.Authorization.slice(7).split('.')
    assert.ok(await crypto.subtle.verify('RSASSA-PKCS1-v1_5',pair.publicKey,Buffer.from(s,'base64url'),Buffer.from(h+'.'+p)))
    return Response.json({token:'mock',expires_at:new Date(start+3600000),permissions:{actions:'write',contents:'read'},repositories:[{full_name:'paras-moharle/tailscaled-reborn'}]})
  }
  assert.equal(await installation(env,start,send),'mock')
  await assert.rejects(installation(env,start,async()=>Response.json({token:'mock',expires_at:new Date(start+3600000),permissions:{actions:'write',contents:'read'},repositories:[]})),/installation-scope/)
})
test('outage sends independent failure ping with no credential details',async()=>{
  const original=globalThis.fetch
  const seen=[]
  try{
    globalThis.fetch=async(url,opts)=>{
      if(url.startsWith('https://hc-ping.com/')){seen.push([url,opts.body]);return new Response('ok')}
      throw Error('network failed sensitive information')
    }
    await assert.rejects(worker.scheduled({noRetry(){}},{HEARTBEAT_ID:'a'.repeat(36)}),/attention/)
    assert.ok(seen[0][0].endsWith('/fail'))
    assert.match(seen[0][1],/upstream request-error/)
    assert.doesNotMatch(seen[0][1],/sensitive/)
  }finally{globalThis.fetch=original}
})
test('ambiguous dispatch failure is reserved before POST and retry is bounded',async()=>{
  const f=fixture()
  const get=async(url,opts)=>{
    if(opts.method==='POST'){f.calls.push('attempt');throw Error('timeout')}
    const data=url.endsWith('/latest')?{tag_name:'v1.106.7',draft:false,prerelease:false}:
      url.endsWith('.yml')?{state:'active'}:url.endsWith('tailscaled-reborn')?{default_branch:'main'}:
      url.endsWith('json')?{engine:{Version:'1.104.7'}}:url.includes('matching-refs')?[]:
      url.includes('artifacts')?{artifacts:[]}:{workflow_runs:[]}
    return Response.json(data)
  }
  for(const days of [0,0,1,2,70])await daily(f.env,start+day*days,get,async()=>'dummy')
  assert.equal(f.calls.length,2)
})
test('running qualification never receives a second request',async()=>{
  const f=fixture()
  f.runs=[{status:'in_progress',created_at:new Date(start),display_title:'Qualify '+f.tag}]
  assert.deepEqual(await f.tick(),[])
  assert.match(String(await f.tick(2)),/stalled-run/)
  assert.equal(f.calls.length,0)
})

test('simultaneous cron ticks admit only one dispatch in an isolate',async()=>{
  const f=fixture()
  const reports=await Promise.all(Array.from({length:8},()=>f.tick()))
  assert.equal(f.calls.length,1)
  assert.equal(reports.filter(x=>x.includes('scheduler overlap')).length,7)
  assert.deepEqual(await f.tick(),[])
})
test('feed expiry and recovery at long intervals are independent of repository activity',async()=>{
  for (const days of [61,101,181,366]) {
    const f=fixture()
    f.env.MONITOR_FEED='enabled'
    assert.match(String(await f.tick(days)),/renew timestamp/)
    f.expiry=start+(days+30)*day
    const issues=await f.tick(days+1)
    assert.deepEqual(issues,days>300?['renew root']:[])
    assert.equal(f.calls.length,0)
    f.snapshot=2
    assert.match(String(await f.tick(days+2)),/stale-snapshot/)
    f.snapshot=1
    f.tag='v1.106.8'
    await f.tick(days+3)
    assert.equal(f.calls.length,1)
  }
})
test('failed heartbeat transport is observable even after discovery errors',async()=>{
  const original=globalThis.fetch
  try {
    globalThis.fetch=async()=>new Response(null,{status:503})
    await assert.rejects(worker.scheduled({noRetry(){}},{HEARTBEAT_ID:'a'.repeat(36)}),/heartbeat-unavailable/)
  } finally {globalThis.fetch=original}
})
test('local signing cost, disposable key, no external requests', async()=>{
  const pair=await crypto.subtle.generateKey({name:'RSASSA-PKCS1-v1_5',modulusLength:2048,publicExponent:new Uint8Array([1,0,1]),hash:'SHA-256'},true,['sign','verify'])
  const env={CLIENT_ID:'dummy',INSTALLATION_ID:'4',APP_PKCS8_BASE64:Buffer.from(await crypto.subtle.exportKey('pkcs8',pair.privateKey)).toString('base64')}
  const cpu=process.cpuUsage()
  for(let i=0;i<50;i++) await installation(env,start,async()=>Response.json({token:'mock',expires_at:new Date(start+3600000),permissions:{actions:'write',contents:'read'},repositories:[{full_name:'paras-moharle/tailscaled-reborn'}]}))
  const delta=process.cpuUsage(cpu)
  console.log('Node CPU ms per installation fixture',(delta.system+delta.user)/50000)
})

test('an uploaded artifact cannot mask failed receipt retention',async()=>{
  const f=fixture()
  await f.tick()
  f.artifacts=[{name:'engine-'+f.tag+'-r1',expired:false,workflow_run:{head_branch:'main'}}]
  assert.match(String(await f.tick(1)),/receipt missing/)
  assert.equal(f.calls.length,2)
  f.receipt=true
  assert.deepEqual(await f.tick(2),[])
})
test('KV loss uses retained failure history and respects daily backoff',async()=>{
  const f=fixture()
  await f.tick()
  const failure=id=>({id,created_at:new Date(start+(id-1)*day),status:'completed',conclusion:'failure',display_title:'Qualify '+f.tag})
  f.runs=[failure(1)]
  f.store.clear()
  assert.match(String(await f.tick(0.5)),/failed/)
  assert.equal(f.calls.length,1)
  await f.tick(1)
  f.runs.unshift(failure(2))
  f.store.clear()
  assert.match(String(await f.tick(100)),/exhausted/)
  assert.equal(f.calls.length,2)
})
test('missing KV, reservation write failure and API outage fail closed',async()=>{
  for(const method of ['get','put']){
    const f=fixture()
    f.env.STATE[method]=async()=>{throw Error('private')}
    assert.deepEqual(await f.tick(),['qualification request-error'])
    assert.equal(f.calls.length,0)
  }
  for(const code of [401,403,429,503]){
    const f=fixture()
    const issues=await daily(f.env,start,async(url,o)=>url.endsWith('engine-dispatch.yml')?
      new Response(null,{status:code}):f.send(url,o),async()=>'mock')
    assert.deepEqual(issues,['qualification http-'+code])
    assert.equal(f.calls.length,0)
  }
})
test('successful dispatch is pending until a receipt, including after upstream advances',async()=>{
  const f=fixture()
  await f.tick()
  f.runs=[{id:1,status:'completed',conclusion:'success',display_title:'Qualify '+f.tag}]
  assert.match(String(await f.tick(1)),/receipt missing/)
  f.tag='v1.106.8'
  assert.match(String(await f.tick(2)),/previous qualification receipt missing/)
})
test('v2 pin skips the current stable release and rejects unexpected branches and tags',async()=>{
  const f=fixture()
  const tick=(suffix,data)=>daily(f.env,start,(url,o)=>url.endsWith(suffix)?Response.json(data):f.send(url,o),async()=>'mock')
  assert.deepEqual(await tick('release.json',{engine:{Version:'1.106.7'}}),[])
  assert.match(String(await tick('/tailscaled-reborn',{default_branch:'other'})),/unexpected-default/)
  for (const tag of ['v1.107.0','v1.108.0-beta','v1.108.0\nref=other']) {
    f.tag=tag
    assert.match(String(await f.tick()),/invalid-release/)
  }
  assert.equal(f.calls.length,0)
})
test('disabled native schedule has no bearing on dispatch-only qualification',async()=>{
  const f=fixture()
  await daily(f.env,start,(url,o)=>{
    assert.ok(!url.includes('watch-upstream'))
    return f.send(url,o)
  },async()=>'mock')
  assert.equal(f.calls.length,1)
})

test('expired token, missing credentials and wrong permissions never authorize dispatch',async()=>{
  const pair=await crypto.subtle.generateKey({name:'RSASSA-PKCS1-v1_5',modulusLength:2048,publicExponent:new Uint8Array([1,0,1]),hash:'SHA-256'},true,['sign','verify'])
  const f=fixture()
  Object.assign(f.env,{CLIENT_ID:'dummy',INSTALLATION_ID:'4',APP_PKCS8_BASE64:Buffer.from(await crypto.subtle.exportKey('pkcs8',pair.privateKey)).toString('base64')})
  const auth={token:'mock',expires_at:new Date(start+3600000),permissions:{actions:'write',contents:'read'},repositories:[{full_name:'paras-moharle/tailscaled-reborn'}]}
  for(const change of [{expires_at:new Date(start-1)},{token:''},{permissions:{actions:'read',contents:'read'}}]){
    await assert.rejects(installation(f.env,start,async()=>Response.json({...auth,...change})),/installation-scope/)
  }
  const original=globalThis.fetch
  const beats=[]
  try {
    globalThis.fetch=async(url,options)=>{
      if(url.startsWith('https://hc-ping.com/')){
        beats.push([url,options.body])
        return new Response('OK')
      }
      if(url.endsWith('/access_tokens'))return Response.json({...auth,expires_at:new Date(Date.now()+3600000)})
      return f.send(url,options)
    }
    const event={noRetry(){}}
    f.tag='v1.104.7'
    await assert.rejects(worker.scheduled(event,f.env),/heartbeat-config/)
    f.env.HEARTBEAT_ID='b'.repeat(36)
    await worker.scheduled(event,f.env)
    assert.deepEqual(beats,[['https://hc-ping.com/'+f.env.HEARTBEAT_ID,'healthy']])
  } finally {globalThis.fetch=original}
})

test('failed build and rejected patch remain failures after a successful dispatch',async()=>{
  for(const reason of ['patch rejected','compiler error']){
    const f=fixture()
    await f.tick()
    f.runs=[{id:1,status:'completed',conclusion:'failure',display_title:'Qualify '+f.tag,reason}]
    assert.match(String(await f.tick(0.5)),/qualification failed/)
    assert.equal(f.calls.length,1)
    assert.match(String(await f.tick(1)),/qualification failed/)
    assert.equal(f.calls.length,2)
  }
})

test('higher receipt supersedes failed r1 and expiry never redispatches',async()=>{
  const f=fixture()
  f.runs=[{id:1,status:'completed',conclusion:'failure',display_title:'Qualify '+f.tag}]
  f.receipt=true
  f.revision=12
  assert.deepEqual(await f.tick(),[])
  f.expired=true
  assert.match(String(await f.tick(1)),/artifact expired/)
  f.expired=false
  f.digest='e'.repeat(64)
  assert.match(String(await f.tick(2)),/artifact-mismatch/)
  assert.equal(f.calls.length,0)
})
test('advanced manifest or promoted floor resolves previous reservation',async()=>{
  for(const promoted of [false,true]){
    const f=fixture()
    await f.tick()
    if(promoted) f.env.MONITOR_FEED='enabled'
    else f.pin='1.106.7'
    assert.deepEqual(await f.tick(1),[])
    assert.equal(f.calls.length,1)
  }
})

test('accepted dispatch, ambiguous POST and pending promotion have distinct reports',async()=>{
  const f=fixture()
  const notes=[]
  const tick=(send=f.send)=>daily(f.env,start,send,async()=>'mock',notes)
  assert.deepEqual(await tick(),[])
  assert.match(notes.pop(),/accepted awaiting qualification/)
  assert.deepEqual(await tick(),[])
  assert.match(notes.pop(),/pending qualification/)
  f.receipt=true
  assert.deepEqual(await tick(),[])
  assert.match(notes.pop(),/host qualified r1 awaiting promotion/)
  f.receipt=false
  f.store.clear()
  assert.match(String(await tick((url,o)=>o.method==='POST'?new Response(null,{status:503}):f.send(url,o))),/dispatch failed/)
})
