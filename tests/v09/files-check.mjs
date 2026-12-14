// Extension to the isolated chat suite. Never contacts the live IM or object storage.
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { PORTS, ok, student, testUser, call, open, send, cid, imNum } from './lib.mjs'

const { a, b, gateway: gw } = PORTS
const { token } = await testUser(100013, 'file-test')
const seller = await student(3, 'file-test')
const other = await testUser(100012, 'file-test')
const conv = (await open(gw, token, 101)).data.id
const bytes = Buffer.from('a'.repeat(1048575) + '跨片文本')
const sha256 = createHash('sha256').update(bytes).digest('hex')
const root = '/api/v1/im/files'
const init = await call(gw, root, { token, body: { conversationId: conv, name: '课件.txt', size: bytes.length, sha256 } })
assert.equal(init.status, 200)
const { uploadId, partSize } = init.data
assert.match(uploadId,/^[a-f0-9-]{36}$/)
assert.equal(partSize, 1048576)
const path = root + '/' + uploadId
assert.equal((await call(a,path,{ token: seller.token })).status,404)
for (const index of [1,1,0]) {
  const res = await fetch((index ? b : gw) + path + '/parts/' + index, {
    method: 'PUT', body: bytes.subarray(index * partSize,(index+1)*partSize),
    headers: { Authorization: 'Bearer ' + token, 'X-StarHub-Client':'web','Content-Type':'application/octet-stream' },
    signal: AbortSignal.timeout(15000),
  })
  assert.equal(res.status,200)
  await res.json()
}
assert.deepEqual((await call(a,path,{ token })).data.parts, [0,1])
assert.equal((await call(gw,path+'/complete',{token,body:{}})).data.state,'READY')
assert.equal((await call(gw,path+'/download',{token:seller.token})).status,404)
const key = cid()
const msg = await send(gw,token,conv,key,'FILE',{ uploadId })
assert.equal(msg.data.message.file.sha256,sha256)
assert.equal((await send(b,token,conv,key,'FILE',{uploadId})).data.replayed,true)
assert.equal((await call(gw,path+'/download',{token:other.token})).status,404)
const full = await fetch(gw + path + '/download', {
  headers: { Authorization:'Bearer ' + seller.token },
  signal: AbortSignal.timeout(15000),
})
assert.equal(full.status,200)
assert.equal(Number(full.headers.get('content-length')),bytes.length)
assert.equal(createHash('sha256').update(Buffer.from(await full.arrayBuffer())).digest('hex'),sha256)
const downloaded = await fetch(gw + path + '/download', {
  headers: { Authorization:'Bearer ' + seller.token,Range:'bytes=1048575-' },
  signal: AbortSignal.timeout(15000),
})
assert.equal(downloaded.status,206)
assert.equal(await downloaded.text(),'跨片文本')
assert.equal(imNum("SELECT COUNT(*) FROM message WHERE type='FILE' AND client_msg_id='" + key + "'"),1)
ok('private attachment: 1 MiB + UTF-8 tail, resume across nodes, immutable binding, replay, member-only Range GET')
