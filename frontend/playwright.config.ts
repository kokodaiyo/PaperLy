import { defineConfig } from '@playwright/test'

const baseURL = process.env.PAPERLY_E2E_BASE_URL ?? 'http://127.0.0.1:5173'

export default defineConfig({
  testDir: './e2e',
  use: { baseURL, browserName: 'chromium', screenshot: 'only-on-failure' },
  webServer: { command: 'npm run dev', url: baseURL, reuseExistingServer: !process.env.CI },
})
