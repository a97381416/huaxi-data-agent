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
        <span v-if="badge" class="rounded-full border border-amber-200 bg-amber-50 px-1.5 py-px text-[10.5px] font-medium text-amber-700">
          {{ badge }}
        </span>
        <span
          v-if="rewritten"
          class="rounded-full border border-blue-200 bg-blue-50 px-1.5 py-px text-[10.5px] font-medium text-blue-700"
          title="系统已自动注入数据权限过滤或安全 LIMIT 条件"
        >
          含权限/LIMIT 改写
        </span>
      </div>

      <div class="flex flex-wrap items-center gap-1.5">
        <button
          v-if="rewritten && compareSql"
          type="button"
          class="rounded border px-1.5 py-0.5 text-[11px] transition-colors"
          :class="showCompare ? 'border-blue-300 bg-blue-50 font-semibold text-blue-600' : 'border-gray-200 bg-white text-gray-600 hover:border-blue-300 hover:text-blue-600'"
          @click="showCompare = !showCompare"
        >
          {{ showCompare ? '收起入参对比' : '对比模型原始 SQL' }}
        </button>

        <div class="inline-flex rounded border border-gray-200 bg-white p-0.5 text-[11px]">
          <button
            type="button"
            class="rounded px-1.5 py-px transition-colors"
            :class="!compactMode ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
            @click="compactMode = false"
          >
            格式化
          </button>
          <button
            type="button"
            class="rounded px-1.5 py-px transition-colors"
            :class="compactMode ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
            @click="compactMode = true"
          >
            单行
          </button>
        </div>

        <button
          type="button"
          class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] font-medium text-blue-600 hover:border-blue-300 hover:bg-blue-50"
          @click="copySql(displaySql, '已复制 SQL')"
        >
          复制 SQL
        </button>
      </div>
    </div>

    <!-- 主 SQL 代码区（行号 + 语法高亮） -->
    <div
      class="thin-scroll max-h-[280px] overflow-auto py-2 font-mono text-[11.5px] leading-[1.6]"
      :class="isError ? 'bg-red-50/30' : 'bg-slate-50/70'"
    >
      <div
        v-for="(lineHtml, idx) in sqlLines"
        :key="idx"
        class="flex px-2 hover:bg-blue-50/40"
      >
        <span class="mr-3 w-7 shrink-0 select-none text-right text-[10.5px] text-gray-400">{{ idx + 1 }}</span>
        <span class="min-w-0 flex-1 whitespace-pre-wrap break-words text-gray-800" v-html="lineHtml || ' '"></span>
      </div>
    </div>

    <!-- 模型原始入参 SQL 对比区（按需展开） -->
    <div v-if="showCompare && compareSql" class="border-t border-blue-100 bg-blue-50/30">
      <div class="flex items-center justify-between border-b border-blue-100 px-3 py-1 text-[11px] text-blue-700">
        <span class="font-semibold">模型原始入参 SQL（改写前）</span>
        <button
          type="button"
          class="rounded px-1.5 py-px text-[11px] font-medium text-blue-600 hover:bg-blue-100/60"
          @click="copySql(formattedCompareSql, '已复制模型原始 SQL')"
        >
          复制原始 SQL
        </button>
      </div>
      <div class="thin-scroll max-h-[180px] overflow-auto py-2 font-mono text-[11.5px] leading-[1.6]">
        <div
          v-for="(lineHtml, idx) in compareSqlLines"
          :key="idx"
          class="flex px-2 hover:bg-blue-50/50"
        >
          <span class="mr-3 w-7 shrink-0 select-none text-right text-[10.5px] text-gray-400">{{ idx + 1 }}</span>
          <span class="min-w-0 flex-1 whitespace-pre-wrap break-words text-gray-700" v-html="lineHtml || ' '"></span>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { formatSql, highlightSqlLines } from '@/utils/sqlFormatter'

const props = defineProps({
  sql: { type: String, required: true },
  compareSql: { type: String, default: '' },
  rewritten: { type: Boolean, default: false },
  title: { type: String, default: '执行的 SQL' },
  badge: { type: String, default: '' },
  isError: { type: Boolean, default: false }
})

const compactMode = ref(true) // 默认单行展示，格式化按需切换
const showCompare = ref(false)

watch(
  () => props.sql,
  () => {
    compactMode.value = true
    showCompare.value = false
  }
)

const displaySql = computed(() => formatSql(props.sql, { compact: compactMode.value }))
const sqlLines = computed(() => highlightSqlLines(displaySql.value))

const formattedCompareSql = computed(() => formatSql(props.compareSql, { compact: compactMode.value }))
const compareSqlLines = computed(() => highlightSqlLines(formattedCompareSql.value))

async function copySql(text, msg) {
  try {
    await navigator.clipboard.writeText(String(text ?? ''))
    ElMessage.success(msg)
  } catch {
    ElMessage.error('复制失败，请手动选择文本复制')
  }
}
</script>

<style scoped>
:deep(.hl-keyword) {
  color: #4f46e5;
  font-weight: 600;
}
:deep(.hl-fn) {
  color: #0284c7;
}
:deep(.hl-string) {
  color: #059669;
}
:deep(.hl-ident) {
  color: #0369a1;
}
:deep(.hl-number) {
  color: #d97706;
}
:deep(.hl-comment) {
  color: #94a3b8;
  font-style: italic;
}
</style>
