<template>
  <el-drawer
    v-model="visible"
    direction="rtl"
    size="min(960px, 94vw)"
    append-to-body
    class="review-full-drawer"
  >
    <template #header>
      <div class="flex min-w-0 items-center gap-2">
        <span class="shrink-0 text-[15px]">🧾</span>
        <div class="min-w-0">
          <div class="truncate text-[15px] font-semibold text-gray-900">台账全貌 — {{ basic.title || '审核任务' }}</div>
          <div class="truncate text-[11px] font-normal text-gray-400">
            {{ basic.docNumber || '—' }} · {{ basic.projectName || '—' }} · {{ basic.stageName || '—' }}
          </div>
        </div>
      </div>
    </template>

    <div class="flex h-full min-h-0 flex-col">
      <!-- Tab 栏（替代原锚点导航；一 Tab 一内容） -->
      <div class="flex flex-wrap items-center gap-x-1 gap-y-0.5 border-b border-gray-100 pl-2 pr-3">
        <button
          v-for="t in tabs"
          :key="t.key"
          type="button"
          class="border-b-2 px-2.5 py-1.5 text-xs transition-colors"
          :class="activeTab === t.key
            ? 'border-blue-600 font-semibold text-blue-600'
            : 'border-transparent text-gray-500 hover:text-gray-700'"
          @click="activeTab = t.key"
        >{{ t.label }}</button>
        <span class="ml-auto flex items-center gap-3 text-[11px] text-gray-400">
          <span v-if="hasRefine" class="text-blue-500">{{ refineStats.text }}</span>
          <span>任务 ID <span class="font-mono">{{ block.taskId }}</span></span>
        </span>
      </div>

      <!-- Tab 内容区（一次只显示一个 Tab，区内自滚动） -->
      <div class="relative min-h-0 flex-1">
        <!-- Tab 1 基础信息 -->
        <div v-show="activeTab === 'basic'" class="thin-scroll absolute inset-0 overflow-y-auto px-3 py-2">
          <div class="grid grid-cols-2 gap-x-4 gap-y-1.5 text-xs md:grid-cols-3">
            <div v-for="f in basicFields" :key="f.label" class="flex min-w-0 gap-1.5">
              <span class="w-16 shrink-0 text-gray-400">{{ f.label }}</span>
              <span class="min-w-0 truncate font-medium text-gray-800" :title="f.value">{{ f.value || '—' }}</span>
            </div>
          </div>
        </div>

        <!-- Tab 2 文件填报信息 -->
        <div v-show="activeTab === 'files'" class="thin-scroll absolute inset-0 overflow-y-auto px-3 py-2">
          <div class="mb-2 flex flex-wrap items-center justify-between gap-2 rounded-lg border border-gray-200 bg-gray-50 px-2.5 py-1.5">
            <div class="flex flex-wrap items-center gap-2">
              <el-input v-model="keyword" size="small" placeholder="搜索类别 / 文件 / 摘要" clearable class="w-[190px]" />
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
              <span class="text-gray-400">共 {{ allRows.length }} 项 · 已取得 {{ statusCount('已取得') }} · 空缺 {{ statusCount('空缺') }} · 退回 {{ returnedCount }}</span>
              <span class="text-gray-200">|</span>
              <button type="button" class="text-blue-600 hover:underline" @click="setAllNodes(true)">全部展开</button>
              <button type="button" class="text-blue-600 hover:underline" @click="setAllNodes(false)">全部收起</button>
            </div>
          </div>

          <div class="space-y-1.5">
            <div v-for="group in visibleGroups" :key="group.key" class="overflow-hidden rounded-lg border border-gray-200 bg-white">
              <button
                type="button"
                class="flex w-full items-center justify-between gap-2 border-b border-gray-100 bg-gray-50 px-3 py-1.5 text-left hover:bg-gray-100"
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
                    <col class="w-[20%]" />
                    <col class="w-14" />
                    <col class="w-16" />
                    <col class="w-[18%]" />
                    <col />
                    <col class="w-16" />
                  </colgroup>
                  <thead>
                    <tr class="bg-white text-left text-gray-400">
                      <th class="px-2 py-1.5 font-medium">#</th>
                      <th class="px-2 py-1.5 font-medium">文件类别</th>
                      <th class="px-2 py-1.5 font-medium">预审灯色</th>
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
                      <td class="px-2 py-1.5">
                        <span
                          v-if="row.lightColor"
                          class="inline-flex items-center gap-1 rounded px-1 py-0.5 text-[10px]"
                          :class="lightChipClass(row.lightColor)"
                        >{{ lightLabel(row.lightColor) }}</span>
                        <span v-else class="text-gray-300">—</span>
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
        </div>

        <!-- Tab 3 审批日志 -->
        <div v-show="activeTab === 'logs'" class="thin-scroll absolute inset-0 overflow-y-auto px-3 py-2">
          <div v-if="!auditLogs.length" class="text-xs text-gray-400">暂无审批留痕</div>
          <div v-else class="space-y-1">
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

        <!-- Tab 4 🔧 精修判定（仅预审完成且有可判定行时出现；确认后回填拟办方案并关抽屉） -->
        <div v-if="hasRefine" v-show="activeTab === 'refine'" class="absolute inset-0 px-3 py-2">
          <ReviewRefinePanel
            ref="refinePanelRef"
            :rows="refineRows"
            :initial-decisions="refineInitialDecisions"
            @confirm="onRefinePanelConfirm"
            @stats="refineStats = $event"
          />
        </div>
      </div>
    </div>

    <template #footer>
      <div v-if="isRefineTab" class="flex flex-wrap items-center justify-between gap-2">
        <span class="text-[11px] text-gray-400">统计覆盖全部条目（重点项 + 其余正常项）；退回行意见必填且不得为同意话术</span>
        <div class="flex items-center gap-2">
          <el-button size="small" @click="visible = false">取消</el-button>
          <el-button size="small" type="primary" @click="refinePanelRef?.submit()">✓ 确认精修并回填拟办方案</el-button>
        </div>
      </div>
      <div v-else class="flex items-center justify-end">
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
import ReviewRefinePanel from './ReviewRefinePanel.vue'

/**
 * 台账全貌合并抽屉（2026-12-08 改版）：
 * 原锚点导航升级为真正的 Tab 页（基础信息 / 文件填报 / 审批日志），
 * 「抽屉精修」整体并入为 🔧 精修判定 Tab（复用 ReviewRefinePanel，
 * 卡片「抽屉精修」按钮直接落本 Tab，不再弹第二个抽屉）。
 * Footer 随 Tab 切换：精修 Tab 出确认/取消，其余 Tab 仅关闭。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  block: { type: Object, default: () => ({}) },
  /** 打开时默认落点：'basic'（台账全貌入口）| 'refine'（卡片抽屉精修入口） */
  initialTab: { type: String, default: 'basic' },
  /** 精修 Tab 数据（带 _zone 的预审条目；空=不显示精修 Tab） */
  refineRows: { type: Array, default: () => [] },
  refineInitialDecisions: { type: Object, default: () => ({}) }
})
const emit = defineEmits(['update:modelValue', 'refine-confirm'])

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
const extraVisible = ref(false)
const extraIndex = ref(0)
const activeTab = ref('basic')
const refinePanelRef = ref(null)
const refineStats = ref({ pass: 0, reject: 0, text: '' })

/** 精修 Tab 显隐：仅预审完成且有带 _zone 的可判定行时出现 */
const hasRefine = computed(() => props.refineRows.some((r) => r._zone === 'focus' || r._zone === 'normal'))
const isRefineTab = computed(() => activeTab.value === 'refine' && hasRefine.value)

const tabs = computed(() => {
  const t = [
    { key: 'basic', label: '基础信息' },
    { key: 'files', label: `文件填报 ${allRows.value.length}` },
    { key: 'logs', label: `审批日志 ${auditLogs.value.length}` }
  ]
  if (hasRefine.value) {
    t.push({ key: 'refine', label: `🔧 精修判定 ${props.refineRows.length}` })
  }
  return t
})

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

// 打开时：落默认 Tab（评审决议：台账全貌入口默认「基础信息」）+ 重置精修面板 + 按异常节点展开
watch(visible, (v) => {
  if (!v) return
  activeTab.value = props.initialTab === 'refine' && hasRefine.value ? 'refine' : 'basic'
  nodeOpenInit()
  if (hasRefine.value) {
    refinePanelRef.value?.init()
  }
})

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
function lightChipClass(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'GREEN') return 'bg-emerald-50 text-emerald-600'
  if (c === 'YELLOW') return 'bg-amber-50 text-amber-600'
  if (c === 'RED') return 'bg-red-50 text-red-600'
  return 'bg-gray-100 text-gray-500'
}
function lightLabel(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'GREEN') return '🟢 绿灯'
  if (c === 'YELLOW') return '🟡 黄灯'
  if (c === 'RED') return '🔴 红灯'
  return '预审'
}
function traceStatusClass(status) {
  if (status === '通过') return 'text-emerald-600'
  if (status === '驳回') return 'text-red-600'
  if (status === '部分通过') return 'text-amber-600'
  return 'text-gray-400'
}

function emitDetail(row) {
  const idx = allRows.value.findIndex((r) => r.entryId === row.entryId && r.rowNo === row.rowNo)
  extraIndex.value = Math.max(0, idx)
  extraVisible.value = true
}

/** 精修面板确认：回填事件上抛给详情卡（onRefineConfirm 落草稿）并关抽屉（评审决议：回卡片） */
function onRefinePanelConfirm(payload) {
  emit('refine-confirm', payload)
  visible.value = false
}

nodeOpenInit()
</script>
