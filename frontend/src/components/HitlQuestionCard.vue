<template>
  <div
    :id="`hitl-card-${card.decisionId}`"
    class="overflow-hidden border transition-all duration-200"
    :class="[inSidebar ? 'rounded-lg' : 'rounded-xl', wrapperClass]"
    @keydown.enter="onEnterKey"
  >
    <!-- 1. 待处理态（合并单层顶栏 + 自适应多题/多选项排版 + 30 分钟倒计时） -->
    <template v-if="isPendingActive">
      <!-- 单层白底顶栏 -->
      <div class="flex items-start justify-between gap-2.5 border-b border-gray-100 bg-white px-4 py-2.5">
        <div class="flex min-w-0 flex-1 items-start gap-2.5">
          <span
            class="mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-lg ring-1"
            :class="isRequired ? 'bg-amber-50 text-amber-600 ring-amber-200/80' : 'bg-blue-50 text-blue-600 ring-blue-200/80'"
          >
            <el-icon :size="14">
              <DocumentChecked v-if="isRequired" />
              <ChatDotRound v-else />
            </el-icon>
          </span>

          <div class="min-w-0 flex-1">
            <div class="flex flex-wrap items-center gap-1.5">
              <span class="text-[13px] font-semibold leading-5 text-gray-900">
                {{ headerTitle }}
              </span>
              <span
                v-if="isRequired"
                class="inline-flex items-center rounded border border-amber-200 bg-amber-50 px-1.5 py-0.5 text-[10px] font-medium leading-none text-amber-700"
              >
                必选
              </span>
              <span
                v-else
                class="inline-flex items-center rounded border border-blue-200/80 bg-blue-50 px-1.5 py-0.5 text-[10px] font-medium leading-none text-blue-600"
              >
                可选
              </span>
              <span v-if="!isFlatMode && questions.length > 1" class="text-[11px] text-gray-400">
                步骤 {{ currentStep + 1 }} / {{ questions.length }}
              </span>
            </div>
            <div v-if="headerSubtext" class="mt-0.5 truncate text-[11px] text-gray-400">
              {{ headerSubtext }}
            </div>
          </div>
        </div>

        <!-- 右侧控制簇：30 分钟倒计时 + 排队翻页 + 收起 +（必选态）终止 -->
        <div class="flex shrink-0 items-center gap-1">
          <span
            v-if="hasExpiryTracking"
            class="inline-flex shrink-0 items-center gap-1 rounded-full border px-2 py-0.5 font-mono text-[11px] font-medium tabular-nums"
            :class="countdownBadgeClass"
            :title="isRequired ? '请在倒计时结束前完成确认' : '最长保留 30 分钟，可随时跳过按默认继续'"
          >
            <el-icon :size="11"><Clock /></el-icon>
            <span>剩余 {{ formattedCountdown }}</span>
          </span>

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
              title="暂时收起以查看聊天记录"
              class="flex h-6 items-center gap-0.5 rounded-md px-1.5 text-[11px] text-gray-500 transition-colors hover:bg-gray-100 hover:text-gray-800"
              @click="$emit('collapse')"
            >
              <el-icon :size="12"><ArrowDown /></el-icon>
              <span>收起</span>
            </button>

            <button
              v-if="isRequired"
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

      <!-- 必答态超窗挂起提示条（卡片保持可操作） -->
      <div
        v-if="isRequired && card.parked"
        class="flex items-center gap-2 border-b border-blue-100 bg-blue-50/70 px-4 py-1.5 text-[11px] text-blue-700"
      >
        <span class="shrink-0">⏸</span>
        <span class="min-w-0 break-words">选择确认已转入后台等待（有效至 {{ card.expiresAt || '30分钟内' }}），可随时完成选择后继续</span>
      </div>

      <!-- 分步模式下：可点击步骤导航条（支持自由切换回看） -->
      <div
        v-if="!isFlatMode && questions.length > 1"
        class="flex flex-wrap items-center gap-1.5 border-b border-gray-100 bg-gray-50/70 px-4 py-2"
      >
        <button
          v-for="(q, idx) in questions"
          :key="q.id || idx"
          type="button"
          class="inline-flex max-w-48 items-center gap-1.5 rounded-lg border px-2 py-1 text-[11px] transition-colors"
          :class="stepPillClass(q, idx)"
          @click="currentStep = idx"
        >
          <el-icon v-if="isQuestionAnswered(q)" :size="12" class="shrink-0 text-emerald-600">
            <CircleCheckFilled />
          </el-icon>
          <span
            v-else
            class="inline-flex h-4 w-4 shrink-0 items-center justify-center rounded-full text-[10px] font-semibold"
            :class="idx === currentStep ? 'bg-blue-600 text-white' : 'bg-gray-200 text-gray-600'"
          >
            {{ idx + 1 }}
          </span>
          <span class="truncate">{{ shortStepTitle(q, idx) }}</span>
        </button>
      </div>

      <div v-if="!questions.length" class="px-4 py-5 text-center text-xs text-gray-500">
        {{ isRequired ? '暂无待确认问题项。' : '暂无需要补充的细节问题，您可以直接跳过让 AI 按默认继续。' }}
      </div>

      <!-- 问题渲染主体（同屏紧凑平铺 / 分步单题共用同一渲染结构） -->
      <div v-else class="thin-scroll max-h-[58vh] divide-y divide-gray-100 overflow-y-auto bg-white">
        <div
          v-for="item in visibleQuestions"
          :key="item.q.id || item.index"
          class="space-y-2.5 px-4 py-3 text-[13px] text-gray-800"
        >
          <!-- 题干与操作行 -->
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex min-w-0 flex-1 items-start gap-2 font-medium text-gray-900">
              <span class="min-w-0 flex-1 break-words leading-snug">
                Q{{ item.index + 1 }}. {{ item.q.title }}
              </span>
            </div>

            <div class="flex shrink-0 items-center gap-2">
              <template v-if="item.q.type === 'multiple' && (item.q.options || []).length >= 3">
                <button
                  type="button"
                  class="text-[11px] font-medium text-blue-600 hover:text-blue-700 hover:underline"
                  @click="toggleSelectAllMulti(item.q)"
                >
                  {{ isAllFilteredSelected(item.q) ? '取消全选' : '全选' }}
                </button>
                <button
                  v-if="selectedMultiCount(item.q) > 0"
                  type="button"
                  class="text-[11px] text-gray-400 hover:text-gray-600 hover:underline"
                  @click="clearMulti(item.q)"
                >
                  清空
                </button>
              </template>

              <span class="whitespace-nowrap rounded border border-blue-100 bg-blue-50 px-1.5 py-0.5 text-[11px] font-normal text-blue-600">
                {{ questionTypeBadge(item.q) }}
              </span>
            </div>
          </div>

          <!-- 选项搜索框（候选项 > 5 时显示） -->
          <div
            v-if="(item.q.type === 'single' || item.q.type === 'multiple') && (item.q.options || []).length > 5"
            class="relative"
          >
            <input
              v-model="searchKeywords[item.q.id]"
              data-hitl-search="true"
              type="text"
              placeholder="输入关键词快速筛选选项..."
              class="w-full rounded-lg border border-gray-200 bg-gray-50/70 px-3 py-1.5 pr-7 text-xs text-gray-800 outline-none transition-colors focus:border-blue-400 focus:bg-white"
            />
            <button
              v-if="searchKeywords[item.q.id]"
              type="button"
              class="absolute right-2 top-1/2 -translate-y-1/2 text-xs text-gray-400 hover:text-gray-600"
              @click="searchKeywords[item.q.id] = ''"
            >
              ✕
            </button>
          </div>

          <!-- 多选已选 Chips 托盘（开启搜索或发生筛选时常驻展示，防漏选误提交） -->
          <div
            v-if="item.q.type === 'multiple' && selectedMultiChips(item.q).length && ((item.q.options || []).length > 5 || Boolean((searchKeywords[item.q.id] || '').trim()))"
            class="flex flex-wrap items-center gap-1.5 rounded-lg bg-blue-50/50 px-2.5 py-1.5"
          >
            <span class="text-[11px] font-medium text-blue-700">已选：</span>
            <button
              v-for="chip in selectedMultiChips(item.q)"
              :key="chip.key"
              type="button"
              class="inline-flex items-center gap-1 rounded-md border border-blue-200 bg-white px-2 py-0.5 text-[11px] text-blue-700 transition-colors hover:border-red-200 hover:bg-red-50 hover:text-red-600"
              @click="removeMultiChip(item.q.id, chip.key)"
            >
              <span class="max-w-44 truncate">{{ chip.label }}</span>
              <span class="text-[10px]">✕</span>
            </button>
          </div>

          <!-- 1) 单选 / 多选统一自适应选项区（chips 流式胶囊 | grid2 2列网格 | list 单列） -->
          <template v-if="item.q.type === 'single' || item.q.type === 'multiple'">
            <div
              :class="optionContainerClass(item.q)"
            >
              <label
                v-for="opt in filteredOptionsFor(item.q)"
                :key="opt"
                class="group cursor-pointer select-none border transition-all"
                :class="optionItemClass(item.q, opt)"
              >
                <input
                  v-if="item.q.type === 'single'"
                  type="radio"
                  :name="`q-${card.decisionId}-${item.q.id}`"
                  :value="opt"
                  :checked="singleSelected(item.q.id) === opt"
                  class="sr-only"
                  @change="setSingle(item.q.id, opt)"
                />
                <input
                  v-else
                  type="checkbox"
                  :checked="isMultiChecked(item.q.id, opt)"
                  class="sr-only"
                  @change="toggleMulti(item.q.id, opt)"
                />

                <!-- 自绘统一选择指示器 -->
                <span
                  v-if="item.q.type === 'single'"
                  class="flex h-3.5 w-3.5 shrink-0 items-center justify-center rounded-full border transition-colors"
                  :class="[
                    questionLayoutMode(item.q) === 'chips' ? '' : 'mt-0.5',
                    isOptionSelected(item.q, opt) ? 'border-blue-600 bg-white' : 'border-gray-300 bg-white group-hover:border-blue-400'
                  ]"
                >
                  <span
                    v-if="isOptionSelected(item.q, opt)"
                    class="h-1.5 w-1.5 rounded-full bg-blue-600"
                  />
                </span>
                <span
                  v-else
                  class="flex h-3.5 w-3.5 shrink-0 items-center justify-center rounded border transition-colors"
                  :class="[
                    questionLayoutMode(item.q) === 'chips' ? '' : 'mt-0.5',
                    isOptionSelected(item.q, opt) ? 'border-blue-600 bg-blue-600 text-white' : 'border-gray-300 bg-white group-hover:border-blue-400'
                  ]"
                >
                  <el-icon v-if="isOptionSelected(item.q, opt)" :size="10"><Check /></el-icon>
                </span>

                <div class="min-w-0 flex-1">
                  <div class="flex flex-wrap items-center gap-1.5">
                    <span class="break-words leading-snug">{{ parseOptionDisplay(opt).text }}</span>
                    <span
                      v-if="isRecommendOption(item.q, opt)"
                      class="shrink-0 rounded bg-blue-100 px-1 py-0.5 text-[10px] font-medium leading-none text-blue-700"
                    >
                      推荐
                    </span>
                    <span
                      v-else-if="isDefaultOptionTag(item.q, opt)"
                      class="shrink-0 rounded bg-gray-100 px-1 py-0.5 text-[10px] font-medium leading-none text-gray-600"
                    >
                      默认
                    </span>
                  </div>
                  <div
                    v-if="optionDesc(item.q, opt)"
                    class="mt-0.5 break-words text-[11px] leading-snug text-gray-500"
                  >
                    {{ optionDesc(item.q, opt) }}
                  </div>
                </div>
              </label>

              <!-- chips 模式下：未展开前以末尾轻量虚线胶囊节省一整行高度 -->
              <button
                v-if="item.q.allowCustom !== false && questionLayoutMode(item.q) === 'chips' && !isCustomActiveOrExpanded(item.q)"
                type="button"
                class="inline-flex items-center gap-1 rounded-lg border border-dashed border-gray-300 bg-white px-3 py-1.5 text-xs text-gray-500 transition-colors hover:border-blue-400 hover:bg-blue-50/40 hover:text-blue-600"
                @click="activateCustomInput(item.q)"
              >
                <span>+ 自定义补充</span>
              </button>

              <div
                v-if="(searchKeywords[item.q.id] || '').trim() && !filteredOptionsFor(item.q).length"
                class="col-span-full w-full rounded-lg border border-dashed border-gray-200 py-3 text-center text-xs text-gray-400"
              >
                未找到匹配「{{ (searchKeywords[item.q.id] || '').trim() }}」的选项
              </div>
            </div>

            <!-- 自定义「其他」输入框：chips 模式按需展开，其它模式保持底部轻输入行 -->
            <div
              v-if="item.q.allowCustom !== false && (questionLayoutMode(item.q) !== 'chips' || isCustomActiveOrExpanded(item.q))"
              class="flex items-center gap-2 rounded-lg border px-3 py-1.5 transition-colors"
              :class="isCustomSelected(item.q) ? 'border-blue-400 bg-blue-50/70' : 'border-gray-200 bg-white'"
            >
              <button
                type="button"
                :role="item.q.type === 'single' ? 'radio' : 'checkbox'"
                :aria-checked="isCustomSelected(item.q)"
                class="flex h-3.5 w-3.5 shrink-0 items-center justify-center border transition-colors"
                :class="[
                  item.q.type === 'single' ? 'rounded-full' : 'rounded',
                  isCustomSelected(item.q)
                    ? (item.q.type === 'single' ? 'border-blue-600 bg-white' : 'border-blue-600 bg-blue-600 text-white')
                    : 'border-gray-300 bg-white'
                ]"
                @click="toggleCustomOption(item.q)"
              >
                <span v-if="item.q.type === 'single' && isCustomSelected(item.q)" class="h-1.5 w-1.5 rounded-full bg-blue-600" />
                <el-icon v-else-if="item.q.type === 'multiple' && isCustomSelected(item.q)" :size="10"><Check /></el-icon>
              </button>

              <span class="shrink-0 text-xs text-gray-600">其他：</span>
              <input
                :ref="(el) => setCustomInputRef(item.q.id, el)"
                v-model="customInputs[item.q.id]"
                type="text"
                :placeholder="item.q.type === 'multiple' ? '请输入自定义补充...' : '请输入自定义说明...'"
                class="min-w-0 flex-1 border-0 bg-transparent text-xs text-gray-800 outline-none focus:outline-none"
                @focus="ensureCustomSelected(item.q)"
              />
              <button
                v-if="questionLayoutMode(item.q) === 'chips'"
                type="button"
                class="shrink-0 text-[11px] text-gray-400 hover:text-gray-600"
                @click="collapseCustomInput(item.q)"
              >
                收起
              </button>
            </div>
          </template>

          <!-- 2) 文本填空 -->
          <div v-else>
            <el-input
              v-model="textAnswers[item.q.id]"
              type="textarea"
              :rows="3"
              placeholder="请输入您的补充说明..."
              maxlength="400"
              show-word-limit
            />
          </div>
        </div>
      </div>

      <!-- 底部操作栏 -->
      <div class="flex flex-wrap items-center justify-between gap-2 border-t border-gray-100 bg-gray-50/70 px-4 py-2.5">
        <div class="flex min-w-0 flex-1 items-center gap-2">
          <el-button
            v-if="!isRequired"
            size="small"
            plain
            :disabled="submitting"
            :loading="submitting && activeOption === 'SKIP_QUESTION'"
            @click="submitSkip"
          >
            跳过，按默认继续
          </el-button>
          <template v-else>
            <el-button
              size="small"
              plain
              type="danger"
              :disabled="submitting"
              :loading="submitting && activeOption === 'ABORTED'"
              @click="submitAbort"
            >
              终止任务
            </el-button>
            <span v-if="footerHintText" class="truncate text-[11px] text-gray-500" :title="footerHintText">
              💡 {{ footerHintText }}
            </span>
          </template>
        </div>

        <div class="flex shrink-0 items-center gap-2">
          <template v-if="!isFlatMode && questions.length > 1">
            <el-button
              v-if="currentStep > 0"
              size="small"
              :disabled="submitting"
              @click="currentStep--"
            >
              ← 上一题
            </el-button>
            <el-button
              v-if="currentStep < questions.length - 1"
              size="small"
              type="primary"
              :disabled="submitting"
              @click="currentStep++"
            >
              下一题 →
            </el-button>
            <el-button
              v-else
              size="small"
              type="primary"
              :loading="submitting && activeOption === 'SUBMIT_ANSWERS'"
              :disabled="submitting || !questions.length"
              @click="submitAnswers"
            >
              {{ submitButtonLabel }}
            </el-button>
          </template>

          <el-button
            v-else
            size="small"
            type="primary"
            :loading="submitting && activeOption === 'SUBMIT_ANSWERS'"
            :disabled="submitting || !questions.length"
            @click="submitAnswers"
          >
            {{ submitButtonLabel }}
          </el-button>
        </div>
      </div>
    </template>

    <!-- 2. 已作答留痕条 -->
    <div
      v-else-if="card.status === 'ANSWERED'"
      class="text-xs text-blue-900"
      :class="inSidebar ? 'px-2.5 py-2' : 'px-3.5 py-2'"
    >
      <div class="flex items-start justify-between gap-2">
        <div class="flex min-w-0 flex-1 items-start gap-2">
          <span class="shrink-0">{{ isRequired ? '📋' : '💬' }}</span>
          <span
            v-if="isRequired && questions.length === 1"
            class="min-w-0 flex-1"
            :class="inSidebar ? 'break-words leading-relaxed' : 'truncate'"
          >
            已确认选择：{{ formatSavedAnswer(questions[0].id) }}
          </span>
          <span
            v-else-if="isRequired"
            class="min-w-0 flex-1"
            :class="inSidebar ? 'break-words leading-relaxed' : 'truncate'"
          >
            已完成 {{ questions.length }} 项选择确认
          </span>
          <span
            v-else
            class="min-w-0 flex-1"
            :class="inSidebar ? 'break-words leading-relaxed' : 'truncate'"
          >
            已补充 {{ questions.length }} 项需求细节
          </span>
        </div>
        <button
          type="button"
          class="shrink-0 text-blue-600 hover:underline"
          @click="expanded = !expanded"
        >
          {{ expanded ? '收起详情 ▴' : '展开查看 ▾' }}
        </button>
      </div>
      <div v-if="expanded" class="mt-2 space-y-1 rounded-lg bg-white/80 p-2 text-gray-700">
        <div v-for="(q, idx) in questions" :key="q.id || idx" class="flex items-start gap-2">
          <span class="shrink-0 font-medium text-gray-500">Q{{ idx + 1 }}:</span>
          <span class="min-w-0 flex-1 break-words">{{ formatSavedAnswer(q.id) }}</span>
        </div>
      </div>
    </div>

    <!-- 3. 跳过 / 终止 / 超时 / 过期 / 失效 -->
    <div
      v-else
      class="flex items-start gap-2 text-xs text-gray-500"
      :class="inSidebar ? 'px-2.5 py-2 leading-relaxed' : 'px-3.5 py-2'"
    >
      <span class="shrink-0">{{ isExpired ? '⌛' : (isSuperseded || card.status === 'ABORTED') ? '⏹️' : '⏭️' }}</span>
      <span v-if="isExpired" class="min-w-0 flex-1 break-words">该选择确认已过期，如需继续请重新发起</span>
      <span v-else-if="isSuperseded" class="min-w-0 flex-1 break-words">该选择确认已被新对话或停止操作取代</span>
      <span v-else-if="card.status === 'ABORTED'" class="min-w-0 flex-1 break-words">已取消本次确认（任务已终止）</span>
      <span v-else-if="card.status === 'TIMED_OUT_SOFT'" class="min-w-0 flex-1 break-words">问答等待超时（30分钟），已自动跳过并由 AI 按默认假设继续</span>
      <span v-else-if="card.status === 'SKIPPED'" class="min-w-0 flex-1 break-words">已跳过需求补充，AI 将按默认假设继续</span>
      <span v-else class="min-w-0 flex-1 break-words">该需求澄清提问已结束（{{ card.status }}）</span>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ArrowDown, ChatDotRound, Check, CircleCheckFilled, Clock, Close, DocumentChecked } from '@element-plus/icons-vue'
import { decideHitlDecision } from '@/api/hitl'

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
  aborting: { type: Boolean, default: false }
})

const emit = defineEmits(['decided', 'expired', 'step', 'collapse', 'abort'])

const currentStep = ref(0)
const submitting = ref(false)
const activeOption = ref('')
const expanded = ref(false)
const remainSec = ref(0)
let timer = null
let graceTimer = null

const singleMap = reactive({})
const multiMap = reactive({})
const customInputs = reactive({})
const textAnswers = reactive({})
const searchKeywords = reactive({})
const customExpanded = reactive({})
const customInputRefs = {}

const isRequired = computed(() => Boolean(props.card?.rawPayload?.required))
const contextHint = computed(() => String(props.card?.rawPayload?.contextHint || '').trim())
const footerTip = computed(() => String(props.card?.rawPayload?.footerTip || '').trim())
const hasExpiryTracking = computed(() => props.card?.remainingSeconds != null)

const isExpired = computed(() => {
  if (props.card.status === 'EXPIRED') return true
  return isRequired.value && props.card.status === 'PENDING' && hasExpiryTracking.value && remainSec.value <= 0
})
const isSuperseded = computed(() => props.card.status === 'SUPERSEDED')
const isPendingActive = computed(() => props.card.status === 'PENDING' && !isExpired.value)

const questions = computed(() => {
  const raw = props.card?.rawPayload
  if (raw && Array.isArray(raw.questions)) return raw.questions
  return []
})

/** 轻量可选澄清（1~3 题）默认同屏紧凑平铺；重型必选（≥2 题）保留可点击步骤条 */
const isFlatMode = computed(() => {
  if (questions.value.length <= 1) return true
  if (!isRequired.value && questions.value.length <= 3) return true
  return false
})

const currentQ = computed(() => questions.value[currentStep.value] || null)

const visibleQuestions = computed(() => {
  if (isFlatMode.value) {
    return questions.value.map((q, index) => ({ q, index }))
  }
  if (!currentQ.value) return []
  return [{ q: currentQ.value, index: currentStep.value }]
})

const headerTitle = computed(() => {
  if (isRequired.value) return contextHint.value || '需要您做出选择确认'
  return contextHint.value || '确认分析口径'
})

const headerSubtext = computed(() => {
  if (isFlatMode.value && questions.value.length > 1) {
    return `共 ${questions.value.length} 项细节，可同屏一次选完或跳过`
  }
  return ''
})

const footerHintText = computed(() => footerTip.value || '')

const submitButtonLabel = computed(() => {
  if (!isRequired.value) return '确认并继续 →'
  return questions.value.length <= 1 ? '确认选择' : '提交确认'
})

const formattedCountdown = computed(() => {
  const s = Math.max(0, remainSec.value)
  const m = String(Math.floor(s / 60)).padStart(2, '0')
  const sec = String(s % 60).padStart(2, '0')
  return `${m}:${sec}`
})

const countdownBadgeClass = computed(() => {
  if (remainSec.value > 0 && remainSec.value <= 120) {
    return 'border-amber-200 bg-amber-50 text-amber-700'
  }
  return 'border-gray-200 bg-gray-50 text-gray-600'
})

function resetLocalState() {
  currentStep.value = 0
  expanded.value = false
  Object.keys(singleMap).forEach((k) => delete singleMap[k])
  Object.keys(multiMap).forEach((k) => delete multiMap[k])
  Object.keys(customInputs).forEach((k) => delete customInputs[k])
  Object.keys(textAnswers).forEach((k) => delete textAnswers[k])
  Object.keys(searchKeywords).forEach((k) => delete searchKeywords[k])
  Object.keys(customExpanded).forEach((k) => delete customExpanded[k])
  for (const q of questions.value) {
    if (!q || !q.id || q.defaultValue == null) continue
    if (q.type === 'text') {
      const val = String(q.defaultValue).trim()
      if (val) textAnswers[q.id] = val
    } else if (q.type === 'single') {
      const val = String(q.defaultValue).trim()
      if (val && (q.options || []).includes(val)) {
        singleMap[q.id] = val
      }
    } else if (q.type === 'multiple' && Array.isArray(q.defaultValue)) {
      const opts = q.options || []
      const matched = q.defaultValue.map((x) => String(x).trim()).filter((x) => opts.includes(x))
      if (matched.length) multiMap[q.id] = matched
    }
  }
  remainSec.value = Math.max(0, Number(props.card?.remainingSeconds ?? 1800))
}

function stopTimer() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
  if (graceTimer) {
    clearTimeout(graceTimer)
    graceTimer = null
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
        if (isRequired.value) {
          emit('expired', props.card.decisionId)
        } else {
          // 可选模式预留 3s 缓冲等待后端推送 TIMED_OUT_SOFT，若无推送再收口
          graceTimer = setTimeout(() => {
            if (props.card.status === 'PENDING') {
              emit('expired', props.card.decisionId)
            }
          }, 3000)
        }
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

watch(() => props.card.remainingSeconds, (v) => {
  if (v != null) {
    remainSec.value = Math.max(0, Number(v))
  }
})

watch(() => props.card.status, (st) => {
  if (st !== 'PENDING') {
    stopTimer()
  } else {
    startTimer()
  }
})

onMounted(() => {
  resetLocalState()
  startTimer()
})

onBeforeUnmount(stopTimer)

function optionDesc(q, opt) {
  const descs = q?.optionDescriptions
  if (!descs || typeof descs !== 'object') return ''
  return descs[opt] || ''
}

function parseOptionDisplay(opt) {
  const raw = String(opt || '')
  const match = raw.match(/^(.*?)[（(]推荐[）)]$/)
  if (match && match[1].trim()) {
    return { text: match[1].trim(), taggedRecommend: true }
  }
  return { text: raw, taggedRecommend: false }
}

function isDefaultOption(q, opt) {
  if (!q || q.defaultValue == null) return false
  if (Array.isArray(q.defaultValue)) {
    return q.defaultValue.map((x) => String(x).trim()).includes(String(opt).trim())
  }
  return String(q.defaultValue).trim() === String(opt).trim()
}

function isRecommendOption(q, opt) {
  return parseOptionDisplay(opt).taggedRecommend || (!isRequired.value && isDefaultOption(q, opt))
}

function isDefaultOptionTag(q, opt) {
  return isRequired.value && isDefaultOption(q, opt) && !parseOptionDisplay(opt).taggedRecommend
}

/** 按选项文案长度与副标题自动选择排列密度：chips 流式胶囊 | grid2 2列网格 | list 单列 */
function questionLayoutMode(q) {
  if (!q || q.type === 'text') return 'text'
  const opts = q.options || []
  const hasDesc = opts.some((opt) => Boolean(optionDesc(q, opt)))
  const maxLen = opts.reduce((m, opt) => Math.max(m, parseOptionDisplay(opt).text.length), 0)
  if (props.inSidebar || maxLen > 24) return 'list'
  if (!hasDesc && maxLen <= 12) return 'chips'
  return 'grid2'
}

function optionContainerClass(q) {
  const mode = questionLayoutMode(q)
  const count = (q?.options || []).length
  const scrollCls = count > 6 ? 'thin-scroll max-h-60 overflow-y-auto pr-0.5' : ''
  if (mode === 'chips') {
    return `flex flex-wrap items-center gap-2 ${scrollCls}`
  }
  if (mode === 'grid2') {
    return `grid grid-cols-1 sm:grid-cols-2 gap-2 ${scrollCls}`
  }
  return `space-y-2 ${scrollCls}`
}

function optionItemClass(q, opt) {
  const mode = questionLayoutMode(q)
  const selected = isOptionSelected(q, opt)
  const colorCls = selected
    ? 'border-blue-500 bg-blue-50/80 text-blue-900 font-medium'
    : 'border-gray-200 bg-white text-gray-700 hover:border-blue-300 hover:bg-gray-50'
  if (mode === 'chips') {
    return `inline-flex items-center gap-2 rounded-lg px-3 py-1.5 text-xs ${colorCls}`
  }
  return `flex items-start gap-2.5 rounded-lg px-3 py-2 text-xs ${colorCls}`
}

function filteredOptionsFor(q) {
  const opts = q?.options || []
  const kw = String(searchKeywords[q?.id] || '').trim().toLowerCase()
  if (!kw) return opts
  const descs = q?.optionDescriptions || {}
  return opts.filter((opt) => {
    const desc = String(descs[opt] || '').toLowerCase()
    return String(opt).toLowerCase().includes(kw) || desc.includes(kw)
  })
}

const wrapperClass = computed(() => {
  if (isPendingActive.value) {
    return props.highlighted
      ? 'border-blue-400 bg-white shadow-md ring-2 ring-blue-300/70'
      : 'border-blue-200 bg-white shadow-sm'
  }
  if (props.card.status === 'ANSWERED') {
    return 'border-blue-200 bg-blue-50/50'
  }
  return 'border-gray-200 bg-gray-50/70'
})

function questionTypeBadge(q) {
  if (!q) return '单选'
  if (q.type === 'multiple') {
    const cnt = selectedMultiCount(q)
    return cnt > 0 ? `多选 · 已选 ${cnt} 项` : '多选'
  }
  if (q.type === 'text') return '填空'
  return '单选'
}

function shortStepTitle(q, idx) {
  const title = String(q?.title || `第 ${idx + 1} 题`).trim()
  return title.length > 14 ? `${title.slice(0, 14)}…` : title
}

function isQuestionAnswered(q) {
  if (!q || !q.id) return false
  if (q.type === 'text') return Boolean((textAnswers[q.id] || '').trim())
  if (q.type === 'multiple') {
    return (multiMap[q.id] || []).some((v) => v !== '__CUSTOM__' || Boolean((customInputs[q.id] || '').trim()))
  }
  const sel = singleMap[q.id]
  return Boolean(sel) && (sel !== '__CUSTOM__' || Boolean((customInputs[q.id] || '').trim()))
}

function stepPillClass(q, idx) {
  if (idx === currentStep.value) {
    return 'border-blue-300 bg-blue-50 font-medium text-blue-700'
  }
  if (isQuestionAnswered(q)) {
    return 'border-emerald-200 bg-white text-gray-700 hover:border-blue-200'
  }
  return 'border-gray-200 bg-white text-gray-500 hover:border-gray-300'
}

function isOptionSelected(q, opt) {
  if (!q) return false
  if (q.type === 'multiple') return isMultiChecked(q.id, opt)
  return singleSelected(q.id) === opt
}

function singleSelected(qid) {
  return singleMap[qid] || ''
}

function setSingle(qid, val) {
  singleMap[qid] = val
}

function isMultiChecked(qid, val) {
  const arr = multiMap[qid] || []
  return arr.includes(val)
}

function ensureMultiChecked(qid, val) {
  const arr = multiMap[qid] || []
  if (!arr.includes(val)) multiMap[qid] = [...arr, val]
}

function toggleMulti(qid, val) {
  const arr = multiMap[qid] || []
  if (arr.includes(val)) {
    multiMap[qid] = arr.filter((x) => x !== val)
  } else {
    multiMap[qid] = [...arr, val]
  }
}

function selectedMultiCount(q) {
  return (multiMap[q?.id] || []).length
}

function isAllFilteredSelected(q) {
  const visible = filteredOptionsFor(q)
  if (!visible.length) return false
  const cur = new Set(multiMap[q.id] || [])
  return visible.every((opt) => cur.has(opt))
}

function toggleSelectAllMulti(q) {
  const visible = filteredOptionsFor(q)
  if (!visible.length) return
  const cur = new Set(multiMap[q.id] || [])
  if (visible.every((opt) => cur.has(opt))) {
    visible.forEach((opt) => cur.delete(opt))
  } else {
    visible.forEach((opt) => cur.add(opt))
  }
  multiMap[q.id] = Array.from(cur)
}

function clearMulti(q) {
  multiMap[q.id] = []
  customExpanded[q.id] = false
}

function selectedMultiChips(q) {
  const arr = multiMap[q?.id] || []
  return arr.map((key) => {
    if (key === '__CUSTOM__') {
      const txt = (customInputs[q.id] || '').trim()
      return { key, label: txt ? `自定义：${txt}` : '自定义补充' }
    }
    return { key, label: parseOptionDisplay(key).text }
  })
}

function removeMultiChip(qid, key) {
  multiMap[qid] = (multiMap[qid] || []).filter((x) => x !== key)
  if (key === '__CUSTOM__') customExpanded[qid] = false
}

function isCustomSelected(q) {
  if (!q) return false
  return q.type === 'multiple' ? isMultiChecked(q.id, '__CUSTOM__') : singleSelected(q.id) === '__CUSTOM__'
}

function isCustomActiveOrExpanded(q) {
  return Boolean(customExpanded[q.id]) || isCustomSelected(q) || Boolean((customInputs[q.id] || '').trim())
}

function ensureCustomSelected(q) {
  if (q.type === 'multiple') {
    ensureMultiChecked(q.id, '__CUSTOM__')
  } else {
    setSingle(q.id, '__CUSTOM__')
  }
}

function toggleCustomOption(q) {
  if (q.type === 'multiple') {
    toggleMulti(q.id, '__CUSTOM__')
  } else {
    setSingle(q.id, '__CUSTOM__')
  }
}

function setCustomInputRef(qid, el) {
  if (el) customInputRefs[qid] = el
}

function activateCustomInput(q) {
  customExpanded[q.id] = true
  ensureCustomSelected(q)
  nextTick(() => {
    customInputRefs[q.id]?.focus?.()
  })
}

function collapseCustomInput(q) {
  customExpanded[q.id] = false
  if (q.type === 'multiple') {
    multiMap[q.id] = (multiMap[q.id] || []).filter((x) => x !== '__CUSTOM__')
  } else if (singleMap[q.id] === '__CUSTOM__') {
    delete singleMap[q.id]
  }
}

function buildAnswersPayload() {
  const out = {}
  for (const q of questions.value) {
    const qid = q.id
    if (q.type === 'text') {
      out[qid] = (textAnswers[qid] || '').trim()
    } else if (q.type === 'multiple') {
      const arr = [...(multiMap[qid] || [])]
      const idx = arr.indexOf('__CUSTOM__')
      if (idx >= 0) {
        const custom = (customInputs[qid] || '').trim()
        arr.splice(idx, 1, ...(custom ? [custom] : []))
      }
      out[qid] = arr
    } else {
      const sel = singleMap[qid] || ''
      out[qid] = sel === '__CUSTOM__' ? (customInputs[qid] || '').trim() : sel
    }
  }
  return out
}

function formatSavedAnswer(qid) {
  const ans = props.card?.answerJson
  if (!ans || typeof ans !== 'object') return '—'
  const v = ans[qid]
  if (Array.isArray(v)) return v.length ? v.join('、') : '未选择'
  return v || '未填写'
}

function onEnterKey(e) {
  if (!isPendingActive.value || submitting.value || e.isComposing) return
  const tag = e.target?.tagName
  if (tag === 'TEXTAREA' || tag === 'INPUT' || tag === 'BUTTON') return
  e.preventDefault()
  if (!isFlatMode.value && currentStep.value < questions.value.length - 1) {
    currentStep.value++
  } else {
    submitAnswers()
  }
}

async function submitAnswers() {
  if (!questions.value.length || !isPendingActive.value) return
  for (let i = 0; i < questions.value.length; i++) {
    const q = questions.value[i]
    const qid = q.id
    if (q.type === 'single' && singleMap[qid] === '__CUSTOM__' && !(customInputs[qid] || '').trim()) {
      if (!isFlatMode.value) currentStep.value = i
      ElMessage.warning(`请填写第 ${i + 1} 题的自定义内容`)
      return
    }
    if (q.type === 'multiple' && isMultiChecked(qid, '__CUSTOM__') && !(customInputs[qid] || '').trim()) {
      if (!isFlatMode.value) currentStep.value = i
      ElMessage.warning(`请填写第 ${i + 1} 题的自定义内容`)
      return
    }
  }
  const answers = buildAnswersPayload()
  const hasAny = Object.values(answers).some((v) => (Array.isArray(v) ? v.length > 0 : Boolean(v)))
  if (!hasAny) {
    ElMessage.warning(isRequired.value ? '请至少选择或填写一项内容' : '请至少填写一题回答，或点击「跳过，按默认继续」')
    return
  }
  await sendDecide('SUBMIT_ANSWERS', answers)
}

async function submitSkip() {
  if (isRequired.value) return
  await sendDecide('SKIP_QUESTION', null)
}

async function submitAbort() {
  if (!isRequired.value) return
  await sendDecide('ABORTED', null)
}

async function sendDecide(option, answerJson) {
  if (submitting.value || !isPendingActive.value) return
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
    ElMessage.error(msg)
  } finally {
    submitting.value = false
    activeOption.value = ''
  }
}
</script>
