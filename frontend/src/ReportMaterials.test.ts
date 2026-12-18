import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import ReportMaterials from './ReportMaterials.vue'
import { reportApi, type Draft, type CoursePreview, type DocumentJob, type ReportOverview } from './api'
vi.mock('./api', async original => ({ ...await original<typeof import('./api')>(), reportApi: { overview: vi.fn(), versions: vi.fn(), previewCourses: vi.fn(), confirmCourses: vi.fn(), uploadSection: vi.fn(), generate: vi.fn(), job: vi.fn(), submit: vi.fn(), withdraw: vi.fn(), version: vi.fn() } }))
const draft: Draft = { id: 'd1', revision: 8, topic: '研究课题', reportDate: '2026-12-17', plans: [], updatedAt: '2026-12-17T00:00:00Z', courses: [], sections: {}, editable: true }
const overview: ReportOverview = { status: 'DRAFT', revision: 8, completion: {}, missing: [], latestVersion: null, effectiveVersion: null, latestReviewedVersion: null, latestJob: null }
const valid: CoursePreview = { previewId: 'p1', fileName: '课程.xlsx', totalRows: 1, errorRows: 0, canConfirm: true, expiresAt: '2026-12-17T00:30:00Z', rows: [{ rowNumber: 2, name: '数学', credits: 2, grade: '优秀', errors: [] }] }
const queued: DocumentJob = { id: 'j1', revision: 8, status: 'QUEUED', attempts: 0, stale: false, errorCode: null, errorMessage: null, wordFileId: null, pdfFileId: null, pages: null }
let wrapper: ReturnType<typeof mount>
beforeEach(() => { vi.resetAllMocks(); vi.mocked(reportApi.overview).mockResolvedValue({ ...overview }); vi.mocked(reportApi.versions).mockResolvedValue({ items: [], total: 0, page: 0, size: 10 }) })
afterEach(() => { wrapper?.unmount(); document.body.innerHTML = ''; vi.useRealTimers() })
async function start(props = {}) { wrapper = mount(ReportMaterials, { attachTo: document.body, props: { draft, dirty: false, tab: 'courses', ...props } }); await flushPromises() }
async function upload(label: string, name: string) {
  const input = wrapper.get(`input[aria-label="${label}"]`)
  Object.defineProperty(input.element, 'files', { value: [new File(['data'], name)], configurable: true })
  await input.trigger('change'); await flushPromises()
}
it('有行级错误时显示原始 Excel 行号，不能确认导入', async () => {
  vi.mocked(reportApi.previewCourses).mockResolvedValue({ ...valid, previewId: null, canConfirm: false, errorRows: 1, rows: [{ ...valid.rows[0]!, errors: [{ field: 'grade', message: '成绩无法识别' }] }] })
  await start({ uploadTitle: '上传课程 Excel' }); await upload('上传课程 Excel', '课程.xlsx')
  expect(wrapper.get('.course-preview').text()).toContain('成绩无法识别')
  expect(wrapper.get('.course-preview tbody td').text()).toBe('2')
  expect(wrapper.get('.course-preview .primary').attributes('disabled')).toBeDefined()
  expect(reportApi.confirmCourses).not.toHaveBeenCalled()
})
it('只有确认才替换课程，并携带当前草稿修订号', async () => {
  vi.mocked(reportApi.previewCourses).mockResolvedValue(valid)
  vi.mocked(reportApi.confirmCourses).mockResolvedValue({ ...draft, revision: 9, courses: [{ name: '数学', credits: 2, grade: '优秀' }] })
  await start({ uploadTitle: '上传课程 Excel' }); await upload('上传课程 Excel', '课程.xlsx')
  expect(reportApi.confirmCourses).not.toHaveBeenCalled()
  await wrapper.get('.course-preview .primary').trigger('click'); await flushPromises()
  expect(reportApi.confirmCourses).toHaveBeenCalledWith('p1', 8)
  expect(wrapper.emitted('updated')?.[0]?.[0]).toMatchObject({ revision: 9 })
  expect(wrapper.find('.course-preview').exists()).toBe(false)
})
it('五部分共用上传接口，并保留当前修订号', async () => {
  vi.mocked(reportApi.uploadSection).mockResolvedValue({ ...draft, revision: 9 })
  await start({ tab: 'design', uploadTitle: '上传方案设计 Word' }); await upload('上传方案设计 Word', '方案.docx')
  expect(reportApi.uploadSection).toHaveBeenCalledWith('design', expect.any(File), 8)
  expect(wrapper.emitted('updated')).toHaveLength(1)
})
it('恢复未完成任务轮询，完成后显示下载和 PDF 预览，过时结果不能提交', async () => {
  vi.useFakeTimers()
  vi.mocked(reportApi.overview).mockResolvedValue({ ...overview, latestJob: queued })
  vi.mocked(reportApi.job).mockResolvedValue({ ...queued, status: 'SUCCEEDED', attempts: 1, wordFileId: 'w1', pdfFileId: 'p1', stale: true })
  await start({ tab: 'documents' }); expect(wrapper.get('.job-status').text()).toContain('等待生成')
  await vi.advanceTimersByTimeAsync(2000); await flushPromises()
  expect(wrapper.get('.job-status').text()).toContain('Word 和 PDF 已生成')
  expect(wrapper.get('.job-status').text()).toContain('内容已更新，请重新生成')
  expect(wrapper.get('.job-status').text()).not.toContain('草稿修订')
  expect(wrapper.find('.generated-content-status').exists()).toBe(false)
  const buttons = wrapper.findAll('.job-status button')
  expect(buttons.find(b => b.text() === '提交指导审核')?.attributes('disabled')).toBeDefined()
  const preview = wrapper.get('a[target="_blank"]')
  expect(preview.text()).toBe('预览生成 PDF')
  expect(preview.attributes('href')).toBe('#/opening-report/detail/documents/pdf/p1')
  expect(wrapper.find('iframe').exists()).toBe(false)
  expect(wrapper.get('a[href="/api/v1/files/w1?download=true"]').text()).toBe('下载 Word')
})
it('排队查询逐步放慢，开始排版后恢复短间隔，完成后停止查询', async () => {
  vi.useFakeTimers()
  vi.spyOn(Math, 'random').mockReturnValue(0)
  vi.mocked(reportApi.overview).mockResolvedValue({ ...overview, latestJob: queued })
  vi.mocked(reportApi.job)
    .mockResolvedValueOnce(queued)
    .mockResolvedValueOnce({ ...queued, status: 'RUNNING' })
    .mockResolvedValueOnce({ ...queued, status: 'SUCCEEDED', wordFileId: 'w1', pdfFileId: 'p1' })
  await start({ tab: 'documents' })
  await vi.advanceTimersByTimeAsync(1500)
  expect(reportApi.job).toHaveBeenCalledTimes(1)
  await vi.advanceTimersByTimeAsync(2999)
  expect(reportApi.job).toHaveBeenCalledTimes(1)
  await vi.advanceTimersByTimeAsync(1)
  expect(wrapper.get('.job-status').text()).toContain('正在排版并转换 PDF')
  await vi.advanceTimersByTimeAsync(1500)
  await vi.advanceTimersByTimeAsync(30_000)
  expect(reportApi.job).toHaveBeenCalledTimes(3)
  expect(wrapper.get('.job-status').text()).toContain('Word 和 PDF 已生成')
})
it('未保存表单或待审核时禁止修改上传和重新生成', async () => {
  await start({ dirty: true, uploadTitle: '上传课程 Excel' })
  for (const input of wrapper.findAll('input[type="file"]')) expect(input.attributes('disabled')).toBeDefined()
  await wrapper.setProps({ dirty: false, draft: { ...draft, editable: false } })
  for (const input of wrapper.findAll('input[type="file"]')) expect(input.attributes('disabled')).toBeDefined()
})

it('切换标签保留尚未确认的课程预览', async () => {
  vi.mocked(reportApi.previewCourses).mockResolvedValue(valid)
  await start({ uploadTitle: '上传课程 Excel' }); await upload('上传课程 Excel', '课程.xlsx')
  await wrapper.setProps({ tab: 'conditions', uploadTitle: undefined })
  expect(wrapper.find('.course-preview').exists()).toBe(false)
  expect(wrapper.get('#report-panel-conditions').isVisible()).toBe(true)
  expect(wrapper.get('#report-panel-conditions').text()).toContain('尚缺少的实验条件')
  await wrapper.setProps({ tab: 'courses', uploadTitle: '上传课程 Excel' })
  expect(wrapper.get('.course-preview').isVisible()).toBe(true)
  expect(wrapper.get('.course-preview').text()).toContain('数学')
  expect(reportApi.confirmCourses).not.toHaveBeenCalled()
})

it('成功结果用最新内容提示替代内部草稿修订号', async () => {
  vi.mocked(reportApi.overview).mockResolvedValue({ ...overview, latestJob: { ...queued, status: 'SUCCEEDED', stale: false, attempts: 1, pages: 11, wordFileId: 'w1', pdfFileId: 'p1' } })
  await start({ tab: 'documents' })
  expect(wrapper.get('.generated-content-status').text()).toBe('已根据最新保存的内容生成')
  expect(wrapper.get('.job-status').text()).toContain('共 11 页')
  expect(wrapper.get('.job-status').text()).not.toContain('草稿修订')
})

it('待审核报告提示先撤回，再重新生成', async () => {
  await start({ tab: 'documents', draft: { ...draft, editable: false } })
  expect(wrapper.get('.pending-report-help').text()).toContain('撤回当前待审核版本')
  expect(wrapper.get('.pending-report-help a').attributes('href')).toBe('#/opening-report/detail/versions')
})
