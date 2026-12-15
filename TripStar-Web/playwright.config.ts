import { defineConfig, devices } from '@playwright/test'

/**
 * E2E 冒烟：默认连接本地已启动的 React 5174 与后端 8081。
 *
 * 首次运行前：npm run dev（React）+ 启动后端；npx playwright install chromium。
 */
export default defineConfig({
  testDir: './e2e',
  timeout: 180_000,
  expect: { timeout: 20_000 },
  fullyParallel: false,
  workers: 1,
  reporter: [['list']],
  use: {
    baseURL: 'http://localhost:5174',
    headless: true,
    viewport: { width: 1280, height: 900 },
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
})
