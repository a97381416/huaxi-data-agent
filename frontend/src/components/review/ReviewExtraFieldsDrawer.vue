<template>
  <el-drawer
    v-model="visible"
    direction="rtl"
    size="440px"
    append-to-body
    :show-close="true"
    class="review-extra-drawer"
  >
    <template #header>
      <div class="flex min-w-0 items-center gap-2">
        <span class="shrink-0 text-[15px]">📄</span>
        <div class="min-w-0">
          <div class="truncate text-[15px] font-semibold text-gray-900">文件条目详情</div>
          <div class="truncate text-[11px] font-normal text-gray-400" :title="taskTitle">{{ taskTitle }}</div>
        </div>
      </div>
    </template>

    <div v-if="current" class="flex h-full flex-col gap-3">
      <div class="flex flex-wrap items-center gap-2">
        <span class="rounded-md bg-gray-100 px-2 py-1 font-mono text-xs text-gray-600"># {{ current.rowNo }}</span>
        <span class="text-sm font-semibold text-gray-900">{{ current.category || '—' }}</span>
        <span
          class="rounded-md border px-1.5 py-0.5 text-[11px]"
          :class="statusClass(current.statusLabel)"
        >{{ current.statusLabel }}</span>
        <span
          v-if="current.returned"
          class="rounded-md border border-red-200 bg-red-50 px-1.5 py-0.5 text-[11px] text-red-600"
        >上次退回</span>
      </div>

      <div class="thin-scroll min-h-0 flex-1 overflow-y-auto rounded-lg border border-gray-200">
        <dl class="divide-y divide-gray-100 text-xs">
          <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
            <dt class="text-gray-400">文件</dt>
            <dd class="min-w-0 break-all">
              <a
                v-if="current.fileUrl"
                :href="current.fileUrl"
                target="_blank"
                rel="noopener"
                class="text-blue-600 hover:underline"
              >📎 {{ current.fileName || '查看原件' }}</a>
              <span v-else class="text-gray-400">—</span>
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
                class="text-blue-600 hover:underline"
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
            <dd class="font-mono text-gray-700">{{ current.providerTime || '—' }}</dd>
          </div>
          <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
            <dt class="text-gray-400">备注</dt>
            <dd class="whitespace-pre-wrap break-words text-gray-700">{{ current.remark || '—' }}</dd>
          </div>
          <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
            <dt class="text-gray-400">上次 PM 意见</dt>
            <dd class="whitespace-pre-wrap break-words text-blue-700">{{ current.pmOpinion || '—' }}</dd>
          </div>
          <div class="grid grid-cols-[96px_1fr] gap-3 px-3 py-2.5">
            <dt class="text-gray-400">条目 ID</dt>
            <dd class="break-all font-mono text-[11px] text-gray-500">{{ current.entryId || '—' }}</dd>
          </div>
        </dl>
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
  taskTitle: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue', 'update:index'])

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v)
})
const total = computed(() => props.items.length)
const current = computed(() => props.items[props.index] || null)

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
</script>
