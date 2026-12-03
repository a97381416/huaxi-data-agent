<template>
  <el-drawer
    v-model="visible"
    direction="rtl"
    size="min(880px, 92vw)"
    append-to-body
    class="review-full-drawer"
  >
    <template #header>
      <div class="flex min-w-0 items-center gap-2">
        <span class="shrink-0 text-[15px]">⤢</span>
        <div class="min-w-0">
          <div class="truncate text-[15px] font-semibold text-gray-900">台账全貌 — {{ basic.title || '审核任务' }}</div>
          <div class="truncate text-[11px] font-normal text-gray-400">
            {{ basic.docNumber || '—' }} · {{ basic.projectName || '—' }} · {{ basic.stageName || '—' }}
          </div>
        </div>
      </div>
    </template>

    <div class="flex h-full flex-col gap-3">
      <!-- 顶部锚点条 -->
      <div class="sticky top-0 z-10 flex flex-wrap items-center gap-2 rounded-lg border border-gray-200 bg-white/95 px-3 py-2 backdrop-blur">
        <button v-for="a in anchors" :key="a.key" type="button" class="rounded-md px-2 py-1 text-xs text-gray-600 hover:bg-blue-50 hover:text-blue-600" @click="scrollTo(a.key)">
          {{ a.label }}
        </button>
        <span class="ml-auto text-[11px] text-gray-400">任务 ID <span class="font-mono">{{ block.taskId }}</span></span>
      </div>

      <div ref="scrollBody" class="thin-scroll min-h-0 flex-1 space-y-3 overflow-y-auto pr-0.5">
        <!-- ① 基础信息 -->
        <section ref="sectionBasic" class="overflow-hidden rounded-lg border border-gray-200 bg-white">
          <h3 class="border-b border-gray-100 bg-gray-50 px-3.5 py-2 text-xs font-semibold text-gray-700">① 基础信息</h3>
          <div class="grid grid-cols-2 gap-x-5 gap-y-2 px-3.5 py-3 text-xs md:grid-cols-3">
            <div v-for="f in basicFields" :key="f.label" class="flex min-w-0 gap-1.5">
              <span class="shrink-0 text-gray-400">{{ f.label }}：</span>
              <span class="min-w-0 truncate font-medium text-gray-800" :title="f.value">{{ f.value || '—' }}</span>
            </div>
          </div>
        </section>

        <!-- ② 文件填报信息 -->
        <section ref="sectionFiles" class="overflow-hidden rounded-lg border border-gray-200 bg-white">
          <div class="flex flex-wrap items-center justify-between gap-2 border-b border-gray-100 bg-gray-50 px-3.5 py-2">
            <h3 class="text-xs font-semibold text-gray-700">② 文件填报信息</h3>
            <span class="text-[11px] text-gray-400">共 {{ allRows.length }} 项 · 已取得 {{ statusCount('已取得') }} · 空缺 {{ statusCount('空缺') }} · 退回 {{ returnedCount }}</span>
          </div>
          <div class="flex flex-wrap items-center justify-between gap-2 border-b border-gray-100 bg-gray-50/60 px-3.5 py-2">
            <div class="flex flex-wrap items-center gap-2">
              <el-input v-model="keyword" size="small" placeholder="搜索类别 / 文件 / 摘要" clearable class="w-[200px]" />
              <button
                v-for="f in fileFilters"
                :key="f.value"
                type="button"
                class="inline-flex h-6 items-center rounded-full border px-2.5 text-xs"
                :class="fileFilter === f.value ? f.activeCls : 'border-gray-200 bg-white text-gray-600'"
                @click="fileFilter = f.value"
              >{{ f.label }}</button>
            </div>
            <div class="flex items-center gap-2 text-[11px]">
              <button type="button" class="text-blue-600 hover:underline" @click="setAllNodes(true)">全部展开</button>
              <button type="button" class="text-blue-600 hover:underline" @click="setAllNodes(false)">全部收起</button>
            </div>
          </div>

          <div class="space-y-2 p-3">
            <div v-for="group in visibleGroups" :key="group.key" class="overflow-hidden rounded-lg border border-gray-200">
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
                  空缺 {{ group.vacant }} · 退回 {{ group.returned }} · 共 {{ group.items.length }}
                </span>
              </button>
              <div v-if="nodeOpen[group.key]">
                <table class="w-full table-fixed border-collapse text-xs">
                  <colgroup>
                    <col class="w-8" />
                    <col class="w-[22%]" />
                    <col class="w-14" />
                    <col class="w-[20%]" />
                    <col />
                    <col class="w-16" />
                  </colgroup>
                  <thead>
                    <tr class="bg-white text-left text-gray-400">
                      <th class="px-2 py-1.5 font-medium">#</th>
                      <th class="px-2 py-1.5 font-medium">文件类别</th>
                      <th class="px-2 py-1.5 font-medium">状态</th>
                      <th class="px-2 py-1.5 font-medium">附件</th>
                      <th class="px-2 py-1.5 font-medium">摘要</th>
                      <th class="px-2 py-1.5 text-right font-medium">操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="row in group.items" :key="row.entryId || row.rowNo" class="border-t border-gray-100 align-top">
                      <td class="px-2 py-1.5 font-mono text-gray-400">{{ row.rowNo }}</td>
                      <td class="px-2 py-1.5">
                        <div class="break-words font-medium text-gray-800">{{ row.category || '—' }}</div>
                        <div v-if="row.returned" class="mt-0.5 inline-flex rounded bg-red-50 px-1 text-[10px] text-red-600">上次退回</div>
                      </td>
                      <td class="px-2 py-1.5"><span :class="statusTextClass(row.statusLabel)">{{ row.statusLabel }}</span></td>
                      <td class="px-2 py-1.5">
                        <a v-if="row.fileUrl" :href="row.fileUrl" target="_blank" rel="noopener" class="break-all text-blue-600 hover:underline" :title="row.fileName">📎 {{ row.fileName || '原件' }}</a>
                        <a v-else-if="row.extraAttachmentUrl" :href="row.extraAttachmentUrl" target="_blank" rel="noopener" class="break-all text-amber-600 hover:underline" :title="row.extraAttachmentName">📎 {{ row.extraAttachmentName || '补充附件' }}</a>
                        <span v-else class="text-gray-300">—</span>
                      </td>
                      <td class="px-2 py-1.5 text-gray-600">
                        <div class="line-clamp-2 break-words" :title="row.summary">{{ row.summary || '—' }}</div>
                      </td>
                      <td class="px-2 py-1.5 text-right">
                        <button type="button" class="rounded px-1 text-[11px] text-blue-600 hover:bg-blue-50" @click="emitDetail(row)">更多 ▸</button>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
            <el-empty v-if="!visibleGroups.length" description="没有符合条件的文件条目" :image-size="60" />
          </div>
        </section>

        <!-- ③ 审批日志 -->
        <section ref="sectionLogs" class="overflow-hidden rounded-lg border border-gray-200 bg-white">
          <h3 class="border-b border-gray-100 bg-gray-50 px-3.5 py-2 text-xs font-semibold text-gray-700">③ 审批日志</h3>
          <div class="px-3.5 py-3">
            <div v-if="!auditLogs.length" class="text-xs text-gray-400">暂无审批留痕</div>
            <div v-else class="space-y-2">
              <div v-for="(log, li) in auditLogs" :key="li" class="flex items-start gap-2 text-xs">
                <span class="w-32 shrink-0 font-mono text-[11px] text-gray-400">{{ log.time || '—' }}</span>
                <span class="min-w-0 break-words text-gray-700">
                  {{ log.node || '—' }} · {{ log.assignee || '—' }}：
                  <span :class="traceStatusClass(log.status)">{{ log.status }}</span>
                  <span v-if="log.opinion">——「{{ log.opinion }}」</span>
                </span>
              </div>
            </div>
          </div>
        </section>
      </div>
    </div>

    <template #footer>
      <div class="flex items-center justify-end">
        <el-button size="small" @click="visible = false">关闭</el-button>
      </div>
    </template>
  </el-drawer>

  <ReviewExtraFieldsDrawer
    v-model="extraVisible"
    :items="allRows"
    :index="extraIndex"
    :task-title="basic.title || ''"
    @update:index="extraIndex = $event"
  />
</template>

<script setup>
import { computed, reactive, ref, watch } from 'vue'
import ReviewExtraFieldsDrawer from './ReviewExtraFieldsDrawer.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  block: { type: Object, default: () => ({}) }
})
const emit = defineEmits(['update:modelValue'])

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v)
})

const payload = computed(() => props.block?.blockPayload || {})
const basic = computed(() => payload.value.basicInfo || {})
const nodes = computed(() => (Array.isArray(payload.value.nodes) ? payload.value.nodes : []))
const auditLogs = computed(() => (Array.isArray(payload.value.auditLogs) ? payload.value.auditLogs : []))

const allRows = computed(() => {
  const out = []
  for (const group of nodes.value) {
    for (const item of group.items || []) {
      out.push({ ...item, nodeName: group.nodeName })
    }
  }
  return out
})
const returnedCount = computed(() => allRows.value.filter((r) => r.returned).length)

const keyword = ref('')
const fileFilter = ref('all')
const nodeOpen = reactive({})
const scrollBody = ref(null)
const sectionBasic = ref(null)
const sectionFiles = ref(null)
const sectionLogs = ref(null)
const extraVisible = ref(false)
const extraIndex = ref(0)

const anchors = [
  { key: 'basic', label: '① 基础信息' },
  { key: 'files', label: '② 文件填报信息' },
  { key: 'logs', label: '③ 审批日志' }
]

const fileFilters = computed(() => [
  { value: 'all', label: `全部 ${allRows.value.length}`, activeCls: 'border-blue-200 bg-blue-50 font-semibold text-blue-600' },
  { value: 'vacant', label: `空缺 ${statusCount('空缺')}`, activeCls: 'border-amber-200 bg-amber-50 font-semibold text-amber-600' },
  { value: 'returned', label: `上次退回 ${returnedCount.value}`, activeCls: 'border-red-200 bg-red-50 font-semibold text-red-600' },
  { value: 'extra', label: '有备注/附件', activeCls: 'border-gray-300 bg-gray-100 font-semibold text-gray-700' }
])

const visibleGroups = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  const out = []
  for (const group of nodes.value) {
    const items = (group.items || []).filter((row) => {
      if (fileFilter.value === 'vacant' && row.statusLabel !== '空缺') return false
      if (fileFilter.value === 'returned' && !row.returned) return false
      if (fileFilter.value === 'extra' && !row.remark && !row.extraAttachmentUrl) return false
      if (!kw) return true
      return [row.category, row.fileName, row.summary, row.remark]
        .some((v) => String(v || '').toLowerCase().includes(kw))
    })
    if (items.length) {
      out.push({
        key: group.nodeId || group.nodeName || String(out.length),
        nodeName: group.nodeName || '文件填报',
        items,
        vacant: items.filter((r) => r.statusLabel === '空缺').length,
        returned: items.filter((r) => r.returned).length
      })
    }
  }
  return out
})

const basicFields = computed(() => {
  const b = basic.value
  return [
    { label: '任务标题', value: b.title },
    { label: '台账批次', value: b.docNumber },
    { label: '所属项目', value: b.projectName },
    { label: '项目编号', value: b.projectCode },
    { label: '阶段/环节', value: b.stageName },
    { label: '所属部门', value: b.deptName },
    { label: '台账状态', value: b.ledgerStatusLabel },
    { label: '提交人', value: b.initiatorName },
    { label: '创建时间', value: b.createTime },
    { label: '流程类型', value: b.flowType === 'special' ? '特殊流程' : '常规流程' },
    { label: '我的角色', value: b.pmOpinion ? 'PM审核（逐条意见）' : '部门/领导审核（总意见）' },
    { label: '终结权限', value: b.canFinish ? '有（可直接办结）' : '无（特殊流程须选下级）' }
  ]
})

// 打开时按异常节点默认展开
watch(visible, (v) => {
  if (!v) return
  nodeOpenInit()
})
watch(nodes, () => { if (visible.value) nodeOpenInit() }, { deep: false })

function nodeOpenInit() {
  for (const group of nodes.value) {
    const key = group.nodeId || group.nodeName
    nodeOpen[key] = group.defaultOpen !== false
  }
}

function toggleNode(key) {
  nodeOpen[key] = !nodeOpen[key]
}
function setAllNodes(open) {
  for (const group of visibleGroups.value) nodeOpen[group.key] = open
}

function statusCount(label) {
  return allRows.value.filter((r) => r.statusLabel === label).length
}
function statusTextClass(label) {
  if (label === '已取得') return 'text-emerald-600'
  if (label === '空缺') return 'font-medium text-amber-600'
  if (label === '不涉及') return 'text-gray-500'
  return 'text-gray-400'
}
function traceStatusClass(status) {
  if (status === '通过') return 'text-emerald-600'
  if (status === '驳回') return 'text-red-600'
  if (status === '部分通过') return 'text-amber-600'
  return 'text-gray-400'
}

function scrollTo(key) {
  const el = key === 'basic' ? sectionBasic.value : key === 'files' ? sectionFiles.value : sectionLogs.value
  el?.scrollIntoView?.({ behavior: 'smooth', block: 'start' })
}

function emitDetail(row) {
  const idx = allRows.value.findIndex((r) => r.entryId === row.entryId && r.rowNo === row.rowNo)
  extraIndex.value = Math.max(0, idx)
  extraVisible.value = true
}

nodeOpenInit()
</script>
