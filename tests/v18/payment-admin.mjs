import assert from 'node:assert/strict'
import { chromium } from '../../apps/web/node_modules/playwright/index.mjs'
import { preview } from '../../apps/admin-web/node_modules/vite/dist/node/index.js'
import { resolve } from 'node:path'

const api='http://127.0.0.1:'+process.env.PAY_TEST_ADMIN_PORT
async function login(username,password) {
  const res=await fetch(api+'/login',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify({username,password})})
  const data=await res.json()
  assert.ok(data.token,data.msg)
  return {Authorization:'Bearer '+data.token}
}
const admin=await login('admin',process.env.STARHUB_ADMIN_INIT)
const observer=await login('observer',process.env.STARHUB_OBSERVER_INIT)
const path=api+'/starhub/payment'
const pageData=await (await fetch(path,{headers:admin})).json()
assert.equal(pageData.data?.total,3,pageData.msg || pageData.message)
const id=pageData.data.rows.find(r=>r.state==='PARTIALLY_REFUNDED').id
for (const url of [path,path+'/'+id+'/query']) {
  const res=await fetch(url,{headers:observer,method:url===path?'GET':'POST'})
  assert.equal((await res.json()).code,403)
}
const server=await preview({configFile:false,root:resolve('apps/admin-web'),preview:{host:'127.0.0.1',port:0,
  proxy:{'/admin-api':{target:api,rewrite:s=>s.slice(10)}}}})
let browser
try {
  browser=await chromium.launch({channel:process.platform==='win32'?'msedge':undefined})
  const page=await browser.newPage({viewport:{width:1440,height:900}})
  page.on('pageerror',e=>console.warn(e.message))
  page.setDefaultTimeout(12000)
  page.on('response',r=>{ if (r.status()>=400) console.warn('HTTP',r.status(),new URL(r.url()).pathname) })
  await page.addInitScript(token=>sessionStorage.setItem('StarHub-Admin-Token',token),admin.Authorization.slice(7))
  await page.goto('http://127.0.0.1:'+server.httpServer.address().port+'/starhub/payment')
  await page.locator('.payments').getByText('¥22.00',{exact:true}).waitFor()
  await page.waitForTimeout(500)
  await page.screenshot({path:'.local/payment-center.png'})
  await page.getByRole('tab',{name:/退款记录/}).click()
  await page.getByText('缺少配菜').waitFor()
  await page.getByRole('row').filter({hasText:'缺少配菜'}).getByText('主动查单').click()
  await page.getByText('双方记录一致').waitFor()
  await page.waitForTimeout(400)
  await page.screenshot({path:'.local/payment-lookup.png'})
  await page.keyboard.press('Escape')
  await page.getByRole('tab',{name:/异常订单/}).click()
  await page.getByText('当前筛选范围内没有异常订单').waitFor()
  await page.getByRole('tab',{name:/支付流水/}).click()
  await page.getByPlaceholder('订单号或尾号、门店、顾客 ID').fill(id.slice(-10))
  await page.getByRole('button',{name:'查询',exact:true}).click()
  await page.getByText('¥10.00',{exact:true}).waitFor()
  await page.setViewportSize({width:780,height:850})
  await page.waitForTimeout(400)
  await page.locator('.compact').getByText('主动查单').waitFor()
  await page.screenshot({path:'.local/payment-narrow.png'})
  console.log('PASS: RuoYi permissions, payment filters, refunds, active lookup, anomaly tab')
} catch (error) {
  await browser?.contexts()[0]?.pages()[0]?.screenshot({path:'.local/payment-failure.png'})
  throw error
} finally {
  await browser?.close()
  server.httpServer.close()
}
