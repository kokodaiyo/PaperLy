<script setup lang="ts">
import type { ErrorBody } from './api'
defineProps<{ error: ErrorBody | null }>()
</script>
<template>
  <div v-if="error" class="error-panel" role="alert">
    <strong>{{ error.message }}</strong>
    <ul v-if="error.details.length"><li v-for="(detail, index) in error.details" :key="index">{{ detail.message }}</li></ul>
    <small v-if="error.traceId">问题编号 {{ error.traceId }}</small>
  </div>
</template>
