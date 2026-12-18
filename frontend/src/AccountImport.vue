<script setup lang="ts">
import { computed, ref } from 'vue'
import { api, errorBody, type ErrorBody, type ImportPreview, type ImportReceipt } from './api'
import ErrorNotice from './ErrorNotice.vue'
const emit = defineEmits<{ imported: [count: number] }>()
const file = ref<File | null>(null)
const input = ref<HTMLInputElement | null>(null)
const preview = ref<ImportPreview | null>(null)
const receipt = ref<ImportReceipt | null>(null)
const error = ref<ErrorBody | null>(null)
const busy = ref<'preview' | 'confirm' | null>(null)
const page = ref(0)
const onlyErrors = ref(false)
const rows = computed(() => preview.value?.rows.filter(row => !onlyErrors.value || row.errors.length > 0) ?? [])
const visibleRows = computed(() => rows.value.slice(page.value * 50, (page.value + 1) * 50))
const blocked = computed(() => ['IMPORT_PREVIEW_EXPIRED', 'IMPORT_PREVIEW_NOT_FOUND', 'IMPORT_CONFLICT'].includes(error.value?.code ?? ''))
const roleName: Record<string, string> = { STUDENT: '学生', TEACHER: '老师' }

function selectFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0] ?? null
  // 文件变化即清空旧预览，防止确认了与当前所选文件不同的数据。
  preview.value = null; receipt.value = null; error.value = null; page.value = 0; onlyErrors.value = false
}
async function upload() {
  if (!file.value || busy.value) return
  busy.value = 'preview'; error.value = null; receipt.value = null; preview.value = null
  try { preview.value = await api.previewUserImport(file.value); page.value = 0; onlyErrors.value = false }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = null }
}
async function confirm() {
  const id = preview.value?.previewId
  if (!id || !preview.value?.canConfirm || busy.value || receipt.value || blocked.value) return
  busy.value = 'confirm'; error.value = null
  try { receipt.value = await api.confirmUserImport(id); emit('imported', receipt.value.importedCount) }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = null }
}
function clear() {
  preview.value = null; receipt.value = null; error.value = null; file.value = null; page.value = 0; onlyErrors.value = false
  if (input.value) input.value.value = ''
}
</script>

<template>
  <section class="card import-panel" :aria-busy="!!busy">
    <div class="card-heading"><div><h2>Excel 批量导入账号</h2></div><a class="button secondary" href="/api/v1/admin/users/import/template" download>下载账号模板</a></div>
    <p class="section-help">按模板填写学生和老师，上传后先检查预览，再确认导入。学生填写六列，老师填写身份、工号和姓名。初始密码统一为 123456。</p>
    <form class="import-upload" @submit.prevent="upload"><label>选择账号表格<input ref="input" type="file" accept=".xlsx" :disabled="!!busy" @change="selectFile" /></label><button class="button primary" type="submit" :disabled="!file || !!busy">{{ busy === 'preview' ? '正在解析…' : '上传并预览' }}</button></form>
    <p class="muted">模板会保留文本学工号的前导零。默认每批最多 5000 个账号、文件不超过 10 MiB，空白行会忽略。</p>
    <ErrorNotice :error="error" />
    <div v-if="preview" class="import-preview">
      <div class="import-summary"><strong>{{ preview.fileName }} · 共 {{ preview.totalRows }} 个账号</strong><span v-if="preview.errorRows" class="import-error-summary">{{ preview.errorRows }} 行有误，整批不能导入</span><span v-else class="account-status">全部校验通过</span></div>
      <p v-if="preview.errorRows" class="section-help">请根据行号修正 Excel 后重新上传。已有账号、密码和指导关系不会被覆盖。</p>
      <p v-else-if="preview.expiresAt" class="section-help">预览有效至 {{ new Date(preview.expiresAt).toLocaleString('zh-CN') }}。确认时会重新检查学工号冲突。</p>
      <label v-if="preview.errorRows" class="error-toggle"><input v-model="onlyErrors" type="checkbox" @change="page = 0" />只查看有误行</label>
      <p class="table-hint">左右滑动表格可查看完整资料和错误原因。</p>
      <div class="table-scroll"><table class="user-table import-table"><thead><tr><th>Excel 行号</th><th>身份</th><th>学工号</th><th>姓名</th><th>学院</th><th>专业</th><th>班级</th><th>校验结果</th></tr></thead><tbody>
        <tr v-for="row in visibleRows" :key="row.rowNumber" :class="{ 'import-row-error': row.errors.length }"><td>{{ row.rowNumber }}</td><td>{{ roleName[row.role] ?? row.role }}</td><td>{{ row.loginName }}</td><td>{{ row.name }}</td><td>{{ row.college || '—' }}</td><td>{{ row.major || '—' }}</td><td>{{ row.className || '—' }}</td><td><ul v-if="row.errors.length" class="row-error-list"><li v-for="(detail, index) in row.errors" :key="index">{{ detail.message }}</li></ul><span v-else class="account-status">通过</span></td></tr>
      </tbody></table></div>
      <div v-if="rows.length > 50" class="pagination"><button class="button secondary" :disabled="!!busy || page === 0" @click="page--">上一页预览</button><span>第 {{ page + 1 }} / {{ Math.ceil(rows.length / 50) }} 页</span><button class="button secondary" :disabled="!!busy || (page + 1) * 50 >= rows.length" @click="page++">下一页预览</button></div>
      <div class="card-footer"><button class="button secondary" :disabled="!!busy" @click="clear">重新选择文件</button><button class="button primary" :disabled="!!busy || !preview.canConfirm || !!receipt || blocked" @click="confirm">{{ busy === 'confirm' ? '正在整批导入…' : receipt ? '本批已导入' : `确认导入 ${preview.totalRows} 个账号` }}</button></div>
      <p v-if="busy === 'confirm'" role="status" class="section-help">正在为每个账号设置密码并保存，较大批次可能需要数分钟。请等待完成，不要重复提交。</p>
      <p v-if="error && !blocked" class="section-help">本页保留导入预览。若确认请求超时，可再次确认同一批次，系统会核对结果，不会重复创建账号。</p>
      <p v-if="receipt" role="status" class="success-message import-receipt">已成功导入 {{ receipt.importedCount }} 个账号，初始密码为 123456。需要时可继续分配导师。</p>
    </div>
  </section>
</template>
