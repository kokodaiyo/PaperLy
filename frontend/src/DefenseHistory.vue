<script setup lang="ts">
import type { DefenseRound } from './api'
import DefenseResult from './DefenseResult.vue'
import { defenseStatus, sessionTime } from './defensePresentation'

defineProps<{ rounds: DefenseRound[]; parentPath: string }>()
</script>

<template>
  <section class="card">
    <div class="card-heading"><h2>答辩记录</h2></div>
    <p v-if="!rounds.length" class="empty-state">暂无已开始的答辩轮次。</p>
    <article v-for="round in rounds" :key="round.id">
      <div class="version-row">
        <div><h3>第 {{ round.number }} 轮 · {{ round.session.groupName }}</h3>
          <p>{{ sessionTime(round.session.startsAt, round.session.endsAt) }} · {{ round.session.location }}</p></div>
        <span class="badge">{{ defenseStatus(round.state) }}</span>
      </div>
      <DefenseResult v-if="round.result" :result="round.result" :parent-path="parentPath" />
      <p v-if="round.cancellationReason" class="defense-opinion">取消原因：{{ round.cancellationReason }}</p>
    </article>
  </section>
</template>
