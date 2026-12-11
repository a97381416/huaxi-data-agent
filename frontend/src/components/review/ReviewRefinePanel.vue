<template>
  <div class="flex h-full min-h-0 flex-col gap-2">
    <!-- 筛选 -->
    <div class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-gray-200 bg-gray-50 px-3 py-1.5">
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

    <!-- 预审精修模式：重点项置顶 + 「其余 N 项」折叠行（对齐 4.2 表C） -->
    <div v-if="isPrecheckMode" class="thin-scroll min-h-0 flex-1 space-y-1.5 overflow-y-auto pr-0.5">
      <div class="overflow-hidden rounded-lg border border-gray-200 bg-white">
        <table class="w-full table-fixed border-collapse text-xs">
          <colgroup>
            <col class="w-12" />
            <col class="w-[24%]" />
            <col class="w-[128px]" />
            <col />
          </colgroup>
          <thead>
            <tr class="border-b border-gray-100 bg-gray-50/80 text-left text-gray-400">
              <th class="px-2.5 py-1.5 font-medium">#</th>
              <th class="px-2.5 py-1.5 font-medium">文件类别 &amp; AI 灯色</th>
              <th class="px-2.5 py-1.5 font-medium">审核判定</th>
              <th class="px-2.5 py-1.5 font-medium">项目经理意见（AI 已预填，可直接修改）</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="row in visibleFocusRows"
              :key="`f-${row.rowNo}`"
              class="border-t border-gray-100 align-top"
              :class="errorRows.has(row.rowNo) ? 'bg-red-50/60' : rowTrClass(row)"
            >
              <td class="px-2.5 py-1.5 font-mono text-gray-400">{{ row.rowNo }}</td>
              <td class="px-2.5 py-1.5">
                <div class="break-words font-medium text-gray-800">{{ row.category || '—' }}</div>
                <div class="mt-1 flex flex-wrap items-center gap-1">
                  <span v-if="lightBadge(row)" class="rounded px-1 py-0.5 text-[10px]" :class="lightBadge(row).cls">{{ lightBadge(row).text }}</span>
                  <span v-if="row.statusLabel && row.statusLabel !== '已取得'" class="rounded bg-gray-100 px-1 text-[10px] text-gray-500">{{ row.statusLabel }}</span>
                </div>
              </td>
              <td class="px-2.5 py-1.5">
                <div class="inline-flex overflow-hidden rounded-md border border-gray-200">
                  <button
                    type="button"
                    class="px-2 py-1 text-[11px] transition-colors"
                    :class="(judge[row.rowNo] || 'pass') === 'pass' ? 'bg-emerald-50 font-semibold text-emerald-600' : 'bg-white text-gray-400 hover:bg-gray-50'"
                    @click="setJudge(row, 'pass')"
                  >✓ 通过</button>
                  <button
                    type="button"
                    class="px-2 py-1 text-[11px] transition-colors"
                    :class="(judge[row.rowNo] || 'pass') === 'reject' ? 'bg-red-50 font-semibold text-red-600' : 'bg-white text-gray-400 hover:bg-gray-50'"
                    @click="setJudge(row, 'reject')"
                  >✕ 退回</button>
                </div>
              </td>
              <td class="px-2.5 py-1.5">
                <input
                  v-model="opinion[row.rowNo]"
                  type="text"
                  class="w-full rounded-md border px-2 py-1 text-[11px] outline-none focus:border-blue-400"
                  :class="errorRows.has(row.rowNo) ? 'border-red-300 bg-white' : 'border-gray-200 bg-white'"
                  :placeholder="opinionPlaceholder(row)"
                  @input="errorRows.delete(row.rowNo)"
                />
                <div v-if="historyTipText(row)" class="mt-1 text-[10px] leading-snug text-amber-600">💡 同类历史驳回：{{ historyTipText(row) }}</div>
                <div v-if="errorRows.has(row.rowNo)" class="mt-0.5 text-[10px] text-red-500">{{ errorRows.get(row.rowNo) }}</div>
              </td>
            </tr>

            <!-- 其余 N 项折叠汇总行 -->
            <tr v-if="normalRows.length && normalCollapsed" class="border-t border-gray-100 bg-emerald-50/40 align-middle">
              <td class="px-2.5 py-1.5 font-mono text-[11px] text-emerald-700">其余{{ normalRows.length }}项</td>
              <td class="px-2.5 py-1.5">
                <div class="truncate text-gray-700" :title="normalRows.map((r) => r.category).join(' / ')">
                  {{ normalRows.slice(0, 3).map((r) => r.category).join(' / ') }}{{ normalRows.length > 3 ? ' 等' : '' }}
                </div>
                <div class="mt-1"><span class="rounded bg-emerald-100 px-1 py-0.5 text-[10px] text-emerald-600">🟢 AI 核验无异常</span></div>
              </td>
              <td class="px-2.5 py-1.5">
                <span class="rounded bg-emerald-50 px-1.5 py-0.5 text-[11px] font-medium text-emerald-600">✓ 全部通过</span>
              </td>
              <td class="px-2.5 py-1.5 text-right">
                <button
                  type="button"
                  class="rounded-md border border-blue-200 bg-white px-2 py-1 text-[11px] font-medium text-blue-600 transition-colors hover:bg-blue-50"
                  @click="normalCollapsed = false"
                >全部展开（{{ normalRows.length }}项）▾</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <!-- 展开后的其余 N 项：顶部收起控制条 + 逐行精修 -->
      <template v-if="normalRows.length && !normalCollapsed">
        <div class="flex items-center justify-between rounded-lg border border-blue-100 bg-blue-50/50 px-3 py-1.5 text-[11px] text-blue-700">
          <span>其余 {{ normalRows.length }} 项已展开（逐条精修后回写拟办方案）</span>
          <button
            type="button"
            class="rounded-md border border-blue-200 bg-white px-2 py-0.5 font-medium text-blue-600 transition-colors hover:bg-blue-50"
            @click="normalCollapsed = true"
          >收起其余 {{ normalRows.length }} 项 ▴</button>
        </div>
        <div class="overflow-hidden rounded-lg border border-gray-200 bg-white">
          <table class="w-full table-fixed border-collapse text-xs">
            <colgroup>
              <col class="w-12" />
              <col class="w-[24%]" />
              <col class="w-[128px]" />
              <col />
            </colgroup>
            <tbody>
              <tr
                v-for="row in visibleNormalRows"
                :key="`n-${row.rowNo}`"
                class="border-t border-gray-100 align-top"
                :class="errorRows.has(row.rowNo) ? 'bg-red-50/60' : rowTrClass(row)"
              >
                <td class="px-2.5 py-1.5 font-mono text-gray-400">{{ row.rowNo }}</td>
                <td class="px-2.5 py-1.5">
                  <div class="break-words font-medium text-gray-800">{{ row.category || '—' }}</div>
                  <div class="mt-1"><span class="rounded bg-emerald-50 px-1 py-0.5 text-[10px] text-emerald-600">🟢 绿灯</span></div>
                </td>
                <td class="px-2.5 py-1.5">
                  <div class="inline-flex overflow-hidden rounded-md border border-gray-200">
                    <button
                      type="button"
                      class="px-2 py-1 text-[11px] transition-colors"
                      :class="(judge[row.rowNo] || 'pass') === 'pass' ? 'bg-emerald-50 font-semibold text-emerald-600' : 'bg-white text-gray-400 hover:bg-gray-50'"
                      @click="setJudge(row, 'pass')"
                    >✓ 通过</button>
                    <button
                      type="button"
                      class="px-2 py-1 text-[11px] transition-colors"
                      :class="(judge[row.rowNo] || 'pass') === 'reject' ? 'bg-red-50 font-semibold text-red-600' : 'bg-white text-gray-400 hover:bg-gray-50'"
                      @click="setJudge(row, 'reject')"
                    >✕ 退回</button>
                  </div>
                </td>
                <td class="px-2.5 py-1.5">
                  <input
                    v-model="opinion[row.rowNo]"
                    type="text"
                    class="w-full rounded-md border px-2 py-1 text-[11px] outline-none focus:border-blue-400"
                    :class="errorRows.has(row.rowNo) ? 'border-red-300 bg-white' : 'border-gray-200 bg-white'"
                    :placeholder="opinionPlaceholder(row)"
                    @input="errorRows.delete(row.rowNo)"
                  />
                  <div v-if="historyTipText(row)" class="mt-1 text-[10px] leading-snug text-amber-600">💡 同类历史驳回：{{ historyTipText(row) }}</div>
                  <div v-if="errorRows.has(row.rowNo)" class="mt-0.5 text-[10px] text-red-500">{{ errorRows.get(row.rowNo) }}</div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
      <el-empty v-if="!visibleFocusRows.length && !visibleNormalRows.length" description="没有符合条件的文件条目" :image-size="60" />
    </div>

    <!-- 慢轨/工作台兼容模式：节点分组表（保留既有交互零破坏） -->
    <div v-else class="thin-scroll min-h-0 flex-1 space-y-2 overflow-y-auto pr-0.5">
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
              <td class="px-2 py-1.5 font-mono text-gray-400">{{ row.rowNo }}</td>
              <td class="px-2 py-1.5">
                <div class="break-words font-medium text-gray-800">{{ row.category || '—' }}</div>
                <div class="mt-0.5 truncate text-[11px] text-gray-400" :title="row.fileName">{{ row.fileName || '—' }}</div>
              </td>
              <td class="px-2 py-1.5">
                <span :class="row.statusLabel === '空缺' ? 'font-medium text-amber-600' : row.statusLabel === '已取得' ? 'text-emerald-600' : 'text-gray-500'">
                  {{ row.statusLabel }}
                </span>
              </td>
              <td class="px-2 py-1.5">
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
              <td class="px-2 py-1.5">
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
</template>

<script setup>
import { computed, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'

/**
 * 精修判定面板（自「人工兜底精修抽屉」抽出为可复用面板，2026-12-08）：
 * 同一份内容既被老抽屉（ReviewPartialJudgeDrawer，审核工作台在用）包装，
 * 也作为「台账全貌」合并抽屉的 🔧 精修判定 Tab 嵌入。
 * 状态初始化由宿主在打开时调用 init()；提交由宿主 footer 调 submit()（校验+emit confirm+返回是否成功）。
 */
const props = defineProps({
  rows: { type: Array, default: () => [] },
  initialDecisions: { type: Object, default: () => ({}) }
})
const emit = defineEmits(['confirm', 'stats'])

const keyword = ref('')
const activeFilter = ref('all')
const nodeOpen = reactive({})
const judge = reactive({})
const opinion = reactive({})
const errorRows = reactive(new Map())
/** 其余 N 项折叠态（预审精修模式专用，默认收起） */
const normalCollapsed = ref(true)

/** 预审精修模式：条目带 _zone（focus/normal）标记即启用 */
const isPrecheckMode = computed(() => props.rows.some((r) => r._zone === 'focus' || r._zone === 'normal'))
const focusRows = computed(() => props.rows.filter((r) => r._zone === 'focus'))
const normalRows = computed(() => props.rows.filter((r) => r._zone === 'normal'))

/** 打开/重置（宿主在抽屉打开时调用） */
function init() {
  keyword.value = ''
  activeFilter.value = 'all'
  errorRows.clear()
  normalCollapsed.value = true
  for (const key of Object.keys(judge)) delete judge[key]
  for (const key of Object.keys(opinion)) delete opinion[key]
  for (const row of props.rows) {
    const initD = props.initialDecisions?.[row.rowNo]
    judge[row.rowNo] = initD ? (initD.pass ? 'pass' : 'reject') : (row.defaultPass === false ? 'reject' : 'pass')
    const preset = initD?.opinion ?? row.defaultOpinion ?? (row.pmOpinion ? String(row.pmOpinion) : '')
    opinion[row.rowNo] = preset ?? ''
  }
  for (const group of groups.value) nodeOpen[group.key] = true
  emitStats()
}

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
const statsText = computed(() => {
  const text = `通过 ${stats.value.pass} 条 · 退回 ${stats.value.reject} 条`
  if (isPrecheckMode.value && normalCollapsed.value) {
    return `${text}（含折叠 ${normalRows.value.length} 项）`
  }
  return text
})

/** 判定变化时向宿主广播统计（合并抽屉 Tab 栏右侧常驻展示） */
function emitStats() {
  emit('stats', { pass: stats.value.pass, reject: stats.value.reject, text: statsText.value })
}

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

function matchKeyword(row) {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return true
  return [row.category, row.fileName, row.summary, row.evidence]
    .some((v) => String(v || '').toLowerCase().includes(kw))
}

const visibleFocusRows = computed(() => focusRows.value.filter((row) => {
  if (activeFilter.value === 'reject' && (judge[row.rowNo] || 'pass') !== 'reject') return false
  if (activeFilter.value === 'vacant' && row.statusLabel !== '空缺') return false
  if (activeFilter.value === 'pending' && !needsAttention(row)) return false
  return matchKeyword(row)
}))

const visibleNormalRows = computed(() => normalRows.value.filter((row) => {
  if (activeFilter.value === 'reject' && (judge[row.rowNo] || 'pass') !== 'reject') return false
  if (activeFilter.value === 'vacant' && row.statusLabel !== '空缺') return false
  if (activeFilter.value === 'pending' && !needsAttention(row)) return false
  return matchKeyword(row)
}))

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
    if (items.length) {
      out.push({
        key: group.key,
        nodeName: group.nodeName,
        items,
        passCount: items.filter((r) => (judge[r.rowNo] || 'pass') !== 'reject').length,
        rejectCount: items.filter((r) => (judge[r.rowNo] || 'pass') === 'reject').length
      })
    }
  }
  return out
})

function toggleNode(key) {
  nodeOpen[key] = !nodeOpen[key]
}

/** AI 灯色徽标（红/黄/绿 + 特殊标记） */
function lightBadge(row) {
  const color = String(row.lightColor || '').toUpperCase()
  if (row.isConfidential) return { text: '涉密短路 · 待人工抽查', cls: 'bg-amber-50 text-amber-600' }
  if (row.sealDegraded) return { text: '印章降级 · 待人工复核', cls: 'bg-amber-50 text-amber-600' }
  if (color === 'RED') return { text: '🔴 红灯 · 异常', cls: 'bg-red-50 text-red-600' }
  if (color === 'YELLOW') return { text: '🟡 黄灯 · 预警', cls: 'bg-amber-50 text-amber-600' }
  if (color === 'GREEN' && row.returned) return { text: '🟢 已补正 · 上次退回', cls: 'bg-emerald-50 text-emerald-600' }
  if (color === 'GREEN') return { text: '🟢 绿灯', cls: 'bg-emerald-50 text-emerald-600' }
  if (row.tagText) return { text: row.tagText, cls: row.tagLevel === 'red' ? 'bg-red-50 text-red-600' : row.tagLevel === 'green' ? 'bg-emerald-50 text-emerald-600' : 'bg-amber-50 text-amber-600' }
  return null
}

function rowTrClass(row) {
  const color = String(row.lightColor || '').toUpperCase()
  if (color === 'RED') return 'bg-red-50/30'
  if (color === 'YELLOW' || row.returned) return 'bg-amber-50/30'
  return ''
}

function setJudge(row, val) {
  judge[row.rowNo] = val
  errorRows.delete(row.rowNo)
  emitStats()
}

function opinionPlaceholder(row) {
  if ((judge[row.rowNo] || 'pass') === 'reject') return '退回原因（必填）：哪里不行、要改什么'
  if (Number(row.notApplicable) !== 0) return '必填：说明原因/结论'
  return '可选：补充说明（缺省按「资料已复核，通过」）'
}

/** 同类历史驳回提示（卡片不放，仅精修面板逐行参考；无则不渲染） */
function historyTipText(row) {
  const tips = Array.isArray(row.historyTips) ? row.historyTips.filter((t) => String(t || '').trim()) : []
  return tips.join('；')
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

/** 宿主 footer「确认」入口：校验→emit confirm→返回是否成功（宿主据此关抽屉） */
function submit() {
  if (!validate()) {
    ElMessage.warning(`有 ${errorRows.size} 行需要补充意见，已标红`)
    activeFilter.value = 'all'
    return false
  }
  const rowDecisions = props.rows.map((row) => {
    const isReject = (judge[row.rowNo] || 'pass') === 'reject'
    let op = String(opinion[row.rowNo] || '').trim()
    if (!isReject && !op && Number(row.notApplicable) === 0) op = row.defaultOpinion || '资料已复核，通过'
    return {
      rowNo: row.rowNo,
      entryId: row.entryId || '',
      category: row.category || '',
      pass: !isReject,
      opinion: op
    }
  })
  emit('confirm', {
    rowDecisions,
    passCount: stats.value.pass,
    rejectCount: stats.value.reject
  })
  return true
}

defineExpose({ init, submit })

// 首次挂载即初始化（宿主打开时通常会再调一次以重置）
init()
</script>
