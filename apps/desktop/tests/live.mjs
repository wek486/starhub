// Run only from the isolated test-v09 harness (infra/test-v09.ps1 -DesktopTest). Drives the debug
// build through WebView2 -> Rust: login, DPAPI session, WebSocket push, read state, files, SQLite
// cache across a restart, an offline start and catch-up after reconnect, and account isolation.
// The app talks to the test gateway (8084) through a local TCP relay on 18084, so "offline" is the
// relay closing; its data lives in %LOCALAPPDATA%\com.starhub.chat\18084 and is removed afterwards.
import {createRequire} from 'node:module'
import {spawn} from 'node:child_process'
import {once} from 'node:events'
import {resolve,join} from 'node:path'
import {randomUUID,createHash} from 'node:crypto'
import {mkdirSync,writeFileSync,readFileSync,rmSync,existsSync} from 'node:fs'
import net from 'node:net'
import {setTimeout as sleep} from 'node:timers/promises'
import assert from 'node:assert/strict'
import {student,text,read,view,waitFor,ok,PRIVATE} from '../../../tests/v09/lib.mjs'
const {chromium}=createRequire(new URL('../../web/package.json',import.meta.url))('playwright')
const GATEWAY=process.env.STARHUB_GATEWAY_URL
if(GATEWAY!=='http://127.0.0.1:8084'||!process.env.STARHUB_STUDENT1)throw Error('isolated environment required')
const RELAY=18084
const dataDir=join(process.env.LOCALAPPDATA,'com.starhub.chat',String(RELAY))
const work=resolve('.local','desktop-live-'+randomUUID().slice(0,8))
rmSync(dataDir,{recursive:true,force:true})
mkdirSync(join(work,'saved'),{recursive:true})

// ---- relay: up() / down() simulate the network coming and going ----
let relay,sockets=new Set()
function up(){
 relay=net.createServer((c)=>{
  const g=net.connect(8084,'127.0.0.1')
  sockets.add(c);sockets.add(g)
  c.pipe(g);g.pipe(c)
  const end=()=>{c.destroy();g.destroy();sockets.delete(c);sockets.delete(g)}
  c.on('error',end);g.on('error',end);c.on('close',end);g.on('close',end)
 })
 return new Promise((r,j)=>relay.once('error',j).listen(RELAY,'127.0.0.1',r))
}
async function down(){
 if(!relay)return
 const closed=new Promise((r)=>relay.close(r))
 for(const s of sockets)s.destroy()
 sockets.clear();await closed;relay=null
}

const {createServer}=await import('vite')
const vite=await createServer({root:resolve('apps/desktop'),logLevel:'error',server:{host:'localhost',port:1420,strictPort:true}})
await vite.listen()
const cdp=30000+Math.floor(Math.random()*15000)
const env={...process.env,STARHUB_DESKTOP_PORT:String(RELAY),STARHUB_DESKTOP_TEST_DIR:work,WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS:'--remote-debugging-port='+cdp}
for(const k of Object.keys(env))if(/PASSWORD|SECRET|KEY|STUDENT|TOKEN/.test(k))delete env[k]
let child,browser,page
async function boot(){
 child=spawn(resolve('apps/desktop/src-tauri/target/debug/starhub-desktop.exe'),[],{env,windowsHide:true,stdio:'ignore'})
 await waitFor(async()=>{try{return (await fetch('http://127.0.0.1:'+cdp+'/json/version')).ok}catch{return false}},'webview startup',60000,200)
 browser=await chromium.connectOverCDP('http://127.0.0.1:'+cdp)
 const ctx=browser.contexts()[0]
 page=ctx.pages()[0]||await ctx.waitForEvent('page')
 await page.waitForFunction(()=>window.__TAURI_INTERNALS__?.invoke!==undefined)
 return (cmd,params={})=>page.evaluate(([c,a])=>window.__TAURI_INTERNALS__.invoke(c,a),[cmd,params])
}
async function stop(){
 if(browser){await browser.close().catch(()=>{});browser=null}
 if(child&&child.exitCode===null){const exited=once(child,'exit');child.kill();await exited}
 await sleep(800)
}
// Rust sends Channel messages to a webview callback; the test only counts them.
const channel=(name)=>page.evaluate((n)=>{window[n]=[];const I=window.__TAURI_INTERNALS__;return '__CHANNEL__:'+I.transformCallback((m)=>window[n].push(m))},name)
const bubbles=()=>page.locator('.bubble').allTextContents()
const sha=(b)=>createHash('sha256').update(b).digest('hex')

try{
 await up()
 let invoke=await boot()
 await invoke('logout')
 const user=await invoke('login',{username:'v09u100013',password:process.env.STARHUB_STUDENT1,campusId:1})
 const account=user.id
 const api=(path,body)=>invoke('api',{account,path,method:body?'POST':'GET',body:body??null})
 const sealed=readFileSync(join(dataDir,'session.bin'))
 assert.ok(!sealed.includes('sh_refresh')&&!sealed.includes('accessToken'),'session.bin must be DPAPI-sealed')
 ok('login through Rust, session sealed with Windows DPAPI')

 const c=await api('/conversations',{listingId:'108'})
 const conversationId=c.id
 const path='/conversations/'+conversationId+'/messages'
 const body={type:'TEXT',clientMsgId:randomUUID(),body:PRIVATE+' desktop-'+randomUUID()}
 const one=await api(path,body)
 const duplicate=await api(path,body)
 assert.equal(one.message.seq,duplicate.message.seq)
 ok('send through Rust, clientMsgId replay keeps one message')

 // WebSocket push: Rust holds the socket and emits im-changed for the webview.
 await page.evaluate(()=>{window.__changed=0;const I=window.__TAURI_INTERNALS__;return I.invoke('plugin:event|listen',{event:'im-changed',target:{kind:'Any'},handler:I.transformCallback(()=>window.__changed++)})})
 await sleep(1500)
 const s=await student(3,'desktop-test')
 await page.evaluate(()=>{window.__changed=0})
 const replyText=PRIVATE+' reply-'+randomUUID()
 const reply=await text(GATEWAY,s.token,conversationId,replyText)
 assert.ok(reply.data?.message?.seq)
 await page.waitForFunction(()=>window.__changed>0,null,{timeout:20000})
 ok('peer reply pushed over the Rust WebSocket (im-changed)')

 // Read state both ways.
 const r=await api('/conversations/'+conversationId+'/read',{readSeq:reply.data.message.seq})
 assert.equal(r.readSeq,reply.data.message.seq)
 assert.ok((await view(GATEWAY,s.token,conversationId)).data.peerReadSeq>=reply.data.message.seq)
 ok('desktop read cursor visible to the peer')

 // Files: native dialog replaced by the debug-only test directory.
 const bytes=Buffer.from(('星集 desktop file '+randomUUID()+'\n').repeat(40000))
 assert.ok(bytes.length>1048576&&bytes.length<52428800)
 writeFileSync(join(work,'pick.txt'),bytes)
 const picked=await invoke('choose_file',{account})
 assert.equal(picked.size,bytes.length)
 const uploadId=await invoke('start_upload',{account,conversationId,handle:picked.handle,onProgress:await channel('__up')})
 assert.ok((await page.evaluate(()=>window.__up.length))>0,'upload progress over Channel')
 const fileMsg=(await api(path,{type:'FILE',clientMsgId:randomUUID(),body:{uploadId}})).message
 assert.equal(fileMsg.file.sha256,sha(bytes))
 const peerGet=await fetch(GATEWAY+'/api/v1/im/files/'+fileMsg.file.id+'/download',{headers:{Authorization:'Bearer '+s.token}})
 assert.equal(sha(Buffer.from(await peerGet.arrayBuffer())),sha(bytes))
 await invoke('download',{account,fileId:fileMsg.file.id,name:fileMsg.file.name,sha256:fileMsg.file.sha256,onProgress:await channel('__down')})
 assert.equal(sha(readFileSync(join(work,'saved',fileMsg.file.name))),sha(bytes))
 ok('file: Rust chunked upload (2 parts), FILE message, peer download and Rust download verified by SHA-256')

 // UI online: restore the sealed session, open the conversation, see the reply.
 await page.reload()
 await page.locator('.conv-items button').first().click({timeout:30000})
 await waitFor(async()=>(await bubbles()).some((t)=>t.includes(replyText)),'reply in UI',30000,200)
 // The UI caches what it showed; make sure the latest page is in SQLite before the restart.
 const {items}=await api(path+'?afterSeq=0&limit=50')
 const cursor=await invoke('save_messages',{account,conversationId,items})
 assert.ok(cursor>=fileMsg.seq)
 ok('UI restored the session and rendered the conversation')

 // Offline restart: relay down, app restarted from the DPAPI session and SQLite only.
 await down()
 await stop()
 invoke=await boot()
 assert.equal((await invoke('restore')).id,account)
 await page.locator('.conv-items button').first().click({timeout:30000})
 await waitFor(async()=>(await bubbles()).some((t)=>t.includes(replyText)),'cached reply while offline',30000,200)
 await page.locator('.chat-offline').waitFor({timeout:15000})
 ok('offline start shows cached list and messages from SQLite')

 // A message arrives while offline; reconnect catches it up without user action.
 const missedText=PRIVATE+' missed-'+randomUUID()
 const missed=await text(GATEWAY,s.token,conversationId,missedText)
 assert.ok(missed.data?.message?.seq)
 await up()
 await waitFor(async()=>(await bubbles()).some((t)=>t.includes(missedText)),'catch-up after reconnect',60000,250)
 ok('reconnect fills the gap (message sent while offline appears)')

 // Peer reads my message: the receipt turns to 已读 without reload.
 const mine=await api(path,{type:'TEXT',clientMsgId:randomUUID(),body:PRIVATE+' mine-'+randomUUID()})
 await read(GATEWAY,s.token,conversationId,mine.message.seq)
 await waitFor(async()=>(await page.locator('.meta-line').allTextContents()).some((t)=>t.includes('已读')),'read receipt',45000,250)
 ok('peer read receipt shown in the desktop UI')

 // Account switch: the new user cannot reach the old user's cache, and starts empty.
 await invoke('logout')
 assert.ok(!existsSync(join(dataDir,'session.bin')),'logout removes the sealed session')
 const other=await invoke('login',{username:'student3',password:process.env.STARHUB_STUDENT3,campusId:1})
 await assert.rejects(invoke('cached_list',{account}))
 await assert.rejects(invoke('cached_messages',{account,conversationId}))
 assert.equal((await invoke('cached_messages',{account:other.id,conversationId})).items.length,0)
 await invoke('logout')
 ok('account switch: old cache rejected, new account has its own empty SQLite')
 console.log('PASS Desktop: DPAPI session, Rust HTTP+WebSocket, read state, files, SQLite cache, offline start, catch-up and account isolation')
}finally{
 await stop();await down();await vite.close()
 rmSync(work,{recursive:true,force:true})
 rmSync(dataDir,{recursive:true,force:true})
}
