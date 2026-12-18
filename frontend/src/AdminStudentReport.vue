<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { adminReportProgress, defenseApi, errorBody, fileUrl, type AdminStudentProgress, type ErrorBody } from './api'
import DefenseResult from './DefenseResult.vue'
import ErrorNotice from './ErrorNotice.vue'
import ReviewComment from './ReviewComment.vue'
import { reportStatusLabel } from './reportSections'
import { defenseStatus, defenseTime, sessionTime } from './defensePresentation'

import { accountsPath, adminCorrectionHistoryPath, adminCorrectionPath, adminProgressPath, pdfPath } from './workspacePaths'

const props = defineProps<{ studentId: string; correctionRoundId?: string; historyRoundId?: string }>()
const progressPath = computed(() => adminProgressPath(props.studentId))
const data = ref<AdminStudentProgress | null>(null)
const error = ref<ErrorBody | null>(null)
const busy = ref(false)
const history = computed(() => data.value?.correctionHistory?.find(entry => entry.roundId === props.historyRoundId))
const correctionRound = computed(() => data.value?.defense.rounds.find(round => round.id === props.correctionRoundId))
const canCorrect = computed(() => data.value?.defense.status !== 'CORRECTING' && correctionRound.value?.state === 'PUBLISHED')
const reason = ref('')
const notice = ref('')
async function correct() {
  if (!props.correctionRoundId || !canCorrect.value || busy.value || !reason.value.trim()) return
  if (!window.confirm('开启更正后，学生将暂时看不到当前结果，已安排的后续场次会取消。确定继续？')) return
  busy.value = true
  error.value = null
  notice.value = ''
  try {
    await defenseApi.correct(props.correctionRoundId, reason.value)
    reason.value = ''
    await load(data.value?.versions.page)
    notice.value = '已开启结果更正，请由原评委和组长处理。'
    window.location.hash = progressPath.value
  } catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
async function load(page = 0) {
  busy.value = true
  error.value = null
  try { data.value = await adminReportProgress(props.studentId, page) }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
onMounted(() => load())
watch(() => props.correctionRoundId, () => { reason.value = ''; error.value = null })
</script>

<template>
  <div class="content">
    <div class="page-heading"><div><h1>{{ correctionRoundId ? '开启结果更正' : historyRoundId ? '更正历史' : '学生报告进度' }}</h1><p v-if="data" class="subtitle">{{ data.studentName }} · {{ data.studentNumber }} · 指导老师 {{ data.advisorName || '尚未分配' }}</p></div>
      <a class="button secondary" :href="correctionRoundId || historyRoundId ? progressPath : accountsPath">{{ correctionRoundId || historyRoundId ? '返回学生进度' : '返回账号列表' }}</a>
    </div>
    <ErrorNotice :error="error" />
    <p v-if="notice" class="success-message" role="status">{{ notice }}</p>
    <p v-if="busy" role="status">正在读取报告进度…</p>
    <section v-if="correctionRoundId && data" class="card">
      <p v-if="!canCorrect">本轮当前无法开启更正。</p>
      <form v-else @submit.prevent="correct">
        <h2>第 {{ correctionRound?.number }} 轮答辩</h2>
        <label>更正原因<textarea v-model.trim="reason" rows="3" maxlength="1000" required /></label>
        <div class="card-footer"><button type="submit" class="button primary" :disabled="busy || !reason">确认开启更正</button></div>
      </form>
    </section>
    <template v-else-if="historyRoundId && data">
      <section v-if="history" class="card">
        <h2>更正记录</h2>
        <p v-for="event in history.corrections" :key="event.occurredAt" class="defense-opinion">{{ defenseTime(event.occurredAt) }} · {{ event.actorName }} · {{ event.reason }}</p>
      </section>
      <section v-if="history?.previousPublications.length" class="card">
        <h2>历次发布</h2>
        <DefenseResult v-for="result in history.previousPublications" :key="result.id" :result="result"
          :parent-path="adminCorrectionHistoryPath(studentId, historyRoundId)" />
      </section>
      <p v-if="!history" class="muted">本轮暂无更正记录。</p>
    </template>
    <template v-else-if="data">
    <section v-if="data.defense" class="card">
      <div class="card-heading"><h2>答辩进度</h2><span class="badge">{{ defenseStatus(data.defense.status) }}</span></div>
      <p v-if="data.defense.assignment">
        {{ data.defense.assignment.session.groupName }} · {{ sessionTime(data.defense.assignment.session.startsAt, data.defense.assignment.session.endsAt) }} · {{ data.defense.assignment.session.location }}
      </p>
      <p v-if="['AWAITING_FOLLOWUP_ASSIGNMENT', 'AWAITING_REASSIGNMENT'].includes(data.defense.status)"><a class="button primary" href="#/admin/defense">前往场次安排答辩</a></p>
      <article v-for="round in data.defense.rounds" :key="round.id">
        <div class="version-row">
          <div><h3>第 {{ round.number }} 轮 · {{ round.session.groupName }}</h3>
            <p>{{ sessionTime(round.session.startsAt, round.session.endsAt) }} · {{ round.session.location }}</p></div>
          <span class="badge">{{ defenseStatus(round.state) }}</span>
        </div>
        <DefenseResult v-if="round.result" :result="round.result" :parent-path="progressPath" />
        <p v-if="data.correctionHistory?.some(entry => entry.roundId === round.id)">
          <a :href="adminCorrectionHistoryPath(studentId, round.id)">查看更正记录和历次发布</a>
        </p>
        <p v-if="round.cancellationReason">取消原因：{{ round.cancellationReason }}</p>
        <a v-if="data.defense.status !== 'CORRECTING' && round.state === 'PUBLISHED'" class="button secondary"
          :href="adminCorrectionPath(studentId, round.id)">开启结果更正</a>
      </article>
    </section>
    <section v-if="data" class="card">
      <div class="card-heading"><h2>正式提交记录</h2><span class="badge">{{ reportStatusLabel(data.status) }}</span></div>
      <p v-if="!data.versions.total" class="empty-state">该生还没有提交正式报告。</p>
      <div v-for="version in data.versions.items" :key="version.id" class="version-row">
        <div><h3>第 {{ version.number }} 版 · {{ reportStatusLabel(version.status) }}</h3><p>{{ version.snapshot.data.basicInfo.topic }} · {{ new Date(version.submittedAt).toLocaleString('zh-CN') }}</p><ReviewComment :version="version" /></div>
        <div class="button-row">
          <a class="button secondary" :href="pdfPath(progressPath, version.pdfFileId)" target="_blank" rel="noopener">预览报告</a>
          <a :href="fileUrl(version.wordFileId, true)">Word</a><a :href="fileUrl(version.pdfFileId, true)">PDF</a>
        </div>
      </div>
      <div v-if="data.versions.total > data.versions.size" class="pagination">
        <button class="button secondary" :disabled="busy || data.versions.page === 0" @click="load(data.versions.page - 1)">上一页</button>
        <span>第 {{ data.versions.page + 1 }} 页</span>
        <button class="button secondary" :disabled="busy || (data.versions.page + 1) * data.versions.size >= data.versions.total" @click="load(data.versions.page + 1)">下一页</button>
      </div>
    </section>
    </template>
  </div>
</template>
