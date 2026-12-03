<template>
  <div v-if="activeCard" class="mx-auto w-full">
    <!-- 收起态：44px 迷你悬浮条（保留下方卡片实例状态不销毁） -->
    <div
      v-show="collapsed"
      class="flex items-center justify-between gap-3 rounded-2xl border border-blue-200 bg-white px-4 py-2.5 shadow-lg shadow-gray-200/70 transition-all"
    >
      <div class="flex min-w-0 flex-1 items-center gap-2.5 text-xs">
        <span class="h-2 w-2 shrink-0 rounded-full bg-blue-600" />
        <span class="shrink-0 font-medium text-blue-600">{{ cardTypeLabel(activeCard.type) }}</span>
        <span class="min-w-0 flex-1 truncate text-gray-600" :title="cardBrief(activeCard)">
          {{ cardBrief(activeCard) }}
        </span>
      </div>
      <div class="flex shrink-0 items-center gap-2">
        <el-button
          size="small"
          link
          type="danger"
          :loading="aborting"
          @click="handleAbortCard"
        >
          终止
        </el-button>
        <el-button size="small" type="primary" plain :disabled="aborting" @click="collapsed = false">
          <el-icon class="mr-1"><ArrowUp /></el-icon>
          <span>展开继续</span>
        </el-button>
      </div>
    </div>

    <!-- 展开态：统一底部浮层（替代输入框成为当前唯一操作焦点） -->
    <div
      v-show="!collapsed"
      class="overflow-hidden rounded-2xl border border-gray-200/90 bg-white shadow-xl shadow-gray-900/10"
    >
      <!-- 浮层控制栏：待办标识 + 多待办切换 + 终止 + 收起 -->
      <div class="flex items-center justify-between gap-2 border-b border-gray-100 bg-gray-50/80 px-3.5 py-1.5 text-[11px] text-gray-500">
        <div class="flex min-w-0 flex-1 items-center gap-2">
          <span class="h-1.5 w-1.5 shrink-0 rounded-full bg-blue-600" />
          <span class="font-medium text-gray-700">{{ cardTypeLabel(activeCard.type) }}</span>
          <span class="text-gray-400">· 请在下方卡片完成操作</span>
        </div>

        <div class="flex shrink-0 items-center gap-2.5">
          <div v-if="pendingList.length > 1" class="flex items-center gap-1 font-mono text-[11px] text-gray-500">
            <button
              type="button"
              class="rounded px-1 py-0.5 hover:bg-gray-200/70 disabled:opacity-40"
              :disabled="activeIndex <= 0 || aborting"
              @click="stepPending(-1)"
            >
              ‹
            </button>
            <span>{{ activeIndex + 1 }} / {{ pendingList.length }}</span>
            <button
              type="button"
              class="rounded px-1 py-0.5 hover:bg-gray-200/70 disabled:opacity-40"
              :disabled="activeIndex >= pendingList.length - 1 || aborting"
              @click="stepPending(1)"
            >
              ›
            </button>
          </div>

          <button
            type="button"
            class="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[11px] text-gray-400 transition-colors hover:bg-red-50 hover:text-red-600 disabled:opacity-50"
            title="终止/作废当前待办任务并返回对话"
            :disabled="aborting"
            @click="handleAbortCard"
          >
            <el-icon :size="12"><Close /></el-icon>
            <span>{{ aborting ? '终止中…' : '终止' }}</span>
          </button>

          <span class="text-gray-200">|</span>

          <button
            type="button"
            class="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[11px] text-gray-500 transition-colors hover:bg-gray-200/60 hover:text-gray-800"
            title="暂时收起以查看上方聊天记录"
            @click="collapsed = true"
          >
            <el-icon :size="12"><ArrowDown /></el-icon>
            <span>收起</span>
          </button>
        </div>
      </div>

      <!-- 卡片主体（去掉内部重复边框/阴影，由外层浮层统一承载） -->
      <div class="dock-card-body">
        <component
          :key="activeCard.decisionId"
          :is="cardComponent(activeCard.type)"
          :card="activeCard"
          :highlighted="focusDecisionId === activeCard.decisionId"
          :prefill-event="prefillEvent"
          @decided="(resp) => $emit('decided', resp)"
          @expired="(id) => $emit('expired', id)"
          @revoked="(gid) => $emit('revoked', gid)"
        />
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { ArrowDown, ArrowUp, Close } from '@element-plus/icons-vue'
import { decideHitlDecision } from '@/api/hitl'
import HitlPermissionCard from '@/components/HitlPermissionCard.vue'
import HitlQuestionCard from '@/components/HitlQuestionCard.vue'
import HitlVerifyCard from '@/components/HitlVerifyCard.vue'
import HitlPlanCard from '@/components/HitlPlanCard.vue'
import FillLocatorCard from '@/components/FillLocatorCard.vue'
import FillNodeCard from '@/components/FillNodeCard.vue'
import FillFormCard from '@/components/FillFormCard.vue'
import ReviewWorkbenchCard from '@/components/ReviewWorkbenchCard.vue'

const TYPE_LABEL_MAP = {
  FILL_LOCATOR: '填报定位',
  FILL_NODE: '选择填报节点',
  FILL_FORM: '资料节点填报',
  QUESTION: '待补充确认',
  VERIFY_OUTCOME: '结果核对',
  PLAN_CONFIRM: '计划确认',
  PERMISSION: '授权确认',
  REVIEW_WORKBENCH: '审核工作台'
}

function cardComponent(type) {
  if (type === 'QUESTION') return HitlQuestionCard
  if (type === 'VERIFY_OUTCOME') return HitlVerifyCard
  if (type === 'PLAN_CONFIRM') return HitlPlanCard
  if (type === 'FILL_LOCATOR') return FillLocatorCard
  if (type === 'FILL_NODE') return FillNodeCard
  if (type === 'FILL_FORM') return FillFormCard
  if (type === 'REVIEW_WORKBENCH') return ReviewWorkbenchCard
  return HitlPermissionCard
}

function cardTypeLabel(type) {
  return TYPE_LABEL_MAP[type] || '待处理事项'
}

function cardBrief(card) {
  return card?.targetSummary || card?.actionSummary || card?.actionLabel || '点击展开继续处理'
}

function resolveAbortPayload(card) {
  const type = card?.type
  if (type === 'FILL_LOCATOR') return { option: 'CANCEL_LOCATOR', answerJson: {} }
  if (type === 'FILL_NODE') return { option: 'STOP_FILL', answerJson: {} }
  if (type === 'FILL_FORM') return { option: 'CANCEL_FILL_FORM' }
  if (type === 'REVIEW_WORKBENCH') return { option: 'CANCEL_REVIEW' }
  if (type === 'QUESTION' || type === 'VERIFY_OUTCOME') return { option: 'ABORTED' }
  if (type === 'PLAN_CONFIRM') return { option: 'REVISE_PLAN', userWords: '用户取消/终止本次计划' }
  return { option: 'REJECTED', userWords: '用户取消/终止本次操作' }
}

const props = defineProps({
  decisions: { type: Array, default: () => [] },
  focusDecisionId: { type: String, default: '' },
  prefillEvent: { type: Object, default: null }
})

const emit = defineEmits(['decided', 'expired', 'revoked'])

const collapsed = ref(false)
const aborting = ref(false)
const manualFocusId = ref('')

const pendingList = computed(() => (props.decisions || []).filter((d) => d.status === 'PENDING'))

const activeIndex = computed(() => {
  if (!pendingList.value.length) return -1
  const targetId = manualFocusId.value || props.focusDecisionId
  if (targetId) {
    const idx = pendingList.value.findIndex((d) => d.decisionId === targetId)
    if (idx >= 0) return idx
  }
  return 0
})

const activeCard = computed(() =>
  activeIndex.value >= 0 ? pendingList.value[activeIndex.value] : null
)

watch(
  () => props.focusDecisionId,
  (id) => {
    if (id) {
      manualFocusId.value = id
      collapsed.value = false
    }
  }
)

// 切换到新卡片（如从定位卡进入节点卡、或从节点卡进入表单卡）时自动展开
watch(
  () => activeCard.value?.decisionId,
  (newId, oldId) => {
    if (newId && newId !== oldId) {
      collapsed.value = false
    }
    if (!newId) {
      manualFocusId.value = ''
      collapsed.value = false
    }
  }
)

function stepPending(delta) {
  const next = activeIndex.value + delta
  if (next >= 0 && next < pendingList.value.length) {
    manualFocusId.value = pendingList.value[next].decisionId
  }
}

async function handleAbortCard() {
  const card = activeCard.value
  if (!card || aborting.value) return
  try {
    await ElMessageBox.confirm(
      `确定要终止/作废当前「${cardTypeLabel(card.type)}」并返回对话输入框吗？`,
      '终止当前任务',
      {
        type: 'warning',
        confirmButtonText: '确认终止',
        cancelButtonText: '继续处理'
      }
    )
  } catch {
    return
  }

  aborting.value = true
  try {
    const commandId = `cmd_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
    const payload = resolveAbortPayload(card)
    const resp = await decideHitlDecision(card.decisionId, {
      ...payload,
      revision: card.revision,
      commandId
    })
    emit('decided', resp)
  } catch (err) {
    const msg = err?.message || ''
    if (msg.includes('EXPIRED')) {
      emit('expired', card.decisionId)
    }
  } finally {
    aborting.value = false
  }
}
</script>

<style scoped>
.dock-card-body > :deep(*) {
  border: none !important;
  border-radius: 0 !important;
  box-shadow: none !important;
}
</style>
