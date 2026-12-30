<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { defenseApi, type ReportSummary, type ReportSummaryKey, type ReportSummaryCategory } from './api'

const props = defineProps<{ roundId: string }>()
const summary = ref<ReportSummary | null>(null)
const busy = ref(false)
const refreshFailed = ref(false)
let timer: ReturnType<typeof setTimeout> | undefined
let disposed = false

const labels: Record<ReportSummaryKey, string> = {
  problem: '解决的问题',
  plannedFunctions: '拟开展的核心功能',
  completedFunctions: '报告称已完成的核心功能',
  technicalApproach: '主要技术方案',
  expectedOutcome: '预期成果',
}
const generating = computed(() => summary.value?.status === 'QUEUED' || summary.value?.status === 'RUNNING')
const categories: Record<ReportSummaryCategory, string> = {
  problem: '项目问题', coreFunctions: '核心功能', technicalApproach: '技术方案', expectedOutcome: '预期成果',
}
const hasEvidence = computed(() => !!summary.value?.excerpts?.length)
const hasSummary = computed(() => !!summary.value?.items?.length)
const failureMessage = computed(() => {
  switch (summary.value?.errorCode) {
    case 'REPORT_TEXT_UNAVAILABLE': return '无法从这份 Word 提取可用正文，请预览原报告。'
    case 'REPORT_TEXT_TOO_LONG': return '报告正文超出本次可处理范围，请预览原报告。'
    case 'MODEL_ACCESS_DENIED':
    case 'MODEL_NOT_CONFIGURED':
    case 'MODEL_REQUEST_REJECTED': return 'AI 服务配置异常，请联系管理员。仍可查看原报告。'
    case 'MODEL_RATE_LIMIT': return 'AI 服务繁忙，稍后可重试。已选原文可继续查看。'
    case 'MODEL_TIMEOUT': return '摘要生成超时，可以重试。'
    case 'QUEUE_TIMEOUT': return '摘要排队超时，可以重试。'
    case 'MODEL_OUTPUT_LIMIT': return '模型未在生成上限内完成简介，可以重试。已选原文可继续查看。'
    case 'MODEL_EMPTY_CONTENT': return '模型未返回简介，可以重试。'
    case 'MODEL_RESPONSE_FILTERED': return '模型暂未提供可展示的简介，请核对原报告。'
    case 'MODEL_INVALID_RESPONSE': return '生成结果未通过摘要校验，可以重试。'
    default: return '摘要暂时无法生成，可以重试。'
  }
})

async function update(generate = false) {
  if (disposed || busy.value) return
  clearTimeout(timer)
  busy.value = true
  refreshFailed.value = false
  try {
    const next = await (generate ? defenseApi.generateReportSummary(props.roundId) : defenseApi.reportSummary(props.roundId))
    if (disposed) return
    summary.value = next
    if (generating.value) timer = setTimeout(() => void update(), 2000)
  } catch {
    if (!disposed) refreshFailed.value = true
  } finally {
    busy.value = false
  }
}

onMounted(() => void update())
onUnmounted(() => {
  disposed = true
  clearTimeout(timer)
})
</script>

<template>
  <section v-if="refreshFailed || (summary && summary.status !== 'DISABLED')" class="card">
    <div class="card-heading">
      <h2>报告简介</h2>
      <button v-if="refreshFailed" type="button" class="button secondary" :disabled="busy" @click="update()">
        刷新摘要状态
      </button>
      <button v-else-if="summary?.status === 'NOT_REQUESTED' || summary?.status === 'FAILED'"
        type="button" class="button secondary" :disabled="busy" @click="update(true)">
        {{ busy ? '正在提交…' : summary.status === 'FAILED' ? '重试生成' : '生成 AI 简介' }}
      </button>
    </div>
    <p v-if="refreshFailed" role="status">暂时无法读取摘要状态，请刷新或预览原报告。</p>
    <p v-else-if="generating" role="status">{{ summary?.status === 'QUEUED' ? '摘要正在排队…' : hasEvidence ? summary?.evidenceComplete === false ? '已交付部分原文，正在补齐其余类别…' : '正在生成和核验简介…' : '正在从本轮报告查找原文…' }}</p>
    <p v-else-if="summary?.status === 'FAILED'" role="status">{{ failureMessage }}</p>
    <p v-else-if="summary?.status === 'SUCCEEDED' && !hasSummary" role="status">
      本轮材料暂未形成通过核验的简介。请参阅精选原文或预览本轮报告。
    </p>
    <div v-if="hasSummary && summary" class="summary-result">
      <p class="muted">AI 生成并自动核验。请对照原文判断项目进度。</p>
      <p class="summary-intro">{{ summary.items.map(item => item.text).join('') }}</p>
      <details v-for="(item, index) in summary.items" :key="index" class="summary-source">
        <summary>第 {{ index + 1 }} 句 · {{ labels[item.key] }} · {{ item.sections.join('、') }}</summary>
        <blockquote v-for="passage in item.evidence" :key="passage.paragraphId">
          <small class="muted">{{ passage.section }} · {{ passage.paragraphId }}</small>
          {{ passage.text }}
        </blockquote>
      </details>
    </div>
    <div v-if="hasEvidence && summary" :data-evidence-complete="summary.evidenceComplete !== false">
      <h3>AI 精选原文</h3>
      <div v-for="(excerpt, index) in summary.excerpts" :key="index" class="summary-excerpt">
        <h4>{{ categories[excerpt.category] }}</h4>
        <blockquote v-for="passage in excerpt.passages" :key="passage.paragraphId">
          <small class="muted">{{ passage.section }} · {{ passage.paragraphId }}</small>
          {{ passage.text }}
        </blockquote>
      </div>
    </div>
  </section>
</template>

<style scoped>
.summary-intro, blockquote { overflow-wrap: anywhere; }
.summary-source { margin-bottom: 0.5rem; }
.summary-source summary { cursor: pointer; }
.summary-excerpt h4 { margin: 0.75rem 0 0.25rem; }
blockquote { margin: 0 0 0.6rem; padding: 0.25rem 0.75rem; border-inline-start: 2px solid currentColor; }
blockquote small { display: block; }
</style>
