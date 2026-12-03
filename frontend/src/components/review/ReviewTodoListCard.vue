<template>
  <section class="mt-2.5 overflow-hidden rounded-xl border border-gray-200 bg-white shadow-sm">
    <!-- 头：总量 + 非阻塞标识 -->
    <header class="flex flex-wrap items-center justify-between gap-2 border-b border-gray-100 px-4 py-3">
      <div class="flex min-w-0 items-center gap-2">
        <span class="shrink-0 text-[15px]">📋</span>
        <span class="truncate text-sm font-semibold text-gray-900">待审任务</span>
        <span class="shrink-0 text-xs text-gray-500">
          共 {{ total }} 条 · 默认按等待时长倒序
        </span>
      </div>
      <span class="inline-flex shrink-0 items-center gap-1 rounded-full border border-emerald-200 bg-emerald-50 px-2.5 py-0.5 text-[11px] font-medium text-emerald-600">
        <span class="h-1.5 w-1.5 rounded-full bg-emerald-500"></span>
        非阻塞浏览 · 随时可继续对话
      </span>
    </header>

    <!-- 筛选 -->
    <div class="flex flex-wrap items-center justify-between gap-2.5 border-b border-gray-100 bg-gray-50 px-4 py-2.5">
      <div class="flex flex-wrap items-center gap-2">
        <el-input
          v-model="keyword"
          size="small"
          placeholder="搜索任务名称 / 类别 / 提交人"
          clearable
          class="w-[220px]"
        />
        <button
          v-for="f in filters"
          :key="f.value"
          type="button"
          class="inline-flex h-6 items-center rounded-full border px-2.5 text-xs transition-colors"
          :class="activeFilter === f.value ? f.activeCls : 'border-gray-200 bg-white text-gray-600 hover:border-gray-300 hover:bg-gray-50'"
          @click="activeFilter = f.value"
        >
          {{ f.label }}
        </button>
      </div>
      <span class="text-[11px] text-gray-400">{{ matchInfo }}</span>
    </div>

    <!-- 主表 -->
    <div v-if="filteredRows.length" class="overflow-x-auto">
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
      <el-empty description="没有符合条件的任务" :image-size="60">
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

const props = defineProps({
  block: { type: Object, required: true }
})
const emit = defineEmits(['action'])

const PAGE_SIZE = 5

const payload = computed(() => props.block?.blockPayload || {})
const items = computed(() => (Array.isArray(payload.value.items) ? payload.value.items : []))
const summary = computed(() => payload.value.summary || {})
const total = computed(() => Number(summary.value.total ?? items.value.length))
const overdueTotal = computed(() => Number(
  summary.value.overdueCount ?? items.value.filter((it) => it.overdue).length
))
const specialTotal = computed(() => Number(
  summary.value.specialCount ?? items.value.filter((it) => it.flowType === 'special').length
))

const keyword = ref('')
const activeFilter = ref('all')
const page = ref(1)
const navigatingTaskId = ref('')
let navigateTimer = null

const filters = computed(() => [
  { value: 'all', label: `全部 ${total.value}`, activeCls: 'border-blue-200 bg-blue-50 font-semibold text-blue-600' },
  { value: 'overdue', label: `超期 ≥7天 ${overdueTotal.value}`, activeCls: 'border-red-200 bg-red-50 font-semibold text-red-600' },
  { value: 'special', label: `特殊流程 ${specialTotal.value}`, activeCls: 'border-amber-200 bg-amber-50 font-semibold text-amber-600' }
])

const filteredRows = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return items.value.filter((row) => {
    if (activeFilter.value === 'overdue' && !row.overdue) return false
    if (activeFilter.value === 'special' && row.flowType !== 'special') return false
    if (!kw) return true
    return [row.title, row.categoryLabel, row.initiatorName, row.taskId]
      .some((v) => String(v || '').toLowerCase().includes(kw))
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

watch([keyword, activeFilter], () => { page.value = 1 })
watch(totalPages, (tp) => { if (page.value > tp) page.value = tp })

function waitingText(days) {
  const d = Number(days || 0)
  if (d <= 0) return '今天'
  return `${d} 天`
}

function resetFilters() {
  keyword.value = ''
  activeFilter.value = 'all'
  page.value = 1
}

function onViewDetail(row) {
  if (navigatingTaskId.value) return
  navigatingTaskId.value = row.taskId
  emit('action', { type: 'view-detail', taskId: row.taskId, title: row.title })
  clearTimeout(navigateTimer)
  navigateTimer = setTimeout(() => { navigatingTaskId.value = '' }, 1500)
}
</script>
