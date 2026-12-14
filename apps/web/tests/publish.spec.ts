import { test, expect } from '@playwright/test'
import { readFileSync } from 'node:fs'
const password = (name: string) =>
  readFileSync('../../.local/' + name + '.key', 'utf8').trim()
const web = { 'X-StarHub-Client': 'web' }
const admin = 'http://127.0.0.1:5174'

test('发布入口与手机布局', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 850 })
  await page.goto('/')
  await page.getByLabel('学生账号').fill('student1')
  await page.getByLabel('密码').fill(password('student1'))
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.getByText('发布闲置', { exact: true }).click()
  await expect(page.getByLabel('商品名称')).toBeVisible()
  expect(
    await page.evaluate(() => document.documentElement.scrollWidth),
  ).toBeLessThanOrEqual(390)
  await page.screenshot({ path: '../../.local/pub-mobile.png', fullPage: true })
  await page.getByRole('button', { name: '登录设备' }).click()
  await page.getByText('退出当前设备').click()
  await expect(page.getByLabel('学生账号')).toBeVisible()
})

test('卖家两图、退回重提、审核与校区隔离', async ({
  browser,
  page,
  request,
}) => {
  test.skip(
    process.env.STARHUB_WRITE_TEST !== '1',
    '显式开启后会在本地演示库保留一件商品和审核记录',
  )
  test.setTimeout(90000)
  const title = '便携胶片相机套装 · ' + Date.now().toString().slice(-6)
  const login = async (n: number) => {
    const r = await request.post('/api/v1/auth/login', {
      headers: web,
      data: {
        username: 'student' + n,
        campusId: n,
        password: password('student' + n),
      },
    })
    return {
      ...web,
      Authorization: 'Bearer ' + (await r.json()).data.accessToken,
    }
  }
  const buyer = await login(1),
    outside = await login(2)
  const fake=await request.post('/api/v1/media',{headers:buyer,multipart:{file:{name:'bad.jpg',mimeType:'image/jpeg',buffer:Buffer.from('invalid')}}})
  expect(fake.status()).toBe(400)
  await page.goto('/')
  await page.getByLabel('学生账号').fill('student3')
  await page.getByLabel('密码').fill(password('student3'))
  await page.getByRole('button', { name: '登录', exact: true }).click()
  const pictures = []
  for (const id of [102, 108])
    pictures.push({
      name: id + '.png',
      mimeType: 'image/png',
      buffer: await page.locator('a[href="#' + id + '"] svg').screenshot(),
    })
  await page.getByText('发布闲置', { exact: true }).click()
  await page.getByLabel('商品名称').fill(title)
  await page.getByLabel('商品分类').selectOption('1')
  await page.getByLabel('价格（元）').fill('358.50')
  await page.getByLabel('商品描述').fill('胶片相机和双肩包一起出。')
  await page.getByLabel('上传商品图片').setInputFiles(pictures)
  await expect(page.locator('.uploads img')).toHaveCount(2)
  await page.screenshot({ path: '../../.local/publish.png' })
  const draft = page.waitForResponse(
    (r) => r.url().endsWith('/listings') && r.request().method() === 'POST',
  )
  await page.getByText('保存草稿').click()
  const item = (await (await draft).json()).data
  const url = '/api/v1/listings/' + item.id
  const pic = item.images[0].url
  const row = page.locator('.my-item').filter({ hasText: title })
  await expect(row).toContainText('草稿')
  await row.getByText('继续编辑').click()
  await page.getByText('提交审核').click()
  await expect(row).toContainText('待审核')
  for (const path of [url, pic])
    expect((await request.get(path, { headers: buyer })).status()).toBe(404)
  expect(
    (
      await request.post(url + '/submit', {
        headers: buyer,
        data: { version: 1 },
      })
    ).status(),
  ).toBe(404)
  const manager = await browser.newPage()
  try {
    await manager.goto(admin + '/login')
    await manager.getByPlaceholder('账号').fill('admin')
    await manager.getByPlaceholder('密码').fill(password('admin'))
    await manager.getByRole('button', { name: /登\s*录/ }).click()
    await manager.getByRole('button', { name: '商品审核' }).click()
    const review = manager
      .locator('.el-table__body tr')
      .filter({ hasText: title })
    await review.getByText('查看详情').first().click()
    await expect(manager.locator('.images img')).toHaveCount(2)
    await manager
      .getByPlaceholder('驳回时请说明需要卖家修改的内容')
      .fill('请补充面交地点')
    await manager.getByRole('button', { name: '驳回', exact: true }).click()
    await expect(review).toHaveCount(0)
    await page.getByText('刷新').click()
    await expect(row).toContainText('请补充面交地点')
    await row.getByText('继续编辑').click()
    await page
      .getByLabel('商品描述')
      .fill('胶片相机和双肩包一起出，图书馆南门面交。')
    await page.getByText('提交审核').click()
    await expect(row).toContainText('待审核')
    await manager.getByRole('button', { name: /刷\s*新/ }).click()
    await review.getByText('查看详情').first().click()
    await expect(
      manager.getByRole('button', { name: '通过并上架' }),
    ).toBeEnabled()
    await manager.screenshot({ path: '../../.local/review.png' })
    await manager.getByRole('button', { name: '通过并上架' }).click()
    await expect(review).toHaveCount(0)
    const stale=await manager.request.post(admin+'/admin-api/starhub/listings/'+item.id+'/review',{
      headers:{Authorization:'Bearer '+await manager.evaluate(()=>sessionStorage.getItem('StarHub-Admin-Token'))},
      data:{version:item.version,decision:'REJECT',reason:'重复提交测试'}
    })
    expect(stale.status()).toBe(409)
    await page.getByText('刷新').click()
    await expect(row).toContainText('已上架')
    await row.getByText('查看商品').click()
    await expect(page.locator('.gallery img')).toHaveCount(3)
    for (const path of [url, pic]) {
      expect((await request.get(path, { headers: buyer })).status()).toBe(200)
      expect((await request.get(path, { headers: outside })).status()).toBe(404)
    }
    await manager.locator('.avatar-wrapper').hover()
    await manager.getByText('退出登录', { exact: true }).click()
    await manager.getByRole('button', { name: '确定' }).click()
    await expect(manager).toHaveURL(/login/)
  } finally {
    await manager.close()
    for (const headers of [buyer, outside])
      await request.post('/api/v1/auth/logout', { headers })
  }
})
