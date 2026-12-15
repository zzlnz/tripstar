import { expect, test } from '@playwright/test'

test('表单生成后一句话调整并导出 JSON', async ({ page }) => {
  await page.goto('/')
  await page.getByRole('tab', { name: '直接填表' }).click()
  await page.getByPlaceholder('城市，例如 北京').fill('上海')
  await page.getByPlaceholder('例如 4000').fill('3000')
  await page.getByRole('button', { name: '生成行程' }).click()

  await page.waitForURL(/\/result\?/, { timeout: 180_000 })
  await expect(page.getByRole('heading', { level: 1 })).toContainText('上海')

  await page.getByRole('button', { name: '预算', exact: true }).click()
  await expect(page.getByText('预估总费用').first()).toBeVisible()
  await page.getByRole('button', { name: '审核', exact: true }).click()
  await expect(page.getByText('AI 独立审核')).toBeVisible()

  const instruction = page.getByPlaceholder(/例如：第二天太赶了/)
  await instruction.fill('第二天轻松一点')
  await page.getByRole('button', { name: 'AI 调整' }).click()
  await expect(page.getByText('AI 已处理')).toBeVisible({ timeout: 90_000 })

  const downloadPromise = page.waitForEvent('download')
  await page.getByRole('button', { name: '导出 JSON' }).click()
  const download = await downloadPromise
  expect(download.suggestedFilename()).toContain('织途-')
})
