<template>
  <div
    class="overflow-hidden rounded-lg border bg-white"
    :class="isError ? 'border-red-200' : 'border-gray-200'"
  >
    <!-- 顶部栏 -->
    <div
      class="flex flex-wrap items-center justify-between gap-2 border-b px-3 py-1.5"
      :class="isError ? 'border-red-100 bg-red-50/70' : 'border-gray-100 bg-gray-50'"
    >
      <div class="flex min-w-0 items-center gap-1.5">
        <span class="text-xs font-semibold" :class="isError ? 'text-red-700' : 'text-gray-700'">{{ title }}</span>
        <span
          v-if="parsed.state !== JSON_PAYLOAD_STATES.EMPTY"
          class="rounded bg-gray-100 px-1.5 py-px font-mono text-[10.5px] text-gray-500"
        >
          {{ formatBytesSize(parsed.charCount) }}
        </span>
        <span
          v-if="parsed.unwrapLayers > 0"
          class="rounded bg-amber-50 px-1.5 py-px text-[10.5px] text-amber-600"
          title="已自动解开链路传输时的 JSON 字符串编码"
        >
          已解包 {{ parsed.unwrapLayers }} 层编码
        </span>
      </div>

      <!-- 工具条（非空时展示） -->
      <div v-if="parsed.state !== JSON_PAYLOAD_STATES.EMPTY" class="flex flex-wrap items-center gap-1.5">
        <!-- 关键字过滤 -->
        <div
          v-if="parsed.state === JSON_PAYLOAD_STATES.VALID_JSON || parsed.state === JSON_PAYLOAD_STATES.TRUNCATED_JSON"
          class="flex h-6 items-center gap-1 rounded border border-gray-200 bg-white px-1.5"
        >
          <span class="text-[11px] text-gray-400">🔍</span>
          <input
            v-model="searchQuery"
            placeholder="搜字段/值"
            class="w-24 border-none bg-transparent text-[11px] text-gray-700 outline-none"
          />
          <span v-if="searchQuery.trim() && viewMode !== 'tree'" class="font-mono text-[10px] text-blue-600">
            {{ matchLineCount }} 行
          </span>
          <button
            v-if="searchQuery"
            type="button"
            class="text-[10px] text-gray-400 hover:text-gray-600"
            @click="searchQuery = ''"
          >
            ✕
          </button>
        </div>

        <!-- 视图切换分段器 -->
        <div
          v-if="parsed.state === JSON_PAYLOAD_STATES.VALID_JSON || parsed.state === JSON_PAYLOAD_STATES.TRUNCATED_JSON"
          class="inline-flex rounded border border-gray-200 bg-white p-0.5 text-[11px]"
        >
          <button
            type="button"
            class="rounded px-1.5 py-px transition-colors"
            :class="viewMode === 'pretty' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
            @click="viewMode = 'pretty'"
          >
            格式化
          </button>
          <el-tooltip
            :disabled="parsed.state === JSON_PAYLOAD_STATES.VALID_JSON"
            content="报文因超过 64KB 被截断，无法解析为完整结构树"
            placement="top"
          >
            <button
              type="button"
              class="rounded px-1.5 py-px transition-colors"
              :disabled="parsed.state !== JSON_PAYLOAD_STATES.VALID_JSON"
              :class="parsed.state !== JSON_PAYLOAD_STATES.VALID_JSON
                ? 'cursor-not-allowed text-gray-300'
                : viewMode === 'tree'
                  ? 'bg-blue-50 font-semibold text-blue-600'
                  : 'text-gray-500 hover:text-gray-800'"
              @click="parsed.state === JSON_PAYLOAD_STATES.VALID_JSON && (viewMode = 'tree')"
            >
              结构树
            </button>
          </el-tooltip>
          <button
            type="button"
            class="rounded px-1.5 py-px transition-colors"
            :class="viewMode === 'raw' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
            @click="viewMode = 'raw'"
          >
            原文
          </button>
        </div>

        <!-- 结构树全展/全折 -->
        <template v-if="viewMode === 'tree' && parsed.state === JSON_PAYLOAD_STATES.VALID_JSON">
          <button
            type="button"
            class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] text-gray-600 hover:border-blue-300 hover:text-blue-600"
            @click="toggleExpandAll(true)"
          >
            全展开
          </button>
          <button
            type="button"
            class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] text-gray-600 hover:border-blue-300 hover:text-blue-600"
            @click="toggleExpandAll(false)"
          >
            全折叠
          </button>
        </template>

        <button
          type="button"
          class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] text-gray-600 hover:border-blue-300 hover:text-blue-600"
          @click="fullHeight = !fullHeight"
        >
          {{ fullHeight ? '收起高度' : '展开全高' }}
        </button>

        <button
          type="button"
          class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] font-medium text-blue-600 hover:border-blue-300 hover:bg-blue-50"
          @click="copyContent"
        >
          复制
        </button>
      </div>
    </div>

    <!-- 64KB 截断告警条 -->
    <div
      v-if="truncated"
      class="flex items-center gap-1.5 border-b border-amber-100 bg-amber-50 px-3 py-1.5 text-[11.5px] text-amber-700"
    >
      <span>⚠</span>
      <span>报文超过 64KB 采集上限已截断，仅展示已落库部分；{{ parsed.state === JSON_PAYLOAD_STATES.TRUNCATED_JSON ? '格式化视图已尽力对齐缩进。' : '' }}</span>
    </div>

    <!-- 空状态 -->
    <div v-if="parsed.state === JSON_PAYLOAD_STATES.EMPTY" class="bg-gray-50/50 px-3 py-4 text-center text-xs text-gray-400">
      {{ emptyText }}
    </div>

    <!-- 内容区 -->
    <div
      v-else
      class="thin-scroll overflow-auto font-mono text-[11.5px] leading-[1.6]"
      :class="isError ? 'bg-red-50/30' : 'bg-slate-50/60'"
      :style="fullHeight ? undefined : { maxHeight }"
    >
      <!-- 结构树模式 -->
      <div v-if="viewMode === 'tree' && parsed.state === JSON_PAYLOAD_STATES.VALID_JSON" class="p-2.5">
        <JsonTree
          :data="parsed.treeData"
          root-key="root"
          :expand-depth="treeExpandDepth"
          :expand-control-version="expandVersion"
          :expand-all-mode="expandAllMode"
          :search-keyword="searchQuery"
        />
      </div>

      <!-- 格式化高亮模式（带行号） -->
      <div v-else-if="viewMode === 'pretty' && (parsed.state === JSON_PAYLOAD_STATES.VALID_JSON || parsed.state === JSON_PAYLOAD_STATES.TRUNCATED_JSON)" class="py-2">
        <div
          v-for="(lineHtml, idx) in prettyLines"
          :key="idx"
          class="flex px-2 hover:bg-blue-50/40"
          :class="isLineMatched(idx) ? 'bg-amber-100/60' : ''"
        >
          <span class="mr-3 w-8 shrink-0 select-none text-right text-[10.5px] text-gray-400">{{ idx + 1 }}</span>
          <span class="min-w-0 flex-1 whitespace-pre-wrap break-all text-gray-800" v-html="lineHtml || ' '"></span>
        </div>
        <div v-if="truncatedLinesHint" class="border-t border-gray-200 px-3 py-1.5 text-[11px] text-gray-500">
          {{ truncatedLinesHint }}
        </div>
      </div>

      <!-- 原文 / 纯文本降级模式 -->
      <pre v-else class="m-0 whitespace-pre-wrap break-all px-3 py-2.5 text-gray-800">{{ viewMode === 'raw' ? parsed.rawText : parsed.prettyText }}</pre>
    </div>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import JsonTree from './JsonTree.vue'
import {
  JSON_PAYLOAD_STATES,
  formatBytesSize,
  highlightJsonLines,
  inspectJsonPayload
} from '@/utils/jsonFormat'

const HIGHLIGHT_LINE_CAP = 1500

const props = defineProps({
  raw: { type: [String, Object, Number, Boolean], default: '' },
  title: { type: String, default: 'JSON 数据' },
  truncated: { type: Boolean, default: false },
  isError: { type: Boolean, default: false },
  emptyText: { type: String, default: '（无内容）' },
  defaultMode: { type: String, default: 'pretty' },
  maxHeight: { type: String, default: '380px' }
})

const viewMode = ref(props.defaultMode)
const searchQuery = ref('')
const fullHeight = ref(false)
const expandVersion = ref(0)
const expandAllMode = ref(true)

const parsed = computed(() => inspectJsonPayload(props.raw, props.truncated))

const treeExpandDepth = computed(() => (parsed.value.charCount > 16384 ? 1 : 2))

watch(
  () => [props.raw, props.truncated, props.defaultMode],
  () => {
    searchQuery.value = ''
    fullHeight.value = false
    expandVersion.value = 0
    if (parsed.value.state === JSON_PAYLOAD_STATES.VALID_JSON) {
      viewMode.value = props.defaultMode
    } else if (parsed.value.state === JSON_PAYLOAD_STATES.TRUNCATED_JSON) {
      viewMode.value = 'pretty'
    } else {
      viewMode.value = 'raw'
    }
  },
  { immediate: true }
)

const rawPrettyLines = computed(() => {
  if (!parsed.value.prettyText) return []
  return parsed.value.prettyText.split('\n')
})

const truncatedLinesHint = computed(() => {
  const total = rawPrettyLines.value.length
  if (total <= HIGHLIGHT_LINE_CAP) return ''
  return `共 ${total} 行，为保障页面流畅高亮仅渲染前 ${HIGHLIGHT_LINE_CAP} 行；点击「结构树」或「复制」可查看完整内容。`
})

const prettyLines = computed(() => {
  const src = rawPrettyLines.value.slice(0, HIGHLIGHT_LINE_CAP).join('\n')
  if (!src) return []
  return highlightJsonLines(src)
})

const matchedLineSet = computed(() => {
  const q = searchQuery.value.trim().toLowerCase()
  const set = new Set()
  if (!q) return set
  rawPrettyLines.value.slice(0, HIGHLIGHT_LINE_CAP).forEach((line, idx) => {
    if (line.toLowerCase().includes(q)) set.add(idx)
  })
  return set
})

const matchLineCount = computed(() => matchedLineSet.value.size)

function isLineMatched(idx) {
  return matchedLineSet.value.has(idx)
}

function toggleExpandAll(expand) {
  expandAllMode.value = expand
  expandVersion.value++
}

async function copyContent() {
  const text = viewMode.value === 'raw' ? parsed.value.rawText : (parsed.value.prettyText || parsed.value.rawText)
  try {
    await navigator.clipboard.writeText(String(text ?? ''))
    ElMessage.success(viewMode.value === 'raw' ? '已复制原文' : '已复制美化后的内容')
  } catch {
    ElMessage.error('复制失败，请手动选择文本复制')
  }
}
</script>

<style scoped>
:deep(.hl-key) {
  color: #be123c;
  font-weight: 500;
}
:deep(.hl-string) {
  color: #059669;
}
:deep(.hl-number) {
  color: #d97706;
}
:deep(.hl-keyword) {
  color: #4f46e5;
  font-weight: 600;
}
:deep(.hl-punct) {
  color: #64748b;
}
:deep(.hl-comment) {
  color: #94a3b8;
}
</style>
