<script setup lang="ts">
import { fileUrl } from './api'

defineProps<{ fileId: string; backPath: string }>()
</script>

<template>
  <div class="content pdf-page">
    <div class="page-heading">
      <h1>PDF 预览</h1>
      <div class="button-row">
        <a class="button secondary" :href="fileUrl(fileId)" target="_blank" rel="noopener">直接打开 PDF</a>
        <a class="button secondary" :href="fileUrl(fileId, true)">下载 PDF</a>
        <a class="button secondary" :href="backPath">返回来源页面</a>
      </div>
    </div>
    <iframe :src="fileUrl(fileId)" title="开题报告 PDF" />
  </div>
</template>
