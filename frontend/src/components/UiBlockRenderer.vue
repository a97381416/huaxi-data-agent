<template>
  <div v-if="knownBlocks.length" class="flex flex-col">
    <component
      :is="componentFor(block.blockType)"
      v-for="(block, index) in knownBlocks"
      :key="`${block.blockType}-${block.toolCallId || index}`"
      :block="block"
      @action="onAction(block, $event)"
    />
  </div>
</template>

<script setup>
import { computed } from 'vue'
import ReviewTodoListCard from './review/ReviewTodoListCard.vue'
import ReviewDetailCard from './review/ReviewDetailCard.vue'

const props = defineProps({
  blocks: { type: Array, default: () => [] }
})
const emit = defineEmits(['action'])

/** blockType → 卡片组件注册表；未知类型静默跳过（不阻塞正文 Markdown） */
const REGISTRY = {
  REVIEW_TODO_LIST: ReviewTodoListCard,
  REVIEW_DETAIL: ReviewDetailCard
}

const knownBlocks = computed(() => (props.blocks || []).filter((b) => b && REGISTRY[b.blockType]))

function componentFor(type) {
  return REGISTRY[type] || null
}

function onAction(block, event) {
  if (!event) return
  emit('action', { ...event, blockType: block.blockType, toolCallId: block.toolCallId })
}
</script>
