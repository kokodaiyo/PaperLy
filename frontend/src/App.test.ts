import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { api, ApiError, type Draft } from './api'
import App from './StudentReport.vue'

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(),
  api: { me: vi.fn(), draft: vi.fn(), createDraft: vi.fn(), saveBasicInfo: vi.fn(), savePlans: vi.fn() },
}))

const empty: Draft = { id: 'draft-1', revision: 0, topic: '', reportDate: null, plans: [], updatedAt: '2026-12-16T12:00:00Z', courses: [], sections: {}, editable: true }
const student = { id: 'student-1', name: '演示学生', studentNumber: '2026000001', college: '学院', major: '专业', className: '一班', supervisor: '导师', loginName: '2026000001', advisorId: 'teacher-1', role: 'STUDENT' as const }
let wrapper: ReturnType<typeof mount> | undefined

beforeEach(() => { vi.resetAllMocks(); vi.mocked(api.me).mockResolvedValue(student); vi.mocked(api.draft).mockResolvedValue({ ...empty }) })
afterEach(() => wrapper?.unmount())

describe('草稿编辑', () => {
  it('保存失败时保留输入和问题编号', async () => {
    vi.mocked(api.saveBasicInfo).mockRejectedValue(new ApiError(503, { code: 'DATABASE_UNAVAILABLE', message: '数据服务暂时不可用', details: [], traceId: 'trace-demo' }))
    wrapper = mount(App, { props: { student, tab: 'basic' } })
    await flushPromises()
    await wrapper.get('input[name="topic"]').setValue('尚未保存的课题')
    await wrapper.findAll('form')[0]!.trigger('submit')
    await flushPromises()
    expect((wrapper.get('input[name="topic"]').element as HTMLInputElement).value).toBe('尚未保存的课题')
    expect(wrapper.get('[role="alert"]').text()).toContain('trace-demo')
  })

  it('保存基本信息后保留尚未保存的计划', async () => {
    vi.mocked(api.saveBasicInfo).mockResolvedValue({ ...empty, topic: '课题', revision: 1 })
    wrapper = mount(App, { props: { student, tab: 'basic' } })
    await flushPromises()
    await wrapper.setProps({ tab: 'plan' })
    await wrapper.get('.add-plan').trigger('click')
    await wrapper.get('textarea').setValue('待保存的研究计划')
    await wrapper.setProps({ tab: 'basic' })
    await wrapper.get('input[name="topic"]').setValue('课题')
    await wrapper.findAll('form')[0]!.trigger('submit')
    await flushPromises()
    await wrapper.setProps({ tab: 'plan' })
    expect((wrapper.get('textarea').element as HTMLTextAreaElement).value).toBe('待保存的研究计划')
    expect(wrapper.text()).toContain('有尚未保存的修改')
  })

  it('冲突后展示最新草稿，并允许明确保留本地输入', async () => {
    vi.mocked(api.saveBasicInfo).mockRejectedValue(new ApiError(409, { code: 'DRAFT_REVISION_CONFLICT', message: '草稿已被其他页面修改', details: [], traceId: 'trace-conflict' }))
    wrapper = mount(App, { props: { student, tab: 'basic' } })
    await flushPromises()
    vi.mocked(api.draft).mockResolvedValue({ ...empty, topic: '服务器课题', revision: 2 })
    await wrapper.get('input[name="topic"]').setValue('本地课题')
    await wrapper.findAll('form')[0]!.trigger('submit')
    await flushPromises()
    expect(wrapper.get('.conflict-panel').text()).toContain('服务器课题')
    await wrapper.get('.conflict-panel .primary').trigger('click')
    vi.mocked(api.saveBasicInfo).mockResolvedValue({ ...empty, topic: '本地课题', revision: 3 })
    await wrapper.findAll('form')[0]!.trigger('submit')
    await flushPromises()
    expect(api.saveBasicInfo).toHaveBeenLastCalledWith(2, '本地课题', null)
  })
})
