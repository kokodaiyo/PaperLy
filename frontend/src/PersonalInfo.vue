<script setup lang="ts">
import type { Me } from './api'
defineProps<{ user: Me }>()
</script>
<template>
  <div class="content personal-page"><div class="page-heading"><div><p class="eyebrow">MY PROFILE</p><h1>个人信息</h1><p class="subtitle">查看你的账号与身份资料。</p></div></div>
    <section class="card"><div class="card-heading"><div><h2>账号资料</h2></div><span class="muted">由管理员维护</span></div>
      <dl class="profile-grid"><div><dt>姓名</dt><dd>{{ user.name }}</dd></div><div><dt>{{ user.role === 'STUDENT' ? '学号' : '登录账号' }}</dt><dd>{{ user.studentNumber ?? user.loginName }}</dd></div><div><dt>身份</dt><dd>{{ { STUDENT: '学生', TEACHER: '老师', ADMIN: '管理员' }[user.role] }}</dd></div><template v-if="user.role === 'STUDENT'"><div><dt>学院</dt><dd>{{ user.college ?? '未填写' }}</dd></div><div><dt>专业</dt><dd>{{ user.major ?? '未填写' }}</dd></div><div><dt>班级</dt><dd>{{ user.className ?? '未填写' }}</dd></div><div><dt>指导老师</dt><dd>{{ user.supervisor ?? '尚未分配' }}</dd></div></template></dl>
      <p class="section-help">资料如需调整，请联系管理员。</p><a class="button secondary" href="#/password">修改密码</a>
    </section>
  </div>
</template>
