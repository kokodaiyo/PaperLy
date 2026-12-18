import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, expect, it, vi } from 'vitest'
import { api, ApiError, type ImportPreview } from './api'
import AccountImport from './AccountImport.vue'

vi.mock('./api', async importOriginal => ({
  ...await importOriginal<typeof import('./api')>(), api: { previewUserImport: vi.fn(), confirmUserImport: vi.fn() },
}))
const valid: ImportPreview = {
  previewId: 'preview-one', fileName: '账号.xlsx', totalRows: 1, errorRows: 0, canConfirm: true, expiresAt: '2026-12-17T12:30:00Z',
  rows: [{ rowNumber: 2, loginName: '00001', name: '学生甲', role: 'STUDENT', college: '学院', major: '专业', className: '一班', errors: [] }],
}
beforeEach(() => vi.resetAllMocks())
async function upload(wrapper: ReturnType<typeof mount>, name = '账号.xlsx') {
  const input = wrapper.get('input[type="file"]')
  Object.defineProperty(input.element, 'files', { value: [new File(['xlsx'], name)], configurable: true })
  await input.trigger('change')
  await wrapper.get('.import-upload').trigger('submit')
  await flushPromises()
}

it('有行级错误时展示 Excel 行号并禁止整批确认', async () => {
  vi.mocked(api.previewUserImport).mockResolvedValue({ ...valid, previewId: null, canConfirm: false, errorRows: 1,
    rows: [{ ...valid.rows[0]!, errors: [{ field: 'loginName', message: '该学工号在此文件中重复' }] }] })
  const wrapper = mount(AccountImport)
  await upload(wrapper)
  expect(wrapper.text()).toContain('1 行有误，整批不能导入')
  expect(wrapper.get('tbody tr td').text()).toBe('2')
  expect(wrapper.get('.card-footer .primary').attributes('disabled')).toBeDefined()
  expect(api.confirmUserImport).not.toHaveBeenCalled()
  wrapper.unmount()
})

it('确认成功后显示回执并禁用重复点击', async () => {
  vi.mocked(api.previewUserImport).mockResolvedValue(valid)
  vi.mocked(api.confirmUserImport).mockResolvedValue({ previewId: 'preview-one', importedCount: 1, confirmedAt: '2026-12-17T12:10:00Z' })
  const wrapper = mount(AccountImport)
  await upload(wrapper)
  await wrapper.get('.card-footer .primary').trigger('click')
  await flushPromises()
  expect(api.confirmUserImport).toHaveBeenCalledWith('preview-one')
  expect(wrapper.emitted('imported')).toEqual([[1]])
  expect(wrapper.get('.import-receipt').text()).toContain('已成功导入 1 个账号')
  expect(wrapper.get('.card-footer .primary').attributes('disabled')).toBeDefined()
  wrapper.unmount()
})

it('确认超时保留原预览，可用同一编号核对重试', async () => {
  vi.mocked(api.previewUserImport).mockResolvedValue(valid)
  vi.mocked(api.confirmUserImport).mockRejectedValue(new ApiError(0, { code: 'NETWORK_ERROR', message: '连接超时', details: [], traceId: '' }))
  const wrapper = mount(AccountImport)
  await upload(wrapper)
  await wrapper.get('.card-footer .primary').trigger('click')
  await flushPromises()
  expect(wrapper.text()).toContain('00001')
  expect(wrapper.get('.card-footer .primary').attributes('disabled')).toBeUndefined()
  vi.mocked(api.confirmUserImport).mockResolvedValue({ previewId: 'preview-one', importedCount: 1, confirmedAt: '2026-12-17T12:10:00Z' })
  await wrapper.get('.card-footer .primary').trigger('click')
  await flushPromises()
  expect(api.confirmUserImport).toHaveBeenNthCalledWith(2, 'preview-one')
  wrapper.unmount()
})

it('选择新文件会丢弃旧预览，未重新解析前不能确认', async () => {
  vi.mocked(api.previewUserImport).mockResolvedValue(valid)
  const wrapper = mount(AccountImport)
  await upload(wrapper)
  const input = wrapper.get('input[type="file"]')
  Object.defineProperty(input.element, 'files', { value: [new File(['new'], '新文件.xlsx')], configurable: true })
  await input.trigger('change')
  expect(wrapper.find('.import-preview').exists()).toBe(false)
  expect(api.confirmUserImport).not.toHaveBeenCalled()
  wrapper.unmount()
})

it('确认时发现冲突后保留预览并要求重新上传', async () => {
  vi.mocked(api.previewUserImport).mockResolvedValue(valid)
  vi.mocked(api.confirmUserImport).mockRejectedValue(new ApiError(409, { code: 'IMPORT_CONFLICT', message: '预览后账号发生变化', details: [], traceId: 'trace' }))
  const wrapper = mount(AccountImport)
  await upload(wrapper)
  await wrapper.get('.card-footer .primary').trigger('click')
  await flushPromises()
  expect(wrapper.text()).toContain('00001')
  expect(wrapper.get('.card-footer .primary').attributes('disabled')).toBeDefined()
  wrapper.unmount()
})
