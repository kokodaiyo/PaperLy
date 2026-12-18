<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { reportApi, fileUrl, errorBody, type FileInfo, type ErrorBody } from './api'
import ErrorNotice from './ErrorNotice.vue'
const template = ref<FileInfo | null>(null)
const error = ref<ErrorBody | null>(null)
const busy = ref(false)
const notice = ref('')
async function load() { try { template.value = await reportApi.template() } catch (cause) { error.value = errorBody(cause) } }
async function upload(event: Event) {
  const input = event.target as HTMLInputElement; const file = input.files?.[0]; input.value = ''
  if (!file || !window.confirm('替换学校报告模板？已提交的历史报告会保留，尚未提交的报告需使用新模板重新生成。')) return
  busy.value = true; error.value = null; notice.value = ''
  try { template.value = await reportApi.uploadTemplate(file); notice.value = '模板已校验并保存' }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
}
onMounted(load)
</script>
<template>
  <div class="content"><div class="page-heading"><h1>学校报告模板</h1></div>
  <section class="card report-template"><div class="card-heading"><h2>当前模板</h2></div><p class="section-help">系统已导入项目提供的 Word 模板。仅在确需纠正模板时替换，模板必须保留约定的栏目和格式样例。</p><ErrorNotice v-if="error" :error="error" /><p v-if="notice" class="success-message">{{ notice }}</p><p v-if="template">{{ template.fileName }} · {{ (template.bytes / 1024).toFixed(1) }} KB</p><div class="button-row"><a v-if="template" class="button secondary" :href="fileUrl(template.id, true)">下载当前模板</a><label class="button secondary upload-label">上传学校模板<input aria-label="上传学校模板" type="file" accept=".docx" :disabled="busy" @change="upload" /></label></div></section>
  </div>
</template>
