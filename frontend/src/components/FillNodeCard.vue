<template>
  <div
    :id="`hitl-card-${card.decisionId}`"
    class="overflow-hidden transition-all duration-200"
    :class="[
      inSidebar ? 'rounded-lg border border-gray-200/80 bg-gray-50/70' : 'rounded-xl border border-gray-100 bg-white shadow-sm',
      highlighted ? 'ring-2 ring-blue-300/70 border-blue-200' : ''
    ]"
  >
    <!-- 1. 活跃待处理态 -->
    <template v-if="isPendingActive">
      <!-- 紧凑顶栏：定位面包屑 + 分离式进度 + 状态筛选 -->
      <div class="border-b border-gray-100 px-3.5 py-2.5 space-y-2">
        <div class="flex items-center justify-between gap-2 rounded-lg bg-gray-50 px-2.5 py-1.5 text-xs text-gray-600">
          <div class="flex min-w-0 flex-1 items-center gap-1.5">
            <el-icon :size="13" class="shrink-0 text-blue-600"><Location /></el-icon>
            <span class="min-w-0 truncate" :title="breadcrumbText">{{ breadcrumbText }}</span>
            <span
              v-if="nodeData.docNumber"
              class="shrink-0 rounded bg-white px-1.5 py-0.5 font-mono text-[11px] text-gray-500 border border-gray-200/70"
            >
              {{ nodeData.docNumber }}
            </span>
          </div>
          <el-button
            size="small"
            link
            type="primary"
            class="shrink-0"
            :disabled="isBusy"
            @click="handleChangeLocator"
          >
            更换
          </el-button>
        </div>

        <div class="flex flex-wrap items-center justify-between gap-2">
          <!-- 必填 / 选填分离进度 -->
          <div class="flex flex-wrap items-center gap-2.5 text-xs">
            <div class="flex items-center gap-2">
              <span class="text-gray-500">必填进度</span>
              <div class="h-1.5 w-24 overflow-hidden rounded-full bg-gray-100">
                <div
                  class="h-full rounded-full transition-all duration-300"
                  :class="requiredProgressPercent === 100 ? 'bg-emerald-500' : 'bg-blue-600'"
                  :style="{ width: `${requiredProgressPercent}%` }"
                />
              </div>
              <span
                class="font-mono font-medium"
                :class="requiredProgressPercent === 100 ? 'text-emerald-600' : 'text-gray-700'"
              >
                {{ requiredDoneCount }}/{{ requiredTotalCount }}
              </span>
            </div>

            <template v-if="optionalTotalCount > 0">
              <span class="text-gray-300">·</span>
              <span
                class="text-xs"
                :class="optionalAllDone ? 'text-emerald-600' : 'text-gray-500'"
              >
                {{ optionalAllDone ? `选填已完成 ${optionalDoneCount}/${optionalTotalCount}` : `选填 ${optionalDoneCount}/${optionalTotalCount}` }}
              </span>
            </template>
          </div>

          <!-- 筛选胶囊 -->
          <div v-if="allNodes.length" class="flex items-center gap-1">
            <button
              v-for="tab in filterTabs"
              :key="tab.key"
              type="button"
              class="rounded-md border px-2 py-0.5 text-[11px] font-medium transition-colors focus:outline-none"
              :class="filterTab === tab.key
                ? 'border-blue-100 bg-blue-50 text-blue-600'
                : 'border-transparent text-gray-500 hover:bg-gray-100 hover:text-gray-700'"
              @click="filterTab = tab.key"
            >
              {{ tab.label }} ({{ tab.count }})
            </button>
          </div>
        </div>
      </div>

      <!-- 主体网格区 -->
      <div v-loading="nodeCardState === 'LOADING'" class="thin-scroll max-h-80 overflow-y-auto p-3.5 space-y-3">
        <div
          v-if="nodeCardState === 'ERROR' && errorMsg"
          class="rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-xs text-red-700"
        >
          {{ errorMsg }}
        </div>

        <el-empty v-if="!allNodes.length && nodeCardState !== 'LOADING'" :image-size="70">
          <template #description>
            <span class="text-xs text-gray-500">该子阶段暂无可填报的文件节点</span>
          </template>
        </el-empty>

        <div
          v-else-if="!visibleSections.length"
          class="flex flex-col items-center justify-center gap-2 rounded-lg border border-dashed border-gray-200 py-6 text-xs text-gray-400"
        >
          <span>当前筛选下暂无节点</span>
          <el-button size="small" link type="primary" @click="filterTab = 'all'">
            查看全部节点
          </el-button>
        </div>

        <!-- 分组网格（必填 / 选填统一渲染） -->
        <div v-for="section in visibleSections" :key="section.key" class="space-y-2">
          <!-- 分组头：必填展示计数，选填支持折叠 -->
          <button
            v-if="section.collapsible"
            type="button"
            class="flex w-full items-center justify-between rounded-lg bg-gray-50/90 px-2.5 py-1.5 text-xs text-gray-600 transition-colors hover:bg-gray-100 focus:outline-none"
            @click="toggleOptionalExpanded"
          >
            <span class="flex items-center gap-1.5 font-medium">
              <el-icon :size="12" class="text-gray-400">
                <ArrowDown v-if="isOptionalExpanded" />
                <ArrowRight v-else />
              </el-icon>
              <span>{{ section.title }}</span>
              <span
                class="font-normal"
                :class="optionalAllDone ? 'text-emerald-600' : 'text-gray-400'"
              >
                （已填 {{ optionalDoneCount }}/{{ optionalTotalCount }}）
              </span>
            </span>
            <span class="text-[11px] text-blue-600">
              {{ isOptionalExpanded ? '收起' : '展开查看' }}
            </span>
          </button>
          <div v-else class="flex items-center justify-between text-xs text-gray-500">
            <span class="font-medium">{{ section.title }}</span>
            <span class="font-mono text-[11px] text-gray-400">
              {{ requiredDoneCount }}/{{ requiredTotalCount }}
            </span>
          </div>

          <div
            v-show="!section.collapsible || isOptionalExpanded"
            class="grid gap-2.5"
            :class="inSidebar ? 'grid-cols-1' : 'grid-cols-1 sm:grid-cols-2'"
          >
            <button
              v-for="n in section.nodes"
              :key="n.nodeId"
              type="button"
              :disabled="isBusy"
              class="group flex flex-col justify-between gap-2 rounded-lg border p-3 text-left transition-all focus:outline-none disabled:cursor-not-allowed disabled:opacity-70"
              :class="nodeTileClass(n)"
              @click="quickSelectNode(n)"
            >
              <!-- 顶行：状态徽标 + 辅助标记 -->
              <div class="flex items-center justify-between gap-2 text-[11px]">
                <span
                  v-if="isRecommended(n)"
                  class="inline-flex items-center gap-1 rounded-full border border-blue-100 bg-blue-50 px-2 py-0.5 font-medium text-blue-600"
                >
                  <el-icon :size="11"><StarFilled /></el-icon>
                  <span>推荐下一个</span>
                </span>
                <span
                  v-else-if="n.status === 'completed'"
                  class="inline-flex items-center gap-1 font-medium text-emerald-600"
                >
                  <el-icon :size="12"><CircleCheckFilled /></el-icon>
                  <span>已完成</span>
                </span>
                <span
                  v-else-if="n.status === 'partial'"
                  class="inline-flex items-center gap-1 font-medium text-amber-600"
                >
                  <el-icon :size="12"><WarningFilled /></el-icon>
                  <span>待补全</span>
                </span>
                <span v-else class="inline-flex items-center gap-1.5 text-gray-500">
                  <span class="h-1.5 w-1.5 rounded-full bg-gray-300" />
                  <span>{{ section.key === 'optional' ? '可不填' : '待填写' }}</span>
                </span>

                <span
                  v-if="n.status === 'partial'"
                  class="shrink-0 font-medium text-amber-600"
                >
                  {{ n.incompleteCount }} 项待补
                </span>
                <span
                  v-else-if="isRecommended(n) && n.status !== 'completed'"
                  class="shrink-0 text-blue-500"
                >
                  待填写
                </span>
              </div>

              <!-- 中行：节点名称 -->
              <div
                class="line-clamp-2 text-[13px] font-medium leading-snug text-gray-900"
                :title="n.nodeName"
              >
                {{ n.nodeName }}
              </div>

              <!-- 底行：类别/份数 + 一步直达动作 -->
              <div class="flex items-center justify-between gap-2 pt-0.5 text-[11px]">
                <span class="text-gray-400">
                  类别 {{ n.categoryCount }} · {{ n.doneCount }}/{{ n.categoryCount }} 份
                </span>
                <span
                  class="inline-flex shrink-0 items-center gap-0.5 font-medium transition-transform group-hover:translate-x-0.5"
                  :class="nodeActionTextClass(n)"
                >
                  {{ nodeActionLabel(n) }}
                </span>
              </div>
            </button>
          </div>
        </div>
      </div>

      <!-- 脚部：去重后仅保留取消与提交审核 + 明确的不可提交原因 -->
      <div class="flex flex-wrap items-center justify-between gap-2 border-t border-gray-100 bg-gray-50/40 px-3.5 py-2">
        <el-button
          size="small"
          link
          :disabled="isBusy"
          :loading="nodeCardState === 'SUBMITTING' && activeOption === 'STOP_FILL'"
          @click="handleStopFill"
        >
          暂不填报
        </el-button>

        <div class="flex items-center gap-2.5">
          <span v-if="!canSubmitReview" class="text-xs text-gray-400">
            {{ submitDisabledHint }}
          </span>
          <span v-else-if="requiredRemainingCount > 0" class="text-xs text-gray-400">
            还可补填 {{ requiredRemainingCount }} 项必填
          </span>
          <el-button
            size="small"
            type="primary"
            :disabled="isBusy || !canSubmitReview"
            :loading="nodeCardState === 'SUBMITTING' && activeOption === 'SUBMIT_REVIEW_INTENT'"
            @click="handleSubmitReviewIntent"
          >
            提交审核
          </el-button>
        </div>
      </div>
    </template>

    <!-- 2. 已结束留痕条 -->
    <div
      v-else
      class="flex gap-2 text-xs text-gray-600"
      :class="inSidebar ? 'items-start px-2.5 py-2 leading-relaxed' : 'items-center px-3.5 py-2'"
    >
      <el-icon v-if="card.status === 'ANSWERED'" :size="14" class="shrink-0 text-emerald-600" :class="inSidebar ? 'mt-0.5' : ''"><CircleCheckFilled /></el-icon>
      <el-icon v-else :size="14" class="shrink-0 text-gray-400" :class="inSidebar ? 'mt-0.5' : ''"><Clock /></el-icon>
      <span
        v-if="card.status === 'ANSWERED'"
        class="min-w-0 flex-1"
        :class="inSidebar ? 'break-words' : 'truncate'"
      >
        {{ resolvedText }}
      </span>
      <span v-else-if="isExpired" :class="inSidebar ? 'min-w-0 flex-1 break-words' : ''">该节点选择卡已过期，如需继续请重新发起</span>
      <span v-else-if="card.status === 'SUPERSEDED'" :class="inSidebar ? 'min-w-0 flex-1 break-words' : ''">该节点选择卡已被新对话取代</span>
      <span v-else :class="inSidebar ? 'min-w-0 flex-1 break-words' : ''">已暂停本次填报</span>
    </div>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import {
  ArrowDown,
  ArrowRight,
  CircleCheckFilled,
  Clock,
  Location,
  StarFilled,
  WarningFilled
} from '@element-plus/icons-vue'
import { decideHitlDecision } from '@/api/hitl'
import { getFillNodes } from '@/api/fillWizard'

const props = defineProps({
  card: { type: Object, required: true },
  highlighted: { type: Boolean, default: false },
  inSidebar: { type: Boolean, default: false }
})

const emit = defineEmits(['decided', 'expired'])

// 单一互斥状态机：LOADING | SELECTING | SUBMITTING | COMPLETED | CANCELLED | ERROR
const nodeCardState = ref('SELECTING')
const activeOption = ref('')
const submittingNodeId = ref('')
const errorMsg = ref('')
const nodeData = ref(props.card?.rawPayload || {})
const selectedNodeId = ref('')
const filterTab = ref('all')
const optionalManualExpanded = ref(null)

const isExpired = computed(() => props.card.status === 'EXPIRED')
const isPendingActive = computed(() => props.card.status === 'PENDING')
const isBusy = computed(() => nodeCardState.value === 'LOADING' || nodeCardState.value === 'SUBMITTING')

const allNodes = computed(() => Array.isArray(nodeData.value?.nodes) ? nodeData.value.nodes : [])
const requiredNodes = computed(() => allNodes.value.filter((n) => n.required))
const optionalNodes = computed(() => allNodes.value.filter((n) => !n.required))

const requiredTotalCount = computed(() => Number(nodeData.value?.requiredTotal ?? requiredNodes.value.length))
const requiredDoneCount = computed(() =>
  Number(nodeData.value?.requiredDone ?? requiredNodes.value.filter((n) => n.status === 'completed').length)
)
const requiredRemainingCount = computed(() => Math.max(0, requiredTotalCount.value - requiredDoneCount.value))
const requiredProgressPercent = computed(() => {
  if (requiredTotalCount.value <= 0) return 100
  return Math.min(100, Math.round((requiredDoneCount.value / requiredTotalCount.value) * 100))
})

const optionalTotalCount = computed(() => Number(nodeData.value?.optionalTotal ?? optionalNodes.value.length))
const optionalDoneCount = computed(() =>
  Number(nodeData.value?.optionalDone ?? optionalNodes.value.filter((n) => n.status === 'completed').length)
)
const optionalAllDone = computed(() => optionalTotalCount.value > 0 && optionalDoneCount.value >= optionalTotalCount.value)

const pendingRequiredCount = computed(() => requiredNodes.value.filter((n) => n.status !== 'completed').length)
const completedTotalCount = computed(() => allNodes.value.filter((n) => n.status === 'completed').length)

const filterTabs = computed(() => [
  { key: 'all', label: '全部', count: allNodes.value.length },
  { key: 'pending_required', label: '待填必填', count: pendingRequiredCount.value },
  { key: 'completed', label: '已完成', count: completedTotalCount.value }
])

const isOptionalExpanded = computed(() => {
  if (optionalManualExpanded.value !== null) return optionalManualExpanded.value
  if (filterTab.value === 'completed') return true
  // 存在必填项且选填已全部完成时默认折叠，聚焦必填任务
  return !(requiredNodes.value.length > 0 && optionalAllDone.value)
})

function toggleOptionalExpanded() {
  optionalManualExpanded.value = !isOptionalExpanded.value
}

const visibleSections = computed(() => {
  const filterByTab = (list, isRequired) => {
    if (filterTab.value === 'pending_required') {
      return isRequired ? list.filter((n) => n.status !== 'completed') : []
    }
    if (filterTab.value === 'completed') {
      return list.filter((n) => n.status === 'completed')
    }
    return list
  }

  const reqList = filterByTab(requiredNodes.value, true)
  const optList = filterByTab(optionalNodes.value, false)
  const sections = []
  if (reqList.length) {
    sections.push({ key: 'required', title: '必填节点', nodes: reqList, collapsible: false })
  }
  if (optList.length) {
    sections.push({ key: 'optional', title: '选填节点', nodes: optList, collapsible: true })
  }
  return sections
})

const hasAnyFilledNode = computed(() =>
  allNodes.value.some((n) => Number(n.doneCount || 0) > 0)
)
const canSubmitReview = computed(() => {
  if (nodeData.value?.blocked) return false
  return Boolean(nodeData.value?.canSubmitReview) || hasAnyFilledNode.value
})
const submitDisabledHint = computed(() =>
  nodeData.value?.blocked ? '当前阶段暂不可提交' : '完成至少 1 项节点后可提交'
)

const breadcrumbText = computed(() => {
  const d = nodeData.value || {}
  return [d.projectName, d.majorPhaseName, d.subStageName].filter(Boolean).join(' › ') || '当前填报阶段'
})

const resolvedText = computed(() => {
  const opt = props.card.decisionOption
  const ans = props.card.answerJson || {}
  if (opt === 'CHANGE_LOCATOR') return '已选择更换项目或阶段'
  if (opt === 'SUBMIT_REVIEW_INTENT') return '已发起提交审核'
  const pickedName = allNodes.value.find((n) => n.nodeId === selectedNodeId.value)?.nodeName
  return `已选定节点：${ans.nodeName || props.card.targetSummary || pickedName || ''}`
})

function isRecommended(n) {
  return Boolean(
    n?.recommended || (nodeData.value?.recommendedNodeId && nodeData.value.recommendedNodeId === n?.nodeId)
  )
}

function nodeTileClass(n) {
  const isSubmittingSelf =
    nodeCardState.value === 'SUBMITTING' && activeOption.value === 'SELECT_NODE' && submittingNodeId.value === n.nodeId
  if (isSubmittingSelf || isRecommended(n)) {
    return 'border-blue-200 bg-blue-50/40 hover:border-blue-400 hover:bg-blue-50/80'
  }
  if (n.status === 'partial') {
    return 'border-amber-200 bg-amber-50/30 hover:border-amber-300 hover:bg-amber-50/60'
  }
  if (n.status === 'completed') {
    return 'border-gray-200/80 bg-gray-50/60 hover:border-gray-300 hover:bg-white'
  }
  return 'border-gray-200 bg-white hover:border-blue-300 hover:bg-blue-50/30'
}

function nodeActionLabel(n) {
  if (
    nodeCardState.value === 'SUBMITTING' &&
    activeOption.value === 'SELECT_NODE' &&
    submittingNodeId.value === n.nodeId
  ) {
    return '进入中…'
  }
  if (n.status === 'completed') return '查看/修改 →'
  if (n.status === 'partial') return '继续补 →'
  return '去填写 →'
}

function nodeActionTextClass(n) {
  if (isRecommended(n)) return 'text-blue-600'
  if (n.status === 'partial') return 'text-amber-600'
  if (n.status === 'completed') return 'text-gray-500 group-hover:text-blue-600'
  return 'text-gray-600 group-hover:text-blue-600'
}

function pickDefaultNode() {
  const d = nodeData.value || {}
  if (d.recommendedNodeId) {
    selectedNodeId.value = d.recommendedNodeId
    return
  }
  const firstPending = allNodes.value.find((n) => n.status !== 'completed')
  if (firstPending) {
    selectedNodeId.value = firstPending.nodeId
  } else if (allNodes.value.length) {
    selectedNodeId.value = allNodes.value[0].nodeId
  }
}

onMounted(async () => {
  if (!isPendingActive.value) return
  if (allNodes.value.length) {
    pickDefaultNode()
    nodeCardState.value = 'SELECTING'
    return
  }
  if (nodeData.value?.projectId && nodeData.value?.subStageId) {
    nodeCardState.value = 'LOADING'
    try {
      const fresh = await getFillNodes({
        projectId: nodeData.value.projectId,
        subStageId: nodeData.value.subStageId,
        conversationId: props.card.conversationId,
        decisionId: props.card.decisionId
      })
      if (fresh) {
        nodeData.value = fresh
        pickDefaultNode()
      }
      nodeCardState.value = 'SELECTING'
    } catch (err) {
      errorMsg.value = err?.message || '刷新节点列表失败'
      nodeCardState.value = 'ERROR'
    }
  }
})

async function submitNodeDecision(option, answerJson) {
  if (isBusy.value) return
  nodeCardState.value = 'SUBMITTING'
  activeOption.value = option
  errorMsg.value = ''
  try {
    const commandId = `cmd_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
    const resp = await decideHitlDecision(
      props.card.decisionId,
      {
        option,
        revision: props.card.revision,
        commandId,
        answerJson
      },
      { silentError: true }
    )
    nodeCardState.value = 'COMPLETED'
    emit('decided', resp)
  } catch (err) {
    const msg = err?.message || '操作失败，请重试'
    if (msg.includes('EXPIRED')) {
      emit('expired', props.card.decisionId)
    }
    errorMsg.value = msg
    nodeCardState.value = 'ERROR'
  } finally {
    activeOption.value = ''
    submittingNodeId.value = ''
  }
}

function quickSelectNode(n) {
  if (!n || isBusy.value) return
  selectedNodeId.value = n.nodeId
  submittingNodeId.value = n.nodeId
  submitNodeDecision('SELECT_NODE', {
    projectId: nodeData.value.projectId,
    projectName: nodeData.value.projectName,
    subStageId: nodeData.value.subStageId,
    subStageName: nodeData.value.subStageName,
    nodeId: n.nodeId,
    nodeName: n.nodeName
  })
}

function handleChangeLocator() {
  submitNodeDecision('CHANGE_LOCATOR', {})
}

function handleStopFill() {
  submitNodeDecision('STOP_FILL', {})
}

function handleSubmitReviewIntent() {
  if (!canSubmitReview.value) return
  submitNodeDecision('SUBMIT_REVIEW_INTENT', {
    projectId: nodeData.value.projectId,
    projectName: nodeData.value.projectName,
    subStageId: nodeData.value.subStageId,
    subStageName: nodeData.value.subStageName,
    ledgerId: nodeData.value.draftLedgerId,
    docNumber: nodeData.value.docNumber
  })
}
</script>
