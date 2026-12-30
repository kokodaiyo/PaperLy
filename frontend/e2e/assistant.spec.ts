import { expect, test } from '@playwright/test'

for (const width of [1280, 390]) test('助手多轮确认和关闭 · 模拟接口 · ' + width, async ({ page }) => {
  await page.setViewportSize({ width, height: 800 })
  let chat = ''
  let decisions = 0
  await page.route('**/api/v1/**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    const reply = { text: '已预约', rows: [] as string[], path: '#/defense', action: null }
    let json: unknown = { items: [], total: 0, page: 0, size: 10, unreadCount: 0 }
    if (path.endsWith('/me')) json = { id:'u1', name:'示例', role:'STUDENT' }
    if (path.endsWith('/overview')) json = { status:'NOT_STARTED', completion:{}, missing:[] }
    if (path.endsWith('/csrf')) json = { token:'mock', headerName:'X-CSRF-TOKEN' }
    if (path.endsWith('/messages')) {
      expect(request.headers()['x-csrf-token']).toBe('mock')
      const data = request.postDataJSON()
      if (!chat) {
        chat = data.chatId
        json = { ...reply, text:'可以预约', rows:['答辩一组','答辩二组'] }
      } else {
        expect(data.chatId).toBe(chat)
        json = { ...reply, text:'确认预约？', rows:['答辩二组 · 教学楼 301'], action:{id:'a1',kind:'BOOK'} }
      }
    }
    if (path.endsWith('/decisions')) {
      expect(request.postDataJSON()).toEqual({chatId:chat,actionId:'a1',confirm:true})
      decisions++
      json = reply
    }
    await route.fulfill({json})
  })
  await page.goto('/')
  await page.getByRole('button',{name:'AI 助手'}).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByText('有哪些场次可以预约？').click()
  await expect(dialog).toContainText('答辩二组')
  const input = dialog.getByRole('textbox')
  await input.fill('约第二个')
  await input.press('Enter')
  const confirm = dialog.getByRole('button',{name:'确认预约'})
  await expect(confirm).toBeInViewport()
  expect(decisions).toBe(0)
  expect(await dialog.evaluate(d => d.scrollWidth <= d.clientWidth)).toBe(true)
  await confirm.click()
  await expect(dialog).toContainText('已预约')
  expect(decisions).toBe(1)
  await page.keyboard.press('Escape')
  await expect(dialog).toBeHidden()
})
