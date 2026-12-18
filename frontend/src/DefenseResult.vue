<script setup lang="ts">
import type { PublishedResult } from './api'
import { defenseOutcomes, defenseTime } from './defensePresentation'

import { opinionsPath } from './workspacePaths'

defineProps<{ result: PublishedResult; parentPath?: string }>()
</script>

<template>
  <div class="defense-result">
    <h3>{{ defenseOutcomes[result.outcome] }} · {{ result.finalScore }} 分</h3>
    <p class="muted">{{ result.groupName }} · {{ defenseTime(result.publishedAt) }} 发布<span v-if="result.revision > 1"> · 第 {{ result.revision }} 次发布</span></p>
    <h4>答辩组综合意见</h4>
    <p class="defense-opinion">{{ result.groupOpinion }}</p>
    <a v-if="parentPath && result.teacherOpinions.length" :href="opinionsPath(parentPath, result.id)">查看评委修改意见</a>
    <div v-else-if="result.teacherOpinions.length" class="defense-opinions">
      <h4>各评委意见</h4>
      <div v-for="opinion in result.teacherOpinions" :key="opinion.teacherId">
        <h4>{{ opinion.teacherName }}{{ opinion.leader ? '（组长）' : '' }}</h4>
        <p class="defense-opinion">{{ opinion.comment }}</p>
      </div>
    </div>
  </div>
</template>
