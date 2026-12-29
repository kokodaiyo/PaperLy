<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { advisorApi, ApiError, errorBody, fileUrl, type AdvisorTask, type AdvisorTaskDetail, type ErrorBody, type Page, type ReviewDecision, type TaskState } from './api'
import DefenseHistory from './DefenseHistory.vue'
import DefenseResult from './DefenseResult.vue'
import ErrorNotice from './ErrorNotice.vue'
import ReviewComment from './ReviewComment.vue'
import RevisionCheck from './RevisionCheck.vue'
import { reportStatusLabel } from './reportSections'

import { advisorStudentPath, advisorTaskPath, pdfPath } from './workspacePaths'

const props = defineProps<{ taskId?: string; studentId?: string; decisionPage?: boolean }>()
const emit = defineEmits<{ pending: [count: number] }>()
const filters = [{ id: 'PENDING', label: '待审核与验收' }, { id: 'PROCESSED', label: '已处理' }, { id: 'ALL', label: '全部版本' }] as const
const state = ref<TaskState>('PENDING')
const page = ref<Page<AdvisorTask> | null>(null)
const detail = ref<AdvisorTaskDetail | null>(null)
const otherPublishedRounds = computed(() => {
  const current = detail.value
  return current?.publishedRounds?.filter(round => round.result?.id !== current.defenseResult?.id) ?? []
})
const error = ref<ErrorBody | null>(null)
const busy = ref(false)
const decision = ref<ReviewDecision | ''>('')
const comment = ref('')
const characters = computed(() => [...comment.value.trim()].length)
const detailPath = computed(() => props.taskId ? advisorTaskPath(props.taskId) : '#/advisor/tasks')
const listPath = computed(() => props.studentId ? `#/advisor/tasks/student/${props.studentId}` : '#/advisor/tasks')
let requestNumber = 0

async function load(pageNumber = 0) {
  const request = ++requestNumber
  busy.value = true
  error.value = null
  try {
    if (props.taskId) {
      const task = await advisorApi.task(props.taskId)
      if (request === requestNumber) detail.value = task
    }
    else {
      const result = await advisorApi.tasks(state.value, pageNumber, props.studentId)
      if (request !== requestNumber) return
      page.value = result
      if (state.value === 'PENDING' && !props.studentId) emit('pending', result.total)
    }
  } catch (cause) {
    if (request === requestNumber) error.value = errorBody(cause)
  } finally { if (request === requestNumber) busy.value = false }
}

async function save() {
  if (!detail.value || !decision.value || !characters.value || characters.value > 1000 || busy.value) return
  busy.value = true
  error.value = null
  try {
    detail.value = await advisorApi.decide(detail.value.id, decision.value, comment.value)
    decision.value = ''
    comment.value = ''
    window.location.hash = detailPath.value
    void advisorApi.tasks('PENDING').then(result => emit('pending', result.total)).catch(() => {})
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 409) await load()
    if (cause instanceof ApiError && cause.status === 404) detail.value = null
    error.value = errorBody(cause)
  } finally { busy.value = false }
}

watch(() => [props.taskId, props.studentId], () => {
  detail.value = null
  decision.value = ''
  comment.value = ''
  state.value = props.studentId ? 'ALL' : 'PENDING'
  void load()
}, { immediate: true })
</script>

<template>
  <div class="content">
    <div class="page-heading">
      <div><h1>{{ decisionPage ? '提交审核结论' : taskId ? (detail?.reviewType === 'POST_DEFENSE' ? '答辩后修改验收' : '开题报告审核') : '指导审核' }}</h1><p v-if="!taskId" class="subtitle">{{ studentId ? '查看这名学生的正式提交记录。' : '查看当前指导学生的报告和审核记录。' }}</p></div>
      <div class="button-row">
        <a v-if="decisionPage" class="button secondary" :href="detailPath">返回报告审核</a>
        <a v-else-if="taskId" class="button secondary" :href="listPath">返回审核任务</a>
        <a v-else-if="studentId" class="button secondary" :href="advisorStudentPath(studentId)">返回学生资料</a>
        <button class="button secondary" :disabled="busy" @click="load(page?.page ?? 0)">刷新状态</button>
      </div>
    </div>
    <ErrorNotice :error="error" />
    <p v-if="busy" role="status">正在处理…</p>
    <section v-if="!taskId" class="card" aria-label="指导审核任务">
      <div class="button-row">
        <button v-for="filter in filters" :key="filter.id" class="button"
          :class="state === filter.id ? 'primary' : 'secondary'" :aria-pressed="state === filter.id" :disabled="busy"
          @click="state = filter.id; load()">{{ filter.label }}</button>
      </div>
      <p v-if="page && !page.items.length" class="empty-state">当前没有符合条件的审核任务。</p>
      <div v-for="task in page?.items" :key="task.id" class="version-row">
        <div><h3>{{ task.topic || '开题报告' }}</h3><p>{{ task.studentName }} · {{ task.studentNumber }} · 第 {{ task.versionNumber }} 版 · {{ task.reviewType === 'POST_DEFENSE' ? '答辩后修改验收' : '指导审核' }}</p><p>{{ new Date(task.submittedAt).toLocaleString('zh-CN') }}</p></div>
        <div class="button-row"><span class="badge">{{ reportStatusLabel(task.status) }}</span><a class="button secondary" :href="`#/advisor/tasks/${task.id}`">查看报告</a></div>
      </div>
      <div v-if="page && page.total > page.size" class="pagination">
        <button class="button secondary" :disabled="busy || page.page === 0" @click="load(page.page - 1)">上一页</button>
        <span>第 {{ page.page + 1 }} 页 · 共 {{ page.total }} 条</span>
        <button class="button secondary" :disabled="busy || (page.page + 1) * page.size >= page.total" @click="load(page.page + 1)">下一页</button>
      </div>
    </section>
    <template v-else-if="detail && !decisionPage">
      <section class="card">
        <div class="card-heading"><div><h2>{{ detail.version.snapshot.data.basicInfo.topic }}</h2><p>{{ detail.studentName }} · {{ detail.studentNumber }} · 第 {{ detail.version.number }} 版</p></div><span class="badge">{{ reportStatusLabel(detail.version.status) }}</span></div>
        <p>提交时间 {{ new Date(detail.version.submittedAt).toLocaleString('zh-CN') }}</p>
        <p v-if="detail.version.withdrawnAt">撤回时间 {{ new Date(detail.version.withdrawnAt).toLocaleString('zh-CN') }}</p>
        <div class="button-row">
          <a class="button secondary" :href="pdfPath(detailPath, detail.version.pdfFileId)" target="_blank" rel="noopener">预览报告 PDF</a>
          <a v-if="detail.canDecide" class="button primary" :href="`${detailPath}/decision`">{{ detail.reviewType === 'POST_DEFENSE' ? '提交验收结论' : '提交审核结论' }}</a>
          <a :href="fileUrl(detail.version.wordFileId, true)">下载 Word</a>
          <a :href="fileUrl(detail.version.pdfFileId, true)">下载 PDF</a>
          <a :href="`#/advisor/tasks/student/${detail.studentId}`">该生提交历史</a>
        </div>
        <ReviewComment :version="detail.version" />
      </section>
      <section v-if="detail.defenseResult" class="card">
        <h2>已发布的答辩意见</h2>
        <DefenseResult :result="detail.defenseResult" :parent-path="detailPath" />
      </section>
      <DefenseHistory v-if="otherPublishedRounds.length" :rounds="otherPublishedRounds" :parent-path="detailPath" />
      <p v-if="!detail.canDecide && detail.version.status === 'PENDING_REVIEW'" class="muted">答辩结果更正期间暂不能处理此任务。</p>
    </template>
    <section v-else-if="detail && decisionPage" class="card">
        <h2>{{ detail.studentName }} · 第 {{ detail.version.number }} 版{{ detail.reviewType === 'POST_DEFENSE' ? '修改验收' : '报告审核' }}</h2>
        <p v-if="!detail.canDecide">此报告当前无法提交审核结论。</p>
        <form v-else @submit.prevent="save">
          <fieldset :disabled="busy">
            <label>审核结论<select v-model="decision" required><option value="">请选择</option><option value="APPROVED">{{ detail.reviewType === 'POST_DEFENSE' ? '验收通过' : '通过' }}</option><option value="CHANGES_REQUESTED">待修改</option></select></label>
            <label>指导意见<textarea v-model="comment" rows="6" required placeholder="请填写通过依据或需要修改的内容" /></label>
            <div class="card-footer"><span :class="characters > 1000 ? 'danger' : 'muted'">{{ characters }} / 1000 字</span><button class="button primary" :disabled="!decision || characters < 1 || characters > 1000" type="submit">提交结论</button></div>
          </fieldset>
        </form>
    </section>
    <RevisionCheck v-if="taskId && detail?.canDecide" :key="taskId" :task-id="taskId" :parent-path="detailPath" />
  </div>
</template>
