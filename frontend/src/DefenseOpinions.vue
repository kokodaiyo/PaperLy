<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { errorBody, type ErrorBody, type PublishedResult } from './api'
import DefenseResult from './DefenseResult.vue'
import ErrorNotice from './ErrorNotice.vue'

const props = defineProps<{
  resultId: string
  backPath: string
  loadResult: (id: string) => Promise<PublishedResult | null | undefined>
}>()

const result = ref<PublishedResult | null>(null)
const error = ref<ErrorBody | null>(null)
const busy = ref(true)
onMounted(async () => {
  try { result.value = await props.loadResult(props.resultId) ?? null }
  catch (cause) { error.value = errorBody(cause) }
  finally { busy.value = false }
})
</script>

<template>
  <div class="content defense-content">
    <div class="page-heading">
      <h1>评委修改意见</h1>
      <a class="button secondary" :href="backPath">返回答辩记录</a>
    </div>
    <ErrorNotice :error="error" />
    <p v-if="busy" role="status">正在读取答辩意见…</p>
    <section v-else-if="result" class="card"><DefenseResult :result="result" /></section>
    <p v-else-if="!error">此发布结果当前不可查看，请返回答辩记录。</p>
  </div>
</template>
