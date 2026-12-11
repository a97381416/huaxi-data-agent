<template>
  <div class="flex min-h-0 flex-1 flex-col overflow-hidden">
    <!-- 头：标题 + 待办/已审切换 + 恢复暂存 + 刷新 -->
    <div class="shrink-0 space-y-2.5 border-b border-gray-100 bg-white px-5 pb-3 pt-4">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex min-w-0 items-center gap-2.5">
          <h2 class="m-0 text-base font-semibold text-gray-900">待审任务工作台</h2>
          <div class="inline-flex overflow-hidden rounded-lg border border-gray-200 bg-gray-100 text-xs">
            <button
              type="button"
              class="px-3 py-1 font-medium"
              :class="store.queueTab === 'todo' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500'"
              @click="store.queueTab = 'todo'"
            >待办（{{ store.todoCount }}）</button>
            <button
              type="button"
              class="border-l border-gray-200 px-3 py-1 font-medium"
              :class="store.queueTab === 'done' ? 'bg-emerald-50 font-semibold text-emerald-600' : 'text-gray-500'"
              @click="store.queueTab = 'done'"
            >本次已审（{{ store.doneCount }}）</button>
          </div>
        </div>
        <div class="flex items-center gap-2 text-xs">
          <button
            v-if="store.parkedTasks.length"
            type="button"
            class="inline-flex items-center gap-1 rounded-lg border border-amber-200 bg-amber-50 px-2.5 py-1 font-medium text-amber-700 hover:opacity-90"
            @click="openTask(store.parkedTasks[0].taskId)"
          >⏸ 恢复暂存草稿：{{ store.parkedTasks[0].shortName }}</button>
          <button
            type="button"
            class="rounded-lg border border-gray-200 bg-gray-50 px-2.5 py-1 text-gray-500 hover:text-gray-800"
            :disabled="store.queueLoading"
            @click="store.refreshQueue()"
          >
            <el-icon v-if="store.queueLoading" :size="12" class="is-loading"><Loading /></el-icon>
            <span v-else>↻</span> 刷新
          </button>
        </div>
      </div>

      <!-- 多维筛选胶囊（待办 Tab 专属；非互斥真实总数） -->
      <div v-if="store.queueTab === 'todo'" class="flex flex-wrap items-center gap-1.5">
        <button
          v-for="p in filterPills"
          :key="p.key"
          type="button"
          class="inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs transition-all"
          :class="store.queueFilter === p.key ? p.activeCls : 'border-gray-200 bg-gray-50 text-gray-500 hover:text-gray-800'"
          @click="selectFilter(p.key)"
        >
          <span>{{ p.label }}</span>
          <span class="font-mono">{{ p.count }}</span>
        </button>
      </div>

      <!-- 搜索 + 排序工具条 -->
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex min-w-[200px] flex-1 flex-wrap items-center gap-2">
          <el-input
            v-model="store.queueKeyword"
            size="small"
            clearable
            placeholder="搜索项目、任务名称、批次号、提交人…"
            class="max-w-sm"
            @input="scheduleKeywordSearch"
            @clear="onKeywordClear"
          />
          <button
            v-if="store.queueFilter !== 'all' || store.queueKeyword"
            type="button"
            class="text-xs text-blue-600 hover:underline"
            @click="resetFilters"
          >重置筛选</button>
        </div>
        <div v-if="store.queueTab === 'todo'" class="flex shrink-0 items-center gap-2 text-xs text-gray-500">
          <span>排序：</span>
          <!-- 内联下拉：不用 el-select 弹层（teleport 到 body 在贴边窄面板里定位失准），跟随面板设计语言 -->
          <div class="sort-dropdown relative">
            <button
              type="button"
              class="inline-flex items-center gap-1.5 rounded-lg border px-2.5 py-1 font-medium transition-colors"
              :class="sortOpen ? 'border-blue-600 text-blue-600' : 'border-gray-200 bg-white text-gray-700 hover:border-blue-600 hover:text-blue-600'"
              @click.stop="sortOpen = !sortOpen"
            >
              <span>{{ currentSortLabel }}</span>
              <span class="text-[9px] leading-none transition-transform duration-200" :class="sortOpen ? 'rotate-180' : ''">▼</span>
            </button>
            <transition name="sort-pop">
              <div
                v-if="sortOpen"
                class="absolute right-0 top-full z-20 mt-1.5 w-44 overflow-hidden rounded-xl border border-gray-100 bg-white py-1 shadow-lg shadow-gray-200/60"
              >
                <button
                  v-for="opt in sortOptions"
                  :key="opt.value"
                  type="button"
                  class="flex w-full items-center justify-between gap-2 px-3 py-1.5 text-left text-xs"
                  :class="store.queueSort === opt.value ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-600 hover:bg-gray-50'"
                  @click="pickSort(opt.value)"
                >
                  <span>{{ opt.label }}</span>
                  <span v-if="store.queueSort === opt.value">✓</span>
                </button>
              </div>
            </transition>
          </div>
        </div>
      </div>
    </div>

    <!-- 主体：全高列表区（独立滚动） -->
    <div class="thin-scroll min-h-0 flex-1 overflow-y-auto px-5 py-4">
      <!-- 已审 Tab -->
      <template v-if="store.queueTab === 'done'">
        <div v-if="!store.doneList.length" class="rounded-xl border border-dashed border-gray-200 py-16 text-center text-xs text-gray-500">
          本次会话还没有已提交的任务
        </div>
        <div v-else class="space-y-2.5">
          <div
            v-for="d in store.doneList"
            :key="d.taskId"
            class="rounded-xl border border-emerald-100 bg-emerald-50/40 p-3.5"
          >
            <div class="flex flex-wrap items-center justify-between gap-2">
              <span class="min-w-0 flex-1 truncate text-sm font-semibold text-gray-800">{{ d.title }}</span>
              <span class="shrink-0 rounded border border-emerald-200 bg-emerald-50 px-2 py-0.5 text-xs font-semibold text-emerald-600">✓ {{ d.actionTitle }}</span>
            </div>
            <div class="mt-1 font-mono text-[11px] text-gray-400">{{ d.time }}</div>
          </div>
        </div>
      </template>

      <!-- 待办 Tab -->
      <template v-else>
        <div v-if="!filteredRows.length" class="rounded-xl border border-dashed border-gray-200 py-16 text-center text-xs text-gray-500">
          <div class="mb-2 text-sm font-medium text-gray-800">当前筛选条件下没有待办任务</div>
          <button
            v-if="store.queueFilter !== 'all' || store.queueKeyword"
            type="button"
            class="text-blue-600 hover:underline"
            @click="resetFilters"
          >查看全部待办（{{ store.todoCount }}）</button>
          <div v-else-if="store.queueLoading" class="flex items-center justify-center gap-2">
            <el-icon :size="14" class="is-loading"><Loading /></el-icon> 正在同步待办队列…
          </div>
          <el-empty v-else description="当前没有待办任务" :image-size="70" />
        </div>
        <div v-else class="space-y-2.5">
          <button
            v-for="row in filteredRows"
            :key="row.taskId"
            type="button"
            class="group w-full rounded-xl border p-3.5 text-left transition-all hover:border-blue-600"
            :class="rowParked(row) ? 'border-amber-200 bg-amber-50/50' : 'border-gray-100 bg-white shadow-sm'"
            @click="openTask(row.taskId, row.title)"
          >
            <div class="flex flex-wrap items-start justify-between gap-3">
              <div class="min-w-0 flex-1">
                <div class="flex flex-wrap items-center gap-1.5">
                  <span class="min-w-0 break-words text-sm font-semibold text-gray-900 transition-colors group-hover:text-blue-600">{{ row.title }}</span>
                  <span v-for="t in rowTags(row)" :key="t" class="shrink-0 rounded border px-1.5 py-0.5 text-[11px] font-medium" :class="tagClass(t)">{{ t }}</span>
                  <span v-if="row.flowType === 'special'" class="shrink-0 rounded border border-purple-200 bg-purple-50 px-1.5 py-0.5 text-[11px] font-medium text-purple-600">特殊流程</span>
                  <span v-if="isOverdue(row)" class="shrink-0 rounded border border-red-200 bg-red-50 px-1.5 py-0.5 text-[11px] font-medium text-red-600">超期 {{ row.waitingDays }} 天</span>
                  <span v-if="rowParked(row)" class="shrink-0 rounded border border-amber-300 bg-amber-50 px-1.5 py-0.5 text-[11px] font-semibold text-amber-700">⏸ 草稿已暂存</span>
                  <span v-if="store.submitted[row.taskId]" class="shrink-0 rounded border border-emerald-200 bg-emerald-50 px-1.5 py-0.5 text-[11px] font-semibold text-emerald-600">✓ 已提交</span>
                </div>
                <div class="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-0.5 text-xs text-gray-500">
                  <span v-if="row.projectName">项目 <b class="font-medium text-gray-700">{{ row.projectName }}</b></span>
                  <template v-for="(seg, si) in rowMetaSegments(row)" :key="si">
                    <span class="text-gray-300">·</span>
                    <span :class="si === rowMetaSegments(row).length - 1 ? 'font-mono' : ''">{{ seg }}</span>
                  </template>
                </div>
              </div>
              <div class="flex shrink-0 flex-col items-end gap-1.5">
                <span class="inline-flex items-center rounded-lg border border-blue-200 bg-blue-50 px-3 py-1.5 text-xs font-semibold text-blue-600 transition-all group-hover:opacity-90">
                  {{ actionText(row) }}
                </span>
                <span class="font-mono text-xs" :class="isOverdue(row) ? 'font-medium text-red-500' : 'text-gray-500'">
                  已等待 {{ waitingText(row.waitingDays) }}
                </span>
              </div>
            </div>

            <!-- AI 预审结论条（中文速报，杜绝英文枚举） -->
            <div v-if="precheckDone(row)" class="mt-2 flex flex-wrap items-center gap-2 rounded-lg border border-gray-100 bg-gray-50 px-3 py-1.5 text-xs">
              <span class="shrink-0 font-medium text-blue-600">AI 预审：</span>
              <span v-if="Number(row.redCount) > 0" class="inline-flex items-center gap-1 rounded-full border border-red-200 bg-red-50 px-2 py-0.5 font-medium text-red-600">
                <span class="h-1.5 w-1.5 rounded-full bg-red-500"></span>异常 {{ row.redCount }}
              </span>
              <span v-if="Number(row.yellowCount) > 0" class="inline-flex items-center gap-1 rounded-full border border-amber-200 bg-amber-50 px-2 py-0.5 font-medium text-amber-600">
                <span class="h-1.5 w-1.5 rounded-full bg-amber-500"></span>预警 {{ row.yellowCount }}
              </span>
              <span v-if="!Number(row.redCount) && !Number(row.yellowCount)" class="inline-flex items-center gap-1 rounded-full border border-emerald-200 bg-emerald-50 px-2 py-0.5 font-medium text-emerald-600">
                <span class="h-1.5 w-1.5 rounded-full bg-emerald-500"></span>全部正常（{{ row.greenCount }}/{{ row.totalEntries }})
              </span>
              <span v-else-if="Number(row.greenCount) > 0" class="text-gray-500">正常 {{ row.greenCount }}</span>
              <span class="min-w-0 flex-1 truncate text-gray-700" :title="row.coverBrief">{{ cleanBrief(row.coverBrief) }}</span>
            </div>
            <div v-else-if="row.precheckStatus === 'QUEUED' || row.precheckStatus === 'RUNNING'" class="mt-2 flex items-center gap-2 text-xs text-blue-600">
              <el-icon :size="12" class="is-loading"><Loading /></el-icon> AI 预审中 {{ row.doneEntries || 0 }}/{{ row.totalEntries || '…' }} 项…
            </div>
            <div v-else class="mt-2 flex items-center gap-2 text-xs text-gray-500">
              <span class="rounded border border-gray-200 bg-gray-50 px-2 py-0.5 text-gray-500">尚未预审</span>
              <span>进入右侧可直接人工审核，后台同步核验原件</span>
            </div>
          </button>
        </div>
      </template>
    </div>

    <!-- 脚：分页 + 统计 + 连审入口 -->
    <footer class="flex flex-wrap items-center justify-between gap-2 shrink-0 border-t border-gray-100 bg-gray-50 px-5 py-3 text-xs text-gray-500">
      <div class="flex flex-wrap items-center gap-2.5">
        <span>
          <template v-if="store.queueTab === 'todo'">
            共 <b class="text-gray-800">{{ viewTotalCount }}</b> 条
            <template v-if="showPagination"> · 第 <b class="font-mono text-gray-800">{{ store.queuePagination.pageNo }}/{{ store.queuePagination.totalPages }}</b> 页</template>
            <template v-else> · 点击任意任务进入右侧核验</template>
          </template>
          <template v-else>
            本次已审 <b class="text-gray-800">{{ store.doneList.length }}</b> 条
          </template>
        </span>
        <div v-if="store.queueTab === 'todo' && showPagination" class="inline-flex items-center gap-1">
          <button
            type="button"
            class="rounded-md border border-gray-200 bg-white px-2 py-0.5 text-xs text-gray-600 transition-colors hover:border-blue-300 hover:text-blue-600 disabled:cursor-not-allowed disabled:opacity-40"
            :disabled="store.queueLoading || store.queuePagination.pageNo <= 1"
            @click="store.goToQueuePage(store.queuePagination.pageNo - 1)"
          >上一页</button>
          <button
            type="button"
            class="rounded-md border border-gray-200 bg-white px-2 py-0.5 text-xs text-gray-600 transition-colors hover:border-blue-300 hover:text-blue-600 disabled:cursor-not-allowed disabled:opacity-40"
            :disabled="store.queueLoading || !store.queuePagination.hasMore"
            @click="store.goToQueuePage(store.queuePagination.pageNo + 1)"
          >下一页</button>
        </div>
      </div>
      <button
        v-if="store.queueTab === 'todo' && filteredRows.length"
        type="button"
        class="rounded-lg bg-blue-600 px-3.5 py-1.5 text-xs font-semibold text-white hover:brightness-110"
        @click="openTask(filteredRows[0].taskId, filteredRows[0].title)"
      >从第 1 条开始连审 →</button>
    </footer>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Loading } from '@element-plus/icons-vue'
import { useReviewWorkbenchStore } from '@/stores/reviewWorkbench'

const store = useReviewWorkbenchStore()

/** 排序选项（value 与 store.queueSort / filteredRows 排序逻辑对应） */
const sortOptions = [
  { value: 'priority', label: '风险与紧急优先' },
  { value: 'waitDesc', label: '等待时长从长到短' },
  { value: 'newest', label: '提交时间最新' }
]
const sortOpen = ref(false)
const currentSortLabel = computed(() => sortOptions.find((o) => o.value === store.queueSort)?.label || '排序')
let keywordTimer = null

function pickSort(value) {
  store.queueSort = value
  sortOpen.value = false
  store.refreshQueue({ pageNo: 1 })
}
function scheduleKeywordSearch() {
  clearTimeout(keywordTimer)
  keywordTimer = setTimeout(() => {
    store.refreshQueue({ pageNo: 1 })
  }, 300)
}
function onKeywordClear() {
  clearTimeout(keywordTimer)
  store.refreshQueue({ pageNo: 1 })
}
function onDocClickClose(e) {
  if (!(e.target instanceof Element) || !e.target.closest('.sort-dropdown')) sortOpen.value = false
}
function onEscClose(e) {
  if (e.key === 'Escape') sortOpen.value = false
}
watch(sortOpen, (open) => {
  if (open) {
    document.addEventListener('click', onDocClickClose, true)
    document.addEventListener('keydown', onEscClose)
  } else {
    document.removeEventListener('click', onDocClickClose, true)
    document.removeEventListener('keydown', onEscClose)
  }
})
onBeforeUnmount(() => {
  clearTimeout(keywordTimer)
  document.removeEventListener('click', onDocClickClose, true)
  document.removeEventListener('keydown', onEscClose)
})

const filterPills = computed(() => {
  const f = store.facets
  return [
    { key: 'all', label: '全部待办', count: Number(f.all ?? 0), activeCls: 'border-blue-200 bg-blue-50 font-semibold text-blue-600' },
    { key: 'risk', label: '🔴 AI 检出风险', count: Number(f.risk ?? 0), activeCls: 'border-red-200 bg-red-50 font-semibold text-red-600' },
    { key: 'resubmit', label: '🔁 二次重提', count: Number(f.resubmit ?? 0), activeCls: 'border-amber-200 bg-amber-50 font-semibold text-amber-600' },
    { key: 'overdue', label: '🟠 已超期 ≥7天', count: Number(f.overdue ?? 0), activeCls: 'border-orange-200 bg-orange-50 font-semibold text-orange-600' },
    { key: 'special', label: '🟣 特殊流程', count: Number(f.special ?? 0), activeCls: 'border-purple-200 bg-purple-50 font-semibold text-purple-600' },
    { key: 'unprechecked', label: '⚪ 尚未预审', count: Number(f.unprechecked ?? 0), activeCls: 'border-gray-300 bg-gray-100 font-semibold text-gray-600' }
  ]
})

const AGREE_ENUM_RE = /(拟办\s*)?(MANUAL_ONLY|APPROVE|PARTIAL_APPROVE)/g
const ENUM_LABELS = { MANUAL_ONLY: '建议人工复核', APPROVE: '建议通过', PARTIAL_APPROVE: '建议部分通过' }

/** 历史缓存兜底清洗：英文枚举 → 中文建议文案 */
function cleanBrief(brief) {
  return String(brief || '').replace(AGREE_ENUM_RE, (m, p1, en) => `${p1 || ''}${ENUM_LABELS[en] || en}`)
}

function hasRisk(row) {
  return Number(row.redCount || 0) + Number(row.yellowCount || 0) > 0
}

function isOverdue(row) {
  return Boolean(row.overdue) || Number(row.waitingDays) >= 7
}

function isResubmit(row) {
  return Array.isArray(row.tags) && row.tags.includes('二次重提')
}

function precheckDone(row) {
  return row.precheckStatus === 'DONE' && (Number(row.greenCount || 0) + Number(row.yellowCount || 0) + Number(row.redCount || 0) > 0 || row.coverBrief)
}

function rowParked(row) {
  const d = store.drafts[String(row.taskId)]
  return Boolean(d && Number(d.dirty) > 0 && String(row.taskId) !== store.activeTaskId)
}

function rowTags(row) {
  return (Array.isArray(row.tags) ? row.tags : []).filter((t) => t !== '超期' && t !== '特殊流程')
}

function tagClass(t) {
  if (t === '二次重提') return 'border-orange-200 bg-orange-50 text-orange-600'
  if (t === '未补齐' || String(t).includes('未补齐')) return 'border-red-200 bg-red-50 text-red-600'
  return 'border-gray-200 bg-gray-50 text-gray-500'
}

/** 辨识副信息：空字段自动省略不拼「· —」；批次号置尾部走 font-mono */
function rowMetaSegments(row) {
  const segs = []
  if (row.nodeName) segs.push(row.nodeName)
  if (row.initiatorName) segs.push(`提交人 ${row.initiatorName}`)
  if (row.docNumber) segs.push(row.docNumber)
  return segs
}

function actionText(row) {
  if (store.submitted[row.taskId]) return '查看留痕 ▸'
  if (rowParked(row)) return '继续审核 →'
  return precheckDone(row) ? '去审核 →' : '进入审核 →'
}

function waitingText(days) {
  const d = Number(days || 0)
  return d <= 0 ? '今天' : `${d} 天`
}

function selectFilter(key) {
  store.queueFilter = key
  // 切维度时回到第 1 页并向后端真分页重取
  store.refreshQueue({ pageNo: 1 })
}

function resetFilters() {
  clearTimeout(keywordTimer)
  store.queueKeyword = ''
  store.queueFilter = 'all'
  store.refreshQueue({ pageNo: 1 })
}

const showPagination = computed(() => Number(store.queuePagination?.totalPages || 1) > 1)
const viewTotalCount = computed(() => (
  store.queuePagination?.serverPaged
    ? Number(store.queuePagination.total ?? filteredRows.value.length)
    : filteredRows.value.length
))

const filteredRows = computed(() => {
  // 服务端已真分页时直接使用当页行（保留本地未触发服务端刷新时的即时排序与兼容）
  if (store.queuePagination?.serverPaged) {
    return store.queueItems
  }
  const kw = store.queueKeyword.trim().toLowerCase()
  let list = store.queueItems.filter((row) => {
    switch (store.queueFilter) {
      case 'risk':
        if (!hasRisk(row)) return false
        break
      case 'resubmit':
        if (!isResubmit(row)) return false
        break
      case 'overdue':
        if (!isOverdue(row)) return false
        break
      case 'special':
        if (row.flowType !== 'special') return false
        break
      case 'unprechecked':
        if (row.precheckStatus === 'DONE') return false
        break
    }
    if (kw) {
      const hay = `${row.title || ''} ${row.projectName || ''} ${row.docNumber || ''} ${row.initiatorName || ''} ${row.coverBrief || ''} ${row.categoryLabel || ''}`.toLowerCase()
      if (!hay.includes(kw)) return false
    }
    return true
  })
  list = [...list]
  if (store.queueSort === 'waitDesc') {
    list.sort((a, b) => Number(b.waitingDays || 0) - Number(a.waitingDays || 0))
  } else if (store.queueSort === 'newest') {
    list.sort((a, b) => String(b.createTime || '').localeCompare(String(a.createTime || '')))
  } else {
    const score = (r) =>
      (isResubmit(r) ? 1000 : 0) + (hasRisk(r) ? 500 : 0) + (r.flowType === 'special' ? 200 : 0) + Number(r.waitingDays || 0)
    list.sort((a, b) => score(b) - score(a))
  }
  return list
})

function openTask(taskId, title) {
  store.openTask(taskId, { title })
}
</script>

<style scoped>
.sort-pop-enter-active,
.sort-pop-leave-active {
  transition: opacity 0.15s ease, transform 0.15s ease;
  transform-origin: top right;
}
.sort-pop-enter-from,
.sort-pop-leave-to {
  opacity: 0;
  transform: translateY(-4px) scale(0.96);
}
</style>
