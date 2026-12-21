// Cron only. No HTTP handler, repository checkout, release keys or installation decisions.
const repo = 'paras-moharle/tailscaled-reborn'
const api = 'https://api.github.com'
const base = '/repos/' + repo
const workflow = base + '/actions/workflows/engine-dispatch.yml'
const day = 86400000
const check = (ok, code) => { if (!ok) throw Object.assign(Error(code), {safeCode:code}) }
const encode = bytes => btoa(String.fromCharCode(...bytes)).replaceAll('+','-').replaceAll('/','_').replace(/=+$/, '')
const utf8 = text => new TextEncoder().encode(text)
const json64 = data => encode(utf8(JSON.stringify(data)))

async function request(send, url, token, body, optional = false) {
  const headers = {'User-Agent':'Reborn-discovery', 'Accept':'application/vnd.github+json'}
  if (token) headers.Authorization = 'Bearer ' + token
  if (url.startsWith(api + '/')) headers['X-GitHub-Api-Version'] = '2026-03-10'
  if (body) headers['Content-Type'] = 'application/json'
  const response = await send(url, {method:body?'POST':'GET', headers,
    body:body && JSON.stringify(body), redirect:'error', signal:AbortSignal.timeout(12000)})
  if (optional && response.status === 404) return null
  check(response.ok, 'http-' + response.status)
  return response.status === 204 ? {} : response.json()
}

export async function installation(env, now, send) {
  check(/^[1-9]\d*$/.test(env.INSTALLATION_ID) && env.CLIENT_ID, 'app-config')
  const seconds = Math.floor(now / 1000)
  const payload = json64({alg:'RS256',typ:'JWT'})+'.'+json64({iss:env.CLIENT_ID,iat:seconds-60,exp:seconds+300})
  const der = Uint8Array.from(atob(env.APP_PKCS8_BASE64.trim()), c=>c.charCodeAt(0))
  const key = await crypto.subtle.importKey('pkcs8',der,{name:'RSASSA-PKCS1-v1_5',hash:'SHA-256'},false,['sign'])
  const sig = await crypto.subtle.sign('RSASSA-PKCS1-v1_5',key,utf8(payload))
  const auth = await request(send,api+'/app/installations/'+env.INSTALLATION_ID+'/access_tokens',
    payload+'.'+encode(new Uint8Array(sig)),{repositories:['tailscaled-reborn'],permissions:{actions:'write',contents:'read'}})
  check(typeof auth.token==='string' && auth.token.length>0 &&
    Date.parse(auth.expires_at)>now+60000 && auth.permissions?.actions==='write' &&
    auth.permissions.contents==='read' && auth.repositories?.length===1 && auth.repositories[0].full_name===repo,'installation-scope')
  return auth.token
}

function version(value) {
  check(/^(0|[1-9]\d{0,5})(\.(0|[1-9]\d{0,5})){2}$/.test(value),'invalid-version')
  return value.split('.').reduce((n,v)=>n*1000000n+BigInt(v),0n)
}

// KV is eventually consistent. Coalesce overlapping ticks in one isolate.
// Independent isolates still rely on GitHub's serialized candidate admission.
const running = new Set()
export async function daily(env, now=Date.now(), send=fetch, login=installation,notes=[]) {
  if (running.has(repo)) return ['scheduler overlap']
  running.add(repo)
  try { return await discover(env,now,send,login,notes) }
  finally { running.delete(repo) }
}
async function discover(env,now,send,login,notes) {
  const issues=[]
  check(['enabled','disabled',undefined].includes(env.MONITOR_FEED),'feed-config')
  const report = async (stage, work) => {
    try { await work() } catch (e) {
      const code = e?.safeCode || 'request-error'
      issues.push(stage+' '+code)
    }
  }
  let token
  await report('credentials',async()=>{token=await login(env,now,send)})
  const gh=(path,body,optional)=>request(send,api+path,token,body,optional)
  const raw=path=>request(send,'https://raw.githubusercontent.com/'+repo+'/'+path)
  let latest, stable
  await report('upstream',async()=>{
    const r=await request(send,api+'/repos/tailscale/tailscale/releases/latest')
    check(r.draft===false && r.prerelease===false && /^v\d+\.\d*[02468]\.\d+$/.test(r.tag_name),'invalid-release')
    version(r.tag_name.slice(1))
    latest=r.tag_name
  })
  // Observe public metadata only. Cryptographic authorization stays in the controller.
  if(env.MONITOR_FEED==='enabled') await report('distribution',async()=>{
    const floor=await raw('updates/floor.json')
    const id=floor.Digest
    check(/^[a-f0-9]{64}$/.test(id),'invalid-digest')
    check(Number.isSafeInteger(floor.Bytes)&&floor.Bytes>0&&floor.Bytes<=96*1024*1024,'invalid-length')
    const root=JSON.parse(atob(floor.Root))
    const expiry=(m,days,role)=>{
      if(!(Date.parse(m.signed.expires)>now+days*day)) issues.push('renew '+role)
    }
    expiry(root,60,'root')
    for (const [role,n] of [['timestamp',floor.Timestamp],['snapshot',floor.Snapshot],['targets',floor.Targets]]) {
      check(Number.isSafeInteger(n)&&n>0,'invalid-counter')
      const m=await raw('updates/metadata/'+(role==='timestamp'?'':n+'.')+role+'.json')
      check(m.signed.version===n,'stale-metadata')
      expiry(m,7,role)
      if(role==='timestamp') check(m.signed.meta['snapshot.json'].version===floor.Snapshot,'stale-snapshot')
      if(role==='snapshot') check(m.signed.meta['targets.json'].version===floor.Targets,'stale-targets')
      if(role==='targets'){
        const file=m.signed.targets['tailscaled-arm64']
        check(file.hashes.sha256===id&&file.length===floor.Bytes,'wrong-asset')
      }
    }
    const release=await gh(base+'/releases/tags/engine-'+id)
    check(release.immutable && !release.draft && release.assets.some(a=>a.name==='tailscaled-arm64'&&
      a.state==='uploaded'&&a.digest==='sha256:'+id&&a.size===floor.Bytes),'asset-unavailable')
    stable=version(floor.Upstream)
    if(latest && stable<version(latest.slice(1))) issues.push('distribution behind upstream')
  })
  if(token && latest) await report('qualification',async()=>{
    const info=await gh(workflow)
    check(info.state==='active','workflow-disabled')
    const branch='main'
    const tag=latest.slice(1)
    check((await gh(base)).default_branch===branch,'unexpected-default-branch')
    const pin=(await raw('main/builder/release.json')).engine
    const prior=await env.STATE.get('last','json')
    const covered=candidate=>version(candidate.slice(1))<=version(pin.Version) ||
      (stable!==undefined && stable>=version(candidate.slice(1)))
    if (prior) check(Number.isSafeInteger(prior.count)&&prior.count>0&&prior.count<=2&&
      /^v[0-9]+\.[0-9]+\.[0-9]+$/.test(prior.tag)&&Number.isSafeInteger(prior.time)&&prior.time<=now,'invalid-reservation')
    const same=prior?.tag===latest
    const receipt=async candidate=>{
      if(covered(candidate)) return true
      const prefix='engine-'+candidate+'-r'
      const refs=await gh(base+'/git/matching-refs/tags/qualified/'+prefix)
      const root='refs/tags/qualified/'
      const revisions=refs.filter(r=>r.ref.startsWith(root+prefix) &&
        /^[1-9][0-9]{0,5}$/.test(r.ref.slice((root+prefix).length)))
      const rev=r=>Number(r.ref.slice((root+prefix).length))
      const ref=revisions.sort((a,b)=>rev(b)-rev(a))[0]
      if(!ref) return false
      const name=ref.ref.slice(root.length)
      check(ref.object?.type==='tag' && /^[a-f0-9]{40}$/.test(ref.object.sha),'invalid-receipt')
      const record=await gh(base+'/git/tags/'+ref.object.sha)
      const match=/^Host qualification run ([1-9][0-9]*) artifact (sha256:[a-f0-9]{64})\s*$/.exec(record.message)
      check(record.tag==='qualified/'+name && record.object?.type==='commit' &&
        /^[a-f0-9]{40}$/.test(record.object.sha) && match,'invalid-receipt')
      const upload=await gh(base+'/actions/runs/'+match[1]+'/artifacts',undefined,true)
      const files=upload?.artifacts.filter(a=>a.name===name) || []
      if(!files.length || files[0].expired){
        issues.push(files.length?'qualified artifact expired':'qualified artifact unavailable')
        return true
      }
      const file=files[0]
      check(files.length===1 && file.digest===match[2] && String(file.workflow_run?.id)===match[1] &&
        file.workflow_run.head_sha===record.object.sha && file.workflow_run.head_branch===branch,'artifact-mismatch')
      notes.push('host qualified r'+rev(ref)+' awaiting promotion')
      return true
    }
    if (prior && !same && !await receipt(prior.tag)) issues.push('previous qualification receipt missing')
    if(await receipt(latest)) return
    const name='engine-'+latest+'-r1'
    const lastRun=same ? await env.STATE.get('run','json') : null
    const history=await gh(workflow+'/runs?branch=main&event=workflow_dispatch&per_page=10')
    const runs=history.workflow_runs.filter(r=>r.display_title==='Qualify '+latest)
    if (same && lastRun?.time===prior.time && Number.isSafeInteger(lastRun.id) &&
        !runs.some(r=>r.id===lastRun.id)) {
      const exact=await gh(base+'/actions/runs/'+lastRun.id,undefined,true)
      if(exact && exact.display_title==='Qualify '+latest && exact.head_branch===branch) runs.unshift(exact)
    }
    const artifacts=await gh(base+'/actions/artifacts?per_page=5&name='+name)
    if(artifacts.artifacts.some(a=>!a.expired&&a.workflow_run?.head_branch===branch&&a.name===name)){
      issues.push('qualification receipt missing')
    }
    if(same && now-prior.time<day-60000){
      if(runs[0]?.status!=='completed') notes.push('dispatch pending qualification')
      if(runs[0]?.status==='completed') issues.push(runs[0].conclusion==='success'?'qualification receipt missing':'qualification failed')
      return
    }
    if(same && (lastRun?.time!==prior.time||!runs.some(r=>r.id===lastRun.id)))issues.push('dispatch execution missing')
    if(runs.length && runs[0].status!=='completed'){
      notes.push('qualification in progress')
      check(now-Date.parse(runs[0].created_at)<day,'stalled-run')
      return
    }
    if(runs.length) issues.push(runs[0].conclusion==='success'?'qualification receipt missing':'qualification failed')
    // KV eviction/restart cannot grant a fresh retry budget if GitHub has history.
    const count=Math.max(same?prior.count:0,runs.length)
    if(runs.length && now-Date.parse(runs[0].created_at)<day-60000) return
    check(count<2,'retry-budget-exhausted')
    check(env.MONITOR_FEED!=='enabled'||stable!==undefined,'feed-unavailable')
    // Reserve first even on ambiguous API timeouts. GitHub serializes builds.
    const entry={tag:latest,time:now,count:count+1}
    await env.STATE.put('last',JSON.stringify(entry))
    let dispatched
    try {
      dispatched=await gh(workflow+'/dispatches',{ref:branch,inputs:{tag:latest}})
      check(Number.isSafeInteger(dispatched.workflow_run_id) && dispatched.workflow_run_id>0,'missing-run-id')
    } catch {
      issues.push('dispatch failed or unconfirmed')
      return
    }
    notes.push('dispatch accepted awaiting qualification')
    await env.STATE.put('run',JSON.stringify({tag:latest,time:now,id:dispatched.workflow_run_id}))
  })
  return issues
}

export default {
  async scheduled(event,env) {
    event.noRetry()
    check(/^[0-9a-f-]{36}$/.test(env.HEARTBEAT_ID),'heartbeat-config')
    let issues
    const notes=[]
    try { issues=await daily(env,Date.now(),fetch,installation,notes) } catch { issues=['scheduler configuration failure'] }
    issues=[...new Set(issues)]
    console.log(JSON.stringify({event:'reborn-daily',issues,notes}))
    const result=await fetch('https://hc-ping.com/'+env.HEARTBEAT_ID+(issues.length?'/fail':''),
      {method:'POST',redirect:'error',body:[...issues,...notes].join('\n')||'healthy',signal:AbortSignal.timeout(10000)})
    check(result.ok,'heartbeat-unavailable')
    check(!issues.length,'operator-attention')
  }
}
