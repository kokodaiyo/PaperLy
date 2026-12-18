<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { errorBody, notificationApi, type ErrorBody, type NotificationPage, type SiteNotification } from './api'
import ErrorNotice from './ErrorNotice.vue'

const emit = defineEmits<{ unread: [number]; open: [string] }>()
const data = ref<NotificationPage | null>(null)
const error = ref<ErrorBody | null>(null)
const busy = ref(false)

async function run(work: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = null
  try { await work() } catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
async function load(page = data.value?.page ?? 0) {
  data.value = await notificationApi.list(page)
  emit('unread', data.value.unreadCount)
}
function open(notification: SiteNotification) {
  void run(async () => {
    if (!notification.readAt) await notificationApi.read(notification.id)
    if (notification.path) {
      if (!notification.readAt && data.value) emit('unread', Math.max(0, data.value.unreadCount - 1))
      emit('open', notification.path)
    } else {
      await load()
    }
  })
}
let refreshTimer: number
onMounted(() => {
  void run(load)
  refreshTimer = window.setInterval(() => {
    if (!document.hidden) void run(load)
  }, 3000)
})
onUnmounted(() => window.clearInterval(refreshTimer))
</script>

<template>
  <div class="content">
    <div class="page-heading"><div><h1>站内通知</h1><p class="subtitle">{{ data ? `${data.unreadCount} 条未读` : '查看报告流程的最新提醒。' }}</p></div>
      <div class="button-row">
        <button class="button secondary" :disabled="busy" @click="run(load)">刷新通知</button>
        <button class="button secondary" :disabled="busy || !data?.unreadCount" @click="run(async () => { await notificationApi.readAll(); await load() })">全部标为已读</button>
      </div>
    </div>
    <ErrorNotice :error="error" />
    <section class="card" aria-label="通知列表">
      <p v-if="busy" role="status">正在处理…</p>
      <p v-if="data && !data.items.length" class="empty-state">暂无站内通知。</p>
      <div v-for="item in data?.items" :key="item.id" class="version-row">
        <div><h3>{{ item.title }} <span v-if="!item.readAt" class="badge">未读</span></h3><p>{{ item.summary }}</p><p>{{ new Date(item.occurredAt).toLocaleString('zh-CN') }}</p></div>
        <div class="button-row">
          <button v-if="item.path" class="button secondary" :disabled="busy" @click="open(item)">查看详情</button>
          <button v-if="!item.readAt" class="text-button" :disabled="busy" @click="run(async () => { await notificationApi.read(item.id); await load() })">标为已读</button>
        </div>
      </div>
      <div v-if="data && data.total > data.size" class="pagination">
        <button class="button secondary" :disabled="busy || data.page === 0" @click="run(() => load(data!.page - 1))">上一页</button>
        <span>第 {{ data.page + 1 }} 页 · 共 {{ data.total }} 条</span>
        <button class="button secondary" :disabled="busy || (data.page + 1) * data.size >= data.total" @click="run(() => load(data!.page + 1))">下一页</button>
      </div>
    </section>
  </div>
</template>
