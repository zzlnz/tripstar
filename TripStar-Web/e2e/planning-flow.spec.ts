import { expect, test } from '@playwright/test'

test('对话生成行程并通过独立审核', async ({ page }) => {
  await page.goto('/')
  await expect(page.getByRole('heading', { name: '告诉 AI 你想怎么玩' })).toBeVisible()

  await page.getByRole('button', { name: '3 天北京，带爸妈，不想太赶' }).click()
  await expect(page.getByText('北京 · 3 天')).toBeVisible({ timeout: 60_000 })

  const input = page.getByPlaceholder(/例如：10 月 1 日去杭州/)
  await input.fill('明天出发，预算4000')
  await input.press('Enter')

  await page.waitForURL(/\/result\?/, { timeout: 180_000 })
  await expect(page.getByRole('button', { name: /Day 1/ }).first()).toBeVisible()
  // 标题优先使用 AI 命名，不再强制包含城市；城市仍展示在副信息里。
  await expect(page.getByRole('heading', { level: 1 })).toBeVisible()
  await expect(page.getByText('北京').first()).toBeVisible()
  // v3/v4：吸顶栏展示真实策略徽标（ai-free / hybrid / 兜底）。
  await expect(page.getByText(/AI 编排|算法骨架 · (AI 选点|自动选点)/)).toBeVisible()

  await page.getByRole('button', { name: '审核', exact: true }).click()
  await expect(page.getByText('AI 独立审核')).toBeVisible()
  await expect(page.getByText('综合分')).toBeVisible()
})
