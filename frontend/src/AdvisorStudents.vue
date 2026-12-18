<script setup lang="ts">
import { ref, watch } from 'vue'
import { api, errorBody, type ErrorBody, type Page, type User } from './api'
import ErrorNotice from './ErrorNotice.vue'
import { advisorStudentPath, advisorStudentsPath } from './workspacePaths'
const props = defineProps<{ pendingReviews: number; studentId?: string }>()
const data = ref<Page<User>>({ items: [], total: 0, page: 0, size: 20 })
const selected = ref<User | null>(null)
const busy = ref(false)
const error = ref<ErrorBody | null>(null)
let request = 0
async function load(page = data.value.page) {
  const sequence = ++request
  const studentId = props.studentId
  busy.value = true; error.value = null; selected.value = null
  try {
    if (studentId) {
      const student = await api.student(studentId)
      if (request === sequence) selected.value = student
    } else {
      const students = await api.students(page)
      if (request === sequence) data.value = students
    }
  } catch (cause) { if (request === sequence) error.value = errorBody(cause) }
  finally { if (request === sequence) busy.value = false }
}
watch(() => props.studentId, () => { void load() }, { immediate: true })
</script>
<template>
  <div class="content"><div class="page-heading"><h1>{{ studentId ? '学生资料' : '我的指导学生' }}</h1>
    <a v-if="studentId" class="button secondary" :href="advisorStudentsPath">返回指导学生</a>
    <button v-else class="button secondary" :disabled="busy" @click="load()">刷新名单</button></div>
    <ErrorNotice :error="error" /><p v-if="busy" role="status">正在读取…</p>
    <section v-if="!studentId" class="card"><div v-if="!data.items.length && !busy" class="empty-state">暂时没有分配的指导学生。</div><div v-for="user in data.items" :key="user.id" class="teacher-option"><div><strong>{{ user.name }}</strong><small> {{ user.loginName }} · {{ user.college }} · {{ user.className }}</small></div><a class="button secondary" :href="advisorStudentPath(user.id)" :aria-label="`查看 ${user.name}`">查看资料</a></div><div class="pagination"><button class="button secondary" :disabled="busy || data.page === 0" @click="load(data.page - 1)">上一页</button><span>共 {{ data.total }} 名学生</span><button class="button secondary" :disabled="busy || (data.page + 1) * data.size >= data.total" @click="load(data.page + 1)">下一页</button></div></section>
    <section v-else-if="selected" class="card"><h2>{{ selected.name }}的学生资料</h2><dl class="profile-grid"><div><dt>学号</dt><dd>{{ selected.loginName }}</dd></div><div><dt>学院</dt><dd>{{ selected.college }}</dd></div><div><dt>专业</dt><dd>{{ selected.major }}</dd></div><div><dt>班级</dt><dd>{{ selected.className }}</dd></div><div><dt>指导老师</dt><dd>{{ selected.supervisor }}</dd></div><div><dt>账号状态</dt><dd>{{ selected.enabled ? '已启用' : '已停用' }}</dd></div></dl><a class="button secondary" :href="`#/advisor/tasks/student/${selected.id}`">查看该生提交历史</a></section>
    <p v-if="!studentId" class="next-step"><a href="#/advisor/tasks">查看指导审核任务</a><span v-if="pendingReviews"> · {{ pendingReviews }} 份报告待审核</span></p>
  </div>
</template>
