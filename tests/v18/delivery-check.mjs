import assert from 'node:assert/strict'
import { setTimeout as wait } from 'node:timers/promises'
import { randomUUID } from 'node:crypto'

const env=process.env
const core='http://127.0.0.1:'+env.DELIVERY_CORE_PORT
const marketing='http://127.0.0.1:'+env.DELIVERY_MKT_PORT
async function call(path,token,body,expected=200) {
  const url=(path.startsWith('/im/')?'http://127.0.0.1:'+env.DELIVERY_IM_PORT:path.startsWith('/marketing/')?marketing:core)+'/api/v1'+path
  const response=await fetch(url,{method:body?'POST':'GET',headers:{
    'X-StarHub-Client':'web','Content-Type':'application/json','Idempotency-Key':randomUUID(),
    ...(token?{Authorization:'Bearer '+token}:{})
  },body:body?JSON.stringify(body):undefined})
  const result=await response.json()
  assert.equal(response.status,expected,path+' '+result.message)
  return result.data
}
async function login(username,password) {
  return (await call('/auth/login',null,{username,password,campusId:1,device:'delivery-test'})).accessToken
}
const buyer=await login('student1',env.STARHUB_STUDENT1)
const shop=await login('student3',env.STARHUB_STUDENT3)
const runner=await login('delivery4',env.STARHUB_STUDENT1)
const base='/marketing/dining'
const id=await call(base+'/orders',buyer,{shop:1,items:{1:1},destination:'东门外测试点',expected:1200})
const order=base+'/orders/'+id+'/'
const mock=env.STARHUB_PAYMENT_MOCK==='true'
async function waitPayment(orderId,state) {
  for (let i=0;i<80;i++) {
    const o=(await call(base,buyer)).orders.find(row=>row.id===orderId)
    if (o?.paymentState===state) return
    await wait(250)
  }
  assert.fail('Timed out waiting for '+state)
}
async function pay(orderId) {
  const path=base+'/orders/'+orderId+'/'
  await waitPayment(orderId,'UNPAID')
  await call(path+'accept',shop,{},409)
  await call(path+'mock-pay',buyer,{total:1})
  await call(path+'mock-pay',buyer,{})
  await waitPayment(orderId,'PAID')
}
if (mock) {
  await pay(id)
  const extra=await call(base+'/orders',buyer,{shop:1,items:{1:1},destination:'',expected:1200})
  await pay(extra)
  await call(base+'/orders/'+extra+'/cancel',shop,{})
  await waitPayment(extra,'REFUNDED')
}
const storeChat='/im/orders/'+id
const storeRoom=(await call(storeChat,buyer)).room
const msg={room:storeRoom,clientId:randomUUID(),text:'请少辣'}
await call(storeChat,buyer,msg)
await call(storeChat,buyer,msg)
assert.equal((await call(storeChat,shop)).messages.length,1)
await call(storeChat,runner,undefined,403)
await call(order+'accept',shop,{})
await call(order+'ready?rewardCent=300',shop,{})
await call(order+'ready?rewardCent=300',shop,{},409)
async function until(predicate) {
  for(let i=0;i<35;i++){
    const o=(await call(base,buyer)).orders.find(x=>x.id===id)
    if(predicate(o)) return o
    await wait(1000)
  }
  throw Error('delivery sync timeout')
}
const dispatched=await until(o=>o.errandId)
const path='/errands/'+dispatched.errandId
const hall=(await call('/errands',runner)).filter(e=>e.dining)
assert.equal(hall.length,1)
assert.equal(hall[0].rewardCent,300)
assert.ok(!JSON.stringify(hall).includes('东门外测试点'))
await call(path+'/cancel',buyer,{},409)
await call(order+'confirm',buyer,{},409)
const grabbed=await call(path+'/grab',runner,{epoch:0})
const group='/im/orders/'+dispatched.errandId
const firstRoom=(await call(group,runner)).room
await call(group,shop,{room:firstRoom,clientId:randomUUID(),text:'已备好'})
assert.equal((await call(group,buyer)).messages[0].role,'SHOP')
const oldCode=await call(order+'pickup-code',shop)
await call(order+'pickup-code',buyer,undefined,403)
assert.ok(grabbed.note.includes('东门外测试点'))
const fix={latitude:31.2,longitude:121.4,epoch:grabbed.epoch}
await call(path+'/location',runner,fix,409)
await call(path+'/release',runner,{epoch:grabbed.epoch})
await call(group,runner,undefined,403)
const again=await call(path+'/grab',runner,{epoch:(await call(path,runner)).epoch})
const command={epoch:again.epoch}
const current=await call(group,runner)
assert.notEqual(current.room,firstRoom)
assert.equal(current.messages.length,0)
await call(group,runner,{room:firstRoom,clientId:randomUUID(),text:'old'},409)
await call(path+'/pickup',runner,command,400)
const pickup=await call(order+'pickup-code',shop)
if (pickup!==oldCode) await call(path+'/pickup',runner,{...command,code:oldCode},400)
await call(path+'/pickup',runner,{...command,code:pickup})
await call(order+'pickup-code',shop,undefined,403)
await call(path+'/location',runner,fix,409)
await call(path+'/location',runner,{...fix,...command})
assert.equal((await call(path+'/location',buyer)).latitude,31.2)
await call(path+'/location',shop,undefined,404)
await call(path+'/location',runner,undefined,409)
await call(path+'/location',runner,command)
assert.equal(await call(path+'/location',buyer),null)
await call(path+'/location',runner,{...fix,...command})
await call(path+'/receipt-code',runner,undefined,404)
const receipt=await call(path+'/receipt-code',buyer)
await call(path+'/deliver',runner,command,400)
await call(path+'/deliver',runner,{...command,code:receipt})
await call(path+'/location',buyer,undefined,409)
await until(o=>o.deliveryState==='DELIVERED')
await call(path+'/confirm',buyer,command)
await until(o=>o.state==='DONE')
assert.equal((await call(base,buyer)).items[0].sold,1)
await call(order+'reviews',buyer,{item:1,stars:5,comment:'好评'})
await call(group,runner,undefined,403)
const rating={stars:4,comment:'按时送达'}
await call(order+'runner-review',shop,rating,409)
await call(order+'runner-review',buyer,rating)
await call(order+'runner-review',buyer,rating,409)
assert.equal((await call(base+'/runner-reviews',runner)).average,4)
const income=base+'/income'
assert.equal((await call(income,runner)).outstanding,300)
await call(base+'/earnings/'+id+'/paid',shop,{})
await call(base+'/earnings/'+id+'/received',buyer,{},409)
await call(base+'/earnings/'+id+'/received',runner,{})
assert.equal((await call(income,runner)).received,300)
assert.equal((await call(income+'?filter=OPEN&page=1',runner)).matches,0)
assert.equal((await call(income+'?filter=RECEIVED&page=1',runner)).matches,1)
await call(base+'/report?shop=1&days=7',buyer,undefined,403)
await call(base+'/items/1/options?shop=1',shop,[
  {kind:'SIZE',label:'标准',extra:0},{kind:'SIZE',label:'加大',extra:300},{kind:'TASTE',label:'微辣',extra:0}
])
const opts=(await call(base,buyer)).items[0].options
const choices={1:[{size:opts[1].id,taste:opts[2].id,qty:1}]}
await call(base+'/orders',buyer,{shop:1,items:{1:1},choices,destination:'',expected:1200},409)
const self=await call(base+'/orders',buyer,{shop:1,items:{1:1},choices,destination:'',expected:1500})
const selfPath=base+'/orders/'+self+'/'
if (mock) await pay(self)
await call(selfPath+'accept',shop,{})
await call(selfPath+'ready',shop,{})
await call(selfPath+'confirm',buyer,{},409)
await call(selfPath+'verify',shop,{code:'no'},400)
const code=await call(selfPath+'pickup-code',buyer)
await call(selfPath+'verify',shop,{code})
await call(selfPath+'verify',shop,{code},409)
const refund=base+'/refunds/'+self
await call(refund,buyer,{action:'apply',amount:500,note:'缺少配菜'})
assert.equal((await call(base+'/refunds?shop=1&filter=MINE',shop))[0].id,self)
await call(base+'/refunds?shop=1',buyer,undefined,403)
await call(refund,shop,{action:'approve'})
if (mock) {
  await waitPayment(self,'PARTIALLY_REFUNDED')
  assert.equal((await call(refund,buyer)).state,'REFUNDED')
  const url=marketing+'/internal/marketing/payments'
  const headers={'X-Internal-Key':env.STARHUB_INTERNAL_KEY,'X-Operator-Id':'1'}
  const list=url+'?days=7&page=1&tab=refund'
  assert.ok([401,403].includes((await fetch(list)).status))
  const page=(await (await fetch(list,{headers})).json()).data
  assert.equal(page.total,2)
  assert.equal(page.stats.paid,3900)
  assert.equal(page.stats.refunded,1700)
  assert.equal(page.stats.problems,0)
  const check=(await (await fetch(url+'/'+self+'/query',{method:'POST',headers})).json()).data
  assert.equal(check.verdict,'MATCH')
  assert.equal(check.ledger.refunded,500)
  assert.equal(check.ledger.total,1500)
  assert.ok(check.local.checkedAt)
  console.log('PASS: payment admin totals, internal authorization and live ledger lookup')
} else {
  await call(refund,shop,{action:'pay'})
  await call(refund,buyer,{action:'dispute',note:'核对退款进度'})
  await call(refund,shop,{action:'pay'},409)
  await call(refund,shop,{action:'recheck',note:'已核对原退款记录'})
  await call(refund,buyer,{action:'receive'})
  await call(refund,buyer,{action:'receive'},409)
  assert.equal((await call(refund,buyer)).history.length,6)
}
const report=await call(base+'/report?shop=1&days=7',shop)
assert.equal(report.total,2700)
assert.equal(report.refunds,500)
assert.equal(report.rewards,300)
assert.equal(report.popular[0].gross,2700)
console.log('PASS: dispatch, location, chat, handoff, reviews, options, pricing, income, after-sales, business report')
