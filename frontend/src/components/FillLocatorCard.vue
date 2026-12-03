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
      <!-- 紧凑顶栏：模式切换 + 步骤徽标 + 可点击面包屑 -->
      <div class="border-b border-gray-100 px-3.5 py-2.5 space-y-2">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div class="flex items-center gap-1.5">
            <button
              type="button"
              class="rounded-lg border px-2.5 py-1 text-xs font-medium transition-colors focus:outline-none"
              :disabled="isBusy"
              :class="activeTab === 'new'
                ? 'border-blue-100 bg-blue-50 text-blue-600'
                : 'border-transparent text-gray-500 hover:bg-gray-100 hover:text-gray-700'"
              @click="switchTab('new')"
            >
              新建填报
            </button>
            <button
              type="button"
              class="rounded-lg border px-2.5 py-1 text-xs font-medium transition-colors focus:outline-none"
              :disabled="isBusy"
              :class="activeTab === 'draft'
                ? 'border-blue-100 bg-blue-50 text-blue-600'
                : 'border-transparent text-gray-500 hover:bg-gray-100 hover:text-gray-700'"
              @click="switchTab('draft')"
            >
              继续草稿 ({{ drafts.length }})
            </button>
            <span v-if="hintMessage" class="truncate text-xs text-amber-600" :title="hintMessage">
              · {{ hintMessage }}
            </span>
          </div>

          <span
            v-if="activeTab === 'new'"
            class="shrink-0 whitespace-nowrap rounded-full bg-blue-50 px-2.5 py-0.5 text-xs font-medium text-blue-600"
          >
            步骤 {{ currentStepNum }} / 3
          </span>
          <span
            v-else
            class="shrink-0 whitespace-nowrap rounded-full bg-gray-100 px-2.5 py-0.5 text-xs font-medium text-gray-600"
          >
            草稿恢复
          </span>
        </div>

        <!-- 可点击回退的面包屑路径（仅新建填报显示） -->
        <div
          v-if="activeTab === 'new'"
          class="flex flex-wrap items-center gap-1.5 rounded-lg bg-gray-50 px-2.5 py-1.5 text-xs"
        >
          <!-- 第 1 步节点 -->
          <button
            v-if="currentStepNum > 1 && selectedProject"
            type="button"
            :disabled="isBusy"
            class="inline-flex max-w-[240px] items-center gap-1 rounded px-1.5 py-0.5 font-medium text-gray-700 transition-colors hover:bg-white hover:text-blue-600 focus:outline-none"
            :title="`点击重选项目：${selectedProject.projectName}`"
            @click="jumpToStep(1)"
          >
            <el-icon :size="12" class="shrink-0 text-emerald-600"><CircleCheckFilled /></el-icon>
            <span class="truncate">{{ selectedProject.projectName }}</span>
            <span class="shrink-0 text-[11px] text-blue-600">(重选)</span>
          </button>
          <span
            v-else
            class="inline-flex items-center gap-1 rounded-md bg-blue-50 px-2 py-0.5 font-medium text-blue-600"
          >
            <span>① 选择项目</span>
          </span>

          <span class="text-gray-300">›</span>

          <!-- 第 2 步节点 -->
          <button
            v-if="currentStepNum > 2 && selectedPhase"
            type="button"
            :disabled="isBusy"
            class="inline-flex max-w-[180px] items-center gap-1 rounded px-1.5 py-0.5 font-medium text-gray-700 transition-colors hover:bg-white hover:text-blue-600 focus:outline-none"
            :title="`点击重选一级阶段：${selectedPhase.phaseName}`"
            @click="jumpToStep(2)"
          >
            <el-icon :size="12" class="shrink-0 text-emerald-600"><CircleCheckFilled /></el-icon>
            <span class="truncate">{{ selectedPhase.phaseName }}</span>
            <span class="shrink-0 text-[11px] text-blue-600">(重选)</span>
          </button>
          <span
            v-else
            class="inline-flex items-center gap-1 rounded-md px-2 py-0.5"
            :class="currentStepNum === 2 ? 'bg-blue-50 font-medium text-blue-600' : 'text-gray-400'"
          >
            <span>② 一级阶段</span>
          </span>

          <span class="text-gray-300">›</span>

          <!-- 第 3 步节点 -->
          <span
            class="inline-flex items-center gap-1 rounded-md px-2 py-0.5"
            :class="currentStepNum === 3 ? 'bg-blue-50 font-medium text-blue-600' : 'text-gray-400'"
          >
            <span>③ 二级子阶段</span>
          </span>
        </div>
      </div>

      <!-- 主体区 -->
      <div class="p-3.5 space-y-2.5">
        <!-- 错误提示条（单通道报错） -->
        <div
          v-if="locatorState === 'ERROR' && errorMsg"
          class="flex items-center justify-between gap-2 rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-xs text-red-700"
        >
          <span class="min-w-0 flex-1 break-words">{{ errorMsg }}</span>
        </div>

        <!-- 草稿列表视图（2列卡片，点击即恢复） -->
        <div v-if="activeTab === 'draft'" v-loading="locatorState === 'LOADING_INIT'">
          <el-empty v-if="!drafts.length && locatorState !== 'LOADING_INIT'" :image-size="70">
            <template #description>
              <span class="text-xs text-gray-500">暂无未提交的填报草稿，可切换至「新建填报」</span>
            </template>
          </el-empty>
          <div
            v-else
            class="thin-scroll grid max-h-80 gap-2.5 overflow-y-auto pr-0.5"
            :class="inSidebar ? 'grid-cols-1' : 'grid-cols-1 sm:grid-cols-2'"
          >
            <button
              v-for="d in drafts"
              :key="d.ledgerId"
              type="button"
              :disabled="isBusy"
              class="group flex flex-col justify-between gap-2 rounded-lg border p-3 text-left transition-all focus:outline-none disabled:cursor-not-allowed disabled:opacity-70"
              :class="tileCardClass(false, selectedDraftId === d.ledgerId)"
              @click="pickDraftAndConfirm(d)"
            >
              <div class="flex items-center justify-between gap-2 text-[11px]">
                <span class="truncate font-mono text-gray-500" :title="d.docNumber || d.ledgerId">
                  {{ d.docNumber || d.ledgerId }}
                </span>
                <span class="shrink-0 rounded-full bg-gray-100 px-2 py-0.5 font-medium text-gray-600">
                  已填 {{ d.filledCount }}/{{ d.totalCount }}
                </span>
              </div>

              <div class="space-y-0.5">
                <div
                  class="line-clamp-1 text-[13px] font-medium text-gray-900"
                  :title="`${d.projectName} › ${d.phaseName}`"
                >
                  {{ d.projectName }} › {{ d.phaseName }}
                </div>
                <div class="truncate text-xs text-gray-500" :title="d.majorPhaseName">
                  {{ d.majorPhaseName }}
                </div>
              </div>

              <div class="flex items-center justify-between gap-2 pt-0.5 text-[11px]">
                <div class="h-1.5 flex-1 overflow-hidden rounded-full bg-gray-100">
                  <div
                    class="h-full rounded-full transition-all duration-300"
                    :class="progressBarColor(calcPercent(d.filledCount, d.totalCount))"
                    :style="{ width: `${calcPercent(d.filledCount, d.totalCount)}%` }"
                  />
                </div>
                <span class="shrink-0 font-medium text-blue-600 transition-transform group-hover:translate-x-0.5">
                  {{ isSubmittingTarget(d.ledgerId) ? '恢复中…' : '继续填写 →' }}
                </span>
              </div>
            </button>
          </div>
        </div>

        <!-- 新建填报 3 步联动视图 -->
        <div
          v-else
          v-loading="locatorState === 'LOADING_INIT' || locatorState === 'LOADING_NEXT' || locatorState === 'SUBMITTING'"
          class="min-h-[88px] space-y-2.5"
        >
          <!-- 第 1 步：选项目（搜索 + 2列卡片，点击即进步骤2） -->
          <div v-if="currentStepNum === 1" data-step="1" class="space-y-2.5">
            <div class="flex flex-wrap items-center justify-between gap-2">
              <div class="min-w-0 flex-1 max-w-sm">
                <el-input
                  v-model="projectKeyword"
                  size="small"
                  clearable
                  placeholder="搜索项目名称 / 编号..."
                  :prefix-icon="Search"
                  :disabled="isBusy"
                />
              </div>
              <span class="text-[11px] text-gray-400">点击项目直接进入阶段选择</span>
            </div>

            <el-empty v-if="!filteredProjects.length && locatorState !== 'LOADING_INIT'" :image-size="70">
              <template #description>
                <span class="text-xs text-gray-500">未匹配到项目</span>
              </template>
            </el-empty>
            <div
              v-else
              class="thin-scroll grid max-h-80 gap-2.5 overflow-y-auto pr-0.5"
              :class="inSidebar ? 'grid-cols-1' : 'grid-cols-1 sm:grid-cols-2'"
            >
              <button
                v-for="p in filteredProjects"
                :key="p.projectId"
                type="button"
                :disabled="p.locked || isBusy"
                class="group flex flex-col justify-between gap-2 rounded-lg border p-3 text-left transition-all focus:outline-none disabled:cursor-not-allowed"
                :class="tileCardClass(p.locked, selectedProjectId === p.projectId)"
                @click="pickProjectAndNext(p)"
              >
                <div class="flex items-center justify-between gap-2 text-[11px]">
                  <span v-if="p.projectCode" class="truncate font-mono text-gray-500">
                    {{ p.projectCode }}
                  </span>
                  <span v-else class="text-gray-400">工程项目</span>

                  <span v-if="p.locked" class="inline-flex shrink-0 items-center gap-1 text-gray-400">
                    <el-icon :size="12"><Lock /></el-icon>
                    <span>{{ p.lockReason || '前置未完成' }}</span>
                  </span>
                  <span
                    v-else
                    class="shrink-0 font-mono font-medium"
                    :class="progressTextColor(p.progressPercent ?? 0)"
                  >
                    {{ p.progressPercent ?? 0 }}%
                  </span>
                </div>

                <div
                  class="line-clamp-2 text-[13px] font-medium leading-snug text-gray-900"
                  :class="p.locked ? 'text-gray-400' : ''"
                  :title="p.projectName"
                >
                  {{ p.projectName }}
                </div>

                <div class="flex items-center justify-between gap-2 pt-0.5 text-[11px]">
                  <div class="h-1.5 flex-1 overflow-hidden rounded-full bg-gray-100">
                    <div
                      class="h-full rounded-full transition-all duration-300"
                      :class="progressBarColor(p.progressPercent ?? 0)"
                      :style="{ width: `${Math.min(100, Math.max(0, p.progressPercent ?? 0))}%` }"
                    />
                  </div>
                  <span
                    v-if="!p.locked"
                    class="shrink-0 font-medium text-blue-600 transition-transform group-hover:translate-x-0.5"
                  >
                    {{ isLoadingTarget(p.projectId) ? '加载中…' : '进入 →' }}
                  </span>
                </div>
              </button>
            </div>
          </div>

          <!-- 第 2 步：选一级阶段（3列卡片一屏全览，点击即进步骤3） -->
          <div v-else-if="currentStepNum === 2" data-step="2" class="space-y-2">
            <div class="flex items-center justify-between text-xs text-gray-500">
              <span>请选择要填报的一级阶段（点击直接进入）</span>
              <span class="font-mono text-[11px] text-gray-400">{{ phases.length }} 项</span>
            </div>

            <el-empty v-if="!phases.length" :image-size="70">
              <template #description>
                <span class="text-xs text-gray-500">该项目暂无可填报的一级阶段</span>
              </template>
            </el-empty>
            <div
              v-else
              class="thin-scroll grid max-h-80 gap-2.5 overflow-y-auto pr-0.5"
              :class="inSidebar ? 'grid-cols-1' : 'grid-cols-1 sm:grid-cols-2 md:grid-cols-3'"
            >
              <button
                v-for="ph in phases"
                :key="ph.phaseId"
                type="button"
                :disabled="ph.locked || isBusy"
                class="group flex flex-col justify-between gap-2.5 rounded-lg border p-3 text-left transition-all focus:outline-none disabled:cursor-not-allowed"
                :class="tileCardClass(ph.locked, selectedPhaseId === ph.phaseId)"
                @click="pickPhaseAndNext(ph)"
              >
                <div class="flex items-start justify-between gap-2">
                  <span
                    class="line-clamp-2 text-sm font-semibold leading-snug"
                    :class="ph.locked ? 'text-gray-400' : 'text-gray-900'"
                    :title="ph.phaseName"
                  >
                    {{ ph.phaseName }}
                  </span>
                  <span v-if="ph.locked" class="inline-flex shrink-0 items-center gap-1 text-[11px] text-gray-400">
                    <el-icon :size="12"><Lock /></el-icon>
                  </span>
                  <span
                    v-else
                    class="shrink-0 font-mono text-xs font-medium"
                    :class="progressTextColor(calcPercent(ph.uploadedCount, ph.entryTotal))"
                  >
                    {{ calcPercent(ph.uploadedCount, ph.entryTotal) }}%
                  </span>
                </div>

                <div class="h-1.5 w-full overflow-hidden rounded-full bg-gray-100">
                  <div
                    class="h-full rounded-full transition-all duration-300"
                    :class="progressBarColor(calcPercent(ph.uploadedCount, ph.entryTotal))"
                    :style="{ width: `${calcPercent(ph.uploadedCount, ph.entryTotal)}%` }"
                  />
                </div>

                <div class="flex items-center justify-between gap-2 text-[11px]">
                  <span v-if="ph.locked" class="truncate text-gray-400">
                    {{ ph.lockReason || '前置未完成' }}
                  </span>
                  <span v-else class="text-gray-500">
                    已传 {{ ph.uploadedCount ?? 0 }}/{{ ph.entryTotal ?? 0 }}
                  </span>
                  <span
                    v-if="!ph.locked"
                    class="shrink-0 font-medium text-blue-600 transition-transform group-hover:translate-x-0.5"
                  >
                    {{ isLoadingTarget(ph.phaseId) ? '加载中…' : '进入 →' }}
                  </span>
                </div>
              </button>
            </div>
          </div>

          <!-- 第 3 步：选二级子阶段（2列卡片，点击直接确认定位） -->
          <div v-else data-step="3" class="space-y-2">
            <div class="flex items-center justify-between text-xs text-gray-500">
              <span>请选择二级子阶段（点击直接进入节点选择）</span>
              <span class="font-mono text-[11px] text-gray-400">{{ subStages.length }} 项</span>
            </div>

            <el-empty v-if="!subStages.length" :image-size="70">
              <template #description>
                <span class="text-xs text-gray-500">该阶段下暂无二级子阶段</span>
              </template>
            </el-empty>
            <div
              v-else
              class="thin-scroll grid max-h-80 gap-2.5 overflow-y-auto pr-0.5"
              :class="inSidebar ? 'grid-cols-1' : 'grid-cols-1 sm:grid-cols-2'"
            >
              <button
                v-for="sub in subStages"
                :key="sub.subStageId || sub.phaseId"
                type="button"
                :disabled="sub.locked || isBusy"
                class="group flex flex-col justify-between gap-2 rounded-lg border p-3 text-left transition-all focus:outline-none disabled:cursor-not-allowed"
                :class="tileCardClass(sub.locked, selectedSubStageId === (sub.subStageId || sub.phaseId))"
                @click="pickSubStageAndConfirm(sub)"
              >
                <div class="flex items-center justify-between gap-2 text-[11px]">
                  <div class="flex min-w-0 items-center gap-1.5">
                    <span v-if="sub.phaseCode" class="truncate font-mono text-gray-500">
                      {{ sub.phaseCode }}
                    </span>
                    <span
                      v-if="sub.hasDraft"
                      class="shrink-0 rounded-full border border-blue-100 bg-blue-50 px-2 py-0.5 text-[10px] font-medium text-blue-600"
                    >
                      有草稿
                    </span>
                  </div>

                  <span v-if="sub.locked" class="inline-flex shrink-0 items-center gap-1 text-gray-400">
                    <el-icon :size="12"><Lock /></el-icon>
                    <span>{{ sub.lockReason || '前置未完成' }}</span>
                  </span>
                  <span
                    v-else
                    class="shrink-0 font-mono font-medium"
                    :class="progressTextColor(calcPercent(sub.uploadedCount, sub.entryTotal))"
                  >
                    {{ calcPercent(sub.uploadedCount, sub.entryTotal) }}%
                  </span>
                </div>

                <div
                  class="line-clamp-2 text-[13px] font-medium leading-snug"
                  :class="sub.locked ? 'text-gray-400' : 'text-gray-900'"
                  :title="sub.phaseName"
                >
                  {{ sub.phaseName }}
                </div>

                <div class="flex items-center justify-between gap-2 pt-0.5 text-[11px]">
                  <div class="flex min-w-0 flex-1 items-center gap-2">
                    <div class="h-1.5 flex-1 overflow-hidden rounded-full bg-gray-100">
                      <div
                        class="h-full rounded-full transition-all duration-300"
                        :class="progressBarColor(calcPercent(sub.uploadedCount, sub.entryTotal))"
                        :style="{ width: `${calcPercent(sub.uploadedCount, sub.entryTotal)}%` }"
                      />
                    </div>
                    <span class="shrink-0 text-gray-500">
                      已传 {{ sub.uploadedCount ?? 0 }}/{{ sub.entryTotal ?? 0 }}
                    </span>
                  </div>
                  <span
                    v-if="!sub.locked"
                    class="shrink-0 font-medium text-blue-600 transition-transform group-hover:translate-x-0.5"
                  >
                    {{ isSubmittingTarget(sub.subStageId || sub.phaseId) ? '进入中…' : '进入填报 →' }}
                  </span>
                </div>
              </button>
            </div>
          </div>
        </div>
      </div>

      <!-- 脚部：仅保留暂不填报与上一步回退 -->
      <div class="flex items-center justify-between gap-2 border-t border-gray-100 bg-gray-50/40 px-3.5 py-2">
        <el-button
          size="small"
          link
          :disabled="isBusy"
          @click="handleCancel"
        >
          暂不填报
        </el-button>
        <el-button
          v-if="activeTab === 'new' && currentStepNum > 1"
          size="small"
          :disabled="isBusy"
          @click="handlePrev"
        >
          ← 上一步
        </el-button>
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
        已完成定位：{{ resolvedSummary }}
      </span>
      <span v-else-if="isExpired" :class="inSidebar ? 'min-w-0 flex-1 break-words' : ''">该填报定位卡已过期，如需继续请重新发起</span>
      <span v-else-if="card.status === 'SUPERSEDED'" :class="inSidebar ? 'min-w-0 flex-1 break-words' : ''">该填报定位卡已被新对话取代</span>
      <span v-else :class="inSidebar ? 'min-w-0 flex-1 break-words' : ''">已取消本次填报定位</span>
    </div>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { CircleCheckFilled, Clock, Lock, Search } from '@element-plus/icons-vue'
import { decideHitlDecision } from '@/api/hitl'
import { getLocatorPhases, getLocatorProjects, getLocatorSubStages } from '@/api/fillWizard'

const props = defineProps({
  card: { type: Object, required: true },
  highlighted: { type: Boolean, default: false },
  inSidebar: { type: Boolean, default: false }
})

const emit = defineEmits(['decided', 'expired'])

// 单一互斥状态机：LOADING_INIT | DRAFT_LIST | STEP_PROJECT | STEP_PHASE | STEP_SUB_STAGE | LOADING_NEXT | SUBMITTING | COMPLETED | CANCELLED | ERROR
const locatorState = ref('LOADING_INIT')
const activeTab = ref('new')
const currentStepNum = ref(1)
const errorMsg = ref('')
const pendingTargetId = ref('')

const drafts = ref([])
const projects = ref([])
const phases = ref([])
const subStages = ref([])

const projectKeyword = ref('')
const selectedDraftId = ref('')
const selectedProjectId = ref('')
const selectedPhaseId = ref('')
const selectedSubStageId = ref('')

const raw = computed(() => props.card?.rawPayload || {})
const hintMessage = computed(() => raw.value.hintMessage || '')
const isExpired = computed(() => props.card.status === 'EXPIRED')
const isPendingActive = computed(() => props.card.status === 'PENDING')

const isBusy = computed(() =>
  ['LOADING_INIT', 'LOADING_NEXT', 'SUBMITTING'].includes(locatorState.value)
)

const selectedProject = computed(() =>
  projects.value.find((p) => p.projectId === selectedProjectId.value) || raw.value.preselectedProject || null
)
const selectedPhase = computed(() =>
  phases.value.find((p) => p.phaseId === selectedPhaseId.value) || raw.value.preselectedPhase || null
)
const selectedSubStage = computed(() =>
  subStages.value.find((s) => (s.subStageId || s.phaseId) === selectedSubStageId.value) || null
)

const filteredProjects = computed(() => {
  const kw = projectKeyword.value.trim().toLowerCase()
  if (!kw) return projects.value
  return projects.value.filter(
    (p) =>
      (p.projectName || '').toLowerCase().includes(kw) ||
      (p.projectCode || '').toLowerCase().includes(kw)
  )
})

const resolvedSummary = computed(() => {
  const ans = props.card?.answerJson || {}
  const parts = [ans.projectName, ans.phaseName, ans.subStageName].filter(Boolean)
  return parts.length ? parts.join(' › ') : '已确认填报目标'
})

function calcPercent(done, total) {
  const t = Number(total || 0)
  if (t <= 0) return 0
  return Math.min(100, Math.max(0, Math.round((Number(done || 0) / t) * 100)))
}

function progressBarColor(pct) {
  if (pct >= 100) return 'bg-emerald-500'
  if (pct > 0) return 'bg-blue-600'
  return 'bg-gray-200'
}

function progressTextColor(pct) {
  if (pct >= 100) return 'text-emerald-600'
  if (pct > 0) return 'text-blue-600'
  return 'text-gray-400'
}

function tileCardClass(locked, selected) {
  if (locked) return 'cursor-not-allowed border-gray-100 bg-gray-50/80 text-gray-400 opacity-70'
  if (selected) return 'border-blue-200 bg-blue-50/40 text-gray-900 hover:border-blue-400 hover:bg-blue-50/70'
  return 'border-gray-200 bg-white text-gray-700 hover:border-blue-300 hover:bg-blue-50/30'
}

function isLoadingTarget(id) {
  return locatorState.value === 'LOADING_NEXT' && pendingTargetId.value === id
}

function isSubmittingTarget(id) {
  return locatorState.value === 'SUBMITTING' && pendingTargetId.value === id
}

function syncStepState() {
  if (activeTab.value === 'draft') {
    locatorState.value = 'DRAFT_LIST'
    return
  }
  if (currentStepNum.value === 1) locatorState.value = 'STEP_PROJECT'
  else if (currentStepNum.value === 2) locatorState.value = 'STEP_PHASE'
  else locatorState.value = 'STEP_SUB_STAGE'
}

async function switchTab(tab) {
  if (isBusy.value || activeTab.value === tab) return
  errorMsg.value = ''
  activeTab.value = tab
  if (tab === 'draft' && !drafts.value.length && !projects.value.length) {
    await initLoadProjects()
    return
  }
  if (tab === 'new' && currentStepNum.value === 1 && !projects.value.length) {
    await initLoadProjects()
    return
  }
  syncStepState()
}

async function initLoadProjects() {
  locatorState.value = 'LOADING_INIT'
  errorMsg.value = ''
  try {
    const res = await getLocatorProjects({
      includeDrafts: true,
      conversationId: props.card.conversationId,
      decisionId: props.card.decisionId
    })
    projects.value = Array.isArray(res?.projects) ? res.projects : []
    drafts.value = Array.isArray(res?.drafts) ? res.drafts : []
    if (!selectedProjectId.value) {
      const firstUnlocked = projects.value.find((p) => !p.locked)
      if (firstUnlocked) selectedProjectId.value = firstUnlocked.projectId
    }
    if (!selectedDraftId.value && drafts.value.length) {
      selectedDraftId.value = drafts.value[0].ledgerId
    }
    if (raw.value.preferDrafts && drafts.value.length) {
      activeTab.value = 'draft'
    }
    syncStepState()
  } catch (err) {
    errorMsg.value = err?.message || '加载项目与草稿列表失败，请重试'
    locatorState.value = 'ERROR'
  }
}

onMounted(async () => {
  if (!isPendingActive.value) return
  const r = raw.value
  if (Array.isArray(r.initialProjects)) {
    projects.value = r.initialProjects
    drafts.value = Array.isArray(r.initialDrafts) ? r.initialDrafts : []
    const firstUnlocked = projects.value.find((p) => !p.locked)
    if (firstUnlocked) selectedProjectId.value = firstUnlocked.projectId
    if (drafts.value.length) selectedDraftId.value = drafts.value[0].ledgerId
    activeTab.value = r.preferDrafts && drafts.value.length ? 'draft' : 'new'
    currentStepNum.value = 1
    syncStepState()
    return
  }
  if (r.initialStep === 'STEP_SUB_STAGE' && r.preselectedProject && r.preselectedPhase) {
    projects.value = [r.preselectedProject]
    selectedProjectId.value = r.preselectedProject.projectId
    phases.value = [r.preselectedPhase]
    selectedPhaseId.value = r.preselectedPhase.phaseId
    currentStepNum.value = 3
    activeTab.value = 'new'
    if (Array.isArray(r.subStageCandidates) && r.subStageCandidates.length) {
      subStages.value = r.subStageCandidates
      const firstUnlocked = subStages.value.find((s) => !s.locked)
      if (firstUnlocked) selectedSubStageId.value = firstUnlocked.subStageId || firstUnlocked.phaseId
      syncStepState()
    } else {
      await loadSubStagesForStep3()
    }
    return
  }
  if (r.initialStep === 'STEP_PHASE' && r.preselectedProject) {
    projects.value = [r.preselectedProject]
    selectedProjectId.value = r.preselectedProject.projectId
    currentStepNum.value = 2
    activeTab.value = 'new'
    if (Array.isArray(r.phaseCandidates) && r.phaseCandidates.length) {
      phases.value = r.phaseCandidates
      const firstUnlocked = phases.value.find((ph) => !ph.locked)
      if (firstUnlocked) selectedPhaseId.value = firstUnlocked.phaseId
      syncStepState()
    } else {
      await loadPhasesForStep2()
    }
    return
  }
  if (Array.isArray(r.projectCandidates) && r.projectCandidates.length) {
    projects.value = r.projectCandidates
    const firstUnlocked = projects.value.find((p) => !p.locked)
    if (firstUnlocked) selectedProjectId.value = firstUnlocked.projectId
    activeTab.value = 'new'
    currentStepNum.value = 1
    syncStepState()
    return
  }
  await initLoadProjects()
})

async function loadPhasesForStep2() {
  locatorState.value = 'LOADING_NEXT'
  errorMsg.value = ''
  try {
    const list = await getLocatorPhases({
      projectId: selectedProjectId.value,
      conversationId: props.card.conversationId,
      decisionId: props.card.decisionId
    })
    phases.value = Array.isArray(list) ? list : []
    selectedPhaseId.value = ''
    const firstUnlocked = phases.value.find((ph) => !ph.locked)
    if (firstUnlocked) selectedPhaseId.value = firstUnlocked.phaseId
    currentStepNum.value = 2
    syncStepState()
  } catch (err) {
    errorMsg.value = err?.message || '加载阶段列表失败，请重试'
    locatorState.value = 'ERROR'
  } finally {
    pendingTargetId.value = ''
  }
}

async function loadSubStagesForStep3() {
  locatorState.value = 'LOADING_NEXT'
  errorMsg.value = ''
  try {
    const list = await getLocatorSubStages({
      projectId: selectedProjectId.value,
      phaseId: selectedPhaseId.value,
      conversationId: props.card.conversationId,
      decisionId: props.card.decisionId
    })
    subStages.value = Array.isArray(list) ? list : []
    selectedSubStageId.value = ''
    const firstUnlocked = subStages.value.find((s) => !s.locked)
    if (firstUnlocked) selectedSubStageId.value = firstUnlocked.subStageId || firstUnlocked.phaseId
    currentStepNum.value = 3
    syncStepState()
  } catch (err) {
    errorMsg.value = err?.message || '加载子阶段列表失败，请重试'
    locatorState.value = 'ERROR'
  } finally {
    pendingTargetId.value = ''
  }
}

async function pickProjectAndNext(p) {
  if (!p || p.locked || isBusy.value) return
  selectedProjectId.value = p.projectId
  selectedPhaseId.value = ''
  selectedSubStageId.value = ''
  pendingTargetId.value = p.projectId
  await loadPhasesForStep2()
}

async function pickPhaseAndNext(ph) {
  if (!ph || ph.locked || isBusy.value) return
  selectedPhaseId.value = ph.phaseId
  selectedSubStageId.value = ''
  pendingTargetId.value = ph.phaseId
  await loadSubStagesForStep3()
}

function pickSubStageAndConfirm(sub) {
  if (!sub || sub.locked || isBusy.value) return
  const id = sub.subStageId || sub.phaseId
  selectedSubStageId.value = id
  pendingTargetId.value = id
  handleConfirmLocator()
}

function pickDraftAndConfirm(d) {
  if (!d || isBusy.value) return
  selectedDraftId.value = d.ledgerId
  pendingTargetId.value = d.ledgerId
  handleConfirmDraft()
}

async function jumpToStep(targetStep) {
  if (isBusy.value || targetStep < 1 || targetStep >= currentStepNum.value) return
  errorMsg.value = ''
  currentStepNum.value = targetStep
  if (targetStep === 1 && projects.value.length <= 1) {
    await initLoadProjects()
    return
  }
  if (targetStep === 2 && phases.value.length <= 1) {
    await loadPhasesForStep2()
    return
  }
  syncStepState()
}

function handlePrev() {
  jumpToStep(currentStepNum.value - 1)
}

async function submitChoice(option, answerJson) {
  locatorState.value = 'SUBMITTING'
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
    locatorState.value = option === 'CANCEL_LOCATOR' ? 'CANCELLED' : 'COMPLETED'
    emit('decided', resp)
  } catch (err) {
    const msg = err?.message || '操作失败，请重试'
    if (msg.includes('EXPIRED')) {
      emit('expired', props.card.decisionId)
    }
    errorMsg.value = msg
    locatorState.value = 'ERROR'
  } finally {
    pendingTargetId.value = ''
  }
}

function handleConfirmDraft() {
  const d = drafts.value.find((x) => x.ledgerId === selectedDraftId.value)
  if (!d) return
  submitChoice('CONFIRM_LOCATOR', {
    projectId: d.projectId,
    projectName: d.projectName,
    phaseId: d.majorPhaseId,
    phaseName: d.majorPhaseName,
    subStageId: d.subStageId || d.phaseId,
    subStageName: d.phaseName,
    fromDraft: true,
    ledgerId: d.ledgerId,
    docNumber: d.docNumber
  })
}

function handleConfirmLocator() {
  const p = selectedProject.value
  const ph = selectedPhase.value
  const sub = selectedSubStage.value
  if (!p || !sub) return
  submitChoice('CONFIRM_LOCATOR', {
    projectId: p.projectId,
    projectName: p.projectName,
    phaseId: ph?.phaseId || sub.majorPhaseId || '',
    phaseName: ph?.phaseName || sub.majorPhaseName || '',
    subStageId: sub.subStageId || sub.phaseId,
    subStageName: sub.phaseName,
    fromDraft: Boolean(sub.hasDraft),
    ledgerId: sub.draftLedgerId || null
  })
}

function handleCancel() {
  submitChoice('CANCEL_LOCATOR', {})
}
</script>
