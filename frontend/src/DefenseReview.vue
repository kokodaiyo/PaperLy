<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ApiError, defenseApi, errorBody, type DefenseOutcome, type ErrorBody, type TeacherDefenseRound } from './api'
import { defenseOutcomes, defenseStatus, sessionTime } from './defensePresentation'
import DefenseResult from './DefenseResult.vue'
import ErrorNotice from './ErrorNotice.vue'
import ReportSummary from './ReportSummary.vue'

import { pdfPath, teacherRoundPath, teacherSessionPath } from './workspacePaths'

const props = defineProps<{ roundId: string; publishPage?: boolean; returnScoreId?: string }>()
const roundPath = computed(() => teacherRoundPath(props.roundId))
const actionPage = computed(() => props.publishPage || !!props.returnScoreId)
const data = ref<TeacherDefenseRound | null>(null)
const busy = ref(false)
const error = ref<ErrorBody | null>(null)
const notice = ref('')
const score = ref<number | ''>('')
const comment = ref('')
const outcome = ref<DefenseOutcome | ''>('')
const opinion = ref('')
const reason = ref('')
const scoringOpen = computed(() => ['IN_PROGRESS', 'AWAITING_RESULT', 'CORRECTING'].includes(data.value?.round.state ?? ''))
const editing = computed(() => scoringOpen.value && !['LOCKED', 'SUBMITTED'].includes(data.value?.myScore?.state ?? ''))
const scoreValid = computed(() => score.value === '' || (Number.isInteger(score.value) && score.value >= 0 && score.value <= 100))
const commentLength = computed(() => [...comment.value.trim()].length)
const opinionLength = computed(() => [...opinion.value.trim()].length)
const canReturn = computed(() => data.value?.leader && scoringOpen.value)
const returnReviewer = computed(() => data.value?.reviewers.find(reviewer => reviewer.score?.id === props.returnScoreId))
const options = computed(() => (Object.keys(defenseOutcomes) as DefenseOutcome[])
  .filter(value => value === 'FAIL' || (data.value?.finalScorePreview ?? 0) >= 60))

async function load(syncInputs = true) {
  data.value = await defenseApi.teacherRound(props.roundId)
  if (syncInputs) {
    score.value = data.value.myScore?.score ?? ''
    comment.value = data.value.myScore?.comment ?? ''
  }
}

async function run(action?: () => Promise<void>, success = '') {
  if (busy.value) return
  busy.value = true
  error.value = null
  notice.value = ''
  try {
    if (action) await action()
    else await load()
    notice.value = success
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 404) data.value = null
    if (cause instanceof ApiError && cause.status === 409) {
      try { await load(false) } catch { /* Keep the original error. */ }
    }
    error.value = errorBody(cause)
  } finally { busy.value = false }
}

function save(submit: boolean) {
  const input = { score: score.value === '' ? null : score.value, comment: comment.value }
  void run(async () => {
    if (submit) await defenseApi.submitScore(props.roundId, input)
    else await defenseApi.saveScore(props.roundId, input)
    await load()
  }, submit ? '评分已提交。' : '评分草稿已保存。')
}

function returnScore() {
  const id = props.returnScoreId
  if (!id || !canReturn.value || !returnReviewer.value) return
  void run(async () => {
    data.value = await defenseApi.returnScore(props.roundId, id, reason.value)
    reason.value = ''
    window.location.hash = roundPath.value
  }, '评分已退回，系统会提醒原评委。')
}

function publish() {
  const decision = outcome.value
  if (!decision || !window.confirm('确认发布本轮答辩结果？学生和指导老师将能查看发布内容。')) return
  void run(async () => {
    data.value = await defenseApi.publish(props.roundId, decision, opinion.value)
    outcome.value = ''
    opinion.value = ''
    window.location.hash = roundPath.value
  }, '答辩结果已发布。')
}

onMounted(() => run())
</script>

<template>
  <div class="content defense-content">
    <div class="page-heading">
      <div><h1>{{ publishPage ? '发布答辩结果' : returnScoreId ? '退回评分' : '答辩评审' }}</h1><p v-if="data">{{ data.studentName }} · {{ data.studentNumber }} · 第 {{ data.round.number }} 轮</p></div>
      <div class="button-row">
        <a class="button secondary" :href="actionPage ? roundPath : data ? teacherSessionPath(data.round.session.id) : '#/defense-teacher/sessions'">{{ actionPage ? '返回答辩评审' : '返回场次' }}</a>
        <button class="button secondary" :disabled="busy" @click="run(undefined)">刷新</button>
      </div>
    </div>
    <ErrorNotice :error="error" />
    <p v-if="notice" class="success-message" role="status">{{ notice }}</p>
    <p v-if="busy && !data" role="status">正在读取本轮评审…</p>
    <template v-if="data && !actionPage">
      <section class="card">
        <div class="card-heading">
          <h2>{{ data.round.session.groupName }}</h2><span class="badge">{{ defenseStatus(data.round.state) }}</span>
        </div>
        <p>{{ sessionTime(data.round.session.startsAt, data.round.session.endsAt) }} · {{ data.round.session.location }}</p>
        <a v-if="data.round.state !== 'CANCELLED'" class="button secondary" :href="pdfPath(roundPath, data.pdfFileId)" target="_blank" rel="noopener">预览本轮报告</a>
        <DefenseResult v-if="data.round.result" :result="data.round.result" :parent-path="roundPath" />
      </section>
      <ReportSummary v-if="data.round.state !== 'CANCELLED'" :key="roundId" :round-id="roundId" />
      <section class="card">
        <div class="card-heading">
          <h2>我的评分</h2><span class="badge">{{ defenseStatus(data.myScore?.state ?? 'PENDING') }}</span>
        </div>
        <p v-if="data.myScore?.state === 'RETURNED'" class="defense-opinion">退回原因：{{ data.myScore.returnReason }}</p>
        <form v-if="editing" @submit.prevent="save(true)">
          <fieldset :disabled="busy">
            <label>总分（0–100）<input v-model.number="score" type="number" min="0" max="100" step="1" /></label>
            <label>评分意见<textarea v-model="comment" rows="5" /></label>
            <div class="card-footer">
              <span class="muted">{{ commentLength }} / 1000 字</span>
              <div class="button-row">
                <button type="button" class="button secondary" :disabled="!scoreValid || commentLength > 1000" @click="save(false)">保存草稿</button>
                <button type="submit" class="button primary" :disabled="score === '' || !scoreValid || !commentLength || commentLength > 1000">提交评分</button>
              </div>
            </div>
          </fieldset>
        </form>
        <template v-else-if="data.myScore">
          <p v-if="data.myScore.score !== null">{{ data.myScore.score }} 分</p><p class="defense-opinion">{{ data.myScore.comment }}</p>
        </template>
      </section>
      <section v-if="data.leader" class="card">
        <h2>评委提交情况</h2>
        <div v-for="reviewer in data.reviewers" :key="reviewer.teacherId" class="version-row">
          <div>
            <h3>{{ reviewer.teacherName }}{{ reviewer.leader ? '（组长）' : '' }} <span class="badge">{{ defenseStatus(reviewer.state) }}</span></h3>
            <p v-if="reviewer.score">{{ reviewer.score.score }} 分</p>
            <p v-if="reviewer.score" class="defense-opinion">{{ reviewer.score.comment }}</p>
          </div>
          <a v-if="reviewer.score && canReturn" class="button secondary"
            :href="`${roundPath}/scores/${reviewer.score.id}/return`">退回评分</a>
        </div>
      </section>
      <section v-if="data.leader && scoringOpen" class="card">
        <h2>发布答辩结果</h2>
        <p v-if="data.finalScorePreview !== null">最终成绩 {{ data.finalScorePreview }} 分</p>
        <p v-if="!data.canPublish" class="muted">{{ data.round.state === 'IN_PROGRESS'
          ? '场次结束并交齐评分后可发布。' : '等待所有评委提交评分。' }}</p>
        <a v-else class="button primary" :href="`${roundPath}/publish`">发布结果</a>
      </section>
    </template>
    <section v-else-if="data && returnScoreId" class="card">
      <p v-if="!canReturn || !returnReviewer">当前评分无法退回。</p>
      <form v-else @submit.prevent="returnScore">
        <h2>{{ returnReviewer.teacherName }} · {{ returnReviewer.score?.score }} 分</h2>
        <label>退回原因<textarea v-model.trim="reason" maxlength="1000" rows="3" required /></label>
        <div class="card-footer"><button type="submit" class="button primary" :disabled="busy || !reason">确认退回</button></div>
      </form>
    </section>
    <section v-else-if="data && publishPage" class="card">
        <h2 v-if="data.finalScorePreview !== null">最终成绩 {{ data.finalScorePreview }} 分</h2>
        <p v-if="!data.canPublish">当前轮次还不能发布结果。</p>
        <form v-else @submit.prevent="publish">
          <fieldset :disabled="busy">
            <label>最终结果<select v-model="outcome" required>
              <option value="">请选择</option>
              <option v-for="value in options" :key="value" :value="value">{{ defenseOutcomes[value] }}</option>
            </select></label>
            <label>答辩组综合意见<textarea v-model="opinion" rows="5" required /></label>
            <div class="card-footer">
              <span class="muted">{{ opinionLength }} / 1000 字</span>
              <button type="submit" class="button primary" :disabled="!outcome || !options.includes(outcome) || !opinionLength || opinionLength > 1000">发布结果</button>
            </div>
          </fieldset>
        </form>
    </section>
  </div>
</template>
