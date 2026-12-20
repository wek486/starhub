import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import assert from 'node:assert/strict'

const source = readFileSync(new URL('../../apps/mobile/dist/build/mp-weixin/api.js', import.meta.url), 'utf8')
const storage = new Map()
const grant = { user: { id: '123', campusId: 1 }, accessToken: 'test-access' }
let calls = 0
const uni = {
  setStorageSync: (key, value) => storage.set(key, value),
  getStorageSync: key => storage.get(key),
  removeStorageSync: key => storage.delete(key),
  login({ provider, success }) {
    assert.equal(provider, 'weixin')
    success({ code: 'code-' + ++calls })
  },
  request({ url, header, data, success }) {
    if (url.endsWith('/auth/refresh')) {
      assert.equal(header.Cookie, 'sh_refresh=first')
      return success({ statusCode: 200, header: { 'Set-Cookie': 'sh_refresh=second; HttpOnly' }, data: { data: grant } })
    }
    assert.ok(url.endsWith('/auth/wechat'))
    assert.equal(data.code, 'code-' + calls)
    if (calls === 1) {
      assert.equal(data.registrationCampus, undefined)
      return success({ statusCode: 200, data: { data: { needsRegistration: true } } })
    }
    assert.equal(data.registrationCampus, 1)
    success({ statusCode: 200, cookies: ['sh_refresh=first; HttpOnly'], data: { data: { grant } } })
  },
}
function launch() {
  const exports = {}
  runInNewContext(source, { exports, require: () => ({ reactive: x => x, index: uni }) })
  return exports
}
const app = launch()
assert.equal(await app.loginWechat(), false)
assert.equal(storage.size, 0)
assert.equal(await app.loginWechat(1), true)
assert.equal(calls, 2)
assert.equal(app.session.profile.id, grant.user.id)
const restarted = launch()
await Promise.all([restarted.restore(), restarted.restore()])
assert.equal(restarted.session.profile.id, grant.user.id)
assert.equal(storage.get('sh_refresh'), 'second')
console.log('PASS: compiled mini program login, registration, restart and refresh rotation')
