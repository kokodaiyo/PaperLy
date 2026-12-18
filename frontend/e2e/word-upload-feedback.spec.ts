import { expect, test } from '@playwright/test'

test('Word 上传立即显示反馈，繁忙时恢复上传入口', async ({ page }) => {
  const feedback = '正在上传并校验 Word，高峰期可能需要等待'
  const retryMessage = 'Word 校验繁忙，请稍后重新上传'
  let respond!: () => void
  const pending = new Promise<void>(resolve => { respond = resolve })
  const replies = new Map<string, unknown>([
    ['/api/v1/me', { id: 'student', studentNumber: 'S001', loginName: 'S001', name: '测试学生', role: 'STUDENT' }],
    ['/api/v1/auth/csrf', { headerName: 'X-CSRF-TOKEN', token: 'test-token' }],
    ['/api/v1/me/opening-report/draft', { id: 'draft', revision: 1, topic: '测试报告', reportDate: '2026-12-18',
      plans: [], updatedAt: '2026-12-18T00:00:00Z', courses: [], sections: {}, editable: true }],
    ['/api/v1/me/opening-report/overview', { status: 'DRAFT', revision: 1, completion: {}, missing: [], editable: true }],
    ['/api/v1/me/opening-report/versions', { items: [], total: 0, page: 0, size: 10 }],
    ['/api/v1/me/notifications', { items: [], unreadCount: 0 }],
  ])
  await page.route('**/api/v1/**', async route => {
    const path = new URL(route.request().url()).pathname
    if (path.endsWith('/sections/design') && route.request().method() === 'PUT') {
      await pending
      await route.fulfill({ status: 503, json: { code: 'WORD_VALIDATION_BUSY', message: retryMessage, details: [], traceId: '' } })
    } else {
      await route.fulfill({ json: replies.get(path) ?? [] })
    }
  })

  await page.goto('/#/opening-report/detail/design/upload')
  const input = page.getByLabel('上传方案设计 Word', { exact: true })
  await expect(input).toBeEnabled()
  await input.evaluate(element => {
    const section = element.closest('section')!
    element.addEventListener('change', () => performance.mark('word-selected'), { capture: true, once: true })
    new MutationObserver((_, observer) => {
      if (section.querySelector('[role="status"]')?.textContent?.includes('正在上传并校验 Word')) {
        performance.measure('word-upload-feedback', 'word-selected')
        observer.disconnect()
      }
    }).observe(section, { childList: true, subtree: true })
  })
  try {
    await input.setInputFiles({ name: '方案.docx', mimeType: 'application/octet-stream', buffer: Buffer.from('test') })
    await expect(page.getByRole('status').filter({ hasText: feedback })).toBeVisible()
    await expect(input).toBeDisabled()
    const elapsed = await page.evaluate(() => performance.getEntriesByName('word-upload-feedback')[0]!.duration)
    console.log(`Word upload feedback after ${elapsed.toFixed(1)} ms, before the server response`)
  } finally {
    respond()
  }
  await expect(page.getByText(retryMessage, { exact: true })).toBeVisible()
  await expect(input).toBeEnabled()
})
