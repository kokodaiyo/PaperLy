import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import ReportSummaryPanel from './ReportSummary.vue'
import { defenseApi, type ReportSummary } from './api'

vi.mock('./api', () => ({
  defenseApi: { reportSummary: vi.fn(), generateReportSummary: vi.fn() },
}))

const ready: ReportSummary = {
  status: 'SUCCEEDED',
  errorCode: null,
  excerpts: [],
  items: [
    { key: 'plannedFunctions', text: '拟实现设备预约。', sections: ['二、研究内容和目标'], evidence: [] },
  ],
}

let panel: ReturnType<typeof mount>
beforeEach(() => vi.resetAllMocks())
afterEach(() => {
  panel?.unmount()
  vi.useRealTimers()
})

it('loads the cached summary on opening the page without starting a generation', async () => {
  vi.mocked(defenseApi.reportSummary).mockResolvedValue(ready)
  panel = mount(ReportSummaryPanel, { props: { roundId: 'round-1' } })
  await flushPromises()
  expect(panel.text()).toContain('拟开展的核心功能')
  expect(panel.text()).toContain('二、研究内容和目标')
  expect(panel.text()).not.toContain('已完成的核心功能')
  expect(defenseApi.generateReportSummary).not.toHaveBeenCalled()
})

it('starts on a click, reports a timeout, and allows a retry', async () => {
  vi.useFakeTimers()
  vi.mocked(defenseApi.reportSummary)
    .mockResolvedValueOnce({ status: 'NOT_REQUESTED', items: [], excerpts: [], errorCode: null })
    .mockResolvedValueOnce({ status: 'FAILED', items: [], excerpts: [], errorCode: 'MODEL_TIMEOUT' })
    .mockResolvedValueOnce(ready)
  vi.mocked(defenseApi.generateReportSummary).mockResolvedValue({ status: 'QUEUED', items: [], excerpts: [], errorCode: null })
  panel = mount(ReportSummaryPanel, { props: { roundId: 'round-1' } })
  await flushPromises()
  expect(panel.get('button').text()).toBe('生成 AI 简介')
  await panel.get('button').trigger('click')
  await flushPromises()
  expect(panel.text()).toContain('摘要正在排队')
  await vi.advanceTimersByTimeAsync(2000)
  expect(panel.text()).toContain('摘要生成超时')
  await panel.get('button').trigger('click')
  await flushPromises()
  await vi.advanceTimersByTimeAsync(2000)
  expect(panel.text()).toContain('拟实现设备预约')
  expect(defenseApi.generateReportSummary).toHaveBeenCalledTimes(2)
  await vi.advanceTimersByTimeAsync(8000)
  expect(defenseApi.reportSummary).toHaveBeenCalledTimes(3)
})

it('shows original evidence while verification is running and retains it after failure', async () => {
  vi.useFakeTimers()
  const excerpts: ReportSummary['excerpts'] = [{ category: 'coreFunctions', passages: [
    { paragraphId: '2.1', section: '二、研究内容和目标', text: '预约后端接口尚未开发。' },
  ] }]
  vi.mocked(defenseApi.reportSummary)
    .mockResolvedValueOnce({ status: 'RUNNING', items: [], excerpts, errorCode: null })
    .mockResolvedValueOnce({ status: 'FAILED', items: [], excerpts, errorCode: 'MODEL_TIMEOUT' })
  panel = mount(ReportSummaryPanel, { props: { roundId: 'round-1' } })
  await flushPromises()
  expect(panel.text()).toContain('AI 精选原文')
  expect(panel.text()).toContain('预约后端接口尚未开发')
  expect(panel.text()).toContain('正在生成和核验简介')
  await vi.advanceTimersByTimeAsync(2000)
  expect(panel.text()).toContain('预约后端接口尚未开发')
  expect(panel.get('button').text()).toBe('重试生成')
})
