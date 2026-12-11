<template>
  <div class="overflow-hidden rounded-lg border border-gray-200 bg-white">
    <!-- 顶部栏 -->
    <div class="flex flex-wrap items-center justify-between gap-2 border-b border-gray-100 bg-gray-50 px-3 py-1.5">
      <div class="flex min-w-0 items-center gap-1.5">
        <span class="text-xs font-semibold text-gray-700">{{ title }}</span>
        <span v-if="!empty" class="rounded bg-gray-100 px-1.5 py-px font-mono text-[10.5px] text-gray-600">
          {{ countLabel }}
        </span>
      </div>

      <div v-if="!empty && rows.length" class="flex flex-wrap items-center gap-1.5">
        <div class="flex h-6 items-center gap-1 rounded border border-gray-200 bg-white px-1.5">
          <span class="text-[11px] text-gray-400">🔍</span>
          <input
            v-model="filterText"
            placeholder="过滤当前行"
            class="w-24 border-none bg-transparent text-[11px] text-gray-700 outline-none"
          />
          <span v-if="filterText.trim()" class="font-mono text-[10px] text-blue-600">
            {{ filteredRows.length }}/{{ rows.length }}
          </span>
          <button
            v-if="filterText"
            type="button"
            class="text-[10px] text-gray-400 hover:text-gray-600"
            @click="filterText = ''"
          >
            ✕
          </button>
        </div>

        <button
          type="button"
          class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] font-medium text-blue-600 hover:border-blue-300 hover:bg-blue-50"
          title="复制为制表符分隔格式，可直接粘贴到 Excel"
          @click="copyTsv"
        >
          复制 TSV
        </button>
        <button
          type="button"
          class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] text-gray-600 hover:border-blue-300 hover:text-blue-600"
          @click="fullscreen = true"
        >
          ⛶ 放大
        </button>
      </div>
    </div>

    <!-- 空结果集态 -->
    <div v-if="empty" class="py-5">
      <el-empty :description="emptyText" :image-size="48" />
    </div>

    <!-- 表格主体（提示：单击单元格可复制值） -->
    <div v-else class="w-full overflow-hidden">
      <el-table
        :data="filteredRows"
        size="small"
        border
        stripe
        max-height="310"
        class="w-full text-xs"
        empty-text="当前过滤条件下无匹配行"
        @cell-click="handleCellClick"
      >
        <el-table-column type="index" label="#" width="46" align="center" fixed="left" />
        <el-table-column
          v-for="col in columnSpecs"
          :key="col.name"
          :prop="col.name"
          :label="col.name"
          :min-width="col.minWidth"
          show-overflow-tooltip
        >
          <template #default="{ row }">
            <span v-if="isNullCell(row[col.name])" class="font-mono text-[11px] italic text-gray-400">NULL</span>
            <span
              v-else-if="isMaskedCell(row[col.name])"
              class="rounded bg-amber-50 px-1 py-px font-mono text-[11px] text-amber-700"
              title="敏感字段已由系统脱敏"
            >
              ********
            </span>
            <span
              v-else
              class="cursor-pointer font-mono text-[11.5px] text-gray-800"
              title="点击复制该单元格值"
            >
              {{ row[col.name] }}
            </span>
          </template>
        </el-table-column>
      </el-table>
      <div class="flex items-center justify-between border-t border-gray-100 bg-gray-50/70 px-3 py-1 text-[11px] text-gray-400">
        <span>点击任意单元格可快速复制值；宽表支持横向滚动或点击「⛶ 放大」全屏查看</span>
        <span v-if="totalRows != null && totalRows > rows.length" class="font-medium text-amber-600">
          上下文仅预览前 {{ rows.length }} / 共 {{ totalRows }} 行
        </span>
      </div>
    </div>

    <!-- 全屏宽表格弹窗 -->
    <el-dialog
      v-model="fullscreen"
      :title="`${title}（${countLabel}）`"
      width="920px"
      top="4vh"
      append-to-body
      destroy-on-close
    >
      <div class="mb-2.5 flex flex-wrap items-center justify-between gap-2">
        <div class="flex items-center gap-2">
          <el-input
            v-model="filterText"
            size="small"
            clearable
            placeholder="搜索任意列数据..."
            style="width: 240px"
          />
          <span v-if="filterText.trim()" class="text-xs text-blue-600">
            匹配 {{ filteredRows.length }} / {{ rows.length }} 行
          </span>
        </div>
        <el-button size="small" type="primary" plain @click="copyTsv">复制 TSV（粘贴到 Excel）</el-button>
      </div>
      <el-table
        :data="filteredRows"
        size="small"
        border
        stripe
        max-height="65vh"
        class="w-full"
        @cell-click="handleCellClick"
      >
        <el-table-column type="index" label="#" width="50" align="center" fixed="left" />
        <el-table-column
          v-for="col in columnSpecs"
          :key="col.name"
          :prop="col.name"
          :label="col.name"
          :min-width="col.minWidth"
          show-overflow-tooltip
        >
          <template #default="{ row }">
            <span v-if="isNullCell(row[col.name])" class="font-mono text-xs italic text-gray-400">NULL</span>
            <span v-else-if="isMaskedCell(row[col.name])" class="rounded bg-amber-50 px-1 py-px font-mono text-xs text-amber-700">
              ********
            </span>
            <span v-else class="cursor-pointer font-mono text-xs text-gray-800">{{ row[col.name] }}</span>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { rowsToTsv } from '@/utils/sqlTraceParser'

const props = defineProps({
  columns: { type: Array, default: () => [] },
  rows: { type: Array, default: () => [] },
  totalRows: { type: Number, default: null },
  empty: { type: Boolean, default: false },
  emptyText: { type: String, default: '查询成功，返回 0 行数据' },
  title: { type: String, default: 'SQL 查询结果' }
})

const filterText = ref('')
const fullscreen = ref(false)

watch(
  () => [props.columns, props.rows],
  () => {
    filterText.value = ''
    fullscreen.value = false
  }
)

const countLabel = computed(() => {
  const shown = props.rows.length
  const total = props.totalRows
  const cols = props.columns.length
  if (total != null && total > shown) {
    return `预览 ${shown} / 共 ${total} 行 · ${cols} 列`
  }
  return `${shown} 行 · ${cols} 列`
})

const filteredRows = computed(() => {
  const q = filterText.value.trim().toLowerCase()
  if (!q) return props.rows
  return props.rows.filter((row) =>
    props.columns.some((col) => String(row[col] ?? '').toLowerCase().includes(q))
  )
})

/** 按表头及前 5 行值估算合理列宽（100px ~ 220px） */
const columnSpecs = computed(() =>
  props.columns.map((name) => {
    let maxLen = name.length
    const sample = props.rows.slice(0, 5)
    for (const r of sample) {
      const v = String(r[name] ?? '')
      if (v.length > maxLen) maxLen = v.length
    }
    const px = Math.min(220, Math.max(100, maxLen * 8 + 26))
    return { name, minWidth: px }
  })
)

function isNullCell(val) {
  return val == null || val === 'NULL'
}

function isMaskedCell(val) {
  return val === '********'
}

async function copyTsv() {
  const tsv = rowsToTsv(props.columns, filteredRows.value)
  try {
    await navigator.clipboard.writeText(tsv)
    ElMessage.success(`已复制 ${filteredRows.value.length} 行 TSV 数据`)
  } catch {
    ElMessage.error('复制失败，请手动选择复制')
  }
}

async function handleCellClick(row, column) {
  if (!column?.property) return
  const val = row[column.property]
  if (val == null) return
  try {
    await navigator.clipboard.writeText(String(val))
    ElMessage.success(`已复制 ${column.property} 值`)
  } catch {
    // 忽略剪贴板无权限时的静默点击
  }
}
</script>
