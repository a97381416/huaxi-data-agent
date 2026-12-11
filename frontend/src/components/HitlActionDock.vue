<template>
  <div v-if="activeCard" class="mx-auto w-full">
    <!-- 收起态：44px 迷你悬浮条（保留下方卡片实例状态不销毁） -->
    <div
      v-show="collapsed"
      class="flex items-center justify-between gap-3 rounded-2xl border border-blue-200 bg-white px-4 py-2.5 shadow-lg shadow-gray-200/70 transition-all"
    >
      <div class="flex min-w-0 flex-1 items-center gap-2.5 text-xs">
        <span class="h-2 w-2 shrink-0 rounded-full bg-blue-600" />
        <span class="shrink-0 font-medium text-blue-600">
          {{ placement === 'workbench' ? '待终签确认' : cardTypeLabel(activeCard.type) }}
        </span>
        <span class="min-w-0 flex-1 truncate text-gray-600" :title="cardBrief(activeCard)">
          {{ cardBrief(activeCard) }}
        </span>
      </div>
      <div class="flex shrink-0 items-center gap-2">
        <el-button
          v-if="isOptionalQuestion"
          size="small"
          plain
          :loading="aborting"
          @click="handleSkipOptionalQuestion"
        >
          跳过
        </el-button>
        <el-button
          v-else
          size="small"
          link
          type="danger"
          :loading="aborting"
          @click="handleAbortCard"
        >
          终止
        </el-button>
        <el-button size="small" type="primary" plain :disabled="aborting" @click="setCollapsed(false)">
          <el-icon class="mr-1"><ArrowUp /></el-icon>
          <span>{{ placement === 'workbench' ? '展开签字' : '展开继续' }}</span>
        </el-button>
      </div>
    </div>

    <!-- 展开态：统一浮层承载卡片 -->
    <div
      v-show="!collapsed"
      class="overflow-hidden border border-gray-200/90 bg-white"
      :class="placement === 'workbench' ? 'rounded-t-2xl shadow-xl shadow-gray-900/10' : 'rounded-2xl shadow-lg shadow-gray-900/8'"
    >
      <!-- PERMISSION / QUESTION 卡已将控制簇合并进卡片单层头，消除双层顶栏 -->
      <div
        v-if="!isMergedHeaderCard"
        class="flex items-center justify-between gap-2 border-b border-gray-100 bg-gray-50/70 px-4 py-2 text-xs text-gray-500"
      >
        <div class="flex min-w-0 flex-1 items-center gap-2">
          <span class="h-1.5 w-1.5 shrink-0 rounded-full bg-blue-600" />
          <span class="font-medium text-gray-700">{{ cardTypeLabel(activeCard.type) }}</span>
          <span class="text-[11px] text-gray-400">· 核对后完成操作</span>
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
            title="暂时收起以查看上方内容"
            @click="setCollapsed(true)"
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
          :show-dock-controls="isMergedHeaderCard"
          :placement="placement"
          :dock-pending-index="activeIndex"
          :dock-pending-count="pendingList.length"
          :can-step-prev="activeIndex > 0"
          :can-step-next="activeIndex < pendingList.length - 1"
          :aborting="aborting"
          :from-workbench-fallback="Boolean(fallbackWorkbench && activeCard.rawPayload?.fastTrack)"
          :precheck-pending-notice="precheckPendingNotice"
          @step="stepPending"
          @collapse="setCollapsed(true)"
          @abort="handleAbortCard"
          @open-workbench="(c) => $emit('open-workbench', c)"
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
  prefillEvent: { type: Object, default: null },
  /** 'chat' (左侧对话底栏) | 'workbench' (右侧工作台底栏原地弹出) */
  placement: { type: String, default: 'chat' },
  /** 工作台收起时回落到左侧 Dock 的标记，卡片上露出「回工作台对照」入口 */
  fallbackWorkbench: { type: Boolean, default: false },
  /** 后台预审尚未完成时的提醒文案（透传给终签卡） */
  precheckPendingNotice: { type: String, default: '' }
})

const emit = defineEmits(['decided', 'expired', 'revoked', 'collapsed-change', 'open-workbench'])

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

/** PERMISSION / QUESTION 卡片采用合并单层头，避免双层顶栏 */
const isMergedHeaderCard = computed(() =>
  activeCard.value?.type === 'PERMISSION' || activeCard.value?.type === 'QUESTION'
)

/** 可选轻量澄清卡（required=false）：迷你条支持直接跳过按默认继续 */
const isOptionalQuestion = computed(() =>
  activeCard.value?.type === 'QUESTION' && !activeCard.value?.rawPayload?.required
)

function setCollapsed(val) {
  collapsed.value = Boolean(val)
  emit('collapsed-change', collapsed.value)
}

watch(
  () => props.focusDecisionId,
  (id) => {
    if (id) {
      manualFocusId.value = id
      setCollapsed(false)
    }
  }
)

// 切换到新卡片（或回到工作台待签态）时自动展开
watch(
  () => activeCard.value?.decisionId,
  (newId, oldId) => {
    if (newId && newId !== oldId) {
      setCollapsed(false)
    }
    if (!newId) {
      manualFocusId.value = ''
      setCollapsed(false)
    }
  }
)

function stepPending(delta) {
  const next = activeIndex.value + delta
  if (next >= 0 && next < pendingList.value.length) {
    manualFocusId.value = pendingList.value[next].decisionId
  }
}

async function handleSkipOptionalQuestion() {
  const card = activeCard.value
  if (!card || aborting.value) return
  aborting.value = true
  try {
    const commandId = `cmd_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
    const resp = await decideHitlDecision(card.decisionId, {
      option: 'SKIP_QUESTION',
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

async function handleAbortCard() {
  const card = activeCard.value
  if (!card || aborting.value) return
  try {
    await ElMessageBox.confirm(
      `确定要终止/作废当前「${cardTypeLabel(card.type)}」并返回吗？`,
      '终止当前确认',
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

defineExpose({
  expand: () => setCollapsed(false),
  collapse: () => setCollapsed(true)
})
</script>

<style scoped>
.dock-card-body > :deep(*) {
  border: none !important;
  border-radius: 0 !important;
  box-shadow: none !important;
}
</style>
