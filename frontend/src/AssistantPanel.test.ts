import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, expect, it, vi } from 'vitest'
import { assistantApi, ApiError, type AssistantReply } from './api'
import AssistantPanel from './AssistantPanel.vue'

vi.mock('./api', async original => ({
  ...await original<typeof import('./api')>(),
  assistantApi: { send: vi.fn(), decide: vi.fn() },
}))
beforeEach(() => vi.resetAllMocks())
const card: AssistantReply = { text: '确认预约？', rows: ['第一组'], path: '#/defense', action: { id: 'test', kind: 'BOOK' } }
const result: AssistantReply = { text: '已办理', rows: [], path: '#/defense', action: null }

it('追问复用会话，确认前不写入，超时重试沿用同一操作编号', async () => {
  const send = vi.mocked(assistantApi.send).mockResolvedValueOnce({ ...result, rows: ['A','B'] }).mockResolvedValueOnce(card)
  const decide = vi.mocked(assistantApi.decide).mockRejectedValueOnce(new Error()).mockResolvedValueOnce(result)
  const panel = mount(AssistantPanel, { props: { role: 'STUDENT' } })
  await panel.findAll('.example')[1]!.trigger('click')
  await flushPromises()
  await panel.get('textarea').setValue('第二个')
  await panel.get('form').trigger('submit')
  await flushPromises()
  expect(decide).not.toHaveBeenCalled()
  expect(send.mock.calls[0]![0]).toBe(send.mock.calls[1]![0])
  expect(send.mock.calls[0]![1]).not.toBe(send.mock.calls[1]![1])
  await panel.get('.buttons .primary').trigger('click')
  await flushPromises()
  expect(panel.text()).toContain('重试')
  await panel.get('.buttons .primary').trigger('click')
  await flushPromises()
  expect(decide.mock.calls[1]).toEqual([send.mock.calls[0]![0],'test',true])
  expect(decide.mock.calls[0]).toEqual(decide.mock.calls[1])
  expect(panel.emitted('changed')).toHaveLength(1)
  expect(panel.find('.buttons').exists()).toBe(false)
})

it('取消预约可放弃，过期卡片不能再提交', async () => {
  vi.mocked(assistantApi.send).mockResolvedValue({ ...card, action: { id:'cancel', kind:'CANCEL' } })
  vi.mocked(assistantApi.decide).mockRejectedValue(new ApiError(409, {
    code: 'ACTION_STALE', message: '确认已失效', details: [], traceId: '',
  }))
  const panel = mount(AssistantPanel, { props: { role: 'STUDENT' } })
  await panel.findAll('.example')[2]!.trigger('click')
  await flushPromises()
  expect(panel.get('.buttons .primary').text()).toBe('确认取消预约')
  await panel.get('.buttons .secondary').trigger('click')
  await flushPromises()
  expect(assistantApi.decide).toHaveBeenCalledWith(expect.any(String),'cancel',false)
  expect(panel.find('.buttons').exists()).toBe(false)
  expect(panel.text()).toContain('已失效')
})

it('角色示例分离，业务文本以纯文本显示，新对话清空历史', async () => {
  vi.mocked(assistantApi.send).mockResolvedValue({ ...result, rows: ['<script>danger</script>'] })
  const panel = mount(AssistantPanel, { props: { role: 'TEACHER' } })
  expect(panel.text()).not.toContain('取消我的答辩预约')
  await panel.get('.example').trigger('click')
  await flushPromises()
  expect(panel.find('script').exists()).toBe(false)
  await panel.get('.bar .text-button').trigger('click')
  expect(panel.text()).not.toContain('danger')
})
