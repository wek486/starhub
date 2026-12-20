import assert from 'node:assert/strict'

const core='http://127.0.0.1:'+process.env.DELIVERY_CORE_PORT+'/api/v1'
async function call(path,body,token,status=200) {
  const headers={'Content-Type':'application/json','X-StarHub-Client':'web'}
  if (token) headers.Authorization='Bearer '+token
  const response=await fetch(core+path,{method:body?'POST':'GET',headers,body:body ? JSON.stringify(body) : undefined})
  const payload=await response.json()
  assert.equal(response.status,status,path+' '+payload.message)
  if (payload.data?.grant) assert.match(response.headers.get('set-cookie')||'',/sh_refresh=/)
  assert.ok(!JSON.stringify(payload).includes('session_key'))
  return payload.data
}
const wx='/auth/wechat',binding='/me/wechat'
await call(wx,{openid:'forged'},null,401)
assert.equal((await call(wx,{code:'a-1'})).needsRegistration,true)
await call(wx,{code:'a-1',registrationCampus:1},null,401)
await call(wx,{code:'a-2',registrationCampus:99999},null,400)
const created=await Promise.all([3,4,5].map(n=>call(wx,{code:'a-'+n,registrationCampus:1})))
const user=created[0].grant.user
for (const r of created) assert.equal(r.grant.user.id,user.id)
const {grant}=await call(wx,{code:'a-6',registrationCampus:2})
assert.equal(grant.user.id,user.id)
assert.equal(grant.user.campusId,1)
assert.equal((await call(binding,null,grant.accessToken)).bound,true)
await call(binding,{code:'b-1'},null,401)
const old=await call('/auth/login',{username:'student1',password:process.env.STARHUB_STUDENT1,campusId:1})
assert.equal((await call(binding,null,old.accessToken)).bound,false)
await call(binding,{code:'b-2',password:'no'},old.accessToken,403)
const bind=(code,status)=>call(binding,{code,password:process.env.STARHUB_STUDENT1},old.accessToken,status)
await bind('a-7',409)
await bind('b-3',200)
await bind('b-4',200)
await bind('c-1',409)
assert.equal((await call(wx,{code:'b-5'})).grant.user.id,old.user.id)
const ticket=await call('/auth/qr',{device:'Windows desktop'})
const {code,secret}=ticket
const scan=await call('/auth/qr/scan',{code},grant.accessToken)
assert.equal(scan.device,'Windows desktop')
assert.ok(Date.parse(scan.expiresAt)>Date.now())
assert.equal((await call('/auth/qr/poll',{code,secret})).state,'SCANNED')
await call('/auth/qr/confirm',{code,approve:true},grant.accessToken)
const desktop=await call('/auth/qr/poll',{code,secret})
assert.equal(desktop.grant.user.id,user.id)
assert.notEqual(desktop.grant.accessToken,grant.accessToken)
await call('/auth/qr/poll',{code,secret},null,410)
console.log('PASS: WeChat registration, replay, conflicts, existing account binding, QR redemption')
