<script setup lang="ts">
import DefenseHistory from './DefenseHistory.vue'
import { defenseStatus } from './defensePresentation'
import ReportMaterials from './ReportMaterials.vue'
import ReviewComment from './ReviewComment.vue'
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { api, ApiError, defenseApi, type DefenseRound, type Draft, type ErrorBody, type Plan, type Me, type ReportOverview } from './api'

import { reportTabs, reportDetailPath, reportOverviewPath, reportStatusLabel, type ReportTab } from './reportSections'

const props = withDefaults(defineProps<{ student: Me; tab?: ReportTab | null; versionId?: string; uploadTitle?: string; visible?: boolean }>(), { tab: null, visible: true })
const student = computed(() => props.student)
defineExpose({ hasUnsavedChanges: computed(() => basicDirty.value || plansDirty.value) })
const draft = ref<Draft | null>(null)
const overview = ref<ReportOverview | null>(null)
const materialsBusy = ref(false)
const reportStatus = computed(() => reportStatusLabel(overview.value?.status ?? 'DRAFT'))
const defenseRounds = ref<DefenseRound[]>([])
const defenseProgress = computed(() => overview.value?.progress ?? '')
const showDefenseProgress = computed(() => defenseProgress.value && !['NOT_SUBMITTED', 'PENDING_ADVISOR_REVIEW',
  'ADVISOR_APPROVED_AWAITING_BOOKING', 'ADVISOR_CHANGES_REQUESTED'].includes(defenseProgress.value))
watch(defenseProgress, () => {
  if (showDefenseProgress.value) void defenseApi.rounds().then(rounds => { defenseRounds.value = rounds }).catch(() => {})
})
const completed = computed(() => Object.values(overview.value?.completion ?? {}).filter(Boolean).length)
const currentTab = computed(() => props.tab ?? 'basic')
function syncOverview(value: ReportOverview) {
  overview.value = value
  if (draft.value && draft.value.revision === value.revision) {
    draft.value = { ...draft.value, editable: value.editable ?? value.status !== 'PENDING_REVIEW' }
  }
}
function openDetail(tab: ReportTab = 'basic') { window.location.hash = reportDetailPath(tab) }
function tabKeydown(event: KeyboardEvent, index: number) {
  let next = index
  if (event.key === 'ArrowRight') next = (index + 1) % reportTabs.length
  else if (event.key === 'ArrowLeft') next = (index + reportTabs.length - 1) % reportTabs.length
  else if (event.key === 'Home') next = 0
  else if (event.key === 'End') next = reportTabs.length - 1
  else return
  event.preventDefault()
  const target = reportTabs[next]!
  openDetail(target.key)
  document.getElementById(`report-tab-${target.key}`)?.focus()
}

const loading = ref(false)
const busy = ref(false)
const error = ref<ErrorBody | null>(null)
const notice = ref('')
const topic = ref('')
const reportDate = ref('')
const plans = ref<Plan[]>([])
const remoteDraft = ref<Draft | null>(null)
const hasLoaded = ref(false)
const basicDirty = computed(() => !!draft.value &&
  (topic.value !== draft.value.topic || (reportDate.value || null) !== draft.value.reportDate))
const plansDirty = computed(() => !!draft.value && JSON.stringify(plans.value) !== JSON.stringify(draft.value.plans))
const lastSaved = computed(() => draft.value ? new Date(draft.value.updatedAt).toLocaleString('zh-CN') : '')

function fieldLabel(field: string) {
  const labels: Record<string, string> = {
    topic: '课题名称', reportDate: '报告日期', expectedRevision: '草稿状态', plans: '计划表',
    startDate: '开始日期', endDate: '结束日期', work: '工作内容', outcome: '预期成果',
  }
  const match = /^plans\[(\d+)\](?:\.(\w+))?$/.exec(field)
  if (match) return `计划 ${Number(match[1]) + 1}${match[2] ? ` · ${labels[match[2]] ?? '填写内容'}` : ''}`
  return labels[field] ?? '填写内容'
}

function applyDraft(value: Draft) {
  draft.value = value
  topic.value = value.topic
  reportDate.value = value.reportDate ?? ''
  plans.value = value.plans.map(plan => ({ ...plan }))
}

async function showError(cause: unknown) {
  error.value = cause instanceof ApiError ? cause.body : {
    code: 'UNKNOWN_ERROR', message: '操作失败，输入已保留，请重试', details: [], traceId: '',
  }
  if (cause instanceof ApiError && cause.status === 409) {
    try { remoteDraft.value = await api.draft() } catch { /* 保留原冲突提示，可再次尝试读取 */ }
  }
}

async function load() {
  loading.value = true
  error.value = null
  try {
    try { applyDraft(await api.draft()) } catch (cause) {
      if (!(cause instanceof ApiError && cause.body.code === 'DRAFT_NOT_FOUND')) throw cause
      draft.value = null
    }
    remoteDraft.value = null
    hasLoaded.value = true
  } catch (cause) { await showError(cause) }
  finally { loading.value = false }
}

async function createDraft() {
  busy.value = true
  error.value = null
  try { applyDraft(await api.createDraft()); openDetail() } catch (cause) { await showError(cause) }
  finally { busy.value = false }
}

async function save(section: 'basic' | 'plans') {
  if (!draft.value || busy.value || materialsBusy.value) return
  busy.value = true
  error.value = null
  notice.value = ''
  try {
    const saved = section === 'basic'
      ? await api.saveBasicInfo(draft.value.revision, topic.value, reportDate.value || null)
      : await api.savePlans(draft.value.revision, plans.value)
    draft.value = saved
    if (section === 'basic') {
      topic.value = saved.topic
      reportDate.value = saved.reportDate ?? ''
    } else { plans.value = saved.plans.map(plan => ({ ...plan })) }
    notice.value = section === 'basic' ? '基本信息已保存' : '计划表已保存'
  } catch (cause) { await showError(cause) }
  finally { busy.value = false }
}

function resolveConflict(keepInput: boolean) {
  if (!remoteDraft.value) return
  if (keepInput) draft.value = remoteDraft.value
  else applyDraft(remoteDraft.value)
  remoteDraft.value = null
  error.value = null
  notice.value = keepInput ? '已读取最新版本，当前输入已保留。请检查后再次保存。' : '已载入服务器版本'
}

async function revealActiveTab() {
  await nextTick()
  const target = document.getElementById(`report-tab-${props.tab}`)
  const strip = target?.parentElement
  if (!target || !strip) return
  if (target.offsetLeft < strip.scrollLeft) strip.scrollLeft = target.offsetLeft
  else if (target.offsetLeft + target.offsetWidth > strip.scrollLeft + strip.clientWidth) strip.scrollLeft = target.offsetLeft + target.offsetWidth - strip.clientWidth
}
watch(() => [props.tab, draft.value?.id], () => {
  document.documentElement.scrollTop = 0
  document.body.scrollTop = 0
  void revealActiveTab()
})
window.addEventListener('resize', revealActiveTab)
onUnmounted(() => window.removeEventListener('resize', revealActiveTab))

function addPlan() { plans.value.push({ startDate: '', endDate: '', work: '', outcome: '' }) }
function warnBeforeUnload(event: BeforeUnloadEvent) {
  if (basicDirty.value || plansDirty.value) { event.preventDefault(); event.returnValue = '' }
}
window.addEventListener('beforeunload', warnBeforeUnload)
onUnmounted(() => window.removeEventListener('beforeunload', warnBeforeUnload))
onMounted(load)
</script>

<template>
  <div class="report-page"><div class="content report-content">
    <div class="page-heading report-page-heading"><div><p class="eyebrow">OPENING REPORT</p><h1>{{ uploadTitle || (versionId ? '版本详情' : tab && draft ? '开题报告详情' : '开题报告') }}</h1><p class="subtitle">{{ tab && draft ? (draft.topic || '填写报告内容，逐项准备开题材料。') : '查看本期开题报告的题目、准备状态与报告日期。' }}</p></div><a v-if="(uploadTitle || versionId) && tab" class="button secondary" :href="reportDetailPath(tab)">返回{{ versionId ? '提交记录' : '报告栏目' }}</a><a v-else-if="tab && draft" class="button secondary" :href="reportOverviewPath">返回报告列表</a><a v-else class="button secondary" href="#/defense">查看答辩进度</a></div>
    <div v-if="loading" class="empty-state" role="status">正在读取报告…</div>

        <div v-if="error" class="error-panel" role="alert">
          <strong>{{ error.message }}</strong>
          <ul v-if="error.details.length"><li v-for="detail in error.details" :key="detail.field">{{ detail.message }} <span class="field-path">{{ fieldLabel(detail.field) }}</span></li></ul>
          <small v-if="error.traceId">问题编号 {{ error.traceId }}</small>
          <button v-if="!hasLoaded" class="button secondary" :disabled="loading" @click="load">重新连接</button>
          <button v-if="error.code === 'DRAFT_REVISION_CONFLICT' && !remoteDraft" class="button secondary" :disabled="busy" @click="showError(new ApiError(409, error!))">读取最新草稿</button>
        </div>
        <section v-if="remoteDraft" class="conflict-panel">
          <h2>服务器上有更新的草稿</h2><p>最新课题名称为“{{ remoteDraft.topic || '未填写' }}”，计划共 {{ remoteDraft.plans.length }} 行。</p>
          <ol v-if="remoteDraft.plans.length"><li v-for="(plan, index) in remoteDraft.plans" :key="index">{{ plan.startDate }} 至 {{ plan.endDate }} · {{ plan.work }} · {{ plan.outcome }}</li></ol>
          <p>报告日期为 {{ remoteDraft.reportDate ?? '未填写' }}。当前输入仍保留在下方，可选择如何继续。</p>
          <div class="button-row"><button class="button secondary" @click="resolveConflict(false)">载入服务器版本</button><button class="button primary" @click="resolveConflict(true)">保留当前输入继续编辑</button></div>
        </section>
        <p v-if="notice" class="success-message" role="status">✓ {{ notice }}</p>


        <template v-if="hasLoaded">
      <section v-if="!draft && !loading" class="card report-empty-state"><div class="report-empty-icon" aria-hidden="true">▤</div><h2>还没有开题报告</h2><p>新建报告后，按标签页准备基本信息、课程、五部分 Word 和计划表。</p><button class="button primary" :disabled="busy" @click="createDraft">{{ busy ? '正在创建…' : '新建开题报告' }}</button></section>
      <template v-else-if="draft">
        <section v-show="!tab" class="card report-overview-card" aria-label="报告概况">
          <div class="report-overview-title"><div><p class="eyebrow">本期开题报告</p><h2>{{ draft.topic || '未填写课题名称' }}</h2></div><span class="badge">{{ reportStatus }}</span></div>
          <dl class="report-facts"><div><dt>报告日期</dt><dd>{{ draft.reportDate || '未填写' }}</dd></div><div><dt>最近保存</dt><dd>{{ lastSaved }}</dd></div><div><dt>材料准备</dt><dd>{{ overview ? `${completed} / 8 项已完成` : '正在读取状态…' }}</dd></div></dl>
          <div class="card-footer"><span class="muted">{{ draft.editable ? '可进入详情继续准备报告' : '可在详情中查看提交记录' }}</span><a class="button primary" :href="reportDetailPath()">查看详情</a></div>
          <p v-if="basicDirty || plansDirty" class="unsaved report-unsaved-hint">详情中有尚未保存的修改，返回对应标签页可继续编辑。</p>
        </section>
        <section v-if="!tab && overview?.latestReviewedVersion" class="card" aria-label="最新指导审核">
          <div class="card-heading"><h2>第 {{ overview.latestReviewedVersion.number }} 版审核结果</h2><span class="badge">{{ reportStatusLabel(overview.latestReviewedVersion.status) }}</span></div>
          <ReviewComment :version="overview.latestReviewedVersion" />
          <div class="button-row"><a class="button secondary" :href="`${reportDetailPath('versions')}/${overview.latestReviewedVersion.id}`">查看该版本</a><a v-if="draft.editable && overview.status === 'CHANGES_REQUESTED'" class="button primary" :href="reportDetailPath()">继续修改报告</a></div>
        </section>
        <section v-if="!tab && showDefenseProgress" class="card">
          <div class="card-heading"><h2>开题进度</h2><span class="badge">{{ defenseStatus(defenseProgress) }}</span></div>
          <a href="#/defense">查看答辩安排和后续步骤</a>
        </section>
        <DefenseHistory v-if="!tab && defenseRounds.length" :rounds="defenseRounds" :parent-path="reportOverviewPath" />
        <div v-show="!!tab" class="report-detail">
          <div v-if="!uploadTitle && !versionId" class="report-detail-meta"><span class="badge">{{ reportStatus }}</span><span>最近保存 {{ lastSaved }}</span><span v-if="basicDirty || plansDirty" class="unsaved">有尚未保存的修改</span><span v-else>所有修改已保存</span></div>
          <nav v-if="!uploadTitle && !versionId" class="report-tabs" role="tablist" aria-label="报告详情栏目"><a v-for="(item, index) in reportTabs" :id="`report-tab-${item.key}`" :key="item.key" role="tab" :aria-label="item.label" :aria-describedby="((item.key === 'basic' && basicDirty) || (item.key === 'plan' && plansDirty)) ? `report-tab-dirty-${item.key}` : undefined" :href="reportDetailPath(item.key)" :aria-selected="currentTab === item.key" :aria-controls="`report-panel-${item.key}`" :tabindex="currentTab === item.key ? 0 : -1" @keydown="tabKeydown($event, index)">{{ item.label }}<span v-if="(item.key === 'basic' && basicDirty) || (item.key === 'plan' && plansDirty)" :id="`report-tab-dirty-${item.key}`" class="tab-unsaved" aria-label="有未保存修改">•</span></a></nav>
            <section v-show="tab === 'basic'" id="report-panel-basic" class="card report-tab-panel" role="tabpanel" aria-labelledby="report-tab-basic" tabindex="0">
              <div class="card-heading"><div><h2>基本信息</h2></div><span class="muted">身份资料由管理员维护</span></div>
              <dl v-if="student" class="profile-grid"><div><dt>姓名</dt><dd>{{ student.name }}</dd></div><div><dt>学号</dt><dd>{{ student.studentNumber }}</dd></div><div><dt>学院</dt><dd>{{ student.college }}</dd></div><div><dt>专业</dt><dd>{{ student.major }}</dd></div><div><dt>班级</dt><dd>{{ student.className }}</dd></div><div><dt>指导老师</dt><dd>{{ student.supervisor ?? '尚未分配' }}</dd></div></dl>
              <form @submit.prevent="save('basic')"><fieldset :disabled="busy || materialsBusy || !!remoteDraft || draft.editable === false"><div class="form-grid"><label class="topic-field">课题名称<input v-model="topic" name="topic" maxlength="300" placeholder="请输入研究课题名称" /><span class="input-help">草稿阶段可以继续调整课题名称。</span></label><label>报告日期<input v-model="reportDate" name="reportDate" type="date" /></label></div><div class="card-footer"><span class="muted">{{ basicDirty ? '基本信息有修改' : '基本信息已同步' }}</span><button class="button primary" :disabled="!basicDirty" type="submit">{{ busy ? '正在保存…' : '保存基本信息' }}</button></div></fieldset></form>
            </section>


          <ReportMaterials :draft="draft" :tab="tab" :version-id="versionId" :upload-title="uploadTitle" :visible="visible" :dirty="basicDirty || plansDirty || busy || !!remoteDraft" @updated="draft = $event" @reload="load" @overview="syncOverview" @busy="materialsBusy = $event">
            <section v-show="tab === 'plan'" id="report-panel-plan" class="card report-tab-panel" role="tabpanel" aria-labelledby="report-tab-plan" tabindex="0">
              <div class="card-heading"><div><h2>毕业设计计划</h2></div><span class="muted">{{ plans.length }} 项计划</span></div>
              <p class="section-help">按阶段填写工作内容与预期成果，计划时间可以重叠。</p>
              <form @submit.prevent="save('plans')"><fieldset :disabled="busy || materialsBusy || !!remoteDraft || draft.editable === false">
                <div v-if="!plans.length" class="plan-empty">还没有计划，添加第一项研究安排。</div>
                <div v-for="(plan, index) in plans" :key="index" class="plan-row">
                  <div class="plan-row-heading"><h3>计划 {{ String(index + 1).padStart(2, '0') }}</h3><button class="text-button danger" type="button" :aria-label="`删除计划 ${index + 1}`" @click="plans.splice(index, 1)">删除</button></div>
                  <div class="form-grid"><label>开始日期<input v-model="plan.startDate" :aria-label="`计划 ${index + 1} 开始日期`" type="date" required /></label><label>结束日期<input v-model="plan.endDate" :aria-label="`计划 ${index + 1} 结束日期`" type="date" required :min="plan.startDate" /></label><label>工作内容<textarea v-model="plan.work" :aria-label="`计划 ${index + 1} 工作内容`" rows="3" required maxlength="2000" placeholder="这一阶段要完成什么工作？" /></label><label>预期成果<textarea v-model="plan.outcome" :aria-label="`计划 ${index + 1} 预期成果`" rows="3" required maxlength="2000" placeholder="例如调研报告、系统原型、测试记录" /></label></div>
                </div>
                <button type="button" class="add-plan" @click="addPlan">＋ 添加计划</button>
                <div class="card-footer"><span class="muted">草稿可暂存空计划，正式提交前需至少一项。</span><button class="button primary" type="submit" :disabled="!plansDirty">{{ busy ? '正在保存…' : '保存计划表' }}</button></div>
              </fieldset></form>
            </section>

          </ReportMaterials>
        </div>
      </template>
    </template>
    <footer>PaperLy <span>让研究有序推进</span></footer>
  </div></div>
</template>
