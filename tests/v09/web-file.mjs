// Browser-only smoke test with an isolated Vite server and synthetic, intercepted responses.
import { createRequire } from 'node:module'
import { createHash } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'
import assert from 'node:assert/strict'

const root = new URL('../../apps/web/', import.meta.url)
const require = createRequire(new URL('package.json', root))
const { chromium } = require('@playwright/test')
const { createServer } = await import(pathToFileURL(require.resolve('vite')))
const server = await createServer({ root: fileURLToPath(root), server: { port: 0, strictPort: false } })
let browser
try {
  await server.listen()
  browser = await chromium.launch({ channel: process.platform === 'win32' ? 'msedge' : undefined })
  const page = await browser.newPage({ viewport: { width: 390, height: 844 } })
  const payload = 'StarHub'
  const createdAt = new Date().toISOString()
  const file = { id: '40', name: '课程笔记.txt', size: payload.length, sha256: createHash('sha256').update(payload).digest('hex') }
  const message = { id: '10', conversationId: '5', seq: 1, senderId: '3', clientMsgId: 'test-file-1', type: 'FILE', file, createdAt }
  const view = { id: '5', listing: { id: '8', title: '耳机', available: false }, peer: { id: '3', name: '卖家' },
    role: 'BUYER', lastSeq: 1, readSeq: 0, peerReadSeq: 0, unread: 1, lastMessage: null, updatedAt: createdAt }
  let corrupt = false
  await page.route('**/api/**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname.slice('/api/v1'.length)
    if (path === '/im/files/40/download') {
      assert.equal(request.headers().authorization, 'Bearer fake')
      return route.fulfill({ body: corrupt ? 'StarHux' : payload, contentType: 'application/octet-stream' })
    }
    const data = {
      '/auth/refresh': { accessToken: 'fake', user: { id: '1', username: '买家', campusId: 1, campusName: '湖畔' } },
      '/conversations': [view], '/conversations/5': view,
      '/conversations/5/messages': { items: [message], lastSeq: 1, hasMore: false, readSeq: 0, peerReadSeq: 0 },
      '/conversations/5/read': { readSeq: 1, unread: 0 }, '/im/unread': { total: 0 },
    }[path]
    return route.fulfill({ status: data ? 200 : 404, json: { data } })
  })
  await page.goto(server.resolvedUrls.local[0] + '#messages/5')
  const button = page.getByRole('button', { name: /课程笔记/ })
  const [download] = await Promise.all([page.waitForEvent('download', { timeout: 8000 }), button.click({ timeout: 8000 })])
  assert.equal(download.suggestedFilename(), file.name)
  assert.equal(await readFile(await download.path(), 'utf8'), payload)
  corrupt = true
  let leaked = false
  page.on('download', () => { leaked = true })
  await button.click()
  await page.getByText('文件校验失败，请重新下载').waitFor({ timeout: 3000 })
  assert.equal(leaked, false)
  console.log('PASS 390px web file authenticated download, filename, content and corrupted payload rejection')
} finally {
  await browser?.close()
  await server.close()
}
