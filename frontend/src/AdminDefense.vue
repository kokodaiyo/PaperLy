<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  ApiError, api, defenseApi, errorBody, type DefenseAssignment, type DefenseGroup, type DefenseGroupInput,
  type DefenseOverview, type DefenseSession, type DefenseSessionInput, type ErrorBody, type User,
} from './api'
import ErrorNotice from './ErrorNotice.vue'
import { defenseStatus, defenseTime, inputTime, sessionTime } from './defensePresentation'

import {
  adminGroupsPath, adminSessionPath, adminSessionsPath, adminTeacherWorkPath, type AdminDefenseRoute,
  type AssignmentAction, type SessionAction,
} from './workspacePaths'

const props = defineProps<{ route: AdminDefenseRoute }>()
const tab = computed(() => props.route.tab)
const editing = computed(() => !!(props.route.groupEditor || props.route.sessionEditor || props.route.assignmentEditor))
const listPage = computed(() => !editing.value && !props.route.sessionId)
const title = computed(() => props.route.breadcrumbs.at(-1)?.label ?? '答辩安排')
const returnPath = computed(() => props.route.sessionId ? adminSessionPath(props.route.sessionId)
  : tab.value === 'groups' ? adminGroupsPath : adminSessionsPath)
const groups = ref<DefenseGroup[]>([])
const sessions = ref<DefenseSession[]>([])
const overview = ref<DefenseOverview | null>(null)
const selectedId = computed(() => props.route.sessionId ?? '')
const roster = ref<DefenseAssignment[]>([])
const selected = computed(() => sessions.value.find(session => session.id === selectedId.value))
const targets = computed(() => sessions.value.filter(session => session.id !== selectedId.value && editable(session)))
const busy = ref(false)
const error = ref<ErrorBody | null>(null)
const notice = ref('')

const groupForm = ref<DefenseGroupInput | null>(null)
const groupId = ref<string>()
const teacherSearch = ref('')
const teacherMatches = ref<User[]>([])
const teacherOptions = ref<Record<string, { name: string; loginName: string }>>({})
const teacherSearched = ref(false)

const sessionEditor = ref<SessionAction | null>(null)
const sessionForm = ref<DefenseSessionInput | null>(null)
const targetSessionId = ref('')
const sessionReason = ref('')
const assignmentEditor = ref<AssignmentAction | null>(null)
const assignment = ref<DefenseAssignment | null>(null)
const studentId = ref('')
const studentSearch = ref('')
const assignmentProgress = ref('')
const studentMatches = ref<User[]>([])
const studentSearched = ref(false)
const assignmentDestination = ref('')
const assignmentReason = ref('')
const notifyStudent = ref(true)

function editable(session: DefenseSession) {
  return session.state === 'SCHEDULED' && Date.parse(session.startsAt) > Date.now()
}
async function load() {
  const route = props.route
  const [groupList, sessionList, counts, assignments] = await Promise.all([
    defenseApi.groups(), defenseApi.sessions(), defenseApi.overview(),
    route.sessionId ? defenseApi.assignments(route.sessionId) : Promise.resolve([]),
  ])
  if (props.route !== route) return
  groups.value = groupList
  sessions.value = sessionList
  overview.value = counts
  roster.value = assignments
}
async function run(work: () => Promise<void>, message = '') {
  if (busy.value) return
  busy.value = true
  error.value = null
  notice.value = ''
  try { await work(); notice.value = message }
  catch (cause) {
    error.value = errorBody(cause)
    if (cause instanceof ApiError && cause.status === 409) {
      try { await load() } catch { /* Keep the operation error and form input. */ }
    }
  } finally { busy.value = false }
}
function editGroup(group?: DefenseGroup) {
  groupId.value = group?.id
  groupForm.value = {
    name: group?.name ?? '', leaderId: group?.leaderId ?? '', memberIds: group?.members.map(t => t.id) ?? [],
    reason: group ? '' : undefined,
  }
  teacherSearch.value = ''
  teacherMatches.value = []
  teacherSearched.value = false
  teacherOptions.value = Object.fromEntries(group?.members.map(t => [t.id, t]) ?? [])
}
function searchTeachers() {
  void run(async () => {
    const result = await api.users({ role: 'TEACHER', enabled: 'true', q: teacherSearch.value.trim(), size: 30 })
    teacherMatches.value = result.items
    teacherSearched.value = true
    for (const teacher of result.items) teacherOptions.value[teacher.id] = teacher
  })
}
function toggleTeacher(id: string) {
  if (!groupForm.value) return
  const form = groupForm.value
  if (form.memberIds.includes(id)) {
    form.memberIds = form.memberIds.filter(member => member !== id)
    if (form.leaderId === id) form.leaderId = ''
  } else form.memberIds.push(id)
}
function saveGroup() {
  if (!groupForm.value) return
  const form = groupForm.value
  void run(async () => {
    await defenseApi.saveGroup(form, groupId.value)
    window.location.hash = adminGroupsPath
  }, '答辩组已保存。')
}
function editSession(action: SessionAction) {
  const active = action === 'create' ? undefined : selected.value
  const start = active ? inputTime(active.startsAt) : ''
  sessionEditor.value = action
  assignmentEditor.value = null
  sessionReason.value = ''
  targetSessionId.value = ''
  sessionForm.value = {
    groupId: active?.groupId ?? groups.value[0]?.id ?? '', date: start.slice(0, 10),
    period: start.endsWith('14:00') ? 'AFTERNOON' : 'MORNING', location: active?.location ?? '',
    bookingOpensAt: active ? inputTime(active.bookingOpensAt) : '',
    bookingClosesAt: active ? inputTime(active.bookingClosesAt) : '',
  }
}
function saveSession() {
  if (!sessionForm.value || !sessionEditor.value) return
  const action = sessionEditor.value
  const payload = {
    ...sessionForm.value,
    bookingOpensAt: new Date(sessionForm.value.bookingOpensAt + '+08:00').toISOString(),
    bookingClosesAt: new Date(sessionForm.value.bookingClosesAt + '+08:00').toISOString(),
  }
  void run(async () => {
    const result = action === 'postpone'
      ? await defenseApi.postpone(selectedId.value, { schedule: payload, reason: sessionReason.value })
      : await defenseApi.saveSession({ ...payload, reason: sessionReason.value || undefined }, action === 'edit' ? selectedId.value : undefined)
    window.location.hash = adminSessionPath(result.id)
  }, action === 'postpone' ? '场次已延期。' : '场次已保存。')
}
function transfer() {
  void run(async () => {
    const result = await defenseApi.postpone(selectedId.value, { targetSessionId: targetSessionId.value, reason: sessionReason.value })
    window.location.hash = adminSessionPath(result.id)
  }, '整场安排已移至目标场次。')
}
function editAssignment(action: AssignmentAction, row: DefenseAssignment | null = null) {
  assignmentEditor.value = action
  assignment.value = row
  sessionEditor.value = null
  studentSearch.value = ''
  assignmentProgress.value = ''
  studentMatches.value = []
  studentSearched.value = false
  studentId.value = ''
  assignmentDestination.value = ''
  assignmentReason.value = ''
  notifyStudent.value = true
}
function searchStudents() {
  void run(async () => {
    const result = await api.users({ role: 'STUDENT', enabled: 'true', q: studentSearch.value.trim(), progress: assignmentProgress.value, size: 30 })
    studentMatches.value = result.items
    studentSearched.value = true
    studentId.value = result.items.length === 1 ? result.items[0]!.id : ''
  })
}
function saveAssignment() {
  const action = assignmentEditor.value
  const id = assignment.value?.id
  void run(async () => {
    if (action === 'assign') await defenseApi.assign(studentId.value, selectedId.value, assignmentReason.value)
    if (action === 'move' && id) await defenseApi.move(id, assignmentDestination.value, assignmentReason.value, notifyStudent.value)
    if (action === 'cancel' && id) await defenseApi.cancelAssignment(id, assignmentReason.value, notifyStudent.value)
    window.location.hash = returnPath.value
  }, action === 'cancel' ? '安排已取消，名额已释放。' : '学生安排已保存。')
}
watch(() => props.route, async route => {
  groupForm.value = null
  sessionEditor.value = null
  assignmentEditor.value = null
  roster.value = []
  busy.value = true
  error.value = null
  try {
    await load()
    if (props.route !== route) return
    if (route.groupEditor) {
      const group = groups.value.find(item => item.id === route.groupEditor?.id)
      if (route.groupEditor.id && !group) throw new ApiError(404, { code: 'NOT_FOUND', message: '找不到该答辩安排', details: [], traceId: '' })
      editGroup(group)
    }
    if (route.sessionEditor) editSession(route.sessionEditor)
    if (route.assignmentEditor) {
      const row = roster.value.find(item => item.id === route.assignmentId)
      if (route.assignmentId && !row) throw new ApiError(404, { code: 'NOT_FOUND', message: '找不到该答辩安排', details: [], traceId: '' })
      editAssignment(route.assignmentEditor, row ?? null)
    }
  } catch (cause) {
    if (props.route === route) error.value = errorBody(cause)
  } finally {
    if (props.route === route) busy.value = false
  }
}, { immediate: true })
</script>

<template>
  <div class="content defense-content">
    <div class="page-heading">
      <h1>{{ title }}</h1>
      <a v-if="!listPage" class="button secondary" :href="editing ? returnPath : adminSessionsPath">{{ editing ? '取消并返回' : '返回场次列表' }}</a>
      <button v-else class="button secondary" :disabled="busy" @click="run(load)">刷新</button>
    </div>
    <ErrorNotice :error="error" />
    <p v-if="notice" role="status" class="success-message">{{ notice }}</p>
    <p v-if="busy && (listPage ? !overview : !groupForm && !sessionEditor && !assignmentEditor)" role="status">正在读取答辩安排…</p>
    <div v-if="listPage && overview" class="defense-counts">
      <span v-for="count in overview.students" :key="count.status"><strong>{{ count.count }}</strong> {{ defenseStatus(count.status) }}</span>
    </div>
    <nav v-if="listPage" class="button-row defense-nav" aria-label="答辩设置">
      <a class="button" :class="tab === 'sessions' ? 'primary' : 'secondary'" :aria-current="tab === 'sessions' ? 'page' : undefined" :href="adminSessionsPath">场次与名单</a>
      <a class="button" :class="tab === 'groups' ? 'primary' : 'secondary'" :aria-current="tab === 'groups' ? 'page' : undefined" :href="adminGroupsPath">答辩组</a>
      <a class="button" :class="tab === 'teachers' ? 'primary' : 'secondary'" :aria-current="tab === 'teachers' ? 'page' : undefined" :href="adminTeacherWorkPath">老师评审进度</a>
    </nav>
    <section v-if="listPage && tab === 'teachers'" class="card">
      <h2>老师评审进度</h2>
      <p v-if="!overview?.teacherWork?.length" class="empty-state">暂无评审安排。</p>
      <div v-for="teacher in overview?.teacherWork" :key="teacher.teacherNumber" class="version-row">
        <div><h3>{{ teacher.teacherName }} · {{ teacher.teacherNumber }}</h3>
          <p>待开始 {{ teacher.scheduledSessions }} 场 · 待评分 {{ teacher.pendingScores }} 项 · 已提交 {{ teacher.submittedScores }} 项 · 待发布 {{ teacher.readyToPublish }} 项</p>
        </div>
      </div>
    </section>
    <template v-else-if="tab === 'groups'">
      <section v-if="listPage" class="card">
        <div class="card-heading"><h2>答辩组</h2><div class="button-row">
          <a :href="defenseApi.exportUrl('groups')">导出答辩组</a>
          <a class="button primary" :href="`${adminGroupsPath}/new`">新建答辩组</a>
        </div></div>
        <p v-if="!groups.length && !busy" class="empty-state">暂无答辩组。</p>
        <div v-for="group in groups" :key="group.id" class="version-row">
          <div><h3>{{ group.name }}</h3><p>{{ group.members.map(t => t.name + (t.leader ? '（组长）' : '') + (t.enabled ? '' : '（已停用）')).join('、') }}</p></div>
          <a class="button secondary" :href="`${adminGroupsPath}/${group.id}/edit`">编辑成员</a>
        </div>
      </section>
      <section v-else-if="groupForm" class="card">
        <form class="defense-form" @submit.prevent="saveGroup">
          <fieldset class="form-grid" :disabled="busy">
            <label>组名<input v-model.trim="groupForm.name" maxlength="100" required /></label>
            <label><span id="defense-leader-label">组长</span><select v-model="groupForm.leaderId" aria-labelledby="defense-leader-label" required><option value="">从已选老师中选择</option>
              <option v-for="member in groupForm.memberIds" :key="member" :value="member">{{ teacherOptions[member]?.name }} · {{ teacherOptions[member]?.loginName }}</option>
            </select></label>
            <label class="topic-field">搜索老师<input v-model="teacherSearch" placeholder="姓名或工号" @keydown.enter.prevent="searchTeachers" /></label>
            <div class="button-row topic-field"><button type="button" class="button secondary" @click="searchTeachers">查找老师</button></div>
            <div v-if="teacherMatches.length" class="button-row topic-field" aria-label="搜索结果">
              <button v-for="teacher in teacherMatches" :key="teacher.id" type="button" class="button secondary" @click="toggleTeacher(teacher.id)">
                {{ groupForm.memberIds.includes(teacher.id) ? '移除' : '添加' }} {{ teacher.name }} · {{ teacher.loginName }}
              </button>
            </div>
            <p v-else-if="teacherSearched" class="muted topic-field">没有匹配的启用老师。</p>
            <div class="button-row topic-field" aria-label="已选成员">
              <span>已选成员</span>
              <button v-for="member in groupForm.memberIds" :key="member" type="button" class="button secondary"
                @click="toggleTeacher(member)">移除 {{ teacherOptions[member]?.name }} · {{ teacherOptions[member]?.loginName }}</button>
            </div>
            <label v-if="groupId" class="topic-field">调整原因<textarea v-model.trim="groupForm.reason" required maxlength="1000" /></label>
            <div class="button-row topic-field"><button class="button primary" type="submit">保存答辩组</button>
              <a class="button secondary" :href="returnPath">返回答辩组</a></div>
          </fieldset>
        </form>
      </section>
    </template>

    <template v-else>
      <section v-if="listPage" class="card">
        <div class="card-heading"><h2>答辩场次</h2><div class="button-row">
          <a :href="defenseApi.exportUrl('assignments')">导出名单</a><a :href="defenseApi.exportUrl('progress')">导出进度</a>
          <a :href="defenseApi.exportUrl('students')">导出学生</a>
          <a v-if="groups.length" class="button primary" :href="`${adminSessionsPath}/new`">新建场次</a>
        </div></div>
        <p v-if="!sessions.length && !busy" class="empty-state">{{ groups.length ? '暂无答辩场次。' : '请先在“答辩组”添加老师和组长。' }}</p>
        <div v-for="session in sessions" :key="session.id" class="version-row">
          <div><h3>{{ session.groupName }} <span class="badge">{{ defenseStatus(session.state) }}</span></h3>
            <p>{{ sessionTime(session.startsAt, session.endsAt) }} · {{ session.location }} · {{ session.assignedCount }}/{{ session.capacity }} 人</p></div>
          <a class="button secondary" :href="adminSessionPath(session.id)">查看安排</a>
        </div>
      </section>
      <section v-else-if="selected && !editing" class="card">
        <div class="card-heading"><div><h2>{{ selected.groupName }} · 场次安排</h2>
          <p class="muted">预约窗口 {{ defenseTime(selected.bookingOpensAt) }} 至 {{ defenseTime(selected.bookingClosesAt) }}</p></div>
          <div v-if="editable(selected)" class="button-row">
            <a class="button primary" :href="`${returnPath}/assign`">安排学生</a>
            <a class="button secondary" :href="`${returnPath}/edit`">调整场次</a>
            <a class="button secondary" :href="`${returnPath}/postpone`">整场延期</a>
            <a v-if="targets.length" class="button secondary" :href="`${returnPath}/transfer`">整场移至其他场次</a>
          </div>
        </div>
        <p v-if="!roster.length && !busy" class="empty-state">暂无预约或安排。</p>
        <div v-for="row in roster" :key="row.id" class="version-row">
          <div><h3>{{ row.studentName }} · {{ row.studentNumber }} <span class="badge">{{ defenseStatus(row.roundState ?? row.state) }}</span></h3>
            <p>第 {{ row.roundNumber }} 轮</p>
            <p>{{ row.source === 'ADMIN' ? '管理员安排' : '学生预约' }} · {{ defenseTime(row.createdAt) }}</p>
            <p v-if="row.reason">安排原因：{{ row.reason }}</p><p v-if="row.cancellationReason">取消原因：{{ row.cancellationReason }}</p>
          </div>
          <div class="button-row">
            <a :href="`#/admin/students/${row.studentId}/progress`">查看进度</a>
            <template v-if="row.state === 'ACTIVE' && editable(selected)">
              <a v-if="targets.length" class="button secondary" :href="`${returnPath}/assignments/${row.id}/move`">改排</a>
            </template>
            <a v-if="row.state === 'ACTIVE' || ['IN_PROGRESS', 'AWAITING_RESULT'].includes(row.roundState ?? '')"
              class="button secondary" :href="`${returnPath}/assignments/${row.id}/cancel`">取消安排</a>
          </div>
        </div>
      </section>
      <section v-else-if="sessionEditor && sessionForm" class="card">
        <form class="defense-form" @submit.prevent="sessionEditor === 'transfer' ? transfer() : saveSession()">
          <fieldset class="form-grid" :disabled="busy">
            <label v-if="sessionEditor === 'transfer'" class="topic-field"><span id="defense-transfer-label">目标场次</span><select v-model="targetSessionId" aria-labelledby="defense-transfer-label" required>
              <option value="">请选择</option><option v-for="target in targets" :key="target.id" :value="target.id">
                {{ target.groupName }} · {{ defenseTime(target.startsAt) }} · 剩余 {{ target.capacity - target.assignedCount }} 人</option>
            </select></label>
            <template v-else>
              <label><span id="defense-session-group-label">答辩组</span><select v-model="sessionForm.groupId" aria-labelledby="defense-session-group-label" required :disabled="sessionEditor === 'postpone'">
                <option v-for="group in groups" :key="group.id" :value="group.id">{{ group.name }}</option></select></label>
              <label>答辩地点<input v-model.trim="sessionForm.location" required maxlength="200" /></label>
              <label>答辩日期<input v-model="sessionForm.date" type="date" required /></label>
              <label><span id="defense-period-label">时段</span><select v-model="sessionForm.period" aria-labelledby="defense-period-label"><option value="MORNING">上午 09:00–12:00</option>
                <option value="AFTERNOON">下午 14:00–17:00</option></select></label>
              <label>预约开放时间<input v-model="sessionForm.bookingOpensAt" type="datetime-local" required /></label>
              <label>预约截止时间<input v-model="sessionForm.bookingClosesAt" type="datetime-local" required /></label>
            </template>
            <label v-if="sessionEditor !== 'create'" class="topic-field">调整原因<textarea v-model.trim="sessionReason" maxlength="1000" required /></label>
            <p v-if="sessionEditor === 'edit'" class="muted topic-field">普通调整由管理员私下通知。需要系统通知所有受影响人员时，请使用整场延期。</p>
            <div class="button-row topic-field"><button class="button primary" type="submit">确认保存</button>
              <a class="button secondary" :href="returnPath">返回</a></div>
          </fieldset>
        </form>
      </section>
      <section v-else-if="assignmentEditor" class="card">
        <form class="defense-form" @submit.prevent="saveAssignment">
          <fieldset class="form-grid" :disabled="busy">
            <p v-if="assignment" class="topic-field">{{ assignment.studentName }} · {{ assignment.studentNumber }}</p>
            <template v-if="assignmentEditor === 'assign'">
              <label>搜索学生<input v-model="studentSearch" placeholder="姓名或学号" @keydown.enter.prevent="searchStudents" /></label>
              <label>答辩进度<select v-model="assignmentProgress">
                <option value="">全部进度</option><option value="ELIGIBLE">审核通过待首次答辩</option>
                <option value="AWAITING_FOLLOWUP_ASSIGNMENT">待安排后续答辩</option>
                <option value="AWAITING_REASSIGNMENT">待重新安排答辩</option>
              </select></label>
              <div class="button-row"><button type="button" class="button secondary" @click="searchStudents">查找学生</button></div>
              <label v-if="studentMatches.length" class="topic-field"><span id="defense-student-label">学生</span><select v-model="studentId" aria-labelledby="defense-student-label" required>
                <option value="">请选择学生</option>
                <option v-for="student in studentMatches" :key="student.id" :value="student.id">{{ student.name }} · {{ student.loginName }}</option>
              </select></label>
              <p v-else-if="studentSearched" class="muted topic-field">没有匹配的启用学生。</p>
            </template>
            <label v-if="assignmentEditor === 'move'" class="topic-field"><span id="defense-destination-label">场次</span><select v-model="assignmentDestination" aria-labelledby="defense-destination-label" required>
              <option value="">请选择目标场次</option>
              <option v-for="target in targets" :key="target.id" :value="target.id" :disabled="target.assignedCount >= target.capacity">
                {{ target.groupName }} · {{ defenseTime(target.startsAt) }} · 剩余 {{ target.capacity - target.assignedCount }} 人</option>
            </select></label>
            <label class="topic-field">处理原因<textarea v-model.trim="assignmentReason" maxlength="1000" required /></label>
            <label v-if="assignmentEditor !== 'assign'" class="defense-checkbox topic-field">
              <input v-model="notifyStudent" type="checkbox" /> 向学生发送站内通知</label>
            <div class="button-row topic-field">
              <button class="button primary" type="submit" :disabled="assignmentEditor === 'assign' && !studentId">
                {{ assignmentEditor === 'cancel' ? '确认取消安排' : '确认安排' }}</button>
              <a class="button secondary" :href="returnPath">返回场次安排</a>
            </div>
          </fieldset>
        </form>
      </section>
    </template>
  </div>
</template>
