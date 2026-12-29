<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { adminReportProgress, api, advisorApi, defenseApi, notificationApi, ApiError, errorBody, type ErrorBody, type Me } from './api'
import AssistantPanel from './AssistantPanel.vue'
import LoginForm from './LoginForm.vue'
import PasswordForm from './PasswordForm.vue'
import ReportTemplate from './ReportTemplate.vue'
import AdminUsers from './AdminUsers.vue'
import AdvisorStudents from './AdvisorStudents.vue'
import AdvisorTasks from './AdvisorTasks.vue'
import AdminStudentReport from './AdminStudentReport.vue'
import Notifications from './Notifications.vue'
import StudentReport from './StudentReport.vue'
import StudentDefense from './StudentDefense.vue'
import TeacherDefense from './TeacherDefense.vue'
import DefenseReview from './DefenseReview.vue'
import AdminDefense from './AdminDefense.vue'
import ErrorNotice from './ErrorNotice.vue'
import PersonalInfo from './PersonalInfo.vue'
import PdfPreview from './PdfPreview.vue'
import DefenseOpinions from './DefenseOpinions.vue'
import {
  accountRoute, accountsPath, adminDefenseRoute, adminProgressPath, advisorStudentsPath, advisorTaskPath,
  advisorTasksPath, reportUploadTitle, splitPreviewRoute, teacherRoundPath, templatePath,
} from './workspacePaths'
import BreadcrumbNav, { type Breadcrumb } from './BreadcrumbNav.vue'
import { parseWorkspaceLocation, reportDetailPath, reportOverviewPath, reportTabs } from './reportSections'

const user = ref<Me | null>(null)
const assistant = ref<InstanceType<typeof AssistantPanel>>()
const defenseRefresh = ref(0)
const loading = ref(true)
const needsLogin = ref(false)
const error = ref<ErrorBody | null>(null)
const loginNotice = ref('')
const currentHash = ref(window.location.hash)
const preview = computed(() => splitPreviewRoute(currentHash.value))
const pageHash = computed(() => preview.value.page)
const location = computed(() => parseWorkspaceLocation(pageHash.value, user.value?.role === 'STUDENT'))
const account = computed(() => accountRoute(pageHash.value))
const defenseAdmin = computed(() => adminDefenseRoute(pageHash.value))
const taskId = computed(() => pageHash.value.match(/^#\/advisor\/tasks\/([a-f0-9-]{36})(?:\/decision)?$/)?.[1])
const advisorDecision = computed(() => pageHash.value.endsWith('/decision') && !!taskId.value)
const advisorStudent = computed(() => pageHash.value.match(/^#\/advisor\/tasks\/student\/([a-f0-9-]{36})$/)?.[1])
const advisorProfile = computed(() => pageHash.value.match(/^#\/advisor\/students\/([a-f0-9-]{36})$/)?.[1])
const adminReport = computed(() => pageHash.value.match(/^#\/admin\/students\/([a-f0-9-]{36})\/progress(?:\/(correction|history)\/([a-f0-9-]{36}))?$/))
const versionId = computed(() => pageHash.value.match(/^#\/opening-report\/detail\/versions\/([a-f0-9-]{36})$/)?.[1])
const reportUpload = computed(() => reportUploadTitle(pageHash.value, location.value.tab))
const teacherSessionId = computed(() => pageHash.value.match(/^#\/defense-teacher\/sessions\/([a-f0-9-]{36})$/)?.[1])
const teacherRound = computed(() => pageHash.value.match(/^#\/defense-teacher\/rounds\/([a-f0-9-]{36})(?:\/(publish)|\/scores\/([a-f0-9-]{36})\/return)?$/))
const teacherRoundId = computed(() => teacherRound.value?.[1])
const defensePath = computed(() => ({
  STUDENT: '#/defense', TEACHER: '#/defense-teacher/sessions', ADMIN: '#/admin/defense',
})[user.value?.role ?? 'STUDENT'])
const defenseLabel = computed(() => ({
  STUDENT: '答辩管理', TEACHER: '我的答辩场次', ADMIN: '答辩安排',
})[user.value?.role ?? 'STUDENT'])
const baseView = computed(() => {
  if (pageHash.value === '#/notifications') return 'notifications'
  if (user.value && (pageHash.value === defensePath.value
      || (user.value.role === 'TEACHER' && (teacherSessionId.value || teacherRoundId.value))
      || (user.value.role === 'ADMIN' && defenseAdmin.value))) return 'defense'
  if (user.value?.role === 'TEACHER') {
    if (pageHash.value === advisorTasksPath || taskId.value || advisorStudent.value) return 'advisor-tasks'
    if (advisorProfile.value) return 'advisor-profile'
  }
  if (user.value?.role === 'ADMIN') {
    if (adminReport.value) return 'admin-progress'
    if (pageHash.value === templatePath) return 'report-template'
    if (account.value) return 'accounts'
  }
  return location.value.page
})
const view = computed(() => preview.value.fileId ? 'pdf' : preview.value.resultId ? 'defense-opinions' : baseView.value)

async function loadPublishedResult(id: string) {
  if (user.value?.role === 'STUDENT') {
    const rounds = await defenseApi.rounds()
    return rounds.find(round => round.result?.id === id)?.result
  }
  if (user.value?.role === 'ADMIN' && adminReport.value?.[1]) {
    const data = await adminReportProgress(adminReport.value[1])
    return data.defense.rounds.find(round => round.result?.id === id)?.result
      ?? data.correctionHistory?.flatMap(round => round.previousPublications).find(result => result.id === id)
  }
  if (user.value?.role === 'TEACHER' && taskId.value) {
    const task = await advisorApi.task(taskId.value)
    return task.defenseResult?.id === id ? task.defenseResult : task.publishedRounds?.find(round => round.result?.id === id)?.result
  }
  if (user.value?.role === 'TEACHER' && teacherRoundId.value) {
    const round = await defenseApi.teacherRound(teacherRoundId.value)
    if (round.round.result?.id === id) return round.round.result
  }
}
const unread = ref(0)
const pendingReviews = ref(0)
let badgeTimer: number | undefined
async function updateBadges() {
  const account = user.value
  if (!account || needsLogin.value || document.hidden) return
  const counts = await Promise.allSettled([
    notificationApi.list(0, 1),
    account.role === 'TEACHER' ? advisorApi.tasks('PENDING') : Promise.resolve(null),
  ])
  if (user.value?.id !== account.id || needsLogin.value) return
  const [notifications, tasks] = counts
  if (notifications.status === 'fulfilled' && notifications.value) unread.value = notifications.value.unreadCount
  if (tasks.status === 'fulfilled' && tasks.value) pendingReviews.value = tasks.value.total
}
watch(() => user.value?.id, () => { unread.value = 0; pendingReviews.value = 0; void updateBadges() })
const homePath = computed(() => user.value?.role === 'STUDENT' ? reportOverviewPath : '#/home')
const loggingOut = ref(false)
const report = ref<InstanceType<typeof StudentReport> | null>(null)
const roleLabel = computed(() => ({ ADMIN: '管理员工作台', TEACHER: '老师工作台', STUDENT: '学生工作台' })[user.value?.role ?? 'STUDENT'])
const homeLabel = computed(() => ({ ADMIN: '账号与指导关系', TEACHER: '我的指导学生', STUDENT: '开题报告' })[user.value?.role ?? 'STUDENT'])

const pageBreadcrumbs = computed<Breadcrumb[]>(() => {
  const root = { label: roleLabel.value, href: homePath.value }
  if (baseView.value === 'profile') return [root, { label: '个人信息' }]
  if (baseView.value === 'notifications') return [root, { label: '站内通知' }]
  if (baseView.value === 'report-template') return [root, { label: '学校报告模板' }]
  if (baseView.value === 'accounts') return [root, { label: homeLabel.value, href: accountsPath }, { label: account.value!.title }]
  if (baseView.value === 'defense') {
    const defense = { label: defenseLabel.value, href: defensePath.value }
    if (user.value?.role === 'ADMIN' && defenseAdmin.value) return [root, defense, ...defenseAdmin.value.breadcrumbs]
    if (teacherRoundId.value) {
      const round = { label: '评审与发布', href: teacherRoundPath(teacherRoundId.value) }
      const action = teacherRound.value?.[2] ? '发布答辩结果' : teacherRound.value?.[3] ? '退回评分' : null
      return action ? [root, defense, round, { label: action }] : [root, defense, round]
    }
    return teacherSessionId.value ? [root, defense, { label: '场次与学生名单' }] : [root, defense]
  }
  if (baseView.value === 'admin-progress' && adminReport.value?.[1]) {
    const progress = { label: '学生报告进度', href: adminProgressPath(adminReport.value[1]) }
    const parents = [root, { label: homeLabel.value, href: accountsPath }, progress]
    if (adminReport.value[2] === 'correction') return [...parents, { label: '开启结果更正' }]
    if (adminReport.value[2] === 'history') return [...parents, { label: '更正历史' }]
    return parents
  }
  if (baseView.value === 'advisor-profile') return [root, { label: '我的指导学生', href: advisorStudentsPath }, { label: '学生资料' }]
  if (baseView.value === 'advisor-tasks') {
    const parents = [root, { label: '指导审核', href: advisorTasksPath }]
    if (taskId.value) {
      parents.push({ label: '报告审核', href: advisorTaskPath(taskId.value) })
      return advisorDecision.value ? [...parents, { label: '提交审核结论' }] : parents
    }
    return advisorStudent.value ? [...parents, { label: '学生提交历史' }] : parents
  }
  if (baseView.value === 'password') return [root, { label: '修改密码' }]
  if (baseView.value === 'report' && location.value.tab) {
    const tab = reportTabs.find(item => item.key === location.value.tab)!
    const parents = [root, { label: '开题报告', href: reportOverviewPath }, { label: '报告详情', href: reportDetailPath() },
      { label: tab.label, href: reportDetailPath(tab.key) }]
    if (reportUpload.value) return [...parents, { label: reportUpload.value }]
    if (versionId.value) return [...parents, { label: '版本详情' }]
    return parents
  }
  return [root, { label: homeLabel.value }]
})
const breadcrumbs = computed<Breadcrumb[]>(() => {
  if (!preview.value.fileId && !preview.value.resultId) return pageBreadcrumbs.value
  return [...pageBreadcrumbs.value.map((item, i, items) => i === items.length - 1 ? { ...item, href: pageHash.value } : item),
    { label: preview.value.fileId ? 'PDF 预览' : '评委修改意见' }]
})
function hashChanged() {
  const hash = window.location.hash
  if (currentHash.value === hash) return
  currentHash.value = hash
  if (document.scrollingElement) document.scrollingElement.scrollTop = 0
}
function navigate(path: string) {
  if (path === '#/password' && report.value?.hasUnsavedChanges && !window.confirm('报告还有尚未保存的修改，修改密码成功后需要重新登录。是否继续？')) return
  window.location.hash = path
  hashChanged()
}

function sessionExpired() {
  if (user.value) loginNotice.value = '登录已失效，请重新登录。同一账号重新登录后可继续编辑未保存的内容。'
  needsLogin.value = true
}
async function initialize() {
  loading.value = true; error.value = null
  try { user.value = await api.me(); needsLogin.value = false }
  catch (cause) {
    if (cause instanceof ApiError && cause.status === 401) needsLogin.value = true
    else error.value = errorBody(cause)
  } finally { loading.value = false }
}
function loggedIn(value: Me) {
  const userBeforeLogin = user.value
  const sameUser = user.value?.id === value.id
  user.value = value
  needsLogin.value = false
  loginNotice.value = ''
  if (!sameUser && userBeforeLogin) navigate(homePath.value)
}
async function logout() {
  if (report.value?.hasUnsavedChanges && !window.confirm('报告还有尚未保存的修改，确定退出并放弃这些修改？')) return
  loggingOut.value = true; error.value = null
  try { await api.logout(); user.value = null; needsLogin.value = true; loginNotice.value = '已退出登录' }
  catch (cause) { error.value = errorBody(cause) }
  finally { loggingOut.value = false }
}
function passwordChanged() {
  user.value = null; needsLogin.value = true
  loginNotice.value = '密码已修改，请使用新密码重新登录。'
  navigate(reportOverviewPath)
}
window.addEventListener('paperly:session-expired', sessionExpired)
window.addEventListener('hashchange', hashChanged)
onUnmounted(() => {
  window.removeEventListener('paperly:session-expired', sessionExpired)
  window.removeEventListener('hashchange', hashChanged)
  window.removeEventListener('focus', updateBadges)
  window.clearInterval(badgeTimer)
})
onMounted(() => {
  void initialize()
  window.addEventListener('focus', updateBadges)
  badgeTimer = window.setInterval(updateBadges, 15_000)
})
</script>

<template>
  <div v-if="loading" class="startup-state" role="status">正在连接工作台…</div>
  <div v-else-if="!user && error" class="startup-state"><ErrorNotice :error="error" /><button class="button primary" @click="initialize">重新连接</button></div>
  <template v-else>
    <LoginForm v-if="needsLogin || !user" :notice="loginNotice" @logged-in="loggedIn" />
    <!-- 会话过期时隐藏工作台，保留同一账号尚未保存的表单。切换账号使用 key 重建。 -->
    <div v-if="user" v-show="!needsLogin" class="app-shell">
      <aside class="sidebar"><a class="brand" :href="homePath" aria-label="PaperLy 首页"><span class="brand-mark">P</span><span class="brand-name">PaperLy</span></a><div class="workspace-label">学位论文工作台</div>
        <nav class="sidebar-nav" aria-label="主导航">
          <button :class="{ 'nav-active': view === 'profile' }" :aria-current="view === 'profile' ? 'page' : undefined" aria-label="个人信息" title="个人信息" @click="navigate('#/profile')"><span class="nav-icon" aria-hidden="true">◉</span><span class="nav-label">个人信息</span></button>
          <button :class="{ 'nav-active': ['home', 'report', 'accounts', 'admin-progress', 'advisor-profile'].includes(baseView) }" :aria-current="['home', 'report', 'accounts', 'admin-progress', 'advisor-profile'].includes(baseView) ? 'page' : undefined" :aria-label="homeLabel" :title="homeLabel" @click="navigate(homePath)"><span class="nav-icon" aria-hidden="true">▤</span><span class="nav-label">{{ homeLabel }}</span></button>
          <button v-if="user.role === 'TEACHER'" :class="{ 'nav-active': baseView === 'advisor-tasks' }" :aria-current="baseView === 'advisor-tasks' ? 'page' : undefined" aria-label="指导审核" title="指导审核" @click="navigate('#/advisor/tasks')"><span class="nav-icon" aria-hidden="true">✓</span><span class="nav-label">指导审核 <span v-if="pendingReviews">· {{ pendingReviews }}</span></span></button>
          <button :class="{ 'nav-active': baseView === 'defense' }" :aria-current="baseView === 'defense' ? 'page' : undefined" :aria-label="defenseLabel" :title="defenseLabel" @click="navigate(defensePath)"><span class="nav-icon" aria-hidden="true">▦</span><span class="nav-label">{{ defenseLabel }}</span></button>
          <button v-if="user.role === 'ADMIN'" :class="{ 'nav-active': view === 'report-template' }" :aria-current="view === 'report-template' ? 'page' : undefined" aria-label="学校报告模板" title="学校报告模板" @click="navigate(templatePath)"><span class="nav-icon" aria-hidden="true">▧</span><span class="nav-label">学校报告模板</span></button>
          <button :class="{ 'nav-active': view === 'password' }" :aria-current="view === 'password' ? 'page' : undefined" aria-label="修改密码" title="修改密码" @click="navigate('#/password')"><span class="nav-icon" aria-hidden="true">⚙</span><span class="nav-label">修改密码</span></button>
          <button aria-label="AI 助手" title="AI 助手" aria-haspopup="dialog" @click="assistant?.open()"><span class="nav-icon" aria-hidden="true">✧</span><span class="nav-label">AI 助手</span></button>
        </nav>
        <div class="sidebar-note"><span class="status-dot"></span>{{ roleLabel }}<p>让研究有序推进。</p></div>
      </aside>
      <AssistantPanel v-if="!needsLogin" :key="user.id" ref="assistant" :role="user.role" @changed="defenseRefresh++" @navigate="navigate" />
      <main><header class="topbar"><BreadcrumbNav :items="breadcrumbs" /><div class="user-menu"><button class="text-button notification-entry" :aria-label="unread ? `站内通知，${unread} 条未读` : '站内通知'" @click="navigate('#/notifications')"><span aria-hidden="true">通知</span><span v-if="unread" class="badge">{{ unread > 99 ? '99+' : unread }}</span></button><button class="welcome-user text-button" aria-label="查看个人信息" @click="navigate('#/profile')"><span class="user-avatar" aria-hidden="true">{{ user.name.slice(0, 1) }}</span><span class="welcome-text">欢迎你，{{ user.name }}</span></button><button class="text-button logout-button" :disabled="loggingOut" @click="logout">退出登录</button></div></header>
        <ErrorNotice v-if="error" :error="error" />
        <template v-if="user.role === 'STUDENT'"><StudentReport :key="user.id" ref="report" v-show="view === 'report'" :student="user" :tab="location.tab" :version-id="versionId" :upload-title="reportUpload" :visible="view === 'report' && !needsLogin" /></template>
        <template v-else-if="user.role === 'ADMIN'">
          <AdminUsers v-show="view === 'home' || view === 'accounts'" :key="user.id" :route="account" :visible="view === 'home' || view === 'accounts'" />
          <ReportTemplate v-if="view === 'report-template'" :key="user.id" />
        </template>
        <AdvisorStudents v-else :key="user.id" v-show="view === 'home' || view === 'advisor-profile'" :student-id="advisorProfile" :pending-reviews="pendingReviews" />
        <template v-if="view === 'defense'">
          <StudentDefense v-if="user.role === 'STUDENT'" :key="user.id + defenseRefresh" :student-id="user.id" />
          <AdminDefense v-else-if="user.role === 'ADMIN' && defenseAdmin" :key="user.id" :route="defenseAdmin" />
          <DefenseReview v-else-if="teacherRoundId" :key="teacherRoundId" :round-id="teacherRoundId" :publish-page="!!teacherRound?.[2]" :return-score-id="teacherRound?.[3]" />
          <TeacherDefense v-else :key="teacherSessionId ?? user.id" :session-id="teacherSessionId" />
        </template>
        <AdvisorTasks v-if="view === 'advisor-tasks'" :key="taskId ?? advisorStudent ?? 'advisor-tasks'" :task-id="taskId" :student-id="advisorStudent" :decision-page="advisorDecision" @pending="pendingReviews = $event" />
        <AdminStudentReport v-if="view === 'admin-progress' && adminReport?.[1]" :key="adminReport[1]" :student-id="adminReport[1]" :correction-round-id="adminReport[2] === 'correction' ? adminReport[3] : undefined" :history-round-id="adminReport[2] === 'history' ? adminReport[3] : undefined" />
        <PdfPreview v-if="view === 'pdf' && preview.fileId" :file-id="preview.fileId" :back-path="pageHash" />
        <DefenseOpinions v-if="view === 'defense-opinions' && preview.resultId" :key="currentHash" :result-id="preview.resultId"
          :back-path="pageHash" :load-result="loadPublishedResult" />
        <Notifications v-if="view === 'notifications'" :key="user.id" @unread="unread = $event" @open="navigate" />
        <PersonalInfo v-if="view === 'profile'" :user="user" />
        <PasswordForm v-if="view === 'password'" :key="user.id" @changed="passwordChanged" />
      </main>
    </div>
  </template>
</template>
