<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { adminReportProgress, api, errorBody, type CreateUser, type ErrorBody, type Page, type User } from './api'
import ErrorNotice from './ErrorNotice.vue'
import AccountImport from './AccountImport.vue'
import { defenseStatus } from './defensePresentation'
import { accountsPath, adminProgressPath, assignAdvisorPath, createAccountPath, importAccountsPath, type AccountRoute } from './workspacePaths'

const props = defineProps<{ route?: AccountRoute; visible: boolean }>()
const compact = window.matchMedia?.('(max-width: 680px), (max-height: 680px)')
const pageSize = ref(compact?.matches ? 3 : 5)
const data = ref<Page<User>>({ items: [], total: 0, page: 0, size: pageSize.value })
const pageCount = computed(() => Math.max(1, Math.ceil(data.value.total / data.value.size)))
const role = ref('')
const enabled = ref('')
const progress = ref('')
const progressOptions = ['NOT_SUBMITTED', 'PENDING_REVIEW', 'CHANGES_REQUESTED', 'ELIGIBLE', 'BOOKED', 'IN_PROGRESS',
  'AWAITING_RESULT', 'CORRECTING', 'REVISION_REQUIRED', 'AWAITING_REVISION_REVIEW', 'AWAITING_FOLLOWUP_REVIEW',
  'AWAITING_FOLLOWUP_ASSIGNMENT', 'AWAITING_REASSIGNMENT', 'COMPLETED']
const q = ref('')
const busy = ref(false)
const error = ref<ErrorBody | null>(null)
const notice = ref('')
const form = ref<CreateUser>({ loginName: '', name: '', role: 'STUDENT', college: '', major: '', className: '' })
const assigning = ref<{ id: string; name: string; loginName: string; supervisor: string | null } | null>(null)
const teachers = ref<Page<User>>({ items: [], total: 0, page: 0, size: 20 })
const teacherQuery = ref('')
const roleName: Record<string, string> = { STUDENT: '学生', TEACHER: '老师', ADMIN: '管理员' }

let filters: Parameters<typeof api.users>[0] = {}
let request = 0
let needsReload = true
async function load(page = data.value.page) {
  const id = ++request
  busy.value = true; error.value = null
  try {
    const result = await api.users({ ...filters, page, size: pageSize.value })
    if (request !== id) return
    const last = Math.max(0, Math.ceil(result.total / result.size) - 1)
    if (page > last) { await load(last); return }
    data.value = result
    needsReload = false
  } catch (cause) { if (request === id) error.value = errorBody(cause) }
  finally { if (request === id) busy.value = false }
}
function searchAccounts() {
  filters = { role: role.value, enabled: enabled.value, q: q.value.trim(),
    progress: role.value === 'TEACHER' || role.value === 'ADMIN' ? undefined : progress.value }
  void load(0)
}
function resizePage(event: MediaQueryListEvent) {
  pageSize.value = event.matches ? 3 : 5
  if (!props.visible || props.route) { needsReload = true; return }
  void load(Math.floor(data.value.page * data.value.size / pageSize.value))
}
async function create() {
  busy.value = true; error.value = null; notice.value = ''
  try {
    const body = form.value.role === 'STUDENT' ? { ...form.value } : { loginName: form.value.loginName, name: form.value.name, role: form.value.role }
    await api.createUser(body)
    form.value = { loginName: '', name: '', role: 'STUDENT', college: '', major: '', className: '' }
    notice.value = '账号已创建，初始密码为 123456。请私下通知使用者。'
    data.value.page = 0
    needsReload = true
    window.location.hash = accountsPath
  } catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
async function searchTeachers(page = 0) {
  busy.value = true; error.value = null
  try { teachers.value = await api.users({ role: 'TEACHER', enabled: 'true', q: teacherQuery.value, page, size: pageSize.value }) }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
async function openAssignment(id: string) {
  assigning.value = data.value.items.find(user => user.id === id) ?? null
  teacherQuery.value = ''
  if (!assigning.value) {
    busy.value = true
    try {
      const student = await adminReportProgress(id)
      if (props.route?.studentId !== id) return
      assigning.value = { id, name: student.studentName, loginName: student.studentNumber, supervisor: student.advisorName }
    } catch (cause) {
      if (props.route?.studentId === id) error.value = errorBody(cause)
      return
    } finally { if (props.route?.studentId === id) busy.value = false }
  }
  await searchTeachers()
}
async function assign(teacher: User) {
  if (!assigning.value) return
  busy.value = true; error.value = null; notice.value = ''
  try {
    await api.assignAdvisor(assigning.value.id, teacher.id)
    assigning.value = null
    notice.value = '指导关系已保存，原指导老师的访问权限已收回。'
    needsReload = true
    window.location.hash = accountsPath
  } catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
async function changeStatus(user: User) {
  if (user.enabled && !window.confirm(`确定停用 ${user.name}（${user.loginName}）？该账号已有登录将失效，历史数据保留。`)) return
  busy.value = true; error.value = null; notice.value = ''
  try { await api.setEnabled(user.id, !user.enabled); notice.value = user.enabled ? '账号已停用' : '账号已启用'; await load() }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
async function reset(user: User) {
  if (!window.confirm(`将 ${user.name}（${user.loginName}）的密码重置为 123456？该账号已有登录将失效。`)) return
  busy.value = true; error.value = null; notice.value = ''
  try { await api.resetPassword(user.id); notice.value = '密码已重置为 123456，请私下通知使用者。' }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
function imported() { data.value.page = 0; needsReload = true }
watch(() => [props.visible, props.route?.title, props.route?.studentId] as const, ([visible, title, studentId]) => {
  ++request
  busy.value = false
  error.value = null
  if (!visible) return
  if (studentId) void openAssignment(studentId)
  else if (!title && needsReload) void load()
}, { immediate: true })
onMounted(() => compact?.addEventListener('change', resizePage))
onUnmounted(() => compact?.removeEventListener('change', resizePage))

</script>
<template>
  <div class="content admin-content" :class="{ 'accounts-content': !route }">
    <div class="page-heading">
      <h1>{{ route?.title ?? '账号与指导关系' }}</h1>
      <a v-if="route" class="button secondary" :href="accountsPath">返回账号列表</a>
      <div v-else class="button-row">
        <a class="button secondary" :href="importAccountsPath">Excel 批量导入</a>
        <a class="button primary" :href="createAccountPath">创建账号</a>
      </div>
    </div>
    <ErrorNotice :error="error" />
    <p v-if="notice && !route" role="status" class="success-message">{{ notice }}</p>
    <AccountImport v-if="route?.page === 'import'" @imported="imported" />
    <section v-else-if="route?.page === 'create'" class="card">
      <p class="section-help">新账号的初始密码统一为 123456。</p>
      <form @submit.prevent="create"><fieldset :disabled="busy"><div class="form-grid">
        <label>账号身份<select v-model="form.role" name="role"><option value="STUDENT">学生</option><option value="TEACHER">老师</option></select></label>
        <label>学工号<input v-model="form.loginName" name="newLoginName" required maxlength="32" autocomplete="off" /></label>
        <label>姓名<input v-model="form.name" name="newName" required maxlength="100" /></label>
        <template v-if="form.role === 'STUDENT'"><label>学院<input v-model="form.college" name="college" required maxlength="100" /></label><label>专业<input v-model="form.major" name="major" required maxlength="100" /></label><label>班级<input v-model="form.className" name="className" required maxlength="100" /></label></template>
      </div><div class="card-footer"><span class="muted">学生创建后可在账号列表中分配导师。</span><button type="submit" class="button primary">{{ busy ? '正在保存…' : '确认创建' }}</button></div></fieldset></form>
    </section>

    <section v-else-if="route?.studentId && assigning" class="card assignment-panel">
      <div class="card-heading"><h2>{{ assigning.name }} · {{ assigning.loginName }}</h2></div>
      <p class="section-help">当前导师为 {{ assigning.supervisor ?? '尚未分配' }}。</p>
      <form class="toolbar" @submit.prevent="searchTeachers(0)"><input v-model="teacherQuery" aria-label="搜索指导老师" maxlength="100" placeholder="搜索老师姓名或工号" /><button class="button secondary" :disabled="busy">搜索老师</button></form>
      <p v-if="!teachers.items.length && !busy" class="section-help">没有找到已启用的老师，请先创建老师账号。</p>
      <div v-for="teacher in teachers.items" :key="teacher.id" class="teacher-option"><span>{{ teacher.name }} <small>{{ teacher.loginName }}</small></span><button class="button secondary" :disabled="busy" :aria-label="`选择 ${teacher.name}`" @click="assign(teacher)">选择此老师</button></div>
      <div class="pagination"><button class="button secondary" :disabled="busy || teachers.page === 0" @click="searchTeachers(teachers.page - 1)">上一页老师</button><span>共 {{ teachers.total }} 位老师</span><button class="button secondary" :disabled="busy || (teachers.page + 1) * teachers.size >= teachers.total" @click="searchTeachers(teachers.page + 1)">下一页老师</button></div>
    </section>

    <section v-else-if="!route" class="card accounts-list" :aria-busy="busy"><form class="toolbar" @submit.prevent="searchAccounts"><input v-model="q" aria-label="搜索账号" maxlength="100" placeholder="搜索姓名或学工号" /><select v-model="role" aria-label="筛选身份"><option value="">全部身份</option><option value="STUDENT">学生</option><option value="TEACHER">老师</option><option value="ADMIN">管理员</option></select><select v-model="enabled" aria-label="筛选状态"><option value="">全部状态</option><option value="true">已启用</option><option value="false">已停用</option></select><select v-model="progress" aria-label="筛选开题进度" :disabled="role === 'TEACHER' || role === 'ADMIN'">
        <option value="">全部开题进度</option><option v-for="state in progressOptions" :key="state" :value="state">{{ defenseStatus(state) }}</option>
      </select><button class="button secondary" :disabled="busy">查询</button></form>
      <p v-if="busy" role="status" class="visually-hidden">正在读取账号…</p>
      <p class="table-hint">左右滑动表格可查看指导老师和账号操作。</p>
      <div class="accounts-table"><table class="user-table" aria-label="账号列表"><thead><tr><th>姓名 / 学工号</th><th>身份</th><th>学院 / 专业 / 班级</th><th>指导老师</th><th>状态</th><th>操作</th></tr></thead><tbody>
        <tr v-for="user in data.items" :key="user.id"><td><strong :title="user.name">{{ user.name }}</strong><small>{{ user.loginName }}</small></td><td>{{ roleName[user.role] }}</td><td><span class="account-affiliation" :title="`${user.college} / ${user.major} / ${user.className}`">{{ user.role === 'STUDENT' ? `${user.college} / ${user.major} / ${user.className}` : '—' }}</span></td><td>{{ user.role === 'STUDENT' ? user.supervisor ?? '尚未分配' : '—' }}</td><td><span class="account-status" :class="{ disabled: !user.enabled }">{{ user.enabled ? '已启用' : '已停用' }}</span></td><td><div v-if="user.role !== 'ADMIN'" class="row-actions"><a v-if="user.role === 'STUDENT'" class="text-button" :href="assignAdvisorPath(user.id)">分配导师</a><a v-if="user.role === 'STUDENT'" :href="adminProgressPath(user.id)">报告进度</a><button class="text-button" :disabled="busy" @click="reset(user)">重置密码</button><button class="text-button danger" :disabled="busy" @click="changeStatus(user)">{{ user.enabled ? '停用' : '启用' }}</button></div><span v-else class="muted">通过修改密码维护本人账号</span></td></tr>
      </tbody></table></div>
      <p v-if="!data.items.length && !busy" class="empty-state">没有符合条件的账号。</p>
      <nav class="pagination" aria-label="账号分页">
        <button class="button secondary" :disabled="busy || data.page === 0" @click="load(data.page - 1)">上一页</button>
        <span aria-live="polite">第 {{ data.page + 1 }} / {{ pageCount }} 页 · 共 {{ data.total }} 个账号</span>
        <button class="button secondary" :disabled="busy || data.page + 1 >= pageCount" @click="load(data.page + 1)">下一页</button>
      </nav>
    </section>
    <p v-else-if="busy" role="status">正在读取学生资料…</p>
  </div>
</template>
