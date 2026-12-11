<template>
  <div
    :id="`hitl-card-${card.decisionId}`"
    class="overflow-hidden border transition-all duration-200"
    :class="[inSidebar ? 'rounded-lg' : 'rounded-xl', cardWrapperClass]"
  >
    <!-- 1. 待处理态（极简二次确认：单层头 + 核心摘要 + 例外高亮 + 按需展开 + 按钮栏） -->
    <template v-if="isPendingActive">
      <!-- 单层合并头部：图标 + 确认提问 + 对象/单号 + 右侧控制簇（ⓘ / 倒计时 / 排队 / 暂退 / 终止） -->
      <div class="flex items-start justify-between gap-2.5 border-b border-gray-100 bg-white px-4 py-2.5">
        <div class="flex min-w-0 flex-1 items-start gap-2.5">
          <span
            class="mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-lg ring-1"
            :class="actionTheme.iconBox"
          >
            <el-icon :size="14">
              <component :is="actionTheme.icon" />
            </el-icon>
          </span>

          <div class="min-w-0 flex-1">
            <div class="flex flex-wrap items-center gap-1.5">
              <span class="text-[13px] font-semibold leading-5 text-gray-900">
                {{ confirmHeadline }}
              </span>

              <span
                v-if="fastTrack"
                class="inline-flex items-center rounded border px-1.5 py-0.5 text-[10px] font-medium leading-none"
                :class="actionTheme.badge"
              >
                签后即生效
              </span>

              <span
                v-if="isQueued"
                class="inline-flex items-center rounded border border-blue-200 bg-blue-50 px-1.5 py-0.5 font-mono text-[10px] font-medium leading-none text-blue-700"
              >
                队列 {{ card.queueIndex }}/{{ card.queueTotal }}
              </span>

              <button
                v-if="fromWorkbenchFallback"
                type="button"
                class="inline-flex items-center gap-0.5 rounded border border-blue-200 bg-blue-50/70 px-1.5 py-0.5 text-[10px] font-medium leading-none text-blue-600 transition-colors hover:bg-blue-100"
                @click="$emit('open-workbench', card)"
              >
                <span>回工作台对照 ↗</span>
              </button>
            </div>

            <!-- 第二行：对象名称 · 单号（单行合并，不另起技术噪声行） -->
            <div v-if="targetSubtitle" class="mt-0.5 truncate text-xs text-gray-500" :title="targetSubtitle">
              {{ targetSubtitle }}
            </div>
          </div>
        </div>

        <!-- 右侧控制簇：审计信息 Popover + 倒计时 + 队列翻页 + 暂退/收起 + 终止 -->
        <div class="flex shrink-0 items-center gap-1">
          <!-- 技术与审计详情收进 Popover，零占用主视图 -->
          <el-popover
            v-if="auditMetaRows.length"
            placement="bottom-end"
            :width="272"
            trigger="click"
          >
            <template #reference>
              <button
                type="button"
                title="查看技术参数与审计信息"
                class="flex h-6 w-6 items-center justify-center rounded-md text-gray-400 transition-colors hover:bg-gray-100 hover:text-gray-700"
              >
                <el-icon :size="13"><InfoFilled /></el-icon>
              </button>
            </template>
            <div class="space-y-1.5 text-xs">
              <div class="border-b border-gray-100 pb-1 font-medium text-gray-700">技术与审计标识</div>
              <div
                v-for="(m, mi) in auditMetaRows"
                :key="mi"
                class="flex items-start justify-between gap-2 text-[11px]"
              >
                <span class="shrink-0 text-gray-400">{{ m.label }}</span>
                <span class="min-w-0 break-all text-right font-mono text-gray-700">{{ m.value }}</span>
              </div>
            </div>
          </el-popover>

          <!-- 倒计时胶囊 -->
          <span
            class="inline-flex shrink-0 items-center gap-1 rounded-full border px-2 py-0.5 font-mono text-[11px] font-medium tabular-nums"
            :class="countdownBadgeClass"
            title="请在倒计时结束前完成确认"
          >
            <el-icon :size="11"><Clock /></el-icon>
            <span>{{ formattedCountdown }}</span>
          </span>

          <!-- 来自外层 Dock 的合并控制按钮 -->
          <template v-if="showDockControls">
            <div v-if="dockPendingCount > 1" class="ml-0.5 flex items-center gap-0.5 font-mono text-[11px] text-gray-500">
              <button
                type="button"
                class="rounded px-1 py-0.5 hover:bg-gray-100 disabled:opacity-40"
                :disabled="!canStepPrev || aborting"
                @click="$emit('step', -1)"
              >
                ‹
              </button>
              <span>{{ dockPendingIndex + 1 }}/{{ dockPendingCount }}</span>
              <button
                type="button"
                class="rounded px-1 py-0.5 hover:bg-gray-100 disabled:opacity-40"
                :disabled="!canStepNext || aborting"
                @click="$emit('step', 1)"
              >
                ›
              </button>
            </div>

            <button
              type="button"
              :title="placement === 'workbench' ? '暂退以查看上方原件' : '暂时收起以查看聊天记录'"
              class="flex h-6 items-center gap-0.5 rounded-md px-1.5 text-[11px] text-gray-500 transition-colors hover:bg-gray-100 hover:text-gray-800"
              @click="$emit('collapse')"
            >
              <el-icon :size="12"><ArrowDown /></el-icon>
              <span v-if="placement === 'workbench'">暂退</span>
            </button>

            <button
              type="button"
              title="终止/作废当前待办任务"
              class="flex h-6 w-6 items-center justify-center rounded-md text-gray-400 transition-colors hover:bg-red-50 hover:text-red-600 disabled:opacity-50"
              :disabled="aborting"
              @click="$emit('abort')"
            >
              <el-icon :size="12"><Close /></el-icon>
            </button>
          </template>
        </div>
      </div>

      <!-- 后台挂起提示条 -->
      <div
        v-if="card.parked"
        class="flex items-center gap-1.5 border-b border-blue-100 bg-blue-50/70 px-4 py-1.5 text-[11px] text-blue-700"
      >
        <el-icon :size="12" class="shrink-0 text-blue-500"><VideoPause /></el-icon>
        <span class="min-w-0 flex-1 truncate">
          已转入后台等待确认（有效至 {{ card.expiresAt || '30分钟内' }}）
        </span>
      </div>

      <!-- 核心精简确认体：仅保留 2~4 行关键决策摘要 + 异常亮灯（默认零内部滚动条） -->
      <div class="space-y-2 bg-white px-4 py-3 text-xs">
        <!-- 0. 未预审 / 预审中人工直审提醒（场景 2 / 6B） -->
        <div
          v-if="precheckPendingNotice"
          class="flex items-start gap-2 rounded-lg border border-amber-200/80 bg-amber-50/70 px-2.5 py-1.5 text-[11px] leading-relaxed text-amber-800"
        >
          <span class="shrink-0 font-semibold">⚠</span>
          <span class="min-w-0 flex-1 break-words">{{ precheckPendingNotice }}</span>
        </div>

        <!-- 1. 精简关键摘要行 -->
        <div v-if="summaryRows.length" class="space-y-1.5">
          <div
            v-for="row in summaryRows"
            :key="row.key"
            class="flex items-start gap-2.5 leading-5"
          >
            <span class="w-10 shrink-0 text-[11px] text-gray-400">{{ row.label }}</span>
            <div class="flex min-w-0 flex-1 flex-wrap items-center justify-between gap-x-2 gap-y-0.5">
              <span
                class="min-w-0 break-words text-gray-800"
                :class="[row.clamp ? 'line-clamp-2' : '', row.strong ? 'font-medium' : '']"
              >
                <template v-if="row.key === 'scope' && row.rejectCount > 0">
                  通过 <b class="font-semibold text-emerald-700">{{ row.passCount }}</b> 项
                  <span class="mx-1 text-gray-300">·</span>
                  退回 <b class="font-semibold text-red-600">{{ row.rejectCount }}</b> 项
                </template>
                <template v-else>{{ row.value }}</template>
              </span>

              <button
                v-if="row.hasDetails"
                type="button"
                class="shrink-0 text-[11px] font-medium text-blue-600 hover:text-blue-700 hover:underline"
                @click="detailExpanded = !detailExpanded"
              >
                {{ detailExpanded ? '收起明细 ▴' : '查看明细 ▸' }}
              </button>
            </div>
          </div>
        </div>

        <!-- 2. 退回例外条（仅部分通过含退回项时亮出，直接点名异常条目，不抄通过项） -->
        <div
          v-if="rejectedBrief.items.length"
          class="flex items-start gap-2 rounded-lg border border-red-200/70 bg-red-50/50 px-2.5 py-1.5 text-[11px] leading-relaxed text-red-800"
        >
          <span class="mt-0.5 shrink-0 font-semibold text-red-600">✕ 退回</span>
          <span class="min-w-0 flex-1 break-words">
            {{ rejectedBrief.text }}
          </span>
          <button
            v-if="sortedDetailRows.length"
            type="button"
            class="shrink-0 font-medium text-red-700 hover:underline"
            @click="detailExpanded = !detailExpanded"
          >
            {{ detailExpanded ? '收起' : '原因 ▸' }}
          </button>
        </div>

        <!-- 3. 黄灯合规单行提醒（不平铺子卡，点击才展开完整警示） -->
        <div
          v-if="fastTrack && yellowWarnBrief.count > 0"
          class="rounded-lg border border-amber-200/80 bg-amber-50/60 px-2.5 py-1.5 text-[11px] text-amber-900"
        >
          <div class="flex items-start gap-2 leading-relaxed">
            <span class="shrink-0 font-semibold text-amber-700">⚠ 留意</span>
            <span class="min-w-0 flex-1 break-words">{{ yellowWarnBrief.text }}</span>
            <button
              type="button"
              class="shrink-0 font-medium text-amber-700 hover:underline"
              @click="warnExpanded = !warnExpanded"
            >
              {{ warnExpanded ? '收起' : `详情(${yellowWarnBrief.count}) ▸` }}
            </button>
          </div>

          <div
            v-if="warnExpanded"
            class="thin-scroll mt-1.5 max-h-32 space-y-1 overflow-y-auto border-t border-amber-200/60 pt-1.5"
          >
            <div
              v-for="(w, wi) in yellowWarnItems"
              :key="wi"
              class="flex items-start gap-1.5 text-[11px] text-amber-900"
            >
              <span v-if="w.rowNo" class="shrink-0 rounded bg-amber-100 px-1 font-mono text-[10px] font-semibold text-amber-800">#{{ w.rowNo }}</span>
              <span class="min-w-0 flex-1 break-words">
                <b v-if="w.category" class="font-medium">{{ w.category }}</b>
                <span v-if="w.category && w.reason" class="mx-1 text-amber-400">·</span>
                <span>{{ w.reason }}</span>
              </span>
            </div>
          </div>
        </div>

        <!-- 4. 按需展开：完整逐条明细（退回项置顶，默认折叠） -->
        <div
          v-if="detailExpanded && sortedDetailRows.length"
          class="overflow-hidden rounded-lg border border-gray-200/80 bg-gray-50/50"
        >
          <div class="flex items-center justify-between border-b border-gray-100 bg-gray-50 px-2.5 py-1.5 text-[11px] text-gray-500">
            <span class="font-medium text-gray-700">逐条判定明细（异常优先）</span>
            <span>共 {{ sortedDetailRows.length }} 项{{ extraHiddenRowNote ? ` · ${extraHiddenRowNote}` : '' }}</span>
          </div>
          <div class="thin-scroll max-h-44 divide-y divide-gray-100 overflow-y-auto bg-white">
            <div
              v-for="(item, idx) in sortedDetailRows"
              :key="idx"
              class="px-2.5 py-1.5 text-[11px] leading-relaxed"
            >
              <template v-if="item.isSummary">
                <div class="flex items-center justify-between gap-2 text-gray-400">
                  <span>{{ item.label }}</span>
                  <span>{{ item.opinion }}</span>
                </div>
              </template>
              <template v-else>
                <div class="flex items-start gap-1.5">
                  <span
                    class="mt-0.5 inline-flex shrink-0 items-center rounded px-1 py-0.5 font-mono text-[10px] font-semibold leading-none"
                    :class="rowBadgeClass(item.badgeType)"
                  >
                    {{ rowBadgeText(item) }}
                  </span>
                  <div class="min-w-0 flex-1 break-words">
                    <span class="font-medium text-gray-800">{{ item.category || item.label }}</span>
                    <span v-if="item.opinion" class="text-gray-500">：{{ item.opinion }}</span>
                  </div>
                </div>
              </template>
            </div>
          </div>
        </div>

        <!-- 5. 后续串行排队预览（仅多工具排队时简洁显示） -->
        <div
          v-if="card.queuePreview && card.queuePreview.length"
          class="rounded-lg border border-gray-200/70 bg-gray-50/60 px-2.5 py-1.5 text-[11px] text-gray-500"
        >
          后续还有 {{ card.queuePreview.length }} 项待确认：{{ card.queuePreview.map((x) => stripToolParen(x.label || x.toolName)).join('、') }}
        </div>

        <!-- 6. 拒绝理由内联输入面板 -->
        <div v-if="rejectMode" class="rounded-lg border border-red-200/80 bg-red-50/40 p-2.5">
          <div class="mb-1.5 flex items-center gap-1.5 text-[11px] font-medium text-red-700">
            <el-icon :size="12"><InfoFilled /></el-icon>
            <span>请填写拒绝理由，{{ fastTrack ? '工作台草稿将保留可继续调整' : 'AI 将据此调整方案' }}</span>
          </div>
          <el-input
            v-model="rejectReason"
            type="textarea"
            :rows="2"
            placeholder="例如：附件还没核对完，先不提交"
            maxlength="300"
            show-word-limit
          />
          <div class="mt-2 flex justify-end gap-2">
            <el-button size="small" :disabled="submitting" @click="rejectMode = false">取消</el-button>
            <el-button
              size="small"
              type="danger"
              :loading="submitting && activeOption === 'REJECTED'"
              @click="submitDecision('REJECTED')"
            >
              确认拒绝
            </el-button>
          </div>
        </div>
      </div>

      <!-- 底部操作栏：极简克制，一眼完成确认 -->
      <div class="flex flex-wrap items-center justify-between gap-2 border-t border-gray-100 bg-gray-50/80 px-4 py-2">
        <div class="flex items-center gap-2">
          <button
            v-if="!rejectMode"
            type="button"
            class="inline-flex h-7 items-center gap-1 rounded-lg border border-gray-200 bg-white px-2.5 text-xs font-medium text-gray-600 transition-colors hover:border-red-200 hover:bg-red-50 hover:text-red-600 disabled:cursor-not-allowed disabled:opacity-50"
            :disabled="submitting"
            @click="rejectMode = true"
          >
            <el-icon :size="12"><Close /></el-icon>
            <span>{{ isQueued ? '拒绝当前项' : '拒绝' }}</span>
          </button>

          <el-button
            v-if="isQueued && !rejectMode"
            size="small"
            link
            type="danger"
            :loading="submitting && activeOption === 'REJECT_ALL'"
            :disabled="submitting"
            @click="submitDecision('REJECT_ALL')"
          >
            全部拒绝
          </el-button>
        </div>

        <div class="flex flex-wrap items-center gap-2">
          <el-tooltip
            v-if="card.allowSessionGrant"
            :content="card.scopeDesc || '本会话内同类操作自动放行'"
            placement="top"
          >
            <el-button
              size="small"
              :loading="submitting && activeOption === 'ALLOW_SESSION'"
              :disabled="submitting"
              @click="submitDecision('ALLOW_SESSION')"
            >
              本会话同类放行
            </el-button>
          </el-tooltip>

          <el-button
            size="small"
            :type="actionTheme.primaryBtnType"
            :loading="submitting && activeOption === 'ALLOW_ONCE'"
            :disabled="submitting"
            @click="submitDecision('ALLOW_ONCE')"
          >
            <el-icon v-if="!(submitting && activeOption === 'ALLOW_ONCE')" class="mr-1"><Check /></el-icon>
            <span>{{ primaryButtonLabel }}</span>
          </el-button>
        </div>
      </div>
    </template>

    <!-- 2. 已消费/已批准留痕态 -->
    <div
      v-else-if="isApprovedOrConsumed"
      class="flex flex-wrap items-center justify-between gap-2 text-xs text-emerald-800"
      :class="inSidebar ? 'px-2.5 py-2 leading-relaxed' : 'px-3.5 py-2.5'"
    >
      <div class="flex min-w-0 flex-1 items-start gap-2">
        <el-icon :size="15" class="mt-0.5 shrink-0 text-emerald-600"><CircleCheckFilled /></el-icon>
        <span class="min-w-0 flex-1 break-words">
          <strong>{{ card.answeredByName || '当前用户' }}</strong>
          于 {{ card.answeredAt || card.createdAt }} 批准「{{ cleanActionTitle }}」
          <span class="text-emerald-700/80">（{{ card.decisionOption === 'ALLOW_SESSION' ? '本会话同类放行' : '仅本次' }}）</span>
        </span>
      </div>
      <span v-if="card.status === 'CONSUMED'" class="shrink-0 rounded-md bg-emerald-100 px-1.5 py-0.5 text-[11px] font-medium text-emerald-700">
        已执行
      </span>
    </div>

    <!-- 3. 自动放行提示条（带一键撤销授权按钮） -->
    <div
      v-else-if="card.status === 'AUTO_APPROVED_BY_GRANT'"
      class="flex flex-wrap items-center justify-between gap-2 text-xs text-blue-800"
      :class="inSidebar ? 'px-2.5 py-2 leading-relaxed' : 'px-3.5 py-2.5'"
    >
      <div class="flex min-w-0 flex-1 items-start gap-2">
        <el-icon :size="15" class="mt-0.5 shrink-0 text-blue-600"><CircleCheckFilled /></el-icon>
        <span class="min-w-0 flex-1 break-words">
          已依据您授予的会话权限自动放行「{{ card.actionSummary || cleanActionTitle }}」
        </span>
      </div>
      <button
        v-if="card.grantId && !grantRevoked"
        type="button"
        class="shrink-0 rounded-md border border-blue-200 bg-white px-2 py-0.5 text-[11px] font-medium text-blue-700 transition-colors hover:bg-blue-50"
        @click="onRevokeGrant"
      >
        撤销本会话授权
      </button>
      <span v-else-if="grantRevoked" class="shrink-0 text-[11px] text-gray-400">已撤销同类授权</span>
    </div>

    <!-- 4. 已拒绝留痕态 -->
    <div
      v-else-if="card.status === 'REJECTED'"
      class="flex items-start gap-2 text-xs text-red-800"
      :class="inSidebar ? 'px-2.5 py-2 leading-relaxed' : 'px-3.5 py-2.5'"
    >
      <el-icon :size="15" class="mt-0.5 shrink-0 text-red-500"><CircleCloseFilled /></el-icon>
      <span class="min-w-0 flex-1 break-words">
        <strong>{{ card.answeredByName || '当前用户' }}</strong>
        于 {{ card.answeredAt || card.createdAt }} 拒绝「{{ cleanActionTitle }}」
        <template v-if="card.userWords">｜理由：{{ card.userWords }}</template>
      </span>
    </div>

    <!-- 5. 过期失效态 -->
    <div
      v-else-if="isExpired"
      class="flex items-start gap-2 text-xs text-gray-500"
      :class="inSidebar ? 'px-2.5 py-2 leading-relaxed' : 'px-3.5 py-2.5'"
    >
      <el-icon :size="15" class="mt-0.5 shrink-0 text-gray-400"><Clock /></el-icon>
      <span class="min-w-0 flex-1 break-words">
        该审批单（{{ cleanActionTitle }}）已于 {{ card.expiresAt || '超时' }} 过期失效，如需继续请重新发起
      </span>
    </div>

    <!-- 6. 已被新消息取代态（TakeOver） -->
    <div
      v-else-if="card.status === 'SUPERSEDED'"
      class="flex items-start gap-2 text-xs text-gray-500"
      :class="inSidebar ? 'px-2.5 py-2 leading-relaxed' : 'px-3.5 py-2.5'"
    >
      <el-icon :size="15" class="mt-0.5 shrink-0 text-gray-400"><RemoveFilled /></el-icon>
      <span class="min-w-0 flex-1 break-words">「{{ cleanActionTitle }}」已被新对话取代（未执行）</span>
    </div>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  ArrowDown,
  Check,
  CircleCheckFilled,
  CircleCloseFilled,
  Clock,
  Close,
  DocumentChecked,
  InfoFilled,
  RemoveFilled,
  VideoPause
} from '@element-plus/icons-vue'
import { decideHitlDecision, revokeHitlGrant } from '@/api/hitl'

const props = defineProps({
  card: { type: Object, required: true },
  highlighted: { type: Boolean, default: false },
  inSidebar: { type: Boolean, default: false },
  /** 与 HitlActionDock 合并单层头时由 Dock 注入的控制态 */
  showDockControls: { type: Boolean, default: false },
  placement: { type: String, default: 'chat' },
  dockPendingIndex: { type: Number, default: 0 },
  dockPendingCount: { type: Number, default: 1 },
  canStepPrev: { type: Boolean, default: false },
  canStepNext: { type: Boolean, default: false },
  aborting: { type: Boolean, default: false },
  fromWorkbenchFallback: { type: Boolean, default: false },
  /** 后台预审尚未完成时的轻提醒（右栏终签卡展示） */
  precheckPendingNotice: { type: String, default: '' }
})

const emit = defineEmits(['decided', 'expired', 'revoked', 'step', 'collapse', 'abort', 'open-workbench'])

const rejectMode = ref(false)
const rejectReason = ref('')
const submitting = ref(false)
const activeOption = ref('')
const grantRevoked = ref(false)
const detailExpanded = ref(false)
const warnExpanded = ref(false)
const remaining = ref(Number(props.card.remainingSeconds || 0))
let timer = null

watch(
  () => props.card.remainingSeconds,
  (val) => {
    remaining.value = Number(val || 0)
  }
)

watch(
  () => props.card.decisionId,
  () => {
    detailExpanded.value = false
    warnExpanded.value = false
    rejectMode.value = false
    rejectReason.value = ''
  }
)

const isExpired = computed(
  () => props.card.status === 'EXPIRED' || (props.card.status === 'PENDING' && remaining.value <= 0)
)
const isPendingActive = computed(() => props.card.status === 'PENDING' && remaining.value > 0)
const isApprovedOrConsumed = computed(
  () => props.card.status === 'APPROVED' || props.card.status === 'CONSUMED'
)
const isQueued = computed(() => Number(props.card.queueTotal || 0) > 1)

/** 快轨 L3 终签卡（prepare-submit 直出；签后后端同步执行主平台写） */
const fastTrack = computed(() => Boolean(props.card?.rawPayload?.fastTrack))

/** 涉密/印章降级/解析降级条目清单 */
const yellowWarnItems = computed(() => {
  const list = props.card?.rawPayload?.yellowWarnItems
  return Array.isArray(list) ? list : []
})

/** 剥离动作文案末尾的英文函数名括号，例如 "审核通过 (approveTask)" -> "审核通过" */
function stripToolParen(text) {
  return String(text || '')
    .replace(/\s*[（(][A-Za-z0-9_.-]+[）)]\s*$/, '')
    .trim()
}

const cleanActionTitle = computed(() => {
  const raw = props.card.actionLabel || props.card.toolName || '授权确认'
  return stripToolParen(raw) || raw
})

/** 拆分影响对象中的主体名称与末尾单号/批次编码 */
const targetInfo = computed(() => {
  const raw = String(props.card.targetSummary || props.card.actionSummary || '').trim()
  if (!raw) return { title: '', code: '' }
  const match = raw.match(/^(.+?)\s*[（(]([A-Za-z0-9][A-Za-z0-9_-]{5,})[）)]\s*$/)
  if (match) {
    return { title: match[1].trim(), code: match[2].trim() }
  }
  return { title: raw, code: '' }
})

/** 合并为「对象名 · 单号」一行副标题 */
const targetSubtitle = computed(() => {
  const parts = [targetInfo.value.title, targetInfo.value.code].filter(Boolean)
  return parts.join(' · ')
})

/** 识别核心业务语义（approve / partial / reject / submit / resubmit / default） */
const bizKind = computed(() => {
  const tool = String(props.card.toolName || '').trim()
  if (tool === 'submitLedgerForReview') return 'submit'
  if (tool === 'resubmitLedger') return 'resubmit'
  const rawAction = String(props.card?.rawPayload?.action || '').toLowerCase()
  if (rawAction === 'reject' || tool === 'rejectTask') return 'reject'
  if (rawAction === 'partial' || tool === 'partialApproveLedger') return 'partial'
  if (rawAction === 'approve' || tool === 'approveTask') return 'approve'
  const merged = `${tool} ${cleanActionTitle.value}`.toLowerCase()
  if (/reject|delete|remove|cancel|驳回|删除|作废|撤回/.test(merged)) return 'reject'
  if (/partial|部分通过/.test(merged)) return 'partial'
  if (/approve|审核通过|通过/.test(merged)) return 'approve'
  return 'default'
})

const actionTheme = computed(() => {
  if (bizKind.value === 'reject') {
    return {
      icon: CircleCloseFilled,
      iconBox: 'bg-red-50 text-red-600 ring-red-200/70',
      badge: 'border-red-200/80 bg-red-50 text-red-700',
      primaryBtnType: 'danger'
    }
  }
  if (bizKind.value === 'partial') {
    return {
      icon: DocumentChecked,
      iconBox: 'bg-amber-50 text-amber-600 ring-amber-200/70',
      badge: 'border-amber-200/80 bg-amber-50 text-amber-700',
      primaryBtnType: 'primary'
    }
  }
  if (bizKind.value === 'approve') {
    return {
      icon: DocumentChecked,
      iconBox: 'bg-emerald-50 text-emerald-600 ring-emerald-200/70',
      badge: 'border-blue-200/80 bg-blue-50 text-blue-700',
      primaryBtnType: 'primary'
    }
  }
  return {
    icon: DocumentChecked,
    iconBox: 'bg-blue-50 text-blue-600 ring-blue-200/70',
    badge: 'border-blue-200/80 bg-blue-50 text-blue-700',
    primaryBtnType: 'primary'
  }
})

/** 极简二次确认问句标题 */
const confirmHeadline = computed(() => {
  if (bizKind.value === 'approve') return '确认「审核通过」并提交？'
  if (bizKind.value === 'partial') return '确认「部分通过」并退回补正？'
  if (bizKind.value === 'reject') return '确认「审核驳回」？'
  if (bizKind.value === 'submit') return '确认「提交台账审核」？'
  if (bizKind.value === 'resubmit') return '确认「重新提交审核」？'
  return `确认执行「${cleanActionTitle.value}」？`
})

const primaryButtonLabel = computed(() => {
  if (isQueued.value) return '批准当前项'
  if (bizKind.value === 'reject') return '确认驳回'
  if (bizKind.value === 'partial') return '确认提交部分通过'
  if (bizKind.value === 'approve') return '确认通过并提交'
  if (bizKind.value === 'submit' || bizKind.value === 'resubmit') return '确认提交审核'
  return '确认允许'
})

const countdownBadgeClass = computed(() => {
  if (remaining.value <= 30) return 'border-red-200 bg-red-50 text-red-600'
  if (remaining.value <= 120) return 'border-amber-200 bg-amber-50 text-amber-700'
  return 'border-gray-200 bg-gray-50 text-gray-500'
})

const cardWrapperClass = computed(() => {
  if (props.highlighted) return 'border-blue-500 bg-white shadow-lg ring-2 ring-blue-200'
  if (isPendingActive.value) return 'border-gray-200 bg-white shadow-sm'
  if (isApprovedOrConsumed.value) return 'border-emerald-200/80 bg-emerald-50/50'
  if (props.card.status === 'AUTO_APPROVED_BY_GRANT') return 'border-blue-200/80 bg-blue-50/50'
  if (props.card.status === 'REJECTED') return 'border-red-200/80 bg-red-50/50'
  return 'border-gray-200 bg-gray-50/80 text-gray-500'
})

const formattedCountdown = computed(() => {
  const sec = Math.max(0, remaining.value)
  const m = String(Math.floor(sec / 60)).padStart(2, '0')
  const s = String(sec % 60).padStart(2, '0')
  return `${m}:${s}`
})

function isTechnicalMetaLabel(label) {
  return /ID$/i.test(label) || /^(任务ID|审批人ID|用户ID|节点ID|台账ID|台账单号)$/i.test(label)
}

function formatKeyParamValue(kp) {
  const raw = String(kp?.value ?? '').trim()
  if (!raw) return '—'
  const cleaned = raw.replace(/\(\d{15,}\)/g, '').trim()
  return cleaned || raw
}

/** 解析后端 keyParams，提炼出“核心地图 + 明细列表 + 审计元信息” */
const parsedCard = computed(() => {
  const list = Array.isArray(props.card.keyParams) ? props.card.keyParams : []
  const fields = {}
  const rowItems = []
  const metaRows = []
  const fallbackOthers = []
  let extraRowText = ''

  for (const kp of list) {
    const label = String(kp?.label || '').trim()
    if (!label) continue
    const val = formatKeyParamValue(kp)

    const rowMatch = label.match(/^(PM意见|通过|退回)·第(\d+)行\s*(.*)$/)
    if (rowMatch) {
      const prefix = rowMatch[1]
      rowItems.push({
        isSummary: false,
        badgeType: prefix === '退回' ? 'reject' : prefix === '通过' ? 'pass' : 'pm',
        rowNo: Number(rowMatch[2]),
        category: rowMatch[3].trim(),
        label,
        opinion: val
      })
      continue
    }
    if (label === 'PM意见（其余）' || label === '其余行') {
      extraRowText = val
      rowItems.push({ isSummary: true, label, opinion: val })
      continue
    }
    if (isTechnicalMetaLabel(label)) {
      metaRows.push({ label, value: val })
      continue
    }
    fields[label] = val
    if (!['审核动作', '判定统计', '总体意见', '驳回意见', '影响', '退回到', '下级审批人', '审核人', '本轮提交', '提交说明', '修改处数'].includes(label)) {
      fallbackOthers.push({ label, value: val })
    }
  }

  return { fields, rowItems, metaRows, extraRowText, fallbackOthers }
})

/** 右上角 ⓘ 弹窗里的审计字段（彻底移出主卡片视觉区） */
const auditMetaRows = computed(() => {
  const out = [...parsedCard.value.metaRows]
  if (props.card.toolName) {
    out.push({ label: '调用标识', value: props.card.toolName })
  }
  if (props.card.agentCode && props.card.agentCode !== 'single' && props.card.agentCode !== 'router') {
    out.push({ label: '发起专员', value: props.card.agentCode })
  }
  if (props.card.createdAt) {
    out.push({ label: '发起时间', value: props.card.createdAt })
  }
  return out
})

/** 明细按「退回置顶 -> 其他」重排（解决退回条目被默认文案掩埋的问题） */
const sortedDetailRows = computed(() => {
  const items = parsedCard.value.rowItems
  const rejects = items.filter((r) => !r.isSummary && r.badgeType === 'reject')
  const normals = items.filter((r) => !r.isSummary && r.badgeType !== 'reject')
  const summaries = items.filter((r) => r.isSummary)
  return [...rejects, ...normals, ...summaries]
})

const extraHiddenRowNote = computed(() => parsedCard.value.extraRowText || '')

/** 退回条目单行速览（只露前 3 项，防长列表撑爆） */
const rejectedBrief = computed(() => {
  const rejects = sortedDetailRows.value.filter((r) => !r.isSummary && r.badgeType === 'reject')
  if (!rejects.length) return { items: [], text: '' }
  const top = rejects.slice(0, 3).map((r) => `#${r.rowNo} ${r.category || r.label}`.trim())
  const suffix = rejects.length > 3 ? ` 等 ${rejects.length} 项` : ''
  return { items: rejects, text: top.join('、') + suffix }
})

/** 黄灯合规单行速览 */
const yellowWarnBrief = computed(() => {
  const list = yellowWarnItems.value
  if (!list.length) return { count: 0, text: '' }
  const top = list.slice(0, 2).map((w) => {
    const prefix = w.rowNo ? `#${w.rowNo} ` : ''
    const cat = w.category ? `${w.category}` : ''
    const shortReason = String(w.reason || '').replace(/（.*?）/g, '').trim()
    return `${prefix}${cat}${cat && shortReason ? `（${shortReason}）` : shortReason}`
  })
  const suffix = list.length > 2 ? ` 等 ${list.length} 项` : ''
  return { count: list.length, text: top.join('、') + suffix }
})

/** 从冗长影响描述中提炼 1 句清晰去向 */
function extractShortDestination(fields) {
  if (fields['退回到']) return `退回至 ${fields['退回到']}`
  if (fields['下级审批人']) return `推进至 部门会签（${fields['下级审批人']}）`
  if (fields['审核人']) return fields['审核人']
  const impact = fields['影响'] || ''
  if (!impact) return ''
  // 部分通过前缀已由「结果」行表达，去掉前面重复的计数句
  const stripped = impact
    .replace(/^通过\s*\d+\s*条、退回\s*\d+\s*条[；;，,]?\s*/, '')
    .trim()
  return stripped || impact
}

/** 极简 2~4 行核心确认摘要 */
const summaryRows = computed(() => {
  const { fields, rowItems, extraRowText, fallbackOthers } = parsedCard.value
  const rows = []

  // 1. 范围 / 结果行
  if (fields['判定统计']) {
    const m = fields['判定统计'].match(/通过\s*(\d+)\s*条.*?退回\s*(\d+)\s*条/)
    if (m) {
      rows.push({
        key: 'scope',
        label: '结果',
        passCount: Number(m[1]),
        rejectCount: Number(m[2]),
        value: fields['判定统计'],
        hasDetails: sortedDetailRows.value.length > 0
      })
    } else {
      rows.push({
        key: 'scope',
        label: '结果',
        value: fields['判定统计'],
        hasDetails: sortedDetailRows.value.length > 0
      })
    }
  } else if (rowItems.length > 0) {
    const realCount = rowItems.filter((r) => !r.isSummary).length
    const extraMatch = extraRowText.match(/另有\s*(\d+)\s*行/)
    const total = realCount + (extraMatch ? Number(extraMatch[1]) : 0)
    rows.push({
      key: 'scope',
      label: '范围',
      value: `共 ${total} 个文件类别（全部通过）`,
      hasDetails: sortedDetailRows.value.length > 0
    })
  } else if (fields['本轮提交']) {
    rows.push({ key: 'scope', label: '范围', value: fields['本轮提交'] })
  } else if (fields['修改处数']) {
    rows.push({ key: 'scope', label: '范围', value: `修改 ${fields['修改处数']} 后重新提交` })
  }

  // 2. 去向 / 审核人行
  const dest = extractShortDestination(fields)
  if (dest) {
    rows.push({
      key: 'dest',
      label: fields['审核人'] ? '审核' : '去向',
      value: dest,
      strong: bizKind.value === 'reject'
    })
  }

  // 3. 意见 / 说明行（自动过滤“通过。”/“部分通过。”等空洞默认套话）
  const rawOpinion = fields['驳回意见'] || fields['总体意见'] || fields['提交说明'] || ''
  const isDefaultBoilerplate =
    (bizKind.value === 'approve' && /^通过[。.]?$/.test(rawOpinion))
    || (bizKind.value === 'partial' && /^部分通过[。.]?$/.test(rawOpinion))
  if (rawOpinion && !isDefaultBoilerplate) {
    rows.push({
      key: 'opinion',
      label: fields['提交说明'] ? '说明' : '意见',
      value: rawOpinion,
      clamp: true
    })
  }

  // 4. 通用工具兜底字段（非以上标准 5 类工具）
  for (const extra of fallbackOthers.slice(0, 4)) {
    rows.push({ key: `extra-${extra.label}`, label: extra.label, value: extra.value })
  }

  return rows
})

function rowBadgeClass(type) {
  if (type === 'reject') return 'bg-red-50 text-red-600 ring-1 ring-red-200/80'
  if (type === 'pass') return 'bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200/80'
  return 'bg-gray-100 text-gray-600'
}

function rowBadgeText(item) {
  if (item.badgeType === 'reject') return `退回 #${item.rowNo}`
  if (item.badgeType === 'pass') return `通过 #${item.rowNo}`
  return `#${item.rowNo}`
}

function startCountdown() {
  stopCountdown()
  if (props.card.status !== 'PENDING') return
  timer = setInterval(() => {
    if (remaining.value > 0) {
      remaining.value -= 1
      if (remaining.value === 0) {
        stopCountdown()
        emit('expired', props.card.decisionId)
      }
    } else {
      stopCountdown()
    }
  }, 1000)
}

function stopCountdown() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
}

onMounted(startCountdown)
onBeforeUnmount(stopCountdown)
watch(() => props.card.status, startCountdown)

function generateCommandId() {
  if (typeof crypto !== 'undefined' && crypto.randomUUID) {
    return `cmd_${crypto.randomUUID().replace(/-/g, '').slice(0, 16)}`
  }
  return `cmd_${Date.now()}_${Math.random().toString(36).slice(2, 10)}`
}

async function submitDecision(option) {
  if (submitting.value) return
  if (option === 'REJECTED' && !rejectReason.value.trim()) {
    ElMessage.warning('请填写拒绝理由')
    return
  }
  submitting.value = true
  activeOption.value = option
  try {
    const resp = await decideHitlDecision(props.card.decisionId, {
      option,
      revision: props.card.revision,
      commandId: generateCommandId(),
      userWords: option === 'REJECTED'
        ? rejectReason.value.trim()
        : option === 'REJECT_ALL'
          ? (rejectReason.value.trim() || '用户选择全部拒绝')
          : null
    })
    rejectMode.value = false
    emit('decided', resp)
  } catch (err) {
    const msg = err?.message || '操作失败'
    if (msg.includes('EXPIRED')) {
      remaining.value = 0
      emit('expired', props.card.decisionId)
    }
  } finally {
    submitting.value = false
    activeOption.value = ''
  }
}

async function onRevokeGrant() {
  try {
    await revokeHitlGrant(props.card.grantId)
    grantRevoked.value = true
    ElMessage.success('已撤销本会话同类授权，后续操作将重新弹窗确认')
    emit('revoked', props.card.grantId)
  } catch {
    /* 拦截器已提示 */
  }
}
</script>
