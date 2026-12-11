<template>
  <el-drawer
    v-model="visible"
    direction="rtl"
    size="720px"
    append-to-body
    :show-close="true"
    class="review-extra-drawer"
  >
    <template #header>
      <div class="flex min-w-0 items-center gap-2">
        <span class="shrink-0 text-[15px]">📄</span>
        <div class="min-w-0">
          <div class="truncate text-[15px] font-semibold text-gray-900">
            {{ current?.pending === false ? '只读 · ' : `# ${current?.rowNo} ` }}{{ current?.category || '文件条目详情' }}
          </div>
          <div class="truncate text-[11px] font-normal text-gray-400" :title="taskTitle">最原始文件类别信息 与 AI 核验依据 对照 · {{ taskTitle }}</div>
        </div>
      </div>
    </template>

    <div v-if="current" class="flex h-full min-h-0 flex-col gap-3">
      <!-- 条目头：状态与标签 -->
      <div class="flex flex-wrap items-center gap-2">
        <span v-if="current.pending !== false && Number(current.rowNo) > 0" class="rounded-md bg-gray-100 px-2 py-1 font-mono text-xs text-gray-600"># {{ current.rowNo }}</span>
        <span v-else class="rounded-md bg-gray-100 px-2 py-1 text-xs text-gray-500">只读参考</span>
        <span class="text-sm font-semibold text-gray-900">{{ current.category || '—' }}</span>
        <span v-if="current.groupName" class="rounded-md border border-gray-200 bg-gray-50 px-1.5 py-0.5 text-[11px] text-gray-500">{{ current.groupName }}</span>
        <span v-if="current.lightColor" class="inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[11px] font-medium" :class="lightBadgeClass(current.lightColor)">
          <span class="h-1.5 w-1.5 rounded-full" :class="lightDotClass(current.lightColor)"></span>AI {{ lightLabel(current.lightColor) }}
        </span>
        <span v-else-if="current.pending !== false" class="inline-flex items-center gap-1 rounded-full border border-gray-200 bg-gray-50 px-2 py-0.5 text-[11px] text-gray-500">
          待 AI 核验
        </span>
        <span v-if="current.statusLabel" class="rounded-md border px-1.5 py-0.5 text-[11px]" :class="statusClass(current.statusLabel)">{{ current.statusLabel }}</span>
        <span v-if="current.returned" class="rounded-md border border-red-200 bg-red-50 px-1.5 py-0.5 text-[11px] text-red-600">上次退回</span>
      </div>

      <!-- 双栏对照：左原始填报 / 右 AI 核验 -->
      <div class="grid min-h-0 flex-1 grid-cols-1 gap-3 overflow-hidden lg:grid-cols-2">
        <!-- 左：最原始文件类别信息 -->
        <div class="thin-scroll min-h-0 overflow-y-auto rounded-lg border border-gray-200">
          <div class="sticky top-0 z-10 border-b border-gray-100 bg-gray-50 px-3 py-2 text-xs font-semibold text-gray-700">📄 最原始文件类别信息</div>
          <dl class="m-0 divide-y divide-gray-100 text-xs">
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">文件类别</dt>
              <dd class="min-w-0 break-words font-semibold text-gray-900">{{ current.category || '—' }}</dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">归档分组</dt>
              <dd class="min-w-0 break-words text-gray-700">{{ current.groupName || '—' }}</dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">类别编码</dt>
              <dd class="min-w-0 break-all font-mono text-gray-600">{{ current.categoryCode || '—' }}</dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">正式原件</dt>
              <dd class="min-w-0 break-all">
                <a
                  v-if="current.fileUrl"
                  :href="current.fileUrl"
                  target="_blank"
                  rel="noopener"
                  class="font-medium text-blue-600 hover:underline"
                >📎 {{ current.fileName || '查看原件' }}</a>
                <span v-else class="font-medium text-red-500">未上传正式原件</span>
              </dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">补充附件</dt>
              <dd class="min-w-0 break-all">
                <a
                  v-if="current.extraAttachmentUrl"
                  :href="current.extraAttachmentUrl"
                  target="_blank"
                  rel="noopener"
                  class="font-medium text-amber-600 hover:underline"
                >📎 {{ current.extraAttachmentName || '查看附件' }}</a>
                <span v-else class="text-gray-400">—</span>
              </dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">填报摘要</dt>
              <dd class="whitespace-pre-wrap break-words text-gray-700">{{ current.summary || '—' }}</dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">提供人</dt>
              <dd class="break-words text-gray-700">{{ current.provider || '—' }}</dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">提供时间</dt>
              <dd class="break-words font-mono text-gray-700">{{ current.providerTime || '—' }}</dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">申报人备注</dt>
              <dd class="whitespace-pre-wrap break-words text-gray-700">{{ current.remark || '—' }}</dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">上次 PM 意见</dt>
              <dd class="whitespace-pre-wrap break-words" :class="current.returned ? 'font-medium text-amber-600' : 'text-blue-700'">{{ current.lastPmOpinion || current.pmOpinion || '—（首次提审，无历史退回意见）' }}</dd>
            </div>
            <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
              <dt class="text-gray-400">条目 ID</dt>
              <dd class="break-all font-mono text-[11px] text-gray-500">{{ current.entryId || '—' }}</dd>
            </div>
          </dl>
        </div>

        <!-- 右：AI 核验依据与预填意见 -->
        <div class="thin-scroll min-h-0 space-y-3 overflow-y-auto">
          <div class="rounded-lg border p-3 text-xs leading-relaxed" :class="current.lightColor ? lightSurfaceClass(current.lightColor) : 'border-gray-200 bg-gray-50'">
            <div class="mb-1 font-semibold text-gray-800">AI 原件核验结论</div>
            <div v-if="current.evidence" class="text-gray-700">{{ current.evidence }}</div>
            <div v-else class="text-gray-500">该条目暂未产出 AI 核验结论，请结合左侧最原始文件类别信息与附件链接直接人工核对。</div>
          </div>
          <div v-if="current.historyTips?.length" class="rounded-lg border border-amber-100 bg-amber-50/70 p-3 text-xs leading-relaxed">
            <div class="mb-1 font-semibold text-amber-700">历史同类驳回提示</div>
            <div v-for="(t, ti) in current.historyTips" :key="ti" class="text-gray-700">• {{ t }}</div>
          </div>
          <div v-if="current.defaultOpinion" class="rounded-lg border border-gray-100 bg-gray-50 p-3 text-xs leading-relaxed">
            <div class="mb-1 font-semibold text-gray-700">AI 预填审核意见</div>
            <div class="text-gray-700">{{ current.defaultOpinion }}</div>
          </div>
        </div>
      </div>

      <!-- 当场改判 -->
      <div v-if="canJudge && current.pending !== false && Number(current.rowNo) > 0" class="flex flex-wrap items-center gap-2 border-t border-gray-100 pt-2 text-xs">
        <span class="shrink-0 font-medium text-gray-500">看完改判：</span>
        <button
          type="button"
          class="rounded border px-2.5 py-1"
          :class="isPass === true ? 'border-emerald-200 bg-emerald-50 font-semibold text-emerald-600' : 'border-gray-200 bg-white text-gray-500'"
          @click="emit('judge', { rowNo: current.rowNo, pass: true })"
        >✓ 通过</button>
        <button
          type="button"
          class="rounded border px-2.5 py-1"
          :class="isPass === false ? 'border-red-200 bg-red-50 font-semibold text-red-600' : 'border-gray-200 bg-white text-gray-500'"
          @click="emit('judge', { rowNo: current.rowNo, pass: false })"
        >✕ 退回</button>
      </div>
    </div>

    <template #footer>
      <div class="flex items-center justify-between gap-2">
        <span class="text-[11px] text-gray-400">
          {{ total ? `${Math.min(index + 1, total)} / ${total}` : '—' }}
        </span>
        <div class="flex items-center gap-2">
          <el-button size="small" :disabled="index <= 0" @click="step(-1)">← 上一项</el-button>
          <el-button size="small" :disabled="index >= total - 1" @click="step(1)">下一项 →</el-button>
          <el-button size="small" type="primary" @click="visible = false">完成核对</el-button>
        </div>
      </div>
    </template>
  </el-drawer>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  items: { type: Array, default: () => [] },
  index: { type: Number, default: 0 },
  taskTitle: { type: String, default: '' },
  /** 是否允许当场改判（PM 逐条意见权限 + 未锁定） */
  canJudge: { type: Boolean, default: false },
  /** rowNo → pass 布尔映射（草稿当前判定） */
  passMap: { type: Object, default: () => ({}) }
})
const emit = defineEmits(['update:modelValue', 'update:index', 'judge'])

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v)
})
const total = computed(() => props.items.length)
const current = computed(() => props.items[props.index] || null)
const isPass = computed(() => {
  const val = props.passMap?.[String(current.value?.rowNo)]
  if (val === undefined) return null
  return val !== false
})

function step(delta) {
  const next = props.index + delta
  if (next < 0 || next >= total.value) return
  emit('update:index', next)
}

function statusClass(label) {
  if (label === '已取得') return 'border-emerald-200 bg-emerald-50 text-emerald-600'
  if (label === '空缺') return 'border-amber-200 bg-amber-50 text-amber-600'
  if (label === '不涉及') return 'border-gray-200 bg-gray-50 text-gray-500'
  return 'border-gray-200 bg-white text-gray-500'
}
function lightLabel(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'RED') return '异常'
  if (c === 'YELLOW') return '预警'
  return '正常'
}
function lightBadgeClass(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'RED') return 'border-red-200 bg-red-50 text-red-600'
  if (c === 'YELLOW') return 'border-amber-200 bg-amber-50 text-amber-600'
  return 'border-emerald-200 bg-emerald-50 text-emerald-600'
}
function lightDotClass(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'RED') return 'bg-red-500'
  if (c === 'YELLOW') return 'bg-amber-500'
  return 'bg-emerald-500'
}
function lightSurfaceClass(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'RED') return 'border-red-200 bg-red-50/50'
  if (c === 'YELLOW') return 'border-amber-200 bg-amber-50/50'
  return 'border-emerald-200 bg-emerald-50/40'
}
</script>
