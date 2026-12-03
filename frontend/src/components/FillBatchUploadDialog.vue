<template>
  <el-dialog
    :model-value="visible"
    title="批量上传（自动匹配类别）"
    width="640px"
    append-to-body
    destroy-on-close
    :close-on-click-modal="!uploading"
    :close-on-press-escape="!uploading"
    @close="handleClose"
  >
    <div class="space-y-3">
      <div class="flex flex-wrap items-center justify-between gap-2 text-xs text-gray-500">
        <span>系统已按文件名相似度推荐目标类别，您可手动调整或跳过：</span>
        <label class="inline-flex cursor-pointer items-center gap-1.5 text-gray-700 select-none">
          <input
            v-model="autoPolish"
            type="checkbox"
            class="accent-blue-600"
            :disabled="uploading"
          />
          <span>上传后后台自动润色摘要</span>
        </label>
      </div>

      <div class="thin-scroll max-h-80 space-y-2 overflow-y-auto pr-1">
        <div
          v-for="item in rows"
          :key="item.uid"
          class="flex items-center gap-3 rounded-lg border border-gray-200 bg-white px-3 py-2"
        >
          <div class="min-w-0 flex-1">
            <div class="truncate text-xs font-medium text-gray-800" :title="item.file.name">
              {{ item.file.name }}
            </div>
            <div class="mt-0.5 text-[11px] text-gray-400">
              {{ formatSize(item.file.size) }}
              <span v-if="item.status === 'uploading'" class="ml-2 text-blue-600">上传中…</span>
              <span v-else-if="item.status === 'done'" class="ml-2 text-emerald-600">已上传</span>
              <span v-else-if="item.status === 'failed'" class="ml-2 text-red-500">{{ item.error }}</span>
            </div>
          </div>

          <div class="w-60 shrink-0">
            <el-select
              v-model="item.targetEntryKey"
              size="small"
              clearable
              filterable
              placeholder="请选择匹配类别（留空跳过）"
              class="w-full"
              :disabled="uploading"
            >
              <el-option
                v-for="opt in unlockedEntries"
                :key="opt.entryKey"
                :label="opt.category"
                :value="opt.entryKey"
              />
            </el-select>
          </div>
        </div>
      </div>
    </div>

    <template #footer>
      <div class="flex items-center justify-end gap-2">
        <el-button size="small" :disabled="uploading" @click="handleClose">取消</el-button>
        <el-button
          size="small"
          type="primary"
          :loading="uploading"
          :disabled="!matchedCount"
          @click="handleConfirmUpload"
        >
          上传并填入 ({{ matchedCount }})
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { uploadToMainPlatform } from '@/api/mainPlatform'

const TEMPLATE_PLACEHOLDER_RE = /X年|X月|X日|X{2,}|×{2,}|_{2,}/

const props = defineProps({
  visible: { type: Boolean, default: false },
  files: { type: Array, default: () => [] },
  entries: { type: Array, default: () => [] }
})

const emit = defineEmits(['close', 'applied'])

const rows = ref([])
const uploading = ref(false)
const autoPolish = ref(true)

const unlockedEntries = computed(() => (props.entries || []).filter((e) => !e.locked))
const matchedCount = computed(() => rows.value.filter((r) => Boolean(r.targetEntryKey)).length)

function isTemplateOrEmptySummary(entry) {
  if (!entry) return true
  const s = String(entry.summary || '').trim()
  if (!s) return true
  if (TEMPLATE_PLACEHOLDER_RE.test(s)) return true
  if (Number(entry.notApplicable) === -1 && entry._initialSummary && s === String(entry._initialSummary).trim()) {
    return true
  }
  return false
}

function normalizeName(str) {
  return String(str || '')
    .replace(/\.[^.]+$/, '')
    .toLowerCase()
    .replace(/[\s_\-—()（）【】[\]《》.、,，]+/g, '')
}

function similarity(fileName, category) {
  const a = normalizeName(fileName)
  const b = normalizeName(category)
  if (!a || !b) return 0
  if (a === b) return 1
  if (a.includes(b) || b.includes(a)) return 0.85
  const setA = new Set(a.split(''))
  const setB = new Set(b.split(''))
  let inter = 0
  for (const ch of setA) {
    if (setB.has(ch)) inter++
  }
  return (2 * inter) / (setA.size + setB.size)
}

function bestMatch(fileName) {
  let bestKey = ''
  let bestScore = 0
  for (const e of unlockedEntries.value) {
    const score = similarity(fileName, e.category)
    if (score > bestScore) {
      bestScore = score
      bestKey = e.entryKey
    }
  }
  return bestScore >= 0.3 ? bestKey : ''
}

watch(
  () => [props.visible, props.files],
  ([vis]) => {
    if (!vis) return
    rows.value = (props.files || []).map((file, idx) => ({
      uid: `${Date.now()}_${idx}`,
      file,
      targetEntryKey: bestMatch(file.name),
      status: 'pending',
      url: '',
      error: ''
    }))
  },
  { immediate: true }
)

function formatSize(bytes) {
  const n = Number(bytes || 0)
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / (1024 * 1024)).toFixed(1)} MB`
}

function handleClose() {
  if (uploading.value) return
  emit('close')
}

async function handleConfirmUpload() {
  const targets = rows.value.filter((r) => r.targetEntryKey)
  if (!targets.length) return
  const entryMap = new Map((props.entries || []).map((e) => [e.entryKey, e]))

  uploading.value = true
  const applied = []
  let failCount = 0

  await Promise.all(
    targets.map(async (item) => {
      item.status = 'uploading'
      item.error = ''
      const targetEntry = entryMap.get(item.targetEntryKey)
      try {
        const url = await uploadToMainPlatform(item.file)
        item.status = 'done'
        item.url = url
        applied.push({
          entryKey: item.targetEntryKey,
          fileUrl: url,
          fileName: item.file.name,
          file: item.file,
          shouldPolish: autoPolish.value && isTemplateOrEmptySummary(targetEntry)
        })
      } catch (err) {
        item.status = 'failed'
        item.error = err?.message || '上传失败'
        failCount++
      }
    })
  )

  uploading.value = false
  if (applied.length) {
    emit('applied', applied)
  }
  if (failCount === 0) {
    const polishTodo = applied.filter((x) => x.shouldPolish).length
    if (polishTodo > 0) {
      ElMessage.success(`已填入 ${applied.length} 个文件，后台正在为您异步润色 ${polishTodo} 条摘要`)
    } else {
      ElMessage.success(`已上传并匹配 ${applied.length} 个文件`)
    }
    emit('close')
  }
}
</script>
