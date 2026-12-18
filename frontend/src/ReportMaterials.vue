<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { reportApi, fileUrl, errorBody, ApiError, type Draft, type ErrorBody, type CoursePreview, type DocumentJob, type ReportVersion, type ReportOverview, type Page } from './api'
import ReviewComment from './ReviewComment.vue'
import ErrorNotice from './ErrorNotice.vue'
import { reportDetailPath, reportSections, reportStatusLabel, type ReportTab } from './reportSections'
import { pdfPath, reportUploadPath } from './workspacePaths'
const props = defineProps<{ draft: Draft; dirty: boolean; tab: ReportTab | null; versionId?: string; uploadTitle?: string; visible?: boolean }>()
const emit = defineEmits<{ updated: [draft: Draft]; reload: []; overview: [overview: ReportOverview]; busy: [value: boolean] }>()
const error = ref<ErrorBody | null>(null)
const busy = ref(false)
const notice = ref('')
const preview = ref<CoursePreview | null>(null)
const overview = ref<ReportOverview | null>(null)
const job = ref<DocumentJob | null>(null)
const history = ref<Page<ReportVersion> | null>(null)
const selected = ref<ReportVersion | null>(null)
const sectionNames = reportSections
const defenseFrozen = computed(() => ['IN_PROGRESS', 'AWAITING_RESULT', 'CORRECTING', 'COMPLETED']
  .includes(overview.value?.progress ?? ''))
const editingDisabled = computed(() => busy.value || props.dirty || props.draft.editable === false)
const alreadyReviewed = computed(() => !!job.value && overview.value?.latestReviewedVersion?.jobId === job.value.id)
const active = computed(() => !!job.value && ['QUEUED', 'RUNNING', 'RETRY_WAIT'].includes(job.value.status))
const jobLabel = computed(() => job.value ? ({ QUEUED: '已受理，等待生成', RUNNING: '正在排版并转换 PDF', RETRY_WAIT: '暂时失败，等待自动重试', SUCCEEDED: 'Word 和 PDF 已生成', FAILED: '生成失败' })[job.value.status] : '')
let timer: ReturnType<typeof setTimeout> | undefined
let disposed = false
let refreshId = 0
let pollDelay = 1500
function schedule() {
  clearTimeout(timer)
  if (active.value && !disposed && !document.hidden) {
    timer = setTimeout(poll, pollDelay + Math.random() * 500)
  }
}
function showJob(next: DocumentJob | null) {
  if (next?.id !== job.value?.id || next?.status !== job.value?.status) pollDelay = 1500
  job.value = next
  schedule()
}
async function poll() {
  const previous = job.value
  if (!previous || disposed || document.hidden) return
  try {
    const next = await reportApi.job(previous.id)
    if (disposed || previous !== job.value) return
    pollDelay = Math.min(15_000, pollDelay * 2)
    showJob(next)
    error.value = null
  } catch (cause) {
    if (disposed || previous !== job.value) return
    error.value = errorBody(cause)
    pollDelay = Math.min(15_000, pollDelay * 2)
    schedule()
  }
}
async function refresh(page = history.value?.page ?? 0) {
  const sequence = ++refreshId
  const previous = job.value
  try {
    const [summary, versions] = await Promise.all([reportApi.overview(), reportApi.versions(page)])
    if (disposed || sequence !== refreshId) return
    const updated = versions.items.find(version => version.id === selected.value?.id)
    if (updated) selected.value = updated
    overview.value = summary; emit('overview', summary); history.value = versions
    if (previous === job.value) showJob(summary.latestJob)
  } catch (cause) { if (sequence === refreshId) error.value = errorBody(cause) }
}
async function action(work: () => Promise<void>) {
  if (busy.value) return
  busy.value = true; emit('busy', true); error.value = null; notice.value = ''
  try { await work() } catch (cause) {
    if (cause instanceof ApiError && ['VERSION_STATE_CHANGED', 'REPORT_PENDING_REVIEW'].includes(cause.body.code)) await refresh()
    error.value = errorBody(cause)
  }
  finally { busy.value = false; emit('busy', false) }
}
function fileFrom(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]; input.value = ''; return file
}
async function uploadCourses(event: Event) {
  const file = fileFrom(event); if (!file) return
  preview.value = null
  await action(async () => { preview.value = await reportApi.previewCourses(file) })
}
async function confirmCourses() {
  if (!preview.value?.previewId) return
  await action(async () => {
    const saved = await reportApi.confirmCourses(preview.value!.previewId!, props.draft.revision)
    preview.value = null
    emit('updated', saved)
    notice.value = '课程已整体导入并保存'
    if (props.uploadTitle && props.tab === 'courses') window.location.hash = reportDetailPath('courses')
    await refresh()
  })
}
async function uploadSection(key: string, event: Event) {
  const file = fileFrom(event); if (!file) return
  await action(async () => {
    emit('updated', await reportApi.uploadSection(key, file, props.draft.revision))
    notice.value = 'Word 已校验并保存'
    if (props.uploadTitle && props.tab === key) window.location.hash = reportDetailPath(props.tab)
    await refresh()
  })
}
async function generate() {
  await action(async () => { showJob(await reportApi.generate(props.draft.revision)) })
}
async function submit() {
  if (!job.value || !window.confirm('确认提交这份完整报告给指导老师审核？提交后可在审核结论产生前撤回。')) return
  await action(async () => {
    const receipt = await reportApi.submit(job.value!.id, props.draft.revision)
    notice.value = receipt.status === 'PENDING_REVIEW' ? '报告已提交，等待指导审核' : '该报告已有正式提交记录'; emit('reload'); await refresh(0)
  })
}
async function withdraw(version: ReportVersion) {
  if (!window.confirm(`撤回第 ${version.number} 版报告并继续编辑？`)) return
  await action(async () => {
    const updated = await reportApi.withdraw(version.id)
    if (props.versionId === updated.id) selected.value = updated
    notice.value = '已撤回，可继续准备报告'
    emit('reload')
    await refresh()
  })
}
let versionRequest = 0
async function selectVersion(id?: string) {
  const sequence = ++versionRequest
  selected.value = null
  error.value = null
  if (!id) return
  try {
    const version = await reportApi.version(id)
    if (sequence === versionRequest && !disposed) selected.value = version
  } catch (cause) {
    if (sequence === versionRequest && !disposed) error.value = errorBody(cause)
  }
}
function refreshPending() {
  if (props.visible !== false && props.draft.editable === false && !busy.value && !document.hidden) void refresh()
}
watch(() => props.draft.revision, () => { void refresh() })
watch(() => [props.visible, props.tab], () => { refreshPending() })
watch(() => props.versionId, selectVersion, { immediate: true })
let reviewTimer: ReturnType<typeof setInterval>
onMounted(() => {
  void refresh()
  reviewTimer = setInterval(refreshPending, 10_000)
  window.addEventListener('focus', refreshPending)
  document.addEventListener('visibilitychange', schedule)
})
onUnmounted(() => {
  disposed = true
  clearTimeout(timer)
  clearInterval(reviewTimer)
  window.removeEventListener('focus', refreshPending)
  document.removeEventListener('visibilitychange', schedule)
})
</script>

<template>
  <div class="report-materials">
    <ErrorNotice v-if="error" :error="error" />
    <button v-if="error?.code === 'DRAFT_REVISION_CONFLICT'" class="button secondary" @click="emit('reload')">读取最新草稿</button>
    <p v-if="notice" class="success-message" role="status">{{ notice }}</p>
    <p v-if="dirty" class="section-help">请先到“基本信息”或“计划表”标签保存修改，再导入、上传或生成报告。</p>
    <section v-show="tab === 'courses' && !uploadTitle" id="report-panel-courses" class="card report-tab-panel" role="tabpanel" aria-labelledby="report-tab-courses" tabindex="0">
      <div class="card-heading"><div><h2>已修课程</h2></div><span class="muted">{{ draft.courses?.length ?? 0 }} 条记录</span></div>
      <p class="section-help">使用三列表头“课程名称、学分、成绩”的统一 Excel 模板。上传后先核对预览，确认后整体替换原课程。</p>
      <div class="button-row">
        <a class="button secondary" href="/templates/课程导入模板.xlsx" download>下载课程模板</a>
        <a v-if="!editingDisabled" class="button primary" :href="reportUploadPath('courses')">上传课程 Excel</a>
        <button v-else type="button" class="button primary" disabled>上传课程 Excel</button>
      </div>
      <div v-if="draft.courses?.length" class="table-scroll"><table><caption>当前已保存课程</caption><thead><tr><th>课程名称</th><th>学分</th><th>成绩</th></tr></thead><tbody><tr v-for="(course, index) in draft.courses" :key="index"><td>{{ course.name }}</td><td>{{ course.credits }}</td><td>{{ course.grade }}</td></tr></tbody></table></div>
    </section>
    <section v-if="uploadTitle && tab === 'courses'" class="card">
      <p class="section-help">上传后请核对预览，确认后会整体替换已保存的课程。</p>
      <div class="button-row"><a class="button secondary" href="/templates/课程导入模板.xlsx" download>下载课程模板</a>
        <label class="button secondary upload-label">选择课程文件<input aria-label="上传课程 Excel" type="file" accept=".xlsx" :disabled="editingDisabled" @change="uploadCourses" /></label></div>
      <p v-if="busy" role="status">正在处理课程文件…</p>
      <div v-if="preview" class="course-preview">
        <h2>导入预览 · {{ preview.fileName }}</h2>
        <p>共 {{ preview.totalRows }} 行，{{ preview.errorRows }} 行有误。{{ preview.canConfirm ? '请核对后确认导入。' : '请修正 Excel 后重新上传。' }}</p>
        <div class="table-scroll"><table><thead><tr><th>Excel 行</th><th>课程名称</th><th>学分</th><th>成绩</th><th>校验</th></tr></thead><tbody><tr v-for="row in preview.rows" :key="row.rowNumber"><td>{{ row.rowNumber }}</td><td>{{ row.name }}</td><td>{{ row.credits }}</td><td>{{ row.grade }}</td><td><span v-if="!row.errors.length">通过</span><p v-for="(issue, index) in row.errors" :key="index" class="danger">{{ issue.message }}</p></td></tr></tbody></table></div>
        <div class="button-row"><button class="button primary" :disabled="editingDisabled || !preview.canConfirm" @click="confirmCourses">确认导入并替换课程</button><button class="button secondary" :disabled="busy" @click="preview = null">取消预览</button></div>
      </div>
    </section>
    <section v-for="section in sectionNames" v-show="tab === section.key && !uploadTitle" :id="`report-panel-${section.key}`" :key="section.key" class="card report-tab-panel" role="tabpanel" :aria-labelledby="`report-tab-${section.key}`" tabindex="0">
      <div class="card-heading"><div><h2>{{ section.label }}</h2></div><span class="badge">{{ draft.sections?.[section.key] ? '已上传' : '待上传' }}</span></div>
      <div class="section-requirement"><h3>本部分要求</h3><p>{{ section.requirement }}</p><span class="muted">依据学校开题报告模板</span></div>
      <p class="section-help">上传本部分的 Word 正文，系统将按学校模板统一排版。仅接受 .docx，每份最多 100 MiB；可包含正文、图片和表格。文件中无需重复学校模板的大栏目标题。</p>
      <div class="section-file-card"><div class="file-kind" aria-hidden="true">W</div><div class="section-file-info"><h3>{{ draft.sections?.[section.key]?.fileName ?? '尚未上传本部分 Word' }}</h3><p v-if="draft.sections?.[section.key]">{{ (draft.sections[section.key]!.bytes / 1024).toFixed(1) }} KB · 已校验并保存</p><p v-else>选择对应的 .docx 文件，上传校验通过后保存。</p></div><a v-if="draft.sections?.[section.key]" class="button secondary" :href="fileUrl(draft.sections[section.key]!.id, true)">下载原文件</a></div>
      <div class="card-footer">
        <span class="muted">{{ draft.editable ? '替换文件会保留历史提交版本' : '当前进度暂不能替换文件' }}</span>
        <a v-if="!editingDisabled" class="button primary" :href="reportUploadPath(section.key)">{{ draft.sections?.[section.key] ? '替换 Word' : '上传 Word' }}</a>
        <button v-else type="button" class="button primary" disabled>{{ draft.sections?.[section.key] ? '替换 Word' : '上传 Word' }}</button>
      </div>
    </section>
    <template v-for="section in sectionNames" :key="section.key">
      <section v-if="uploadTitle && tab === section.key" class="card">
        <p class="section-help">{{ section.requirement }}</p>
        <p class="section-help">接受 .docx，每份最多 100 MiB。选取文件后会自动校验并保存。</p>
        <label class="button secondary upload-label">选择 Word 文件<input :aria-label="`上传${section.label} Word`" type="file" accept=".docx" :disabled="editingDisabled" @change="uploadSection(section.key, $event)" /></label>
        <p v-if="busy" role="status">正在上传并校验 Word，高峰期可能需要等待</p>
      </section>
    </template>
    <slot />
    <section v-show="tab === 'documents'" id="report-panel-documents" class="card report-tab-panel" role="tabpanel" aria-labelledby="report-tab-documents" tabindex="0">
      <div class="card-heading"><div><h2>生成、预览与提交</h2></div><button class="text-button" :disabled="busy" @click="refresh()">刷新状态</button></div>
      <p v-if="overview?.latestReviewedVersion?.reviewComment" class="section-help">最新指导意见（第 {{ overview.latestReviewedVersion.number }} 版）：{{ overview.latestReviewedVersion.reviewComment }}</p>
      <p v-if="overview?.effectiveVersion" class="section-help">当前有效的已通过报告：第 {{ overview.effectiveVersion.number }} 版。</p>
      <p v-if="draft.editable === false && !defenseFrozen" class="section-help pending-report-help">报告正在等待指导审核。如需继续修改或重新生成，请先到 <a href="#/opening-report/detail/versions">提交记录</a> 撤回当前待审核版本。</p>
      <ul v-if="overview?.missing.length" class="missing-list"><li v-for="item in overview.missing" :key="item">{{ item }}</li></ul>
      <p v-else-if="draft.editable === false && defenseFrozen" class="section-help">当前开题进度暂不能生成或提交新报告。</p>
      <p v-else-if="overview && draft.editable" class="section-help">报告材料已齐全，可以生成完整 Word 和 PDF 检查内容。</p>
      <button class="button primary" :disabled="editingDisabled || active || !!overview?.missing.length" @click="generate">{{ active ? '正在处理报告…' : job?.status === 'FAILED' ? '重新生成报告' : '生成完整 Word 和 PDF' }}</button>
      <div v-if="job" class="job-status" role="status">
        <h3>{{ jobLabel }}</h3>
        <p v-if="job.status === 'SUCCEEDED' && !job.stale" class="generated-content-status">已根据最新保存的内容生成</p>
        <p v-if="job.pages">共 {{ job.pages }} 页</p>
        <p v-if="job.attempts > 1">系统已自动重试 {{ job.attempts - 1 }} 次</p>
        <p v-if="job.errorMessage" class="danger">{{ job.errorMessage }}（{{ job.errorCode }}）</p>
        <p v-if="job.stale" class="danger">内容已更新，请重新生成</p>
        <div v-if="job.status === 'SUCCEEDED'" class="button-row"><a v-if="job.pdfFileId" class="button secondary" :href="pdfPath(reportDetailPath('documents'), job.pdfFileId)" target="_blank" rel="noopener">预览生成 PDF</a><a class="button secondary" :href="fileUrl(job.wordFileId!, true)">下载 Word</a><a class="button secondary" :href="fileUrl(job.pdfFileId!, true)">下载 PDF</a><button class="button primary" :disabled="editingDisabled || job.stale || alreadyReviewed" @click="submit">提交指导审核</button></div>
        <p v-if="alreadyReviewed" class="section-help">该份文件已有审核结论。如需重新提交，请修改材料并重新生成。</p>
      </div>

    </section>
    <section v-show="tab === 'versions' && !versionId" id="report-panel-versions" class="card report-tab-panel" role="tabpanel" aria-labelledby="report-tab-versions" tabindex="0">
      <div class="card-heading"><div><h2>正式提交版本</h2></div><div class="button-row"><span class="muted">共 {{ history?.total ?? 0 }} 版</span><button class="text-button" :disabled="busy" @click="refresh()">刷新记录</button></div></div>
      <p v-if="!history?.items.length" class="muted">尚无正式提交记录。生成文件不会自动提交审核。</p>
      <div v-for="version in history?.items" :key="version.id" class="version-row">
        <div><h3>第 {{ version.number }} 版 · {{ reportStatusLabel(version.status) }}</h3><p>{{ new Date(version.submittedAt).toLocaleString('zh-CN') }}</p><p v-if="version.reviewComment">指导老师意见：{{ version.reviewComment }}</p></div>
        <div class="button-row"><a class="button secondary" :href="`${reportDetailPath('versions')}/${version.id}`">查看版本与预览</a><a :href="fileUrl(version.wordFileId, true)">Word</a><a :href="fileUrl(version.pdfFileId, true)">PDF</a><button v-if="version.status === 'PENDING_REVIEW' && overview?.progress !== 'CORRECTING'" class="text-button danger" :disabled="busy || dirty" @click="withdraw(version)">撤回</button></div>
      </div>
      <div v-if="history && history.total > history.size" class="button-row"><button class="button secondary" :disabled="history.page === 0 || busy" @click="refresh(history!.page - 1)">上一页</button><span>第 {{ history.page + 1 }} 页</span><button class="button secondary" :disabled="(history.page + 1) * history.size >= history.total || busy" @click="refresh(history!.page + 1)">下一页</button></div>
    </section>
    <section v-if="versionId && selected" class="card">
      <div class="card-heading"><h2>第 {{ selected.number }} 版内容快照</h2><span class="badge">{{ reportStatusLabel(selected.status) }}</span></div>
      <dl class="profile-grid"><div v-for="(value, key) in selected.snapshot.data.basicInfo" :key="key"><dt>{{ ({ name:'姓名', studentNumber:'学号', college:'学院', major:'专业', className:'班级', topic:'课题', supervisor:'导师' } as Record<string, string>)[key] ?? key }}</dt><dd>{{ value }}</dd></div></dl>
      <p>报告日期 {{ selected.snapshot.data.reportDate }} · 课程 {{ selected.snapshot.data.courses.length }} 条 · 计划 {{ selected.snapshot.data.plans.length }} 项</p>
      <ReviewComment :version="selected" />
      <div class="button-row">
        <a class="button primary" :href="pdfPath(`${reportDetailPath('versions')}/${versionId}`, selected.pdfFileId)" target="_blank" rel="noopener">预览该版本 PDF</a>
        <a class="button secondary" :href="fileUrl(selected.wordFileId, true)">下载该版本 Word</a>
        <button v-if="selected.status === 'PENDING_REVIEW' && overview?.progress !== 'CORRECTING'" class="text-button danger"
          :disabled="busy || dirty" @click="withdraw(selected)">撤回</button>
      </div>
    </section>
    <p v-else-if="versionId && !error" role="status">正在读取版本详情…</p>
  </div>
</template>
