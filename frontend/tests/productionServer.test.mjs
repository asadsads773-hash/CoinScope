import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import { once } from 'node:events'
import { mkdtemp, mkdir, writeFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { gunzipSync } from 'node:zlib'
import { createProductionServer } from '../server.mjs'

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(),'coinscope-production-'))
  await mkdir(join(root,'assets'))
  await writeFile(join(root,'index.html'),'<html>production app</html>')
  await writeFile(join(root,'assets','app-abcdefgh.js'),'console.log("app");'.repeat(200))
  const received=[], apiSockets=new Set()
  const api=http.createServer((req,res)=>{let body='';req.on('data',x=>body+=x);req.on('end',()=>{
    received.push({url:req.url,headers:req.headers,body});res.writeHead(200,{'Content-Type':'application/json','Set-Cookie':'COINSCOPE_SESSION=test; HttpOnly','Cache-Control':'no-store'});res.end(JSON.stringify({ok:true}))
  })}).listen(0,'127.0.0.1');await once(api,'listening')
  api.on('connection',socket=>{apiSockets.add(socket);socket.on('close',()=>apiSockets.delete(socket))})
  const target=`http://127.0.0.1:${api.address().port}`
  const app=createProductionServer({root,apiTarget:target,researchTarget:target,wsTarget:target.replace('http:','ws:')})
  app.server.listen(0,'127.0.0.1');await once(app.server,'listening')
  t.after(async()=>{app.shutdown();for(const socket of apiSockets)socket.destroy();await new Promise(r=>api.close(r));await rm(root,{recursive:true,force:true})})
  const base=`http://127.0.0.1:${app.server.address().port}`
  return {app,api,base,received,root}
}

test('production assets use gzip, correct HEAD length, ETag and immutable caching; HTML stays revalidated', async t=>{
  const {base}=await fixture(t)
  const raw=await new Promise((resolve,reject)=>http.get(base+'/assets/app-abcdefgh.js',{headers:{'accept-encoding':'gzip;q=0.5'}},res=>{const chunks=[];res.on('data',x=>chunks.push(x));res.on('end',()=>resolve({headers:res.headers,data:Buffer.concat(chunks)}))}).on('error',reject))
  assert.equal(raw.headers['content-encoding'],'gzip')
  assert.equal(raw.headers['x-frame-options'],'DENY')
  assert.equal(raw.headers['referrer-policy'],'strict-origin-when-cross-origin')
  assert.equal(raw.headers['permissions-policy'],'camera=(), microphone=(), geolocation=()')
  assert.equal(gunzipSync(raw.data).toString(),'console.log("app");'.repeat(200))
  assert.match(raw.headers['cache-control'],/immutable/)
  assert.equal((await fetch(base+'/assets/app-abcdefgh.js',{headers:{'if-none-match':raw.headers.etag}})).status,304)
  const head=await fetch(base+'/assets/app-abcdefgh.js',{method:'HEAD',headers:{'accept-encoding':'identity'}})
  assert.equal(await head.text(),'');assert.equal(Number(head.headers.get('content-length')),3800)
  assert.equal((await fetch(base+'/')).headers.get('cache-control'),'no-cache')
  const login = await fetch(base+'/login')
  assert.match(login.headers.get('strict-transport-security'), /max-age=31536000/)
  assert.match(login.headers.get('content-security-policy'), /script-src 'self'/)
  assert.equal(login.headers.get('x-content-type-options'), 'nosniff')
  const staleChunk = await fetch(base+'/assets/old-chunk.js')
  assert.equal(staleChunk.status, 404)
  assert.equal(staleChunk.headers.get('cache-control'), 'no-store')
})
test('SPA routes work and source/private/missing asset requests cannot read files',async t=>{
  const {base}=await fixture(t)
  assert.match(await(await fetch(base+'/quant-strategies')).text(),/production app/)
  for(const path of ['/.env','/%2eenv','/assets/missing.js','/src/main.js'])assert.equal((await fetch(base+path)).status,404)
  assert.equal((await fetch(base+'/',{method:'POST'})).status,405)
})
test('a running frontend revalidates the SPA shell after a build is replaced', async t => {
  const {base, root} = await fixture(t)
  const original = await fetch(base + '/quant-strategies')
  const etag = original.headers.get('etag')
  await original.text()
  assert.equal((await fetch(base + '/', {headers: {'if-none-match': etag}})).status, 304)

  await writeFile(join(root, 'index.html'), '<html>updated production app</html>')
  const current = await fetch(base + '/quant-strategies', {headers: {'if-none-match': etag}})
  assert.equal(current.status, 200)
  assert.notEqual(current.headers.get('etag'), etag)
  assert.match(await current.text(), /updated production app/)
})
test('API proxy preserves authentication and CSRF, forwards each write once, and never serves the SPA for API routes',async t=>{
  const {base,received}=await fixture(t)
  const result=await fetch(base+'/api/auth/login',{method:'POST',headers:{cookie:'COINSCOPE_SESSION=fixture','x-csrf-token':'fixture-token','content-type':'application/json'},body:'{"fixture":true}'})
  assert.equal((await result.json()).ok,true);assert.match(result.headers.get('set-cookie'),/HttpOnly/)
  assert.equal(result.headers.get('cache-control'),'no-store')
  assert.equal(received.length,1);assert.equal(received[0].body,'{"fixture":true}')
  assert.equal(received[0].headers.cookie,'COINSCOPE_SESSION=fixture');assert.equal(received[0].headers['x-csrf-token'],'fixture-token')
})

test('public ingress replaces spoofed forwarding headers with the socket client address',async t=>{
  const {base,received}=await fixture(t)
  await fetch(base+'/api/auth/session',{headers:{
    forwarded:'for=203.0.113.10;proto=https;host=untrusted.invalid',
    'x-forwarded-for':'203.0.113.11, 203.0.113.12',
    'x-forwarded-proto':'https','x-forwarded-host':'untrusted.invalid',
    'x-forwarded-port':'443','x-real-ip':'203.0.113.13',
  }})
  const headers=received[0].headers
  assert.equal(headers['x-forwarded-for'],'127.0.0.1')
  for(const key of ['forwarded','x-forwarded-proto','x-forwarded-host','x-forwarded-port','x-real-ip'])assert.equal(headers[key],undefined)
})
test('public WS upgrades relay data and strip website credentials',async t=>{
  const {base,api}=await fixture(t)
  const peers=[];t.after(()=>peers.forEach(s=>s.destroy()))
  let forwarded
  api.on('upgrade',(req,socket)=>{forwarded=req.headers;peers.push(socket);socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n');socket.write('fixture-data')})
  const data=await new Promise((resolve,reject)=>{
    const req=http.request(base+'/okx-ws/ws/v5/public',{headers:{connection:'Upgrade',upgrade:'websocket',cookie:'SITE_SECRET=fixture','authorization':'Bearer fixture','x-csrf-token':'fixture'}})
    req.on('upgrade',(_,socket,head)=>{peers.push(socket);if(head.length)resolve(head.toString());else socket.once('data',x=>resolve(x.toString()))})
    req.on('error',reject);req.end()
  })
  assert.equal(data,'fixture-data');assert.equal(forwarded.cookie,undefined);assert.equal(forwarded.authorization,undefined);assert.equal(forwarded['x-csrf-token'],undefined)
})

test('shutdown drains an in-flight API write without replaying it', async t => {
  const {api, app, base, received} = await fixture(t)
  const arrived = once(api, 'request')
  const request = http.request(base + '/api/example', {method: 'POST'})
  const completed = once(request, 'response')
  request.write('first')
  await arrived
  app.shutdown(2000)
  assert.equal(app.server.listening, false)
  request.end('-last')
  const [response] = await completed
  response.resume()
  await once(response, 'end')
  assert.equal(response.statusCode, 200)
  assert.deepEqual(received.map(entry => entry.body), ['first-last'])
})
