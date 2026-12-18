<script setup lang="ts">
import { ref } from 'vue'
import { api, errorBody, type ErrorBody, type Me } from './api'
import ErrorNotice from './ErrorNotice.vue'
defineProps<{ notice?: string }>()
const emit = defineEmits<{ loggedIn: [user: Me] }>()
const loginName = ref('')
const password = ref('')
const busy = ref(false)
const error = ref<ErrorBody | null>(null)
async function login() {
  if (busy.value) return
  busy.value = true
  error.value = null
  try { const user = await api.login(loginName.value, password.value); password.value = ''; emit('loggedIn', user) }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
</script>
<template>
  <div class="login-screen">
    <div class="login-intro"><div class="brand"><span class="brand-mark">P</span>PaperLy</div><p class="eyebrow">YOUR RESEARCH, IN ORDER</p><h1>从开题开始，<br />让研究有序推进。</h1><p>报告准备 · 指导审核 · 答辩管理</p></div>
    <section class="login-card">
      <p class="eyebrow">WELCOME BACK</p><h2>登录工作台</h2><p class="subtitle">使用管理员分配的学工号登录。</p>
      <p v-if="notice" class="login-notice" role="status">{{ notice }}</p>
      <ErrorNotice :error="error" />
      <form @submit.prevent="login"><fieldset :disabled="busy" class="stack-form">
        <label>学工号<input v-model="loginName" name="loginName" autocomplete="username" required maxlength="32" placeholder="请输入学工号" /></label>
        <label>密码<input v-model="password" name="password" type="password" autocomplete="current-password" required maxlength="72" placeholder="请输入密码" /></label>
        <button class="button primary" type="submit">{{ busy ? '正在登录…' : '登录' }}</button>
      </fieldset></form>
      <p class="login-help">账号由管理员创建，忘记密码请联系管理员重置。</p>
    </section>
  </div>
</template>
