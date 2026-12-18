<script setup lang="ts">
import { nextTick, ref, watch } from 'vue'
export interface Breadcrumb { label: string; href?: string }
const props = defineProps<{ items: Breadcrumb[] }>()
const navigation = ref<HTMLElement | null>(null)
watch(() => props.items, async () => {
  await nextTick()
  // On narrow screens keep the current location visible; ancestors remain reachable by scrolling.
  if (navigation.value) navigation.value.scrollLeft = navigation.value.scrollWidth
}, { immediate: true })
</script>
<template>
  <nav ref="navigation" class="breadcrumbs" aria-label="面包屑"><ol><li v-for="(item, index) in items" :key="`${index}-${item.label}`"><span v-if="index" class="breadcrumb-separator" aria-hidden="true">/</span><a v-if="item.href && index !== items.length - 1" :href="item.href">{{ item.label }}</a><span v-else :aria-current="index === items.length - 1 ? 'page' : undefined">{{ item.label }}</span></li></ol></nav>
</template>
