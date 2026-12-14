import { test, expect } from '@playwright/test'
import { readFileSync } from 'node:fs'

for (const username of ['admin', 'observer']) {
  test('若依后台登录、校区菜单和退出 · ' + username, async ({ page }) => {
    await page.goto('http://127.0.0.1:5174/login')
    await page.getByPlaceholder('账号').fill(username)
    await page.getByPlaceholder('密码').fill(
      readFileSync('../../.local/' + username + '.key', 'utf8').trim(),
    )
    await page.getByRole('button', { name: /登\s*录/ }).click()
    await expect(page.getByRole('heading', { name: '星集管理后台' })).toBeVisible({
      timeout: 15000,
    })
    const menu = page.locator('.sidebar-container').getByText('校区范围', { exact: true })
    if (username === 'admin') {
      await page.locator('.sidebar-container').getByText('星集管理', { exact: true }).click()
      await menu.click({ timeout: 5000 })
      await expect(page).toHaveURL(/\/starhub\/campus$/)
      await expect(page.getByText('湖畔校区')).toBeVisible()
      await expect(page.getByText('松林校区')).toBeVisible()
    } else {
      await expect(page.getByText(/当前角色仅可查看/)).toBeVisible()
      await expect(menu).toHaveCount(0)
      await expect(page.getByRole('button', { name: '查看校区范围' })).toHaveCount(0)
    }
    await page.locator('.avatar-wrapper').hover()
    await page.getByText('退出登录', { exact: true }).click()
    await page.getByRole('button', { name: '确定' }).click()
    await expect(page).toHaveURL(/\/login/)
  })
}
