import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { api, reportApi, ApiError, type Me } from './api'
import App from './App.vue'

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(),
  reportApi: { overview: vi.fn(), versions: vi.fn() },
  api: { me: vi.fn(), login: vi.fn(), logout: vi.fn(), draft: vi.fn(), createDraft: vi.fn(), saveBasicInfo: vi.fn(), savePlans: vi.fn() },
}))
const student: Me = { id: 's1', loginName: 'S1', name: '学生一', role: 'STUDENT', studentNumber: 'S1', college: '学院', major: '专业', className: '一班', advisorId: null, supervisor: null }
let wrapper: ReturnType<typeof mount> | undefined
beforeEach(() => {
  vi.resetAllMocks()
  window.history.replaceState(null, '', '/')
  vi.mocked(reportApi.overview).mockResolvedValue({ status: 'DRAFT', revision: 0, completion: {}, missing: ['请填写基本信息'], latestVersion: null, effectiveVersion: null, latestReviewedVersion: null, latestJob: null })
  vi.mocked(reportApi.versions).mockResolvedValue({ items: [], total: 0, page: 0, size: 10 })
  vi.mocked(api.me).mockResolvedValue(student)
  vi.mocked(api.draft).mockResolvedValue({ id: 'draft', revision: 0, topic: '', reportDate: null, plans: [], updatedAt: '2026-12-16T12:00:00Z', courses: [], sections: {}, editable: true })
})
afterEach(() => { wrapper?.unmount(); document.body.innerHTML = '' })

it('未登录时显示登录页，管理员登录后进入账号管理', async () => {
  vi.mocked(api.me).mockRejectedValue(new ApiError(401, { code: 'UNAUTHENTICATED', message: '请先登录', details: [], traceId: '' }))
  vi.mocked(api.login).mockResolvedValue({ ...student, id: 'admin', loginName: 'admin', role: 'ADMIN' })
  wrapper = mount(App, { attachTo: document.body, global: { stubs: { AdminUsers: { template: '<div>账号管理内容</div>' } } } })
  await flushPromises()
  expect(wrapper.find('.login-card').exists()).toBe(true)
  expect(wrapper.find('.app-shell').exists()).toBe(false)
  await wrapper.get('input[name="loginName"]').setValue('admin')
  await wrapper.get('input[name="password"]').setValue('123')
  await wrapper.get('.login-card form').trigger('submit')
  await flushPromises()
  expect(wrapper.text()).toContain('账号管理内容')
  expect(wrapper.find('input[name="topic"]').exists()).toBe(false)
})

it('会话过期后同一账号重新登录，尚未保存的报告内容保留', async () => {
  vi.mocked(api.login).mockResolvedValue(student)
  wrapper = mount(App, { attachTo: document.body })
  await flushPromises()
  window.location.hash = '#/opening-report/detail/basic'; window.dispatchEvent(new Event('hashchange')); await flushPromises()
  await wrapper.get('input[name="topic"]').setValue('不能丢失的研究课题')
  window.dispatchEvent(new Event('paperly:session-expired'))
  await flushPromises()
  expect(wrapper.get('.app-shell').isVisible()).toBe(false)
  await wrapper.get('input[name="loginName"]').setValue('S1')
  await wrapper.get('input[name="password"]').setValue('123456')
  await wrapper.get('.login-card form').trigger('submit')
  await flushPromises()
  expect(wrapper.get('.app-shell').isVisible()).toBe(true)
  expect((wrapper.get('input[name="topic"]').element as HTMLInputElement).value).toBe('不能丢失的研究课题')
})

it('会话过期后切换账号，清除前一名学生的表单内容', async () => {
  vi.mocked(api.login).mockResolvedValue({ ...student, id: 's2', loginName: 'S2', name: '学生二' })
  wrapper = mount(App, { attachTo: document.body })
  await flushPromises()
  await wrapper.get('input[name="topic"]').setValue('学生一的私有内容')
  window.dispatchEvent(new Event('paperly:session-expired'))
  await flushPromises()
  await wrapper.get('input[name="loginName"]').setValue('S2')
  await wrapper.get('input[name="password"]').setValue('123456')
  await wrapper.get('.login-card form').trigger('submit')
  await flushPromises()
  expect((wrapper.get('input[name="topic"]').element as HTMLInputElement).value).toBe('')
  expect(wrapper.text()).not.toContain('学生一的私有内容')
})

it('开题报告入口显示报告概况，个人信息有独立入口和欢迎语', async () => {
  wrapper = mount(App, { attachTo: document.body }); await flushPromises()
  expect(wrapper.get('.report-overview-card').isVisible()).toBe(true)
  expect(wrapper.get('.report-overview-card').text()).toContain('报告日期')
  expect(wrapper.get('.report-overview-card').text()).not.toContain(student.name)
  expect(wrapper.get('#report-panel-basic').isVisible()).toBe(false)
  expect(wrapper.get('.welcome-user').text()).toContain('欢迎你，学生一')
  await wrapper.get('nav[aria-label="主导航"] button[aria-label="个人信息"]').trigger('click'); await flushPromises()
  expect(wrapper.get('.personal-page').isVisible()).toBe(true)
  expect(wrapper.get('.personal-page').text()).toContain('学生一')
  expect(wrapper.get('.report-page').isVisible()).toBe(false)
})

it('详情页横向切换栏目并显示可返回的面包屑，跨标签保留未保存输入', async () => {
  wrapper = mount(App, { attachTo: document.body }); await flushPromises()
  window.history.replaceState(null, '', '#/opening-report/detail/basic'); window.dispatchEvent(new Event('hashchange')); await flushPromises()
  await wrapper.get('input[name="topic"]').setValue('跨标签保留的课题')
  window.history.replaceState(null, '', '#/opening-report/detail/design'); window.dispatchEvent(new Event('hashchange')); await flushPromises()
  expect(wrapper.get('#report-panel-design').isVisible()).toBe(true)
  expect(wrapper.get('#report-panel-basic').isVisible()).toBe(false)
  expect(wrapper.get('#report-panel-design').text()).toContain('技术路线')
  const breadcrumbs = wrapper.get('nav[aria-label="面包屑"]')
  expect(breadcrumbs.text()).toContain('报告详情')
  expect(breadcrumbs.get('[aria-current="page"]').text()).toBe('方案设计')
  expect(breadcrumbs.find('a[href="#/opening-report"]').exists()).toBe(true)
  expect(wrapper.findAll('[role="tab"]')).toHaveLength(10)
  expect(wrapper.get('[role="tablist"]').text()).not.toContain('经费')
  window.history.replaceState(null, '', '#/opening-report/detail/basic'); window.dispatchEvent(new Event('hashchange')); await flushPromises()
  expect((wrapper.get('input[name="topic"]').element as HTMLInputElement).value).toBe('跨标签保留的课题')
})

it('没有报告时可以新建，并进入基本信息标签', async () => {
  vi.mocked(api.draft).mockRejectedValue(new ApiError(404, { code: 'DRAFT_NOT_FOUND', message: '尚未创建', details: [], traceId: '' }))
  vi.mocked(api.createDraft).mockResolvedValue({ id: 'new', revision: 0, topic: '', reportDate: null, plans: [], updatedAt: '2026-12-17T00:00:00Z', courses: [], sections: {}, editable: true })
  wrapper = mount(App, { attachTo: document.body }); await flushPromises()
  expect(wrapper.get('.report-empty-state').text()).toContain('还没有开题报告')
  await wrapper.get('.report-empty-state button').trigger('click'); await flushPromises()
  window.dispatchEvent(new Event('hashchange')); await flushPromises()
  expect(api.createDraft).toHaveBeenCalledOnce()
  expect(wrapper.get('#report-panel-basic').isVisible()).toBe(true)
})
