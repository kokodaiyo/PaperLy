<script setup lang="ts">
import type { ReportVersion } from './api'
defineProps<{ version: ReportVersion }>()
</script>

<template>
  <div v-if="version.reviewComment" class="section-requirement">
    <h3>指导老师意见</h3>
    <p class="review-comment">{{ version.reviewComment }}</p>
    <span v-if="version.reviewedAt" class="muted">{{ version.reviewerName || '指导老师' }} · {{ new Date(version.reviewedAt).toLocaleString('zh-CN') }}</span>
  </div>
</template>
