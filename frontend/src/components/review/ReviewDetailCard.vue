<template>
  <section class="mt-2.5 overflow-hidden rounded-xl border border-gray-200 bg-white shadow-sm">
    <!-- ① 极简头部：标题已承载项目/阶段等核心信息，其余字段收进可展开基本信息 -->
    <header class="border-b border-gray-100 px-4 py-2.5">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex min-w-0 flex-1 flex-wrap items-center gap-1.5">
          <span class="shrink-0 text-[15px]">🧾</span>
          <span class="min-w-0 truncate text-sm font-semibold text-gray-900" :title="basic.title">{{ basic.title || '审核任务详情' }}</span>
          <span
            v-if="isSpecial"
            class="shrink-0 rounded-md border border-red-200 bg-red-50 px-1.5 py-0.5 text-[11px] text-red-600"
          >特殊流程</span>
          <span
            v-else
            class="shrink-0 rounded-md border border-gray-200 bg-gray-50 px-1.5 py-0.5 text-[11px] text-gray-500"
          >常规流程</span>
          <span class="shrink-0 rounded-md border border-blue-100 bg-blue-50 px-1.5 py-0.5 text-[11px] text-blue-600">
            {{ basic.pmOpinion ? 'PM审核（逐条意见）' : '部门/领导审核（总意见）' }}
          </span>
        </div>
        <button
          type="button"
          class="shrink-0 rounded-md px-2 py-1 text-[11px] text-blue-600 transition-colors hover:bg-blue-50"
          @click="basicExpanded = !basicExpanded"
        >
          {{ basicExpanded ? '收起基本信息 ▴' : '基本信息 ▾' }}
        </button>
      </div>
      <div class="mt-1 flex flex-wrap items-center gap-x-3 gap-y-0.5 text-[11px] text-gray-400">
        <span v-if="basic.initiatorName">提交人 <span class="text-gray-600">{{ basic.initiatorName }}</span></span>
        <span v-if="basic.docNumber">批次 <span class="font-mono text-gray-500">{{ basic.docNumber }}</span></span>
        <span v-if="basic.ledgerStatusLabel">台账 <span class="text-gray-600">{{ basic.ledgerStatusLabel }}</span></span>
        <span v-if="showProjectMeta">项目 <span class="text-gray-600">{{ basic.projectName }}</span></span>
        <span v-if="!basic.isLastInNode" class="text-amber-600">会签还有他人未审</span>
      </div>
    </header>

    <!-- 展开后的完整基本信息 -->
    <div v-if="basicExpanded" class="grid grid-cols-2 gap-x-4 gap-y-1.5 border-b border-gray-100 bg-gray-50/80 px-4 py-2.5 text-xs md:grid-cols-3">
      <div v-for="f in extraBasicFields" :key="f.label" class="flex min-w-0 gap-1.5">
        <span class="shrink-0 text-gray-400">{{ f.label }}：</span>
        <span class="min-w-0 truncate text-gray-700" :title="f.value">{{ f.value || '—' }}</span>
      </div>
    </div>

    <!-- 风险速览（仅保留真实条目/会签风险提示） -->
    <div v-if="visibleRisks.length" class="space-y-1 border-b border-amber-200/70 bg-amber-50/70 px-4 py-1.5 text-xs text-amber-800">
      <div v-for="(r, ri) in visibleRisks" :key="ri" class="flex items-center gap-1.5 leading-snug">
        <span class="shrink-0">⚠️</span>
        <span class="min-w-0 break-words [&>p]:m-0 [&>p]:inline" v-html="renderMd(r)"></span>
      </div>
    </div>

    <!-- ② 核心区域：文件填报信息（支持多文件节点） -->
    <template v-if="docLedger">
      <div class="flex flex-wrap items-center justify-between gap-2 border-b border-gray-100 bg-gray-50/70 px-4 py-2">
        <div class="flex flex-wrap items-center gap-2 text-xs font-semibold text-gray-800">
          <span class="h-3.5 w-1 rounded-full bg-blue-600"></span>
          <span>文件填报信息</span>
          <span class="text-[11px] font-normal text-gray-500">
            <template v-if="normalizedNodes.length > 1">{{ normalizedNodes.length }} 个节点 · </template>共 {{ allRows.length }} 项 · 已取得 {{ statusCount('已取得') }} · 空缺 {{ statusCount('空缺') }} · 上次退回 {{ returnedCount }}
          </span>
        </div>
        <div class="flex items-center gap-2 text-[11px]">
          <button type="button" class="text-blue-600 hover:underline" @click="setAllNodes(true)">全部展开</button>
          <button type="button" class="text-blue-600 hover:underline" @click="setAllNodes(false)">全部收起</button>
        </div>
      </div>

      <!-- 单行搜索与状态筛选 -->
      <div class="flex flex-wrap items-center gap-2 border-b border-gray-100 bg-white px-4 py-2">
        <el-input v-model="keyword" size="small" placeholder="搜索类别 / 文件 / 摘要" clearable class="w-[180px]" />
        <div class="flex flex-wrap items-center gap-1.5">
          <button
            v-for="f in fileFilters"
            :key="f.value"
            type="button"
            class="inline-flex h-6 items-center rounded-full border px-2.5 text-xs transition-colors"
            :class="activeFilter === f.value ? f.activeCls : 'border-gray-200 bg-white text-gray-600 hover:border-gray-300'"
            @click="activeFilter = f.value"
          >{{ f.label }}</button>
        </div>
      </div>

      <!-- 多节点快捷定位条 -->
      <div
        v-if="visibleGroups.length > 1"
        class="flex flex-wrap items-center gap-1.5 border-b border-gray-100 bg-gray-50/40 px-4 py-1.5 text-[11px]"
      >
        <span class="shrink-0 text-gray-400">文件节点：</span>
        <button
          v-for="(group, gi) in visibleGroups"
          :key="group.key"
          type="button"
          class="inline-flex items-center gap-1 rounded-md border px-2 py-0.5 transition-colors"
          :class="nodeOpen[group.key]
            ? 'border-blue-200 bg-blue-50 text-blue-700'
            : 'border-gray-200 bg-white text-gray-600 hover:border-gray-300'"
          @click="jumpToNode(group.key)"
        >
          <span class="font-mono text-[10px] text-gray-400">{{ gi + 1 }}.</span>
          <span class="max-w-[140px] truncate">{{ group.nodeName }}</span>
          <span class="text-[10px] text-gray-400">({{ group.items.length }})</span>
          <span v-if="group.vacant > 0" class="rounded bg-amber-100 px-1 text-[10px] text-amber-700">空{{ group.vacant }}</span>
          <span v-if="group.returned > 0" class="rounded bg-red-100 px-1 text-[10px] text-red-600">退{{ group.returned }}</span>
        </button>
      </div>

      <!-- 节点列表主体：提升内容占比，多节点支持纵向滚动 -->
      <div class="thin-scroll min-h-[140px] max-h-[460px] space-y-2.5 overflow-y-auto px-4 py-3">
        <div
          v-for="(group, gi) in visibleGroups"
          :key="group.key"
          :ref="(el) => setNodeRef(group.key, el)"
          class="overflow-hidden rounded-lg border border-gray-200 bg-white"
        >
          <button
            type="button"
            class="flex w-full items-center justify-between gap-2 border-b border-gray-100 bg-gray-50/90 px-3 py-2 text-left transition-colors hover:bg-gray-100/80"
            @click="toggleNode(group.key)"
          >
            <span class="flex min-w-0 items-center gap-1.5 text-xs font-semibold text-gray-800">
              <span class="inline-block w-3 text-[10px] text-gray-400 transition-transform" :class="nodeOpen[group.key] ? '' : '-rotate-90'">▾</span>
              <span
                v-if="visibleGroups.length > 1"
                class="inline-flex h-4 min-w-4 shrink-0 items-center justify-center rounded bg-blue-50 px-1 font-mono text-[10px] font-medium text-blue-600"
              >{{ gi + 1 }}</span>
              <span class="truncate">{{ group.nodeName }}</span>
            </span>
            <span class="flex shrink-0 items-center gap-1.5 text-[11px] text-gray-500">
              <span v-if="group.vacant > 0" class="rounded bg-amber-50 px-1.5 py-0.5 text-[10px] font-medium text-amber-700">空缺 {{ group.vacant }}</span>
              <span v-if="group.returned > 0" class="rounded bg-red-50 px-1.5 py-0.5 text-[10px] font-medium text-red-600">退回 {{ group.returned }}</span>
              <span>共 {{ group.items.length }} 项</span>
            </span>
          </button>
          <div v-if="nodeOpen[group.key]" class="overflow-x-auto">
            <table class="w-full table-fixed border-collapse text-xs">
              <colgroup>
                <col class="w-8" />
                <col class="w-[24%]" />
                <col class="w-[68px]" />
                <col class="w-[22%]" />
                <col />
                <col class="w-16" />
              </colgroup>
              <thead>
                <tr class="border-b border-gray-100 bg-white text-left text-[11px] text-gray-400">
                  <th class="px-2.5 py-1.5 font-medium">#</th>
                  <th class="px-2.5 py-1.5 font-medium">文件类别</th>
                  <th class="px-2.5 py-1.5 font-medium">状态</th>
                  <th class="px-2.5 py-1.5 font-medium">附件</th>
                  <th class="px-2.5 py-1.5 font-medium">摘要</th>
                  <th class="px-2.5 py-1.5 text-right font-medium">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in group.items" :key="row.entryId || row.rowNo" class="border-t border-gray-100 align-top transition-colors hover:bg-blue-50/20">
                  <td class="px-2.5 py-2 font-mono text-gray-400">{{ row.rowNo }}</td>
                  <td class="px-2.5 py-2">
                    <div class="break-words font-medium text-gray-800">{{ row.category || '—' }}</div>
                    <div v-if="row.returned || row.remark || row.extraAttachmentUrl" class="mt-1 flex flex-wrap gap-1">
                      <span v-if="row.returned" class="rounded bg-red-50 px-1 text-[10px] text-red-600">上次退回</span>
                      <span v-if="row.remark" class="rounded bg-amber-50 px-1 text-[10px] text-amber-600" :title="row.remark">备注</span>
                      <span v-if="row.extraAttachmentUrl" class="rounded bg-blue-50 px-1 text-[10px] text-blue-600">补充附件</span>
                    </div>
                  </td>
                  <td class="px-2.5 py-2">
                    <span class="inline-flex rounded px-1.5 py-0.5 text-[11px]" :class="statusBadgeClass(row.statusLabel)">{{ row.statusLabel }}</span>
                  </td>
                  <td class="px-2.5 py-2">
                    <a
                      v-if="row.fileUrl"
                      :href="row.fileUrl"
                      target="_blank"
                      rel="noopener"
                      class="break-all text-blue-600 hover:underline"
                      :title="row.fileName || '原件'"
                    >📎 {{ row.fileName || '原件' }}</a>
                    <a
                      v-else-if="row.extraAttachmentUrl"
                      :href="row.extraAttachmentUrl"
                      target="_blank"
                      rel="noopener"
                      class="break-all text-amber-600 hover:underline"
                      :title="row.extraAttachmentName || '补充附件'"
                    >📎 {{ row.extraAttachmentName || '补充附件' }}</a>
                    <span v-else class="text-gray-300">—</span>
                  </td>
                  <td class="px-2.5 py-2 text-gray-600">
                    <div class="line-clamp-2 break-words" :title="row.summary">{{ row.summary || '—' }}</div>
                    <div v-if="row.pmOpinion" class="mt-0.5 line-clamp-1 text-[11px] text-blue-600" :title="row.pmOpinion">PM：{{ row.pmOpinion }}</div>
                  </td>
                  <td class="px-2.5 py-2 text-right">
                    <button type="button" class="rounded px-1.5 py-0.5 text-[11px] text-blue-600 hover:bg-blue-50" @click="openExtra(row)">更多 ▸</button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
        <el-empty v-if="!visibleGroups.length" description="没有符合条件的文件条目" :image-size="56" />
      </div>
    </template>

    <!-- ③ 审批链 & 一行审批记录（支持展开） -->
    <div class="border-t border-gray-100 bg-gray-50/50 px-4 py-2 text-[11px]">
      <div class="flex flex-wrap items-center gap-1.5">
        <span class="mr-0.5 font-medium text-gray-500">审批链</span>
        <template v-for="(c, ci) in chain" :key="ci">
          <span
            class="inline-flex items-center rounded-full border px-2 py-0.5 text-[11px]"
            :class="chainClass(c.status)"
          >{{ chainIcon(c.status) }} {{ c.nodeName }}<template v-if="ci === chain.length - 1"> · 当前</template></span>
          <span v-if="ci < chain.length - 1" class="text-gray-300">→</span>
        </template>
        <span v-if="!chain.length" class="text-gray-400">暂无审批链信息</span>
      </div>

      <div class="mt-1.5 border-t border-gray-100 pt-1.5 text-gray-500">
        <div v-if="!auditLogs.length" class="text-gray-400">审批记录：暂无审批留痕</div>
        <div v-else-if="!traceExpanded" class="flex items-center justify-between gap-2">
          <div class="flex min-w-0 flex-1 items-center gap-1.5 truncate">
            <span class="shrink-0 font-medium text-gray-500">审批记录</span>
            <span class="shrink-0 font-mono text-[10px] text-gray-400">{{ latestLog.time || '—' }}</span>
            <span class="min-w-0 truncate text-gray-600" :title="formatLogTitle(latestLog)">
              {{ latestLog.node || '—' }} · {{ latestLog.assignee || '—' }}：
              <span :class="traceStatusClass(latestLog.status)">{{ latestLog.status }}</span>
              <span v-if="latestLog.opinion">——「{{ latestLog.opinion }}」</span>
            </span>
          </div>
          <button
            type="button"
            class="shrink-0 text-[11px] text-blue-600 hover:underline"
            @click="traceExpanded = true"
          >展开（{{ auditLogs.length }} 条）▾</button>
        </div>
        <template v-else>
          <div class="mb-1 flex items-center justify-between">
            <span class="font-medium text-gray-500">审批记录（共 {{ auditLogs.length }} 条）</span>
            <button
              type="button"
              class="text-[11px] text-blue-600 hover:underline"
              @click="traceExpanded = false"
            >收起 ▴</button>
          </div>
          <div class="space-y-1">
            <div v-for="(log, li) in orderedLogs" :key="li" class="flex items-start gap-2">
              <span class="w-28 shrink-0 font-mono text-[10px] text-gray-400">{{ log.time || '—' }}</span>
              <span class="min-w-0 break-words text-gray-600">
                {{ log.node || '—' }} · {{ log.assignee || '—' }}：
                <span :class="traceStatusClass(log.status)">{{ log.status }}</span>
                <span v-if="log.opinion">——「{{ log.opinion }}」</span>
              </span>
            </div>
          </div>
        </template>
      </div>
    </div>

    <!-- 底部操作 -->
    <footer class="flex flex-wrap items-center justify-between gap-2 border-t border-gray-100 px-4 py-2">
      <span class="text-[11px] text-gray-400">
        <template v-if="docLedger">共 {{ allRows.length }} 项文件 · 空缺 {{ statusCount('空缺') }} · 上次退回 {{ returnedCount }}</template>
        <template v-else>非资料台账类任务 · 仅支持总体意见</template>
      </span>
      <div class="flex items-center gap-2">
        <el-button v-if="docLedger" size="small" @click="fullVisible = true">⤢ 宽屏抽屉看全貌</el-button>
        <el-button type="primary" size="small" @click="emit('action', { type: 'open-workbench', taskId })">
          ✅ 开始审核这条任务
        </el-button>
      </div>
    </footer>

    <ReviewExtraFieldsDrawer
      v-model="extraVisible"
      :items="allRows"
      :index="extraIndex"
      :task-title="basic.title || ''"
      @update:index="extraIndex = $event"
    />
    <ReviewFullDetailDrawer v-model="fullVisible" :block="block" />
  </section>
</template>

<script setup>
import { computed, nextTick, reactive, ref, watch } from 'vue'
import ReviewExtraFieldsDrawer from './ReviewExtraFieldsDrawer.vue'
import ReviewFullDetailDrawer from './ReviewFullDetailDrawer.vue'
import { renderReportMarkdown } from '@/utils/reportMarkdown'

const props = defineProps({
  block: { type: Object, required: true }
})
const emit = defineEmits(['action'])

const payload = computed(() => props.block?.blockPayload || {})
const taskId = computed(() => payload.value.taskId || props.block?.taskId || '')
const basic = computed(() => payload.value.basicInfo || {})
const risks = computed(() => (Array.isArray(payload.value.risks) ? payload.value.risks : []))
const nodes = computed(() => (Array.isArray(payload.value.nodes) ? payload.value.nodes : []))
const chain = computed(() => (Array.isArray(payload.value.chain) ? payload.value.chain : []))
const auditLogs = computed(() => (Array.isArray(payload.value.auditLogs) ? payload.value.auditLogs : []))
const docLedger = computed(() => payload.value.docLedger !== false)
const isSpecial = computed(() => basic.value.flowType === 'special')

const basicExpanded = ref(false)
const traceExpanded = ref(false)
const keyword = ref('')
const activeFilter = ref('all')
const nodeOpen = reactive({})
const nodeRefs = reactive({})
const extraVisible = ref(false)
const extraIndex = ref(0)
const fullVisible = ref(false)

/** 过滤掉冗余的特殊流程会签操作提示（兼容已落库的历史卡片） */
const visibleRisks = computed(() =>
  risks.value.filter((r) => !String(r || '').startsWith('特殊流程：通过后需指定下级会签审批人'))
)

/** 若任务标题未包含项目名，才在头部精简元信息中补充项目名 */
const showProjectMeta = computed(() => {
  const name = String(basic.value.projectName || '').trim()
  if (!name) return false
  return !String(basic.value.title || '').includes(name)
})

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

const extraBasicFields = computed(() => {
  const b = basic.value
  return [
    { label: '所属项目', value: b.projectName },
    { label: '项目编号', value: b.projectCode },
    { label: '阶段/环节', value: b.stageName },
    { label: '所属部门', value: b.deptName },
    { label: '提交人', value: b.initiatorName },
    { label: '台账状态', value: b.ledgerStatusLabel },
    { label: '会签位置', value: b.isLastInNode ? '本节点最后一位' : '还有他人未审' },
    { label: '终结权限', value: b.canFinish ? '有（可直接办结）' : '无（须选下级）' },
    { label: '创建时间', value: b.createTime },
    { label: '任务 ID', value: taskId.value },
    { label: '填报统计', value: `已取得 ${statusCount('已取得')} · 空缺 ${statusCount('空缺')} · 不涉及 ${statusCount('不涉及')}` }
  ]
})

const fileFilters = computed(() => [
  { value: 'all', label: `全部 ${allRows.value.length}`, activeCls: 'border-blue-200 bg-blue-50 font-semibold text-blue-600' },
  { value: 'vacant', label: `空缺 ${statusCount('空缺')}`, activeCls: 'border-amber-200 bg-amber-50 font-semibold text-amber-600' },
  { value: 'returned', label: `上次退回 ${returnedCount.value}`, activeCls: 'border-red-200 bg-red-50 font-semibold text-red-600' },
  { value: 'extra', label: '有备注/附件', activeCls: 'border-gray-300 bg-gray-100 font-semibold text-gray-700' }
])

function nodeKey(group, idx) {
  return group?.nodeId || `${group?.nodeName || '文件填报'}-${idx}`
}

const normalizedNodes = computed(() =>
  nodes.value.map((group, idx) => {
    const items = Array.isArray(group.items) ? group.items : []
    return {
      key: nodeKey(group, idx),
      nodeName: group.nodeName || '文件填报',
      defaultOpen: group.defaultOpen,
      items,
      vacant: items.filter((r) => r.statusLabel === '空缺').length,
      returned: items.filter((r) => r.returned).length
    }
  })
)

const visibleGroups = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  const out = []
  for (const group of normalizedNodes.value) {
    const items = group.items.filter((row) => {
      if (activeFilter.value === 'vacant' && row.statusLabel !== '空缺') return false
      if (activeFilter.value === 'returned' && !row.returned) return false
      if (activeFilter.value === 'extra' && !row.remark && !row.extraAttachmentUrl) return false
      if (!kw) return true
      return [row.category, row.fileName, row.summary, row.pmOpinion]
        .some((v) => String(v || '').toLowerCase().includes(kw))
    })
    if (!items.length) continue
    out.push({
      key: group.key,
      nodeName: group.nodeName,
      items,
      vacant: items.filter((r) => r.statusLabel === '空缺').length,
      returned: items.filter((r) => r.returned).length
    })
  }
  return out
})

/** 按最新记录在前统一排序 */
const orderedLogs = computed(() => [...auditLogs.value].reverse())
const latestLog = computed(() => orderedLogs.value[0] || {})

watch(normalizedNodes, () => initNodeOpen(), { immediate: true })
watch([keyword, activeFilter], ([kw, filter]) => {
  if (String(kw || '').trim() || filter !== 'all') {
    visibleGroups.value.forEach((g) => { nodeOpen[g.key] = true })
  }
})

/** 单节点默认展开以突出文件主体；多节点优先展开异常节点，无异常时默认展开（<=12条全展，否则展首个） */
function initNodeOpen() {
  const list = normalizedNodes.value
  const single = list.length === 1
  const anyAbnormal = list.some((g) => g.defaultOpen === true)
  const expandAllNormal = !anyAbnormal && allRows.value.length <= 12
  list.forEach((group, idx) => {
    if (group.key in nodeOpen) return
    if (single) {
      nodeOpen[group.key] = true
    } else if (group.defaultOpen === true) {
      nodeOpen[group.key] = true
    } else {
      nodeOpen[group.key] = !anyAbnormal && (expandAllNormal || idx === 0)
    }
  })
}

function setNodeRef(key, el) {
  if (el) nodeRefs[key] = el
  else delete nodeRefs[key]
}

function jumpToNode(key) {
  nodeOpen[key] = true
  nextTick(() => {
    nodeRefs[key]?.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' })
  })
}

function toggleNode(key) {
  nodeOpen[key] = !nodeOpen[key]
}
function setAllNodes(open) {
  for (const group of visibleGroups.value) nodeOpen[group.key] = open
}

function openExtra(row) {
  const idx = allRows.value.findIndex((r) => r.rowNo === row.rowNo && r.entryId === row.entryId)
  extraIndex.value = Math.max(0, idx)
  extraVisible.value = true
}

function statusCount(label) {
  return allRows.value.filter((r) => r.statusLabel === label).length
}
function statusBadgeClass(label) {
  if (label === '已取得') return 'bg-emerald-50 text-emerald-700'
  if (label === '空缺') return 'bg-amber-50 font-medium text-amber-700'
  if (label === '不涉及') return 'bg-gray-100 text-gray-500'
  return 'bg-gray-100 text-gray-500'
}
function chainClass(status) {
  if (status === '已通过') return 'border-emerald-200 bg-emerald-50 text-emerald-600'
  if (status === '待审') return 'border-blue-200 bg-blue-50 font-semibold text-blue-600'
  if (status === '已驳回') return 'border-red-200 bg-red-50 text-red-600'
  return 'border-gray-200 bg-white text-gray-500'
}
function chainIcon(status) {
  if (status === '已通过') return '✓'
  if (status === '待审') return '●'
  if (status === '已驳回') return '✕'
  return '○'
}
function traceStatusClass(status) {
  if (status === '通过') return 'text-emerald-600'
  if (status === '驳回') return 'text-red-600'
  if (status === '部分通过') return 'text-amber-600'
  return 'text-gray-400'
}
function formatLogTitle(log) {
  if (!log) return ''
  const parts = [log.time, `${log.node || '—'} · ${log.assignee || '—'}：${log.status || ''}`]
  if (log.opinion) parts.push(`「${log.opinion}」`)
  return parts.filter(Boolean).join(' ')
}
function renderMd(s) {
  return renderReportMarkdown(String(s || ''))
}
</script>
