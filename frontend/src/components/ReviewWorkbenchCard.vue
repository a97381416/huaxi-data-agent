<template>
  <div
    :id="`hitl-card-${card.decisionId}`"
    class="overflow-hidden rounded-xl border transition-all duration-300"
    :class="wrapperClass"
  >
    <!-- 1. 待处理态：上审下决同屏工作台 -->
    <template v-if="isPendingActive">
      <!-- 头部：标题 + 倒计时 -->
      <div class="rounded-t-xl border-b border-blue-200/80 bg-blue-50/80 px-4 py-2.5">
        <div class="flex items-center justify-between gap-2">
          <div class="flex min-w-0 flex-1 items-center gap-2 text-sm font-semibold text-blue-900">
            <span class="shrink-0">🧾</span>
            <span class="truncate">审核工作台 — 结论、意见与下级安排一屏完成</span>
          </div>
          <span v-if="hasExpiryTracking" class="shrink-0 font-mono text-[11px] text-blue-700">
            剩余 {{ formattedCountdown }}
          </span>
        </div>
      </div>

      <!-- 挂起提示条 -->
      <div
        v-if="card.parked"
        class="flex items-center gap-2 border-b border-blue-200/70 bg-blue-50/80 px-4 py-1.5 text-xs text-blue-800"
      >
        <span class="shrink-0">⏸</span>
        <span class="min-w-0 break-words">工作台已转入后台等待（有效至 {{ card.expiresAt || '30分钟内' }}），可随时在对话框追问，完成判定后提交即可</span>
      </div>

      <!-- AI 预填提示条 -->
      <div
        v-if="aiPrefillCount > 0"
        class="flex items-center gap-2 border-b border-blue-200/70 bg-indigo-50/80 px-4 py-1.5 text-xs text-indigo-700"
      >
        <span class="shrink-0">🤖</span>
        <span class="min-w-0 flex-1">AI 已预填 {{ aiPrefillCount }} 项（{{ prefillNote || '以高亮展示' }}），请核对后提交</span>
        <button type="button" class="shrink-0 text-indigo-500 hover:underline" @click="undoPrefill">撤销预填</button>
      </div>

      <!-- 紧凑任务摘要（不重复冗长黄色提示条，空缺项用轻量胶囊标注） -->
      <div class="border-b border-blue-100 bg-gray-50/70 px-4 py-2.5 text-xs">
        <div class="flex flex-wrap items-center gap-x-4 gap-y-1.5">
          <div class="min-w-0 max-w-full">
            <span class="text-gray-400">任务：</span>
            <span class="font-medium text-gray-800">{{ payload.taskTitle || '—' }}</span>
          </div>
          <div><span class="text-gray-400">批次：</span><span class="font-mono text-gray-700">{{ payload.docNumber || '—' }}</span></div>
          <div><span class="text-gray-400">流程：</span><span :class="isSpecial ? 'font-medium text-red-600' : 'text-gray-700'">{{ isSpecial ? '特殊流程' : '常规流程' }}</span></div>
          <div><span class="text-gray-400">角色：</span><span class="text-gray-700">{{ isPm ? 'PM审核（逐条意见）' : '部门/领导（总意见）' }}</span></div>
          <div>
            <span class="text-gray-400">会签：</span>
            <span :class="payload.isLastInNode ? 'text-emerald-600' : 'text-amber-600'">{{ payload.isLastInNode ? '本节点最后一位' : '还有他人未审' }}</span>
          </div>
          <div class="flex flex-wrap items-center gap-1.5 text-gray-600">
            <span>待审 {{ rows.length }} 项</span>
            <span
              v-if="stats.vacant > 0"
              class="inline-flex items-center rounded border border-amber-200/90 bg-amber-50 px-1.5 py-0.5 text-[11px] font-medium text-amber-700"
            >空缺 {{ stats.vacant }}</span>
            <span v-else class="text-gray-400">· 空缺 0</span>
            <span class="text-gray-400">· 不涉及 {{ stats.notInvolved || 0 }}</span>
          </div>
        </div>
      </div>

      <!-- 下半区：审核操作 -->
      <div class="space-y-2.5 border-t border-blue-200/60 bg-blue-50/40 px-4 py-3">
        <!-- 审核动作 -->
        <div class="flex flex-wrap items-center gap-2 text-xs">
          <span class="shrink-0 text-gray-500">审核结论：</span>
          <label v-for="opt in actionOptions" :key="opt.value" class="flex cursor-pointer items-center gap-1">
            <input v-model="action" type="radio" :name="`rw-action-${card.decisionId}`" :value="opt.value" class="accent-blue-600" />
            <span :class="opt.cls">{{ opt.label }}</span>
          </label>
        </div>

        <!-- 总体意见 -->
        <div>
          <div class="mb-1 flex items-center justify-between text-xs">
            <span class="text-gray-500">{{ opinionLabel }}</span>
            <span class="text-[11px] text-gray-400">{{ action === 'reject' ? '必填：哪里不行、要改什么' : '可修改' }}</span>
          </div>
          <el-input
            v-model="overallOpinion"
            type="textarea"
            :rows="2"
            :placeholder="action === 'reject' ? '请填写驳回原因与修改要求…' : '总体审核意见'"
            maxlength="500"
            show-word-limit
          />
        </div>

        <!-- 驳回目标 -->
        <div v-if="action === 'reject'" class="flex flex-wrap items-center gap-2 text-xs">
          <span class="shrink-0 text-gray-500">退回目标：</span>
          <label class="flex cursor-pointer items-center gap-1">
            <input v-model="rejectTarget" type="radio" :name="`rw-target-${card.decisionId}`" value="originator" class="accent-blue-600" />
            退回发起人{{ payload.initiatorName ? `（${payload.initiatorName}）` : '' }}
          </label>
          <label v-if="chain.length >= 2" class="flex cursor-pointer items-center gap-1">
            <input v-model="rejectTarget" type="radio" :name="`rw-target-${card.decisionId}`" value="parent" class="accent-blue-600" />
            退回上级节点（{{ chain[chain.length - 2]?.nodeName || '上级' }}）
          </label>
          <label v-if="specifiableNodes.length" class="flex cursor-pointer items-center gap-1">
            <input v-model="rejectTarget" type="radio" :name="`rw-target-${card.decisionId}`" value="specified" class="accent-blue-600" />
            退回指定节点
          </label>
          <select
            v-if="rejectTarget === 'specified' && specifiableNodes.length"
            v-model="targetNodeName"
            class="rounded border border-gray-200 bg-white px-1.5 py-1 text-xs outline-none focus:border-blue-400"
          >
            <option v-for="n in specifiableNodes" :key="n.nodeName" :value="n.nodeName">{{ n.nodeName }}（{{ n.assigneeNames || '—' }}）</option>
          </select>
          <span class="text-[11px] text-amber-600">⚠ 指定分叉节点会取消其后的并行分支</span>
        </div>

        <!-- 特殊流程末位：下级安排（标签 + 右侧组织架构选人抽屉） -->
        <div v-if="action === 'approve' && isSpecial && payload.isLastInNode" class="rounded-lg border border-gray-200 bg-white px-3 py-2 text-xs">
          <div class="mb-1.5 text-gray-500">下级安排（特殊流程 · 本节点末位）：</div>
          <div class="flex flex-wrap items-center gap-3">
            <label v-if="payload.canFinish" class="flex cursor-pointer items-center gap-1">
              <input v-model="nextMode" type="radio" :name="`rw-next-${card.decisionId}`" value="finish" class="accent-blue-600" />
              直接办结定稿（有权终结）
            </label>
            <label class="flex cursor-pointer items-center gap-1">
              <input v-model="nextMode" type="radio" :name="`rw-next-${card.decisionId}`" value="assign" class="accent-blue-600" />
              指定下一级审批人（部门会签）
            </label>
          </div>
          <div v-if="nextMode === 'assign'" class="mt-1.5 flex flex-wrap items-center gap-1.5">
            <span
              v-for="u in selectedApprovers"
              :key="u.userId"
              class="inline-flex items-center gap-1 rounded-md border border-blue-200 bg-blue-50 px-2 py-0.5 text-[11px] text-blue-700"
            >
              {{ u.nickname }}<span v-if="u.deptName" class="text-blue-400">（{{ u.deptName }}）</span>
              <button type="button" class="text-blue-400 hover:text-red-500" @click="removeApprover(u.userId)">✕</button>
            </span>
            <button
              type="button"
              class="rounded-md border border-dashed border-blue-300 px-2 py-0.5 text-[11px] text-blue-600 hover:bg-blue-50"
              @click="openApproverPicker"
            >+ 选择审批人 ▸</button>
            <span v-if="!selectedApprovers.length" class="text-[11px] text-amber-600">未选人无法提交（或选择直接办结）</span>
          </div>
        </div>

        <!-- 部分通过：摘要条 + 右侧逐条判定抽屉 -->
        <div v-if="action === 'partial'" class="rounded-lg border border-amber-200 bg-amber-50/60 px-3 py-2 text-xs">
          <template v-if="partialStats">
            <div class="flex flex-wrap items-center justify-between gap-2">
              <span class="text-amber-800">
                逐条判定：<b class="text-emerald-600">通过 {{ partialStats.passCount }}</b> 条，
                <b class="text-red-600">退回 {{ partialStats.rejectCount }}</b> 条
              </span>
              <button type="button" class="text-blue-600 hover:underline" @click="openPartialJudge">重新打开逐条判定 ▸</button>
            </div>
            <div class="mt-1 text-[11px] text-gray-500">部分通过固定退回申报人补正，不走下一级审批。</div>
          </template>
          <div v-else class="flex flex-wrap items-center justify-between gap-2">
            <span class="text-gray-600">尚未完成逐条判定</span>
            <button type="button" class="text-blue-600 hover:underline" @click="openPartialJudge">开始逐条判定 ▸</button>
          </div>
        </div>
      </div>

      <!-- 底部操作栏 -->
      <div class="flex flex-wrap items-center justify-between gap-2 border-t border-blue-200/60 bg-gray-50/80 px-4 py-2.5">
        <el-button
          size="small"
          plain
          type="danger"
          :disabled="submitting"
          :loading="submitting && activeOption === 'CANCEL_REVIEW'"
          @click="submitCancel"
        >
          终止任务
        </el-button>
        <span v-if="submitError" class="min-w-0 flex-1 truncate text-[11px] text-red-500" :title="submitError">{{ submitError }}</span>
        <el-button
          size="small"
          type="primary"
          :loading="submitting && activeOption === 'SUBMIT_REVIEW_DECISION'"
          :disabled="submitting"
          @click="submitDecision"
        >
          提交审核判定（进入最终授权确认）
        </el-button>
      </div>

      <!-- 右侧抽屉（互斥）：组织架构选人 480px / 部分通过逐条判定 880px -->
      <ReviewApproverPickerDrawer
        v-model="approverPickerOpen"
        :recommended="approverOptions"
        :depts="depts"
        :selected-ids="nextApproverIds"
        @confirm="onApproversConfirmed"
      />
      <ReviewPartialJudgeDrawer
        v-model="partialJudgeOpen"
        :rows="rows"
        :initial-decisions="partialDecisions"
        :task-title="payload.taskTitle || ''"
        @confirm="onPartialConfirmed"
      />
    </template>

    <!-- 2. 已提交留痕 -->
    <div v-else-if="card.status === 'ANSWERED'" class="px-3.5 py-2 text-xs text-blue-900">
      <div class="flex items-start justify-between gap-2">
        <div class="min-w-0 flex-1">
          <span class="shrink-0">🧾</span>
          已在审核工作台完成判定：<span class="font-medium">{{ answeredSummary }}</span>
        </div>
        <button type="button" class="shrink-0 text-blue-600 hover:underline" @click="expanded = !expanded">
          {{ expanded ? '收起详情 ▴' : '展开查看 ▾' }}
        </button>
      </div>
      <div v-if="expanded" class="mt-2 space-y-1 rounded-lg bg-white/80 p-2 text-gray-700">
        <div v-if="answer.overallOpinion"><span class="text-gray-500">意见：</span>{{ answer.overallOpinion }}</div>
        <div v-for="(rd, i) in answer.rowDecisions || []" :key="i" class="flex items-start gap-1">
          <span :class="rd.pass ? 'text-emerald-600' : 'text-red-600'">{{ rd.pass ? '✓' : '✗' }}</span>
          <span class="min-w-0 break-words">第 {{ rd.rowNo }} 行{{ rd.opinion ? `：${rd.opinion}` : '：通过' }}</span>
        </div>
        <div v-if="answer.nextApproverNames"><span class="text-gray-500">下级审批人：</span>{{ answer.nextApproverNames }}</div>
        <div v-if="answer.finishFlow"><span class="text-gray-500">下级安排：</span>直接办结定稿</div>
      </div>
    </div>

    <!-- 3. 取消 / 过期 / 失效 -->
    <div v-else class="flex items-start gap-2 px-3.5 py-2 text-xs text-gray-500" :class="inSidebar ? 'leading-relaxed' : ''">
      <span class="shrink-0">{{ isExpired ? '⌛' : (isSuperseded || card.status === 'ABORTED') ? '⏹️' : '⏭️' }}</span>
      <span v-if="isExpired" class="min-w-0 flex-1 break-words">该审核工作台已过期，如需继续请重新发起</span>
      <span v-else-if="isSuperseded" class="min-w-0 flex-1 break-words">该审核工作台已被新对话取代</span>
      <span v-else-if="card.status === 'ABORTED'" class="min-w-0 flex-1 break-words">已取消本次审核工作台操作</span>
      <span v-else class="min-w-0 flex-1 break-words">该审核工作台已结束（{{ card.status }}）</span>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { decideHitlDecision } from '@/api/hitl'
import ReviewApproverPickerDrawer from './review/ReviewApproverPickerDrawer.vue'
import ReviewPartialJudgeDrawer from './review/ReviewPartialJudgeDrawer.vue'

const props = defineProps({
  card: { type: Object, required: true },
  highlighted: { type: Boolean, default: false },
  inSidebar: { type: Boolean, default: false },
  prefillEvent: { type: Object, default: null }
})

const emit = defineEmits(['decided', 'expired'])

const submitting = ref(false)
const activeOption = ref('')
const expanded = ref(false)
const traceOpen = ref(false)
const submitError = ref('')
const remainSec = ref(0)
const approverPickerOpen = ref(false)
const partialJudgeOpen = ref(false)
const selectedApprovers = ref([])
const partialStats = ref(null)
let timer = null

// ── 卡片载荷 ──
const payload = computed(() => (props.card?.rawPayload && typeof props.card.rawPayload === 'object') ? props.card.rawPayload : {})
const rows = computed(() => (Array.isArray(payload.value.rows) ? payload.value.rows : []).map((r) => ({ ...r })))
const stats = computed(() => payload.value.stats || {})
const auditLogs = computed(() => (Array.isArray(payload.value.auditLogs) ? payload.value.auditLogs : []))
const chain = computed(() => (Array.isArray(payload.value.chain) ? payload.value.chain : []))
const approverOptions = computed(() => (Array.isArray(payload.value.approverOptions) ? payload.value.approverOptions : []))
const isPm = computed(() => Boolean(payload.value.pmOpinion))
const isSpecial = computed(() => payload.value.flowType === 'special')
const hasExpiryTracking = computed(() => props.card?.remainingSeconds != null)
const projectLine = computed(() => [payload.value.projectName, payload.value.stageName].filter(Boolean).join(' / ') || '—')

const isExpired = computed(() => {
  if (props.card.status === 'EXPIRED') return true
  return props.card.status === 'PENDING' && hasExpiryTracking.value && remainSec.value <= 0
})
const isSuperseded = computed(() => props.card.status === 'SUPERSEDED')
const isPendingActive = computed(() => props.card.status === 'PENDING' && !isExpired.value)

const wrapperClass = computed(() => {
  if (isPendingActive.value) {
    return props.highlighted
      ? 'border-blue-400 bg-white shadow-md ring-2 ring-blue-300/70'
      : 'border-blue-300 bg-white shadow-sm'
  }
  if (props.card.status === 'ANSWERED') return 'border-blue-200 bg-blue-50/50'
  return 'border-gray-200 bg-gray-50/70'
})

const formattedCountdown = computed(() => {
  const s = Math.max(0, remainSec.value)
  const m = String(Math.floor(s / 60)).padStart(2, '0')
  const sec = String(s % 60).padStart(2, '0')
  return `${m}:${sec}`
})

// ── 交互状态 ──
const action = ref('approve')
const overallOpinion = ref('')
const rejectTarget = ref('originator')
const targetNodeName = ref('')
const nextMode = ref('assign')
const rowJudge = reactive({})   // rowNo -> 'pass' | 'reject'
const rowOpinions = reactive({}) // rowNo -> string
let prePrefillSnapshot = null
const aiPrefillCount = ref(0)
const prefillNote = ref('')

/** 已选审批人（抽屉确认后回填；草稿隔离，取消不污染） */
const nextApproverIds = computed(() => selectedApprovers.value.map((u) => u.userId))
/** 部门清单（特殊流程末位时后端随 payload 下发） */
const depts = computed(() => (Array.isArray(payload.value.depts) ? payload.value.depts : []))
/** 逐条判定草稿（回填抽屉时保留已改内容） */
const partialDecisions = computed(() => {
  const out = {}
  for (const row of rows.value) {
    out[row.rowNo] = {
      pass: (rowJudge[row.rowNo] || 'pass') !== 'reject',
      opinion: String(rowOpinions[row.rowNo] || '')
    }
  }
  return out
})

/** 动作选项动态裁剪：部分通过仅 PM 且条目 >1；杜绝无效选项 */
const actionOptions = computed(() => {
  const opts = [{ value: 'approve', label: '审批通过', cls: 'text-blue-700' }]
  if (isPm.value && rows.value.length > 1) {
    opts.push({ value: 'partial', label: '部分通过（逐条判定）', cls: 'text-amber-700' })
  }
  opts.push({ value: 'reject', label: '驳回', cls: 'text-red-600' })
  return opts
})

/** 可指定驳回节点（审批链去掉发起人首位与当前末位） */
const specifiableNodes = computed(() => {
  if (chain.value.length <= 1) return []
  return chain.value.filter((_, i) => i > 0 && i < chain.value.length - 1)
})

const opinionLabel = computed(() => ({
  approve: '总体审核意见',
  partial: '总体意见（缺省「部分通过。」）',
  reject: '驳回意见（必填）'
}[action.value]))

const needsOpinion = (row) => {
  const na = Number(row.notApplicable)
  return na !== 0 && !String(row.pmOpinion || '').trim()
}

function statusClass(label) {
  if (label === '已取得') return 'text-emerald-600'
  if (label === '空缺') return 'text-amber-600 font-medium'
  return 'text-gray-500'
}

function traceStatusClass(status) {
  if (status === '通过') return 'text-emerald-600'
  if (status === '驳回') return 'text-red-600'
  if (status === '部分通过') return 'text-amber-600'
  return 'text-gray-400'
}

function rowHighlight(row) {
  if (row._aiPrefilled) return 'bg-indigo-50/60'
  return ''
}

// ── 初始化（含默认预填：通过→「通过。」） ──
function resetLocalState() {
  action.value = 'approve'
  overallOpinion.value = '通过。'
  rejectTarget.value = 'originator'
  targetNodeName.value = ''
  nextMode.value = payload.value.canFinish ? 'finish' : 'assign'
  selectedApprovers.value = []
  partialStats.value = null
  approverPickerOpen.value = false
  partialJudgeOpen.value = false
  submitError.value = ''
  aiPrefillCount.value = 0
  prefillNote.value = ''
  prePrefillSnapshot = null
  Object.keys(rowJudge).forEach((k) => delete rowJudge[k])
  Object.keys(rowOpinions).forEach((k) => delete rowOpinions[k])
  for (const row of rows.value) {
    if (String(row.pmOpinion || '').trim()) {
      rowOpinions[row.rowNo] = String(row.pmOpinion)
    }
  }
  remainSec.value = Math.max(0, Number(props.card?.remainingSeconds ?? 0))
}

function stopTimer() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
}

function startTimer() {
  stopTimer()
  if (props.card.status !== 'PENDING' || !hasExpiryTracking.value) return
  timer = setInterval(() => {
    if (remainSec.value > 0) {
      remainSec.value -= 1
      if (remainSec.value === 0) {
        stopTimer()
        emit('expired', props.card.decisionId)
      }
    } else {
      stopTimer()
    }
  }, 1000)
}

watch(() => props.card.decisionId, () => {
  resetLocalState()
  startTimer()
})

watch(() => props.card.status, (st) => {
  if (st !== 'PENDING') stopTimer()
  else startTimer()
})

watch(action, (v) => {
  // 动作切换同步意见缺省（仅覆盖"默认话术"，用户手输内容不动）
  if (v === 'reject') {
    if (isDefaultApproveOpinion(overallOpinion.value)) overallOpinion.value = ''
  } else if (v === 'approve') {
    if (!overallOpinion.value.trim() || isDefaultOpinionPlaceholder(overallOpinion.value)) {
      overallOpinion.value = '通过。'
    }
  } else if (v === 'partial') {
    if (!overallOpinion.value.trim() || isDefaultOpinionPlaceholder(overallOpinion.value)) {
      overallOpinion.value = '部分通过。'
    }
  }
  // 互斥抽屉：离开对应结论即关闭；切到部分通过时自动滑出逐条判定
  if (v !== 'approve') approverPickerOpen.value = false
  if (v !== 'partial') {
    partialJudgeOpen.value = false
  } else if (!partialStats.value) {
    nextTick(() => { if (action.value === 'partial') openPartialJudge() })
  }
})

/** 空白或任一动作的缺省话术（通过。/部分通过。）都视为"未个性化输入"，可随动作切换覆盖 */
function isDefaultOpinionPlaceholder(v) {
  const s = String(v || '').trim()
  return !s || s === '通过。' || s === '通过' || s === '部分通过。'
}

function isDefaultApproveOpinion(v) {
  const s = String(v || '').trim()
  return !s || s === '通过。' || s === '通过'
}

// ── AI 预填推送（prefill_review_workbench → FILL_FORM_PREFILL 通道，按 decisionId 匹配） ──
watch(
  () => props.prefillEvent,
  (evt) => {
    if (!evt || evt.decisionId !== props.card.decisionId) return
    if (!isPendingActive.value) return
    const items = Array.isArray(evt.items) ? evt.items : []
    if (!items.length) return

    prePrefillSnapshot = snapshotState()
    let touched = 0
    for (const patch of items) {
      const field = String(patch.field || '')
      if (field === 'overallOpinion') {
        overallOpinion.value = String(patch.value ?? '')
        touched++
      } else if (field === 'action' && ['approve', 'partial', 'reject'].includes(String(patch.value))) {
        action.value = String(patch.value)
        touched++
      } else if (field === 'rowPass') {
        const row = rows.value.find((r) => String(r.rowNo) === String(patch.rowNo))
        if (row) {
          rowJudge[row.rowNo] = patch.value ? 'pass' : 'reject'
          row._aiPrefilled = true
          touched++
        }
      } else if (field === 'rowOpinion') {
        const row = rows.value.find((r) => String(r.rowNo) === String(patch.rowNo))
        if (row) {
          rowOpinions[row.rowNo] = String(patch.value ?? '')
          row._aiPrefilled = true
          touched++
        }
      }
    }
    if (touched > 0) {
      aiPrefillCount.value = touched
      prefillNote.value = String(evt.note || '').trim()
    }
  }
)

function snapshotState() {
  return {
    action: action.value,
    overallOpinion: overallOpinion.value,
    rowJudge: { ...rowJudge },
    rowOpinions: { ...rowOpinions }
  }
}

function undoPrefill() {
  if (!prePrefillSnapshot) return
  action.value = prePrefillSnapshot.action
  overallOpinion.value = prePrefillSnapshot.overallOpinion
  Object.keys(rowJudge).forEach((k) => delete rowJudge[k])
  Object.assign(rowJudge, prePrefillSnapshot.rowJudge)
  Object.keys(rowOpinions).forEach((k) => delete rowOpinions[k])
  Object.assign(rowOpinions, prePrefillSnapshot.rowOpinions)
  for (const row of rows.value) delete row._aiPrefilled
  aiPrefillCount.value = 0
  prePrefillSnapshot = null
}

// ── 右侧抽屉联动（同一时刻至多展开 1 个） ──
function openApproverPicker() {
  partialJudgeOpen.value = false
  approverPickerOpen.value = true
}

function onApproversConfirmed(users) {
  selectedApprovers.value = Array.isArray(users) ? users : []
  approverPickerOpen.value = false
}

function removeApprover(userId) {
  selectedApprovers.value = selectedApprovers.value.filter((u) => u.userId !== userId)
}

function openPartialJudge() {
  approverPickerOpen.value = false
  partialJudgeOpen.value = true
}

function onPartialConfirmed(result) {
  if (!result) return
  for (const d of result.rowDecisions || []) {
    rowJudge[d.rowNo] = d.pass ? 'pass' : 'reject'
    rowOpinions[d.rowNo] = d.opinion || ''
  }
  partialStats.value = {
    passCount: result.passCount ?? 0,
    rejectCount: result.rejectCount ?? 0
  }
  partialJudgeOpen.value = false
  if (isDefaultOpinionPlaceholder(overallOpinion.value)) overallOpinion.value = '部分通过。'
}

// ── 提交 ──
function validate() {
  const op = overallOpinion.value.trim()
  if (!op) return `${opinionLabel.value.replace(/（.*）/g, '')}不能为空`
  if (action.value === 'reject') {
    if (!rejectTarget.value) return '请选择退回目标'
    if (rejectTarget.value === 'specified' && !targetNodeName.value) return '请选择要退回的指定节点'
    return ''
  }
  if (action.value === 'approve') {
    if (isSpecial.value && payload.value.isLastInNode && nextMode.value === 'assign' && !nextApproverIds.value.length) {
      return '特殊流程指定下级时至少勾选 1 名下一级审批人（或选择直接办结定稿）'
    }
    return ''
  }
  // partial：必须先在右侧抽屉完成逐条判定并回填
  if (!partialStats.value) return '请先点「开始逐条判定」完成逐条判定并回填工作台'
  // partial：退回行意见必填且不得是同意话术
  for (const row of rows.value) {
    const j = rowJudge[row.rowNo] || 'pass'
    if (j === 'reject') {
      const v = String(rowOpinions[row.rowNo] || '').trim()
      if (!v) return `第 ${row.rowNo} 行（${row.category}）退回原因必填`
      if (['通过', '通过。', '同意', '同意。', '部分通过。', '资料已复核，通过'].includes(v)) {
        return `第 ${row.rowNo} 行（${row.category}）退回原因不能是同意话术，要说清退回原因`
      }
    }
  }
  return ''
}

function buildAnswerJson() {
  const op = overallOpinion.value.trim()
  const answer = { action: action.value, overallOpinion: op }
  if (action.value === 'partial' || (action.value === 'approve' && isPm.value)) {
    answer.rowDecisions = rows.value.map((row) => ({
      rowNo: row.rowNo,
      pass: action.value === 'partial' ? (rowJudge[row.rowNo] || 'pass') === 'pass' : true,
      opinion: String(rowOpinions[row.rowNo] || '').trim()
    }))
  }
  if (action.value === 'reject') {
    answer.rejectTarget = rejectTarget.value
    if (rejectTarget.value === 'specified') answer.targetNodeName = targetNodeName.value
  }
  if (action.value === 'approve' && isSpecial.value && payload.value.isLastInNode) {
    if (nextMode.value === 'finish' && payload.value.canFinish) {
      answer.finishFlow = true
    } else {
      const names = selectedApprovers.value
        .map((o) => `${o.nickname}（${o.deptName || '—'}）`)
      answer.nextApproverIds = nextApproverIds.value.slice()
      answer.nextApproverNames = names.join('、')
    }
  }
  return answer
}

async function submitDecision() {
  if (submitting.value || !isPendingActive.value) return
  const err = validate()
  if (err) {
    submitError.value = err
    ElMessage.warning(err)
    return
  }
  submitError.value = ''
  await sendDecide('SUBMIT_REVIEW_DECISION', buildAnswerJson())
}

async function submitCancel() {
  if (submitting.value || !isPendingActive.value) return
  await sendDecide('CANCEL_REVIEW', null)
}

async function sendDecide(option, answerJson) {
  submitting.value = true
  activeOption.value = option
  try {
    const commandId = `cmd_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
    const resp = await decideHitlDecision(props.card.decisionId, {
      option,
      revision: props.card.revision,
      commandId,
      answerJson
    })
    emit('decided', resp)
  } catch (err) {
    const msg = err?.response?.data?.msg || err?.message || '提交失败，请重试'
    if (msg.includes('EXPIRED')) {
      remainSec.value = 0
      emit('expired', props.card.decisionId)
    }
    submitError.value = msg
    ElMessage.error(msg)
  } finally {
    submitting.value = false
    activeOption.value = ''
  }
}

// ── 留痕摘要 ──
const answer = computed(() => (props.card?.answerJson && typeof props.card.answerJson === 'object') ? props.card.answerJson : {})
const answeredSummary = computed(() => {
  const a = answer.value
  const label = { approve: '审批通过', partial: '部分通过', reject: '驳回' }[a.action] || a.action || '—'
  const extra = a.finishFlow ? '（直接办结定稿）' : (a.nextApproverNames ? `（下级：${a.nextApproverNames}）` : '')
  return `${label}${extra}｜意见：${a.overallOpinion || '—'}`
})

onMounted(() => {
  resetLocalState()
  startTimer()
})

onBeforeUnmount(stopTimer)
</script>
