import { test, expect } from '@playwright/test'
import { readFileSync } from 'node:fs'

const headers = { 'X-StarHub-Client': 'web' }
const credentials = {
  username: 'student1',
  password: readFileSync('../../.local/student1.key', 'utf8').trim(),
  campusId: 1,
}
const auth = (token: string) => ({
  ...headers,
  Authorization: 'Bearer ' + token,
})
const endpoint = '/api/v1/auth/'
test('登录校验与学生权限', async ({ request }) => {
  for (const [data, status] of [
    [{ ...credentials, campusId: 2 }, 401],
    [{ ...credentials, password: 'wrong' }, 401],
  ] as const) {
    expect(
      (await request.post(endpoint + 'login', { headers, data })).status(),
    ).toBe(status)
  }
  expect(
    (await request.post(endpoint + 'login', { data: credentials })).status(),
  ).toBe(403)
  const token = (
    await (
      await request.post(endpoint + 'login', { headers, data: credentials })
    ).json()
  ).data.accessToken
  expect(
    (
      await request.post('/api/v1/admin/listings/101/review', {
        headers: auth(token),
      })
    ).status(),
  ).toBe(403)
  expect(
    (await request.get('/api/v1/me', { headers: auth('bad-token') })).status(),
  ).toBe(401)
  expect(
    (await request.post(endpoint + 'logout', { headers: auth(token) })).ok(),
  ).toBeTruthy()
  expect(
    (await request.get('/api/v1/me', { headers: auth(token) })).status(),
  ).toBe(401)
})
test('两台设备独立退出、刷新轮换与重放检测', async ({
  request,
  playwright,
}) => {
  const other = await playwright.request.newContext({
    baseURL: 'http://127.0.0.1:5173',
  })
  try {
    const first = await request.post(endpoint + 'login', {
      headers,
      data: { ...credentials, device: '设备 A' },
    })
    const token = (await first.json()).data.accessToken
    const second = await other.post(endpoint + 'login', {
      headers,
      data: { ...credentials, device: '设备 B' },
    })
    const b = (await second.json()).data.accessToken
    const devices = (
      await (
        await other.get('/api/v1/me/sessions', { headers: auth(b) })
      ).json()
    ).data
    const sid = devices.find((d: any) => d.current).sid
    expect(
      (
        await request.delete('/api/v1/me/sessions/' + sid, {
          headers: auth(token),
        })
      ).ok(),
    ).toBeTruthy()
    expect((await other.get('/api/v1/me', { headers: auth(b) })).status()).toBe(
      401,
    )
    expect((await other.post(endpoint + 'refresh', { headers })).status()).toBe(
      401,
    )
    expect(
      (await request.get('/api/v1/me', { headers: auth(token) })).status(),
    ).toBe(200)
    const old = first.headers()['set-cookie'].split(';')[0]
    const rotate = await request.post(endpoint + 'refresh', { headers })
    expect(rotate.status()).toBe(200)
    expect(rotate.headers()['set-cookie'].split(';')[0] !== old).toBeTruthy()
    expect(
      (
        await other.post(endpoint + 'refresh', {
          headers: { ...headers, Cookie: old },
        })
      ).status(),
    ).toBe(401)
    expect(
      (await request.get('/api/v1/me', { headers: auth(token) })).status(),
    ).toBe(401)
  } finally {
    await other.dispose()
  }
})
