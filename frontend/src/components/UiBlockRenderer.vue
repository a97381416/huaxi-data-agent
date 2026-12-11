<template>
  <div v-if="knownBlocks.length" class="flex flex-col">
    <component
      :is="componentFor(block.blockType)"
      v-for="(block, index) in knownBlocks"
      :key="`${block.blockType}-${block.toolCallId || index}`"
      :block="block"
      :precheck-patch-event="block.blockType === 'REVIEW_DETAIL' ? precheckPatchEvent : null"
      :conversation-id="conversationId"
      :locked="block.blockType === 'REVIEW_DETAIL' ? Boolean(lockedTasks?.[String(blockPayloadTaskId(block))]) : false"
      :locked-reason="block.blockType === 'REVIEW_DETAIL' ? (lockedTasks?.[String(blockPayloadTaskId(block))] || '') : ''"
      @action="onAction(block, $event)"
    />
  </div>
</template>

<script setup>
import { computed } from 'vue'
import ReviewTodoListCard from './review/ReviewTodoListCard.vue'
import ReviewDetailCard from './review/ReviewDetailCard.vue'

const props = defineProps({
  blocks: { type: Array, default: () => [] },
  /** PRECHECK_DRAFT_PATCH SSE 补丁事件（ChatView 捕获后按 taskId 路由到对应体检卡） */
  precheckPatchEvent: { type: Object, default: null },
  /** 当前会话 ID（快轨终签等动作回传给 ChatView 使用） */
  conversationId: { type: String, default: '' },
  /** 任务漂移锁定表：{ [taskId]: 原因 }（终签返回 TASK_DRIFTED 后置灰锁定体检卡） */
  lockedTasks: { type: Object, default: () => ({}) }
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

function blockPayloadTaskId(block) {
  return block?.blockPayload?.taskId || block?.taskId || ''
}

function onAction(block, event) {
  if (!event) return
  emit('action', { ...event, blockType: block.blockType, toolCallId: block.toolCallId })
}
</script>
