<template>
  <section class="relative flex min-h-0 flex-1 flex-col overflow-hidden border-l border-gray-100 bg-white">
    <!-- 顶栏：视图标识 + 窄屏分段切换 + 收起工作台（始终保持可操作，不受下方确认遮罩影响） -->
    <div class="flex shrink-0 items-center justify-between gap-2 border-b border-gray-100 bg-white px-4 py-2">
      <div class="flex min-w-0 items-center gap-2 text-xs">
        <span class="text-sm">🧾</span>
        <span class="truncate font-semibold text-gray-700">审核工作台</span>
        <span v-if="store.view === 'detail' && activeTitle" class="min-w-0 truncate text-gray-400">· {{ activeTitle }}</span>
      </div>
      <div class="flex shrink-0 items-center gap-2">
        <!-- 窄屏（<1024px）分段切换 -->
        <div class="inline-flex overflow-hidden rounded-lg border border-gray-200 bg-gray-100 text-xs lg:hidden">
          <button
            type="button"
            class="px-2.5 py-1 font-medium"
            :class="store.narrowPane === 'chat' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500'"
            @click="store.narrowPane = 'chat'"
          >💬 对话</button>
          <button
            type="button"
            class="border-l border-gray-200 px-2.5 py-1 font-medium"
            :class="store.narrowPane === 'bench' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500'"
            @click="store.narrowPane = 'bench'"
          >🧾 工作台</button>
        </div>
        <button
          type="button"
          class="rounded-lg border border-gray-200 bg-gray-50 px-2.5 py-1 text-xs font-medium text-gray-600 hover:bg-white"
          @click="store.closeWorkbench()"
        >收起右侧工作台</button>
      </div>
    </div>

    <!-- 主体内容与局部上拉确认 Sheet 同一容器（只局部遮罩工作台，不锁左侧对话与工作台顶栏） -->
    <div class="relative flex min-h-0 flex-1 flex-col overflow-hidden">
      <!-- 两级视图无缝切换：待办队列 ↔ 审核详情 -->
      <ReviewDetailPanel
        v-if="store.view === 'detail' && store.activeTaskId"
        :side-query-active="sideQueryActive"
        @fast-submit="(e) => emit('fast-submit', e)"
      />
      <ReviewQueuePanel v-else />

      <!-- 局部微暗遮罩（Sheet 展开时激活；点击空白自动暂退成迷你条以便重新翻看原件） -->
      <div
        v-if="hasPendingConfirm && !sheetCollapsed"
        class="absolute inset-0 z-20 bg-gray-900/20 backdrop-blur-[1px] transition-opacity"
        title="点击暂退确认框并核对上方原件"
        @click="dockRef?.collapse?.()"
      />

      <!-- 原地底部上拉轻确认 Sheet（与提交按钮同侧，鼠标零折返） -->
      <Transition name="hitl-dock-slide">
        <div
          v-if="hasPendingConfirm"
          class="pointer-events-none absolute inset-x-0 bottom-0 z-30 flex justify-center"
          :class="sheetCollapsed ? 'px-4 pb-3' : 'px-4 pt-6'"
        >
          <div class="pointer-events-auto w-full max-w-2xl">
            <HitlActionDock
              ref="dockRef"
              placement="workbench"
              :decisions="pendingDecisions"
              :focus-decision-id="focusDecisionId"
              :precheck-pending-notice="precheckPendingNotice"
              @collapsed-change="(val) => (sheetCollapsed = val)"
              @decided="(resp) => emit('decided', resp)"
              @expired="(id) => emit('expired', id)"
            />
          </div>
        </div>
      </Transition>
    </div>
  </section>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { useReviewWorkbenchStore } from '@/stores/reviewWorkbench'
import HitlActionDock from '@/components/HitlActionDock.vue'
import ReviewQueuePanel from './ReviewQueuePanel.vue'
import ReviewDetailPanel from './ReviewDetailPanel.vue'

const props = defineProps({
  /** 左侧正在流式输出（查证中，右侧草稿保持） */
  sideQueryActive: { type: Boolean, default: false },
  /** 归属当前工作台的待确认决策单（一般为当前任务的快轨终签卡） */
  pendingDecisions: { type: Array, default: () => [] },
  focusDecisionId: { type: String, default: '' }
})
const emit = defineEmits(['fast-submit', 'decided', 'expired'])

const store = useReviewWorkbenchStore()
const dockRef = ref(null)
const sheetCollapsed = ref(false)

const activeTitle = computed(() => store.activeDetail?.basicInfo?.title || '')
const precheckPendingNotice = computed(() => {
  const pc = store.activeDetail?.precheck
  if (!pc || store.activeDetail?.docLedger === false) return ''
  const st = String(pc.status || '')
  if (st === 'DONE' || st === 'PARTIAL_DONE') return ''
  if (st === 'QUEUED' || st === 'RUNNING') {
    const done = Number(pc.doneEntries || 0)
    const total = pc.totalEntries ? `${pc.totalEntries}` : '全部'
    return `AI 预审尚在后台运行（已完成 ${done}/${total} 项），本次将按您的人工核验结果直接提交。`
  }
  if (st === 'FAILED' || st === 'CANCELLED') {
    return 'AI 预审本次未完成，本次将按您的人工核验结果直接提交。'
  }
  if (st === 'NONE') {
    return '本任务尚未完成 AI 预审，本次将按您的人工核验结果直接提交。'
  }
  return ''
})
const hasPendingConfirm = computed(() =>
  (props.pendingDecisions || []).some((d) => d.status === 'PENDING')
)

watch(hasPendingConfirm, (has) => {
  if (!has) sheetCollapsed.value = false
})

defineExpose({
  expandConfirm: () => dockRef.value?.expand?.()
})
</script>

<style scoped>
.hitl-dock-slide-enter-active {
  transition: opacity 0.24s ease-out, transform 0.26s cubic-bezier(0.22, 1, 0.36, 1);
}
.hitl-dock-slide-leave-active {
  transition: opacity 0.16s ease-in, transform 0.16s ease-in;
}
.hitl-dock-slide-enter-from {
  opacity: 0;
  transform: translateY(14px);
}
.hitl-dock-slide-leave-to {
  opacity: 0;
  transform: translateY(10px);
}
</style>
