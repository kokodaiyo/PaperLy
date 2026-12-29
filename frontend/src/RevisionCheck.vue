<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { advisorApi, errorBody, type RevisionCheck, type RevisionStatus } from './api'
import { pdfPath } from './workspacePaths'
const props = defineProps<{taskId: string; parentPath: string}>()
const data = ref<RevisionCheck | null>(null)
const busy = ref(false)
const error = ref('')
const states: Record<RevisionStatus,string> = {IMPLEMENTED:'已落实',PARTIALLY_IMPLEMENTED:'部分落实',NOT_IMPLEMENTED:'未落实',INSUFFICIENT_EVIDENCE:'证据不足'}
const changes: Record<string,string> = {ADDED:'新增',DELETED:'删除',MOVED:'移动',MODIFIED:'修改'}
const failures: Record<string,string> = {
  CHECK_TIMEOUT: '检查超时',
  MODEL_TIMEOUT: 'AI 服务响应超时',
  MODEL_RATE_LIMIT: 'AI 服务繁忙',
  MODEL_NOT_CONFIGURED: 'AI 服务尚未配置',
  MODEL_ACCESS_DENIED: 'AI 服务认证失败，请联系管理员',
  MODEL_REQUEST_REJECTED: 'AI 服务拒绝了请求，请联系管理员',
  MODEL_INVALID_RESPONSE: 'AI 返回的结果未通过校验',
  REPORT_TEXT_UNAVAILABLE: '无法提取报告正文',
  REPORT_TEXT_TOO_LONG: '报告正文超出检查范围',
  TOO_MANY_REQUIREMENTS: '修改要求超出单次检查范围',
}
const running = computed(() => ['QUEUED','RUNNING'].includes(data.value?.status ?? ''))
let disposed = false
let timer: ReturnType<typeof setTimeout> | undefined
async function refresh(generate = false) {
  if (disposed || busy.value) return
  clearTimeout(timer)
  busy.value = true
  error.value = ''
  try {
    const result = await advisorApi.revisionCheck(props.taskId, generate)
    if (disposed) return
    data.value = result
    if (running.value) timer = setTimeout(() => void refresh(), 2000)
  } catch (cause) {
    data.value = null
    error.value = errorBody(cause).message
  } finally { busy.value = false }
}
onMounted(() => void refresh())
onUnmounted(() => { disposed = true; clearTimeout(timer) })
</script>

<template>
  <section v-if="error || (data && !['DISABLED','UNAVAILABLE'].includes(data.status))" class="card revision">
    <div class="card-heading">
      <h2>AI 修改意见落实检查</h2>
      <button v-if="error" class="button secondary" :disabled="busy" @click="refresh()">刷新检查状态</button>
      <button v-else-if="data && ['NOT_REQUESTED','FAILED','STALE'].includes(data.status)" class="button secondary" :disabled="busy" @click="refresh(true)">
        {{ data.status === 'NOT_REQUESTED' ? '检查修改落实情况' : '重试检查' }}
      </button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="running" role="status">{{ data?.status === 'QUEUED' ? '等待处理' : data?.requirements ? '正在核对修改要求' : data?.diff ? '正在拆解修改意见' : '正在读取报告' }}<span v-if="data?.requirements"> · {{ data.items?.length ?? 0 }} / {{ data.requirements.length }} 项</span></p>
    <p v-if="data?.status === 'FAILED'" role="status">
      {{ failures[data.errorCode ?? ''] ?? '检查未完成' }}。可查看已有对照或预览报告。
    </p>
    <p v-if="data?.status === 'STALE'" role="status">检查期间审核任务状态发生变化，请刷新核对。</p>
    <details v-for="pair in data?.diff" :key="pair.baseVersion">
      <summary>第 {{ pair.baseVersion }} 版 → 第 {{ pair.targetVersion }} 版 · {{ pair.changes.length }} 处文本变更</summary>
      <div class="button-row">
        <a :href="pdfPath(parentPath,pair.basePdf)" target="_blank" rel="noopener">预览旧版 PDF</a>
        <a :href="pdfPath(parentPath,pair.targetPdf)" target="_blank" rel="noopener">预览新版 PDF</a>
      </div>
      <div v-for="(c,index) in pair.changes" :key="index" class="delta">
        <strong>{{ changes[c.type] }} · {{ (c.after ?? c.before)?.section }}</strong>
        <div class="comparison"><p><small>旧版 {{ c.before?.paragraph }}</small>{{ c.before?.text ?? '—' }}</p><p><small>新版 {{ c.after?.paragraph }}</small>{{ c.after?.text ?? '—' }}</p></div>
      </div>
    </details>
    <p v-if="data?.status === 'SUCCEEDED' && !data.requirements?.length">意见中未识别出独立修改要求，请导师核对。</p>
    <article v-for="item in data?.items" :key="item.requirement.id" class="delta">
      <h3>{{ item.requirement.text }} · {{ states[item.status] }}</h3>
      <p>基准报告第 {{ item.requirement.baseVersion }} 版</p>
      <blockquote v-for="origin in item.requirement.origins" :key="origin.sourceId + origin.quote">
        <small>{{ origin.label }}</small>{{ origin.quote }}
      </blockquote>
      <p>{{ item.reason }}</p>
      <div class="comparison">
        <div v-for="(refs,i) in [item.before,item.after]" :key="i"><strong>{{ i ? '新版依据' : '旧版依据' }}</strong>
          <p v-if="!refs.length" class="muted">无引用</p>
          <p v-for="p in refs" :key="p.id"><small>第 {{ p.version }} 版 · {{ p.section }} · {{ p.paragraph }}</small>{{ p.text }}</p>
        </div>
      </div>
    </article>
    <p v-if="data?.items?.length" class="muted">请结合原文作出最终审核结论。</p>
  </section>
</template>

<style scoped>
.revision details { margin: 1rem 0 }
.revision summary { cursor: pointer }
.delta { border-top: 1px solid #d8dfe0; padding-block: .75rem; overflow-wrap: anywhere }
.comparison { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 1rem }
.comparison p { white-space: pre-wrap }
.comparison small { display: block; margin-bottom: .35rem; color: #526464 }
@media (max-width: 640px) { .comparison { grid-template-columns: 1fr; gap: .25rem } }
</style>
