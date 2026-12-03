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
        <span class="shrink-0 text-[15px]">✂️</span>
        <div class="min-w-0">
          <div class="truncate text-[15px] font-semibold text-gray-900">部分通过 · 逐条判定</div>
          <div class="truncate text-[11px] font-normal text-gray-400">
            {{ taskTitle || '审核任务' }} · 退回行须写明原因，确定后回填工作台
          </div>
        </div>
      </div>
    </template>

    <div class="flex h-full flex-col gap-3">
      <!-- 筛选 -->
      <div class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-gray-200 bg-gray-50 px-3 py-2">
        <div class="flex flex-wrap items-center gap-2">
          <el-input v-model="keyword" size="small" placeholder="搜索类别 / 文件 / 摘要" clearable class="w-[200px]" />
          <button
            v-for="f in filters"
            :key="f.value"
            type="button"
            class="inline-flex h-6 items-center rounded-full border px-2.5 text-xs"
            :class="activeFilter === f.value ? f.activeCls : 'border-gray-200 bg-white text-gray-600'"
            @click="activeFilter = f.value"
          >{{ f.label }}</button>
        </div>
        <span class="text-[11px] text-gray-500">{{ statsText }}</span>
      </div>

      <!-- 节点分组表 -->
      <div class="thin-scroll min-h-0 flex-1 space-y-2 overflow-y-auto pr-0.5">
        <div v-for="group in visibleGroups" :key="group.key" class="overflow-hidden rounded-lg border border-gray-200 bg-white">
          <button
            type="button"
            class="flex w-full items-center justify-between gap-2 border-b border-gray-100 bg-gray-50 px-3 py-2 text-left hover:bg-gray-100"
            @click="toggleNode(group.key)"
          >
            <span class="flex min-w-0 items-center gap-1.5 text-xs font-semibold text-gray-800">
              <span class="inline-block w-3 text-[10px] text-gray-400 transition-transform" :class="nodeOpen[group.key] ? '' : '-rotate-90'">▾</span>
              <span class="truncate">{{ group.nodeName }}</span>
            </span>
            <span class="shrink-0 text-[11px] text-gray-500">
              通过 {{ group.passCount }} · 退回 {{ group.rejectCount }} · 共 {{ group.items.length }}
            </span>
          </button>
          <table v-if="nodeOpen[group.key]" class="w-full table-fixed border-collapse text-xs">
            <colgroup>
              <col class="w-8" />
              <col class="w-[20%]" />
              <col class="w-14" />
              <col class="w-[136px]" />
              <col />
            </colgroup>
            <thead>
              <tr class="bg-white text-left text-gray-400">
                <th class="px-2 py-1.5 font-medium">#</th>
                <th class="px-2 py-1.5 font-medium">文件类别</th>
                <th class="px-2 py-1.5 font-medium">状态</th>
                <th class="px-2 py-1.5 font-medium">审核状态</th>
                <th class="px-2 py-1.5 font-medium">项目经理意见</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="row in group.items"
                :key="row.rowNo"
                class="border-t border-gray-100 align-top"
                :class="errorRows.has(row.rowNo) ? 'bg-red-50/60' : (row.returned ? 'bg-amber-50/30' : '')"
              >
                <td class="px-2 py-2 font-mono text-gray-400">{{ row.rowNo }}</td>
                <td class="px-2 py-2">
                  <div class="break-words font-medium text-gray-800">{{ row.category || '—' }}</div>
                  <div class="mt-0.5 truncate text-[11px] text-gray-400" :title="row.fileName">{{ row.fileName || '—' }}</div>
                </td>
                <td class="px-2 py-2">
                  <span :class="row.statusLabel === '空缺' ? 'font-medium text-amber-600' : row.statusLabel === '已取得' ? 'text-emerald-600' : 'text-gray-500'">
                    {{ row.statusLabel }}
                  </span>
                </td>
                <td class="px-2 py-2">
                  <div class="flex items-center gap-2">
                    <label class="flex cursor-pointer items-center gap-1 text-emerald-600">
                      <input v-model="judge[row.rowNo]" type="radio" :name="`pj-${row.rowNo}`" value="pass" class="accent-emerald-600" />
                      通过
                    </label>
                    <label class="flex cursor-pointer items-center gap-1 text-red-600">
                      <input v-model="judge[row.rowNo]" type="radio" :name="`pj-${row.rowNo}`" value="reject" class="accent-red-600" />
                      退回
                    </label>
                  </div>
                </td>
                <td class="px-2 py-2">
                  <input
                    v-model="opinion[row.rowNo]"
                    type="text"
                    class="w-full rounded-md border px-2 py-1 text-[11px] outline-none focus:border-blue-400"
                    :class="errorRows.has(row.rowNo) ? 'border-red-300 bg-white' : 'border-gray-200 bg-white'"
                    :placeholder="opinionPlaceholder(row)"
                    @input="errorRows.delete(row.rowNo)"
                  />
                  <div v-if="errorRows.has(row.rowNo)" class="mt-0.5 text-[10px] text-red-500">{{ errorRows.get(row.rowNo) }}</div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <el-empty v-if="!visibleGroups.length" description="没有符合条件的文件条目" :image-size="60" />
      </div>
    </div>

    <template #footer>
      <div class="flex flex-wrap items-center justify-between gap-2">
        <span class="text-[11px] text-gray-400">
          未单独判定的行默认通过；空缺/不涉及行按通过也须说明，退回行意见必填
        </span>
        <div class="flex items-center gap-2">
          <el-button size="small" @click="visible = false">取消</el-button>
          <el-button size="small" type="primary" @click="confirm">确认逐条判定并回填工作台</el-button>
        </div>
      </div>
    </template>
  </el-drawer>
</template>

<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'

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

const keyword = ref('')
const activeFilter = ref('all')
const nodeOpen = reactive({})
const judge = reactive({})
const opinion = reactive({})
const errorRows = reactive(new Map())

watch(visible, (open) => {
  if (!open) return
  keyword.value = ''
  activeFilter.value = 'all'
  errorRows.clear()
  for (const key of Object.keys(judge)) delete judge[key]
  for (const key of Object.keys(opinion)) delete opinion[key]
  for (const row of props.rows) {
    const init = props.initialDecisions?.[row.rowNo]
    judge[row.rowNo] = init ? (init.pass ? 'pass' : 'reject') : 'pass'
    opinion[row.rowNo] = init?.opinion ?? (row.pmOpinion ? String(row.pmOpinion) : '')
  }
  for (const group of groups.value) nodeOpen[group.key] = true
})

const groups = computed(() => {
  const map = new Map()
  for (const row of props.rows) {
    const name = row.nodeName || '其他文件'
    if (!map.has(name)) map.set(name, [])
    map.get(name).push(row)
  }
  return [...map.entries()].map(([nodeName, items], idx) => ({ key: `n${idx}`, nodeName, items }))
})

const stats = computed(() => {
  let pass = 0
  let reject = 0
  for (const row of props.rows) {
    if ((judge[row.rowNo] || 'pass') === 'reject') reject++
    else pass++
  }
  return { pass, reject, total: props.rows.length }
})
const statsText = computed(() => `通过 ${stats.value.pass} 条 · 退回 ${stats.value.reject} 条`)

function needOpinion(row) {
  if ((judge[row.rowNo] || 'pass') === 'reject') return true
  return Number(row.notApplicable) !== 0
}
function needsAttention(row) {
  if ((judge[row.rowNo] || 'pass') === 'reject') return true
  if (Number(row.notApplicable) !== 0 && !String(opinion[row.rowNo] || '').trim()) return true
  return false
}

const filters = computed(() => [
  { value: 'all', label: `全部 ${props.rows.length}`, activeCls: 'border-blue-200 bg-blue-50 font-semibold text-blue-600' },
  { value: 'reject', label: `已退回 ${stats.value.reject}`, activeCls: 'border-red-200 bg-red-50 font-semibold text-red-600' },
  { value: 'vacant', label: `空缺 ${props.rows.filter((r) => r.statusLabel === '空缺').length}`, activeCls: 'border-amber-200 bg-amber-50 font-semibold text-amber-600' },
  { value: 'pending', label: `需补意见 ${props.rows.filter(needsAttention).length}`, activeCls: 'border-gray-300 bg-gray-100 font-semibold text-gray-700' }
])

const visibleGroups = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  const out = []
  for (const group of groups.value) {
    const items = group.items.filter((row) => {
      if (activeFilter.value === 'reject' && (judge[row.rowNo] || 'pass') !== 'reject') return false
      if (activeFilter.value === 'vacant' && row.statusLabel !== '空缺') return false
      if (activeFilter.value === 'pending' && !needsAttention(row)) return false
      if (!kw) return true
      return [row.category, row.fileName, row.summary]
        .some((v) => String(v || '').toLowerCase().includes(kw))
    })
    if (!items.length) continue
    out.push({
      key: group.key,
      nodeName: group.nodeName,
      items,
      passCount: items.filter((r) => (judge[r.rowNo] || 'pass') !== 'reject').length,
      rejectCount: items.filter((r) => (judge[r.rowNo] || 'pass') === 'reject').length
    })
  }
  return out
})

function toggleNode(key) {
  nodeOpen[key] = !nodeOpen[key]
}

function opinionPlaceholder(row) {
  if ((judge[row.rowNo] || 'pass') === 'reject') return '退回原因（必填）：哪里不行、要改什么'
  if (Number(row.notApplicable) !== 0) return '必填：说明原因/结论'
  return '可选：补充说明（缺省按「资料已复核，通过」）'
}

const AGREEMENT_PHRASES = ['通过', '通过。', '同意', '同意。', '部分通过。', '资料已复核，通过']

function validate() {
  errorRows.clear()
  for (const row of props.rows) {
    const v = String(opinion[row.rowNo] || '').trim()
    const isReject = (judge[row.rowNo] || 'pass') === 'reject'
    if (isReject) {
      if (!v) {
        errorRows.set(row.rowNo, '退回原因必填')
      } else if (AGREEMENT_PHRASES.includes(v)) {
        errorRows.set(row.rowNo, '退回原因不能是同意话术')
      }
    } else if (Number(row.notApplicable) !== 0 && !v) {
      errorRows.set(row.rowNo, '空缺/不涉及行按通过需说明原因')
    }
  }
  return errorRows.size === 0
}

function confirm() {
  if (!validate()) {
    ElMessage.warning(`有 ${errorRows.size} 行需要补充意见，已标红`)
    activeFilter.value = 'all'
    return
  }
  const rowDecisions = props.rows.map((row) => {
    const isReject = (judge[row.rowNo] || 'pass') === 'reject'
    let op = String(opinion[row.rowNo] || '').trim()
    if (!isReject && !op && Number(row.notApplicable) === 0) op = '资料已复核，通过'
    return { rowNo: row.rowNo, pass: !isReject, opinion: op }
  })
  emit('confirm', {
    rowDecisions,
    passCount: stats.value.pass,
    rejectCount: stats.value.reject
  })
  visible.value = false
}
</script>
