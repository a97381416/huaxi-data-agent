<template>
  <el-drawer
    v-model="visible"
    direction="rtl"
    size="min(880px, 92vw)"
    append-to-body
    class="review-partial-drawer"
  >
    <template #header>
      <div class="flex min-w-0 items-center gap-2">
        <span class="shrink-0 text-[15px]">🔧</span>
        <div class="min-w-0">
          <div class="truncate text-[15px] font-semibold text-gray-900">
            {{ isPrecheckMode ? '人工兜底精修抽屉' : '部分通过 · 逐条判定' }}
          </div>
          <div class="truncate text-[11px] font-normal text-gray-400">
            <template v-if="isPrecheckMode">已预填 AI 预审判定与意见 · {{ taskTitle || '审核任务' }}</template>
            <template v-else>{{ taskTitle || '审核任务' }} · 退回行须写明原因，确定后回填工作台</template>
          </div>
        </div>
      </div>
    </template>

    <ReviewRefinePanel ref="panelRef" :rows="rows" :initial-decisions="initialDecisions" @confirm="onPanelConfirm" />

    <template #footer>
      <div class="flex flex-wrap items-center justify-between gap-2">
        <span class="text-[11px] text-gray-400">
          {{ isPrecheckMode
            ? '统计覆盖全部条目（重点项 + 其余正常项）；退回行意见必填且不得为同意话术'
            : '未单独判定的行默认通过；空缺/不涉及行按通过也须说明，退回行意见必填' }}
        </span>
        <div class="flex items-center gap-2">
          <el-button size="small" @click="visible = false">取消</el-button>
          <el-button size="small" type="primary" @click="panelRef?.submit()">
            {{ isPrecheckMode ? '确认精修并回填拟办方案' : '确认逐条判定并回填工作台' }}
          </el-button>
        </div>
      </div>
    </template>
  </el-drawer>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import ReviewRefinePanel from './ReviewRefinePanel.vue'

/**
 * 精修判定抽屉（薄壳）：内容面板已抽出为 {@link ReviewRefinePanel}（2026-12-08
 * 台账全貌合并抽屉复用同一面板）。对外 props/事件契约保持不变——审核工作台
 * （ReviewWorkbenchCard）与详情卡的既有调用零破坏。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  rows: { type: Array, default: () => [] },
  initialDecisions: { type: Object, default: () => ({}) },
  taskTitle: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue', 'confirm'])

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v)
})

const panelRef = ref(null)
const isPrecheckMode = computed(() => props.rows.some((r) => r._zone === 'focus' || r._zone === 'normal'))

watch(visible, (open) => {
  if (open) panelRef.value?.init()
})

function onPanelConfirm(payload) {
  emit('confirm', payload)
  visible.value = false
}
</script>
