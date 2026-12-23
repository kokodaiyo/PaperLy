<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ApiError, defenseApi, errorBody, type DefenseManagement, type DefenseRound, type ErrorBody } from './api'
import { reportDetailPath } from './reportSections'
import DefenseHistory from './DefenseHistory.vue'
import ErrorNotice from './ErrorNotice.vue'
import { defenseStatus, sessionTime } from './defensePresentation'

const props = defineProps<{ studentId: string }>()
const model = ref<DefenseManagement | null>(null)
const rounds = ref<DefenseRound[]>([])
const busy = ref(false)
const error = ref<ErrorBody | null>(null)
const notice = ref('')
const assignment = computed(() => model.value?.assignment)
const eligibilityText: Record<string, string> = {
  NOT_SUBMITTED: '请先提交开题报告并通过指导老师审核。',
  PENDING_REVIEW: '最新提交的报告通过指导审核后即可预约。',
  CHANGES_REQUESTED: '请按指导意见修改报告，重新提交并通过审核。',
  IN_PROGRESS: '本轮答辩已开始，结果将在组长发布后开放。',
  AWAITING_RESULT: '本场答辩已结束，请等待组长发布结果。',
  CORRECTING: '管理员已开启更正，请等待组长重新发布。',
  COMPLETED: '你已完成开题。',
  REVISION_REQUIRED: '请查看本轮答辩意见，修改报告后重新提交。',
  AWAITING_REVISION_REVIEW: '修改版已提交，请等待指导老师验收。',
  AWAITING_FOLLOWUP_REVIEW: '修改版已提交，请等待指导老师审核。',
  AWAITING_FOLLOWUP_ASSIGNMENT: '修改版已通过审核，请等待管理员安排后续答辩。',
  AWAITING_REASSIGNMENT: '原轮次已取消，请联系管理员重新安排。',
}
function bookingStorageKey(sessionId: string) {
  return `paperly:booking:${props.studentId}:${sessionId}`
}
async function load() {
  const [management, history] = await Promise.all([defenseApi.management(), defenseApi.rounds()])
  model.value = management
  rounds.value = history
  if (management.assignment) window.sessionStorage.removeItem(bookingStorageKey(management.assignment.session.id))
}
async function run(action?: () => Promise<string>) {
  if (busy.value) return
  busy.value = true
  error.value = null
  notice.value = ''
  try {
    if (action) notice.value = await action()
    await load()
  } catch (cause) {
    error.value = errorBody(cause)
    if (action && cause instanceof ApiError && (cause.status === 409 || cause.status === 0 || cause.status >= 500)) {
      try { await load() } catch { /* Keep the original operation error visible. */ }
    }
  } finally { busy.value = false }
}
function book(sessionId: string) {
  void run(async () => {
    const storageKey = bookingStorageKey(sessionId)
    let requestKey = window.sessionStorage.getItem(storageKey)
    if (!requestKey) {
      requestKey = Array.from(crypto.getRandomValues(new Uint32Array(4)), value =>
        value.toString(16).padStart(8, '0')).join('')
      window.sessionStorage.setItem(storageKey, requestKey)
    }
    const booked = await defenseApi.book(sessionId, requestKey)
    const state = booked.state
    window.sessionStorage.removeItem(storageKey)
    return state === 'ACTIVE' ? '预约成功。' : '此前的预约状态已变化，请查看当前答辩安排。'
  })
}
function cancel(id: string) {
  if (window.confirm('确定取消当前预约？取消后，名额将开放给其他学生。')) {
    void run(async () => {
      await defenseApi.cancel(id)
      return '预约已取消。'
    })
  }
}
onMounted(() => run())
</script>

<template>
  <div class="content defense-content">
    <div class="page-heading">
      <div><h1>答辩管理</h1><p class="subtitle">答辩安排、结果与后续进度 · 北京时间</p></div>
      <button type="button" class="button secondary" :disabled="busy" @click="run()">刷新</button>
    </div>
    <ErrorNotice :error="error" />
    <p v-if="notice" role="status" class="success-message">{{ notice }}</p>
    <p v-if="busy && !model" role="status">正在读取答辩安排…</p>

    <section v-if="model && model.eligibility !== 'ELIGIBLE'" class="card">
      <div class="card-heading"><h2>开题进度</h2><span class="badge">{{ defenseStatus(model.eligibility) }}</span></div>
      <p v-if="eligibilityText[model.eligibility]">{{ eligibilityText[model.eligibility] }}</p>
      <a v-if="model.eligibility === 'REVISION_REQUIRED'" class="button primary" :href="reportDetailPath()">修改开题报告</a>
      <a v-else-if="['NOT_SUBMITTED', 'PENDING_REVIEW', 'CHANGES_REQUESTED'].includes(model.eligibility)" href="#/opening-report">查看开题报告</a>
    </section>

    <section v-if="assignment?.state === 'ACTIVE'" class="card">
      <div class="card-heading"><h2>我的答辩安排</h2><span class="badge">{{ defenseStatus(assignment.state) }}</span></div>
      <h3>第 {{ assignment.roundNumber }} 轮 · {{ assignment.session.groupName }}</h3>
      <p>{{ sessionTime(assignment.session.startsAt, assignment.session.endsAt) }} · {{ assignment.session.location }}</p>
      <div v-if="assignment.state === 'ACTIVE'" class="button-row">
        <button v-if="assignment.canCancel" class="button secondary" :disabled="busy" @click="cancel(assignment.id)">取消预约</button>
        <p v-else-if="assignment.roundNumber > 1" class="muted">如需调整后续答辩，请联系管理员。</p>
        <p v-else class="muted">距离答辩不足 72 小时，如需取消或改期请联系管理员。</p>
      </div>
    </section>

    <section v-if="model?.eligibility === 'ELIGIBLE'" class="card">
      <div class="card-heading"><h2>可预约场次</h2><span class="badge">{{ defenseStatus(model.eligibility) }}</span></div>
        <p class="muted">预约和取消均需距场次开始至少 72 小时。</p>
        <p v-if="!model.sessions.length" class="empty-state">当前没有开放的场次。请稍后刷新，或联系管理员。</p>
        <div v-for="session in model.sessions" :key="session.id" class="version-row">
          <div><h3>{{ session.groupName }}</h3><p>{{ sessionTime(session.startsAt, session.endsAt) }} · {{ session.location }}</p></div>
          <div class="button-row">
            <span class="muted">剩余 {{ session.capacity - session.assignedCount }} 个名额</span>
            <button class="button primary" :disabled="busy || session.assignedCount >= session.capacity"
              @click="book(session.id)">{{ session.assignedCount >= session.capacity ? '已满' : '预约' }}</button>
          </div>
        </div>
    </section>

    <DefenseHistory v-if="model" :rounds="rounds" parent-path="#/defense" />
  </div>
</template>
