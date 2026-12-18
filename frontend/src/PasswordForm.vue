<script setup lang="ts">
import { ref } from 'vue'
import { api, errorBody, type ErrorBody } from './api'
import ErrorNotice from './ErrorNotice.vue'
const emit = defineEmits<{ changed: [] }>()
const oldPassword = ref('')
const newPassword = ref('')
const confirmPassword = ref('')
const busy = ref(false)
const error = ref<ErrorBody | null>(null)
async function save() {
  error.value = null
  if (newPassword.value !== confirmPassword.value) {
    error.value = { code: 'PASSWORD_MISMATCH', message: '两次填写的新密码不一致', details: [], traceId: '' }; return
  }
  busy.value = true
  try { await api.changePassword(oldPassword.value, newPassword.value); oldPassword.value = newPassword.value = confirmPassword.value = ''; emit('changed') }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
</script>
<template>
  <div class="content"><div class="page-heading"><div><p class="eyebrow">ACCOUNT SECURITY</p><h1>修改密码</h1><p class="subtitle">修改成功后，所有设备的旧登录都会失效，请重新登录。</p></div></div>
    <section class="card password-card"><ErrorNotice :error="error" />
      <form @submit.prevent="save"><fieldset class="stack-form" :disabled="busy">
        <label>原密码<input v-model="oldPassword" type="password" autocomplete="current-password" required maxlength="72" /></label>
        <label>新密码<input v-model="newPassword" name="newPassword" aria-label="新密码" aria-describedby="new-password-help" type="password" autocomplete="new-password" required minlength="6" maxlength="72" /><span id="new-password-help" class="input-help">至少 6 个字符，最多 72 字节。</span></label>
        <label>确认新密码<input v-model="confirmPassword" type="password" autocomplete="new-password" required minlength="6" maxlength="72" /></label>
        <button type="submit" class="button primary">{{ busy ? '正在修改…' : '保存新密码' }}</button>
      </fieldset></form>
    </section>
  </div>
</template>
