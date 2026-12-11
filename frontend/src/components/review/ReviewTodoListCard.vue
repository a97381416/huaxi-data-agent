<template>
  <!-- 轻锚点（产品决议 2026-12-09：审核交互统一收敛右侧分屏工作台，对话流任何版本不再渲染全量队列卡） -->
  <section v-if="anchorOnly" class="mt-2.5">
    <button
      type="button"
      class="flex w-full items-center justify-between gap-2 rounded-lg border border-gray-200 bg-gray-50 px-3 py-2 text-left text-xs transition-colors hover:border-blue-300"
      @click="emit('action', { type: 'workbench-open-queue' })"
    >
      <span class="min-w-0 truncate font-medium text-gray-800">📋 待办任务队列（当前剩余 {{ total }} 条）</span>
      <span class="shrink-0 rounded-full border border-blue-200 bg-blue-50 px-2 py-0.5 font-medium text-blue-600">点击查看 ▸</span>
    </button>
  </section>
  <section v-else class="mt-2.5 overflow-hidden rounded-xl border border-gray-200 bg-white shadow-sm">
    <!-- 头：驾驶舱标题 + 总量 + 非阻塞标识 + 刷新 -->
    <header class="flex flex-wrap items-center justify-between gap-2 border-b border-gray-100 px-4 py-3">
      <div class="flex min-w-0 items-center gap-2">
        <span class="shrink-0 text-[15px]">⚡</span>
        <span class="truncate text-sm font-semibold text-gray-900">{{ isV2 ? 'AI 智能分拣驾驶舱' : '待审任务' }}</span>
        <span class="shrink-0 text-xs text-gray-500">
          共 {{ total }} 条<template v-if="isV2"> · 互斥主桶 + 行内多标签</template><template v-else> · 默认按等待时长倒序</template>
        </span>
      </div>
      <div class="flex shrink-0 items-center gap-2">
        <span class="inline-flex items-center gap-1 rounded-full border border-emerald-200 bg-emerald-50 px-2.5 py-0.5 text-[11px] font-medium text-emerald-600">
          <span class="h-1.5 w-1.5 rounded-full bg-emerald-500"></span>
          {{ isV2 ? '非阻塞 · 点击分桶秒切' : '非阻塞浏览 · 随时可继续对话' }}
        </span>
        <button
          v-if="isV2"
          type="button"
          class="inline-flex h-6 items-center gap-1 rounded-md border border-gray-200 bg-white px-2 text-[11px] text-gray-600 transition-colors hover:border-gray-300 hover:bg-gray-50 disabled:cursor-not-allowed disabled:opacity-50"
          :disabled="refreshing"
          @click="onRefresh"
        >
          <el-icon v-if="refreshing" :size="12" class="is-loading"><Loading /></el-icon>
          <span>↻ 刷新</span>
        </button>
      </div>
    </header>

    <!-- 四桶 KPI（v2 驾驶舱）：互斥主桶，点击秒切 -->
    <div v-if="isV2" class="grid grid-cols-4 gap-2 border-b border-gray-100 px-4 py-2.5">
      <button
        v-for="b in bucketCards"
        :key="b.code"
        type="button"
        class="flex flex-col items-start gap-0.5 rounded-lg border px-2.5 py-2 text-left transition-colors"
        :class="activeBucket === b.code
          ? 'border-blue-600 bg-blue-50/60 ring-1 ring-blue-600'
          : 'border-gray-200 bg-white hover:bg-gray-50'"
        @click="selectBucket(b.code)"
      >
        <span class="flex w-full items-center justify-between gap-1">
          <span class="truncate text-[11px] font-medium" :style="{ color: b.color }">{{ b.title }}</span>
        </span>
        <span class="text-lg font-semibold leading-tight" :style="{ color: b.color }">{{ bucketCount(b.code) }}</span>
        <span class="w-full truncate text-[10px] text-gray-400">{{ b.desc }}</span>
      </button>
    </div>

    <!-- 筛选条：搜索 + 当前桶（或 v1 筛选chips） + 匹配计数 -->
    <div class="flex flex-wrap items-center justify-between gap-2.5 border-b border-gray-100 bg-gray-50 px-4 py-2.5">
      <div class="flex flex-wrap items-center gap-2">
        <el-input
          v-model="keyword"
          size="small"
          :placeholder="isV2 ? '搜索任务名称/类别/提交人/速报' : '搜索任务名称 / 类别 / 提交人'"
          clearable
          class="w-[220px]"
        />
        <span v-if="isV2" class="inline-flex items-center rounded-full border border-blue-200 bg-blue-50 px-2.5 py-0.5 text-[11px] font-medium text-blue-600">
          当前桶：{{ activeBucketLabel }}
        </span>
        <template v-else>
          <button
            v-for="f in legacyFilters"
            :key="f.value"
            type="button"
            class="inline-flex h-6 items-center rounded-full border px-2.5 text-xs transition-colors"
            :class="activeFilter === f.value ? f.activeCls : 'border-gray-200 bg-white text-gray-600 hover:border-gray-300 hover:bg-gray-50'"
            @click="activeFilter = f.value"
          >
            {{ f.label }}
          </button>
        </template>
      </div>
      <span class="text-[11px] text-gray-400">{{ matchInfo }}</span>
    </div>

    <!-- 主表（v2 驾驶舱列序：任务名称&标签 / AI 预检速报 / 提交人 / 已等待 / 操作） -->
    <div v-if="filteredRows.length && isV2" class="overflow-x-auto">
      <table class="w-full table-fixed border-collapse text-xs">
        <colgroup>
          <col />
          <col class="w-[36%]" />
          <col class="w-[80px]" />
          <col class="w-[72px]" />
          <col class="w-[104px]" />
        </colgroup>
        <thead>
          <tr class="bg-gray-50 text-left text-gray-500">
            <th class="px-3.5 py-2 font-medium">任务名称 &amp; 叠加标签</th>
            <th class="px-2 py-2 font-medium">AI 预检速报</th>
            <th class="px-2 py-2 font-medium">提交人</th>
            <th class="px-2 py-2 font-medium">已等待</th>
            <th class="px-2 py-2 text-right font-medium">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="row in pageRows"
            :key="row.taskId"
            class="border-t border-gray-100 align-top transition-colors hover:bg-blue-50/30"
            :class="row.overdue ? 'bg-red-50/30' : ''"
          >
            <td class="px-3.5 py-2">
              <div class="flex min-w-0 flex-wrap items-center gap-1.5">
                <span class="min-w-0 truncate font-medium text-gray-800" :title="row.title">{{ row.title }}</span>
                <span
                  v-if="row.nodeType === 'submitter'"
                  class="shrink-0 rounded bg-amber-50 px-1 py-0.5 text-[10px] text-amber-600"
                >重新填写</span>
                <span
                  v-for="t in rowTags(row)"
                  :key="t"
                  class="shrink-0 rounded px-1 py-0.5 text-[10px]"
                  :class="tagClass(t)"
                >{{ t }}</span>
                <span v-if="row.precheckStatus === 'DONE'" class="shrink-0 rounded bg-indigo-50 px-1 py-0.5 text-[10px] text-indigo-600">AI 已预审</span>
                <span v-else-if="row.precheckStatus === 'QUEUED' || row.precheckStatus === 'RUNNING'" class="shrink-0 rounded bg-blue-50 px-1 py-0.5 text-[10px] text-blue-600">⏳ 预审中</span>
                <span v-else-if="row.precheckStatus === 'NONE'" class="shrink-0 rounded bg-gray-100 px-1 py-0.5 text-[10px] text-gray-500">待按需预审</span>
              </div>
              <div class="mt-0.5 truncate text-[11px] text-gray-400" :title="row.createTime">
                {{ row.createTime || '—' }} · ID {{ row.taskId }}
              </div>
            </td>
            <td class="px-2 py-2 text-gray-600">
              <span v-if="row.precheckStatus === 'DONE' || row.coverBrief" class="line-clamp-2 break-words" :title="row.coverBrief">
                <span v-if="row.precheckStatus === 'DONE'" class="font-medium text-indigo-600">✨ </span>{{ row.coverBrief || '—' }}
              </span>
              <span v-else-if="row.precheckStatus === 'QUEUED' || row.precheckStatus === 'RUNNING'" class="text-[11px] text-blue-500">
                AI 预审中 {{ row.doneEntries || 0 }}/{{ row.totalEntries || 0 }} 项…
              </span>
              <span v-else class="text-[11px] text-gray-400">打开详情时自动按需预审</span>
            </td>
            <td class="truncate px-2 py-2 text-gray-600" :title="row.initiatorName">{{ row.initiatorName || '—' }}</td>
            <td class="px-2 py-2">
              <span :class="row.overdue ? 'font-semibold text-red-600' : 'text-gray-600'">
                {{ waitingText(row.waitingDays) }}
              </span>
            </td>
            <td class="px-2 py-2 text-right">
              <button
                type="button"
                class="inline-flex items-center gap-0.5 whitespace-nowrap rounded-md px-1.5 py-1 text-xs font-medium text-blue-600 transition-colors hover:bg-blue-50 disabled:cursor-not-allowed disabled:opacity-50"
                :disabled="Boolean(navigatingTaskId)"
                @click="onViewDetail(row)"
              >
                <el-icon v-if="navigatingTaskId === row.taskId" :size="12" class="is-loading"><Loading /></el-icon>
                <span>{{ navigatingTaskId === row.taskId ? '正在打开…' : 'AI 预审 →' }}</span>
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 主表（v1 兼容列序：任务名称 / 类别 / 流程 / 提交人 / 已等待 / 操作，历史消息回放零破坏） -->
    <div v-else-if="filteredRows.length" class="overflow-x-auto">
      <table class="w-full table-fixed border-collapse text-xs">
        <colgroup>
          <col />
          <col class="w-[76px]" />
          <col class="w-[86px]" />
          <col class="w-[84px]" />
          <col class="w-[64px]" />
          <col class="w-[96px]" />
        </colgroup>
        <thead>
          <tr class="bg-gray-50 text-left text-gray-500">
            <th class="px-3.5 py-2 font-medium">任务名称</th>
            <th class="px-2 py-2 font-medium">类别</th>
            <th class="px-2 py-2 font-medium">流程</th>
            <th class="px-2 py-2 font-medium">提交人</th>
            <th class="px-2 py-2 font-medium">已等待</th>
            <th class="px-2 py-2 text-right font-medium">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="row in pageRows"
            :key="row.taskId"
            class="border-t border-gray-100 transition-colors hover:bg-blue-50/30"
            :class="row.overdue ? 'bg-red-50/30' : ''"
          >
            <td class="px-3.5 py-2">
              <div class="flex min-w-0 items-center gap-1.5">
                <span class="truncate font-medium text-gray-800" :title="row.title">{{ row.title }}</span>
                <span
                  v-if="row.nodeType === 'submitter'"
                  class="shrink-0 rounded bg-amber-50 px-1 py-0.5 text-[10px] text-amber-600"
                >重新填写</span>
              </div>
              <div class="mt-0.5 truncate text-[11px] text-gray-400" :title="row.createTime">
                {{ row.createTime || '—' }} · ID {{ row.taskId }}
              </div>
            </td>
            <td class="px-2 py-2 text-gray-600">
              <span class="line-clamp-2" :title="row.categoryLabel">{{ row.categoryLabel || '—' }}</span>
            </td>
            <td class="px-2 py-2">
              <span
                class="inline-flex rounded-md border px-1.5 py-0.5 text-[11px]"
                :class="row.flowType === 'special'
                  ? 'border-red-200 bg-red-50 text-red-600'
                  : 'border-gray-200 bg-gray-50 text-gray-500'"
              >{{ row.flowType === 'special' ? '特殊流程' : '常规' }}</span>
            </td>
            <td class="truncate px-2 py-2 text-gray-600" :title="row.initiatorName">{{ row.initiatorName || '—' }}</td>
            <td class="px-2 py-2">
              <span :class="row.overdue ? 'font-semibold text-red-600' : 'text-gray-600'">
                {{ waitingText(row.waitingDays) }}
              </span>
            </td>
            <td class="px-2 py-2 text-right">
              <button
                type="button"
                class="inline-flex items-center gap-0.5 whitespace-nowrap rounded-md px-1.5 py-1 text-xs font-medium text-blue-600 transition-colors hover:bg-blue-50 disabled:cursor-not-allowed disabled:opacity-50"
                :disabled="Boolean(navigatingTaskId)"
                @click="onViewDetail(row)"
              >
                <el-icon v-if="navigatingTaskId === row.taskId" :size="12" class="is-loading"><Loading /></el-icon>
                <span>{{ navigatingTaskId === row.taskId ? '正在打开…' : '查看详情 →' }}</span>
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 筛选空态 -->
    <div v-else class="px-4 py-6">
      <el-empty :description="isV2 ? '当前分桶没有符合条件的任务' : '没有符合条件的任务'" :image-size="60">
        <el-button size="small" @click="resetFilters">重置筛选</el-button>
      </el-empty>
    </div>

    <!-- 脚：分页 -->
    <footer class="flex flex-wrap items-center justify-between gap-2 border-t border-gray-100 px-4 py-2.5 text-[11px] text-gray-500">
      <span>{{ rangeText }}</span>
      <div class="flex items-center gap-1.5">
        <button
          type="button"
          class="h-6 rounded-md border border-gray-200 bg-white px-2 text-xs disabled:cursor-not-allowed disabled:opacity-40"
          :disabled="page <= 1"
          @click="page--"
        >上一页</button>
        <span class="font-mono text-gray-600">{{ page }} / {{ totalPages }}</span>
        <button
          type="button"
          class="h-6 rounded-md border border-gray-200 bg-white px-2 text-xs disabled:cursor-not-allowed disabled:opacity-40"
          :disabled="page >= totalPages"
          @click="page++"
        >下一页</button>
      </div>
    </footer>
  </section>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { Loading } from '@element-plus/icons-vue'
import { fetchPrecheckTodoList } from '@/api/review'

const props = defineProps({
  block: { type: Object, required: true }
})
const emit = defineEmits(['action'])

const PAGE_SIZE = 5

/** 快轨刷新的本地覆盖载荷（↻ 刷新原地更新，不动 props.block） */
const refreshedPayload = ref(null)
const refreshing = ref(false)

const payload = computed(() => refreshedPayload.value || props.block?.blockPayload || {})
const items = computed(() => (Array.isArray(payload.value.items) ? payload.value.items : []))
const summary = computed(() => payload.value.summary || {})
const total = computed(() => Number(summary.value.total ?? items.value.length))
const isV2 = computed(() => Number(payload.value.version || 1) >= 2 && Boolean(summary.value.buckets))
/** 对话流轻锚点开关（产品决议 2026-12-09：审核交互统一右侧工作台；全量队列卡分支仅作回滚兜底，不再触达） */
const anchorOnly = true
const overdueTotal = computed(() => Number(
  summary.value.overdueCount ?? items.value.filter((it) => it.overdue).length
))
const specialTotal = computed(() => Number(
  summary.value.specialCount ?? items.value.filter((it) => it.flowType === 'special').length
))

/** 四桶 KPI 卡片定义（互斥主桶，颜色对齐原型：红/橙/紫/绿） */
const BUCKET_DEFS = [
  { code: 'P1_RESUBMIT', title: '🔴 二次重提优先', desc: '上次退回后重提，优先补正核对', color: '#dc2626' },
  { code: 'P2_OVERDUE', title: '🟠 超期 ≥ 7 天', desc: '在审时长超过 7 天需催办', color: '#ea580c' },
  { code: 'P3_SPECIAL', title: '🟣 特殊流程会签', desc: '特殊流程需下级会签安排', color: '#7c3aed' },
  { code: 'P4_NORMAL', title: '🟢 常规材料齐全', desc: '常规流程 AI 预审可直签', color: '#059669' }
]
const bucketCards = BUCKET_DEFS

const keyword = ref('')
const activeBucket = ref('P1_RESUBMIT')
const activeFilter = ref('all')
const page = ref(1)
const navigatingTaskId = ref('')
let navigateTimer = null

const activeBucketLabel = computed(() => {
  const def = BUCKET_DEFS.find((b) => b.code === activeBucket.value)
  return def ? def.title : '全部'
})

/** v1 兼容：保留旧筛选 chips */
const legacyFilters = computed(() => [
  { value: 'all', label: `全部 ${total.value}`, activeCls: 'border-blue-200 bg-blue-50 font-semibold text-blue-600' },
  { value: 'overdue', label: `超期 ≥7天 ${overdueTotal.value}`, activeCls: 'border-red-200 bg-red-50 font-semibold text-red-600' },
  { value: 'special', label: `特殊流程 ${specialTotal.value}`, activeCls: 'border-amber-200 bg-amber-50 font-semibold text-amber-600' }
])

function bucketCount(code) {
  return Number(summary.value.buckets?.[code] ?? 0)
}

/** 行内叠加标签（多标签不互斥；v1 无 tags 返回空） */
function rowTags(row) {
  return Array.isArray(row.tags) ? row.tags : []
}

function tagClass(t) {
  if (t === '超期' || t === '未补齐' || String(t).includes('未补齐')) return 'bg-red-50 text-red-600'
  if (t === '特殊流程') return 'bg-purple-50 text-purple-600'
  if (t === '二次重提') return 'bg-orange-50 text-orange-600'
  return 'bg-gray-100 text-gray-500'
}

const filteredRows = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return items.value.filter((row) => {
    if (isV2.value) {
      if (row.bucketCode && row.bucketCode !== activeBucket.value) return false
    } else {
      if (activeFilter.value === 'overdue' && !row.overdue) return false
      if (activeFilter.value === 'special' && row.flowType !== 'special') return false
    }
    if (!kw) return true
    const haystacks = [row.title, row.categoryLabel, row.initiatorName, row.coverBrief, rowTags(row).join(' ')]
    return haystacks.some((v) => String(v || '').toLowerCase().includes(kw))
  })
})

const totalPages = computed(() => Math.max(1, Math.ceil(filteredRows.value.length / PAGE_SIZE)))
const pageRows = computed(() => {
  const p = Math.min(page.value, totalPages.value)
  const start = (p - 1) * PAGE_SIZE
  return filteredRows.value.slice(start, start + PAGE_SIZE)
})
const matchInfo = computed(() => {
  if (!filteredRows.value.length) return '无匹配'
  const start = (Math.min(page.value, totalPages.value) - 1) * PAGE_SIZE + 1
  const end = Math.min(start + PAGE_SIZE - 1, filteredRows.value.length)
  return `显示 ${start}–${end} 条 / 共 ${filteredRows.value.length} 条`
})
const rangeText = computed(() => `共 ${filteredRows.value.length} 条 · 每页 ${PAGE_SIZE} 条`)

watch([keyword, activeBucket, activeFilter], () => { page.value = 1 })
watch(totalPages, (tp) => { if (page.value > tp) page.value = tp })

function waitingText(days) {
  const d = Number(days || 0)
  if (d <= 0) return '今天'
  return `${d} 天`
}

function selectBucket(code) {
  activeBucket.value = code
  page.value = 1
}

function resetFilters() {
  keyword.value = ''
  activeFilter.value = 'all'
  activeBucket.value = 'P1_RESUBMIT'
  page.value = 1
}

/** 快轨刷新：直调 REST 原地更新待办卡（不经 LLM；loading 防重） */
async function onRefresh() {
  if (refreshing.value) return
  refreshing.value = true
  try {
    const data = await fetchPrecheckTodoList(keyword.value.trim() || undefined)
    if (data && typeof data === 'object') {
      refreshedPayload.value = data
      page.value = 1
    }
  } catch {
    /* 拦截器已弹错；刷新失败保留当前列表 */
  } finally {
    refreshing.value = false
  }
}

function onViewDetail(row) {
  if (navigatingTaskId.value) return
  navigatingTaskId.value = row.taskId
  emit('action', { type: 'view-detail', taskId: row.taskId, title: row.title })
  clearTimeout(navigateTimer)
  navigateTimer = setTimeout(() => { navigatingTaskId.value = '' }, 1500)
}
</script>
