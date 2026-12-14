import { test, expect } from '@playwright/test'
import { readFileSync } from 'node:fs'

const adminApi = 'http://127.0.0.1:5174/admin-api'
const key = (user: string) =>
  readFileSync('../../.local/' + user + '.key', 'utf8').trim()
const bearer = (token: string) => ({ Authorization: 'Bearer ' + token })
test('若依角色权限及学生、后台令牌隔离', async ({ request }) => {
  const login = async (username: string) => {
    const r = await request.post(adminApi + '/login', {
      data: { username, password: key(username) },
    })
    const body = await r.json()
    expect(body.code).toBe(200)
    return bearer(body.token)
  }
  const admin = await login('admin')
  const observer = await login('observer')
  const list = async (headers: Record<string, string>) =>
    (await request.get(adminApi + '/starhub/campus', { headers })).json()
  const result = await list(admin)
  expect(result.code).toBe(200)
  expect(result.data.map((c: any) => c.name)).toEqual(['湖畔校区', '松林校区'])
  expect((await list(observer)).code).toBe(403)
  const reviewBase=adminApi+'/starhub/listings'
  expect((await (await request.get(reviewBase,{headers:observer})).json()).code).toBe(403)
  expect((await (await request.post(reviewBase+'/101/review',{headers:observer,data:{decision:'APPROVE',version:0}})).json()).code).toBe(403)
  expect((await request.get('http://127.0.0.1:8080/internal/admin/listings')).status()).toBe(404)
  const loginStudent = await request.post('/api/v1/auth/login', {
    headers: { 'X-StarHub-Client': 'web' },
    data: { username: 'student1', campusId: 1, password: key('student1') },
  })
  const student = bearer((await loginStudent.json()).data.accessToken)
  expect((await list(student)).code).toBe(401)
  expect(
    (await request.get('/api/v1/listings', { headers: admin })).status(),
  ).toBe(401)
  for (const headers of [admin, observer]) {
    await request.post(adminApi + '/logout', { headers })
  }
  await request.post('/api/v1/auth/logout', {
    headers: { ...student, 'X-StarHub-Client': 'web' },
  })
})
