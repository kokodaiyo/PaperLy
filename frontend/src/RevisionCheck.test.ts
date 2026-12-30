import { flushPromises, mount } from '@vue/test-utils'
import { expect, it, vi } from 'vitest'
import RevisionCheck from './RevisionCheck.vue'
import { advisorApi, type RevisionCheck as Check } from './api'

it('starts on demand, polls and keeps the version comparison when evaluation fails', async () => {
  vi.useFakeTimers()
  const blank: Check = { status: 'NOT_REQUESTED', stage: null, errorCode: null, diff: null, requirements: null, items: null }
  const diff = [{ baseVersion: 1, targetVersion: 3, basePdf: 'old', targetPdf: 'new', changes: [] }]
  const api = vi.spyOn(advisorApi, 'revisionCheck')
    .mockResolvedValueOnce(blank)
    .mockResolvedValueOnce({ ...blank, status: 'RUNNING', diff })
    .mockResolvedValueOnce({ ...blank, status: 'FAILED', errorCode: 'MODEL_TIMEOUT', diff })
  const panel = mount(RevisionCheck, { props: { taskId: 'task', parentPath: '#/advisor/tasks/task' } })
  try {
    await flushPromises()
    expect(api).toHaveBeenCalledExactlyOnceWith('task', false)
    await panel.get('button').trigger('click')
    await flushPromises()
    expect(panel.get('summary').text()).toContain('第 1 版 → 第 3 版')
    await vi.advanceTimersByTimeAsync(2000)
    expect(panel.get('button').text()).toContain('重试检查')
    expect(panel.get('summary').text()).toContain('第 1 版 → 第 3 版')
    expect(panel.get('a').attributes('href')).toBe('#/advisor/tasks/task/pdf/old')
  } finally {
    panel.unmount()
    vi.useRealTimers()
    api.mockRestore()
  }
})
