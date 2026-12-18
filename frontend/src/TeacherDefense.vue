<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { defenseApi, errorBody, type DefenseSession, type ErrorBody, type TeacherDefenseSession } from './api'
import ErrorNotice from './ErrorNotice.vue'
import { defenseStatus, sessionTime } from './defensePresentation'

import { pdfPath, teacherRoundPath, teacherSessionPath } from './workspacePaths'

const props = defineProps<{ sessionId?: string }>()
const sessions = ref<DefenseSession[] | null>(null)
const detail = ref<TeacherDefenseSession | null>(null)
const busy = ref(false)
const error = ref<ErrorBody | null>(null)
async function load() {
  busy.value = true
  error.value = null
  try {
    if (props.sessionId) detail.value = await defenseApi.teacherSession(props.sessionId)
    else sessions.value = await defenseApi.teacherSessions()
  } catch (cause) {
    detail.value = null
    error.value = errorBody(cause)
  } finally { busy.value = false }
}
onMounted(load)
</script>

<template>
  <div class="content defense-content">
    <div class="page-heading">
      <div><h1>{{ sessionId ? '场次与学生名单' : '我的答辩场次' }}</h1><p class="subtitle">北京时间</p></div>
      <div class="button-row">
        <a v-if="sessionId" href="#/defense-teacher/sessions" class="button secondary">返回场次</a>
        <button class="button secondary" :disabled="busy" @click="load">刷新</button>
      </div>
    </div>
    <ErrorNotice :error="error" />
    <p v-if="busy" role="status">正在读取场次…</p>
    <section v-if="sessions" class="card">
      <p v-if="!sessions.length" class="empty-state">暂无分配给你的答辩场次。</p>
      <div v-for="session in sessions" :key="session.id" class="version-row">
        <div><h3>{{ session.groupName }} <span class="badge">{{ defenseStatus(session.state) }}</span></h3>
          <p>{{ sessionTime(session.startsAt, session.endsAt) }} · {{ session.location }} · {{ session.assignedCount }} 人</p></div>
        <a class="button secondary" :href="teacherSessionPath(session.id)">查看名单</a>
      </div>
    </section>
    <template v-if="detail">
      <section class="card">
        <div class="card-heading"><h2>{{ detail.session.groupName }}</h2><span class="badge">{{ defenseStatus(detail.session.state) }}</span></div>
        <p>{{ sessionTime(detail.session.startsAt, detail.session.endsAt) }} · {{ detail.session.location }}</p>
        <p>答辩老师：{{ detail.teachers.map(t => t.name + (t.leader ? '（组长）' : '')).join('、') }}</p>
      </section>
      <section class="card">
        <div class="card-heading"><h2>学生名单</h2><span class="badge">{{ detail.students.length }} 人</span></div>
        <p v-if="!detail.students.length" class="empty-state">目前没有学生安排在本场。</p>
        <div v-for="student in detail.students" :key="student.studentId" class="version-row">
          <div><h3>{{ student.studentName }}</h3><p>{{ student.studentNumber }} · 第 {{ student.roundNumber }} 轮</p>
            <p v-if="student.roundState">{{ defenseStatus(student.roundState) }} · {{ defenseStatus(student.myScoreState ?? 'PENDING') }}</p>
          </div>
          <div class="button-row">
            <a v-if="student.pdfFileId" class="button secondary"
              :href="pdfPath(teacherSessionPath(detail.session.id), student.pdfFileId)" target="_blank" rel="noopener">预览报告</a>
            <a v-if="student.roundId" class="button primary" :href="teacherRoundPath(student.roundId)">进入评审</a>
          </div>
        </div>
      </section>
    </template>
  </div>
</template>
