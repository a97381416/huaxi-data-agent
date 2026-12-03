<template>
  <el-drawer
    :model-value="visible && Boolean(entry)"
    direction="rtl"
    size="420px"
    :with-header="false"
    append-to-body
    destroy-on-close
    @close="$emit('close')"
  >
    <div v-if="entry" class="flex h-full flex-col overflow-hidden">
      <!-- 紧凑头部：标题 + 条目名 + 关闭按钮 -->
      <div class="flex shrink-0 items-start justify-between gap-3 border-b border-gray-100 pb-3">
        <div class="min-w-0 flex-1">
          <div class="flex items-center gap-2">
            <span class="text-[15px] font-semibold text-gray-900">更多字段</span>
            <span
              v-if="totalCount > 1"
              class="rounded bg-gray-100 px-1.5 py-0.5 font-mono text-[11px] text-gray-500"
            >
              {{ entryIndex + 1 }} / {{ totalCount }}
            </span>
            <span
              v-if="entry.locked"
              class="inline-flex items-center gap-1 rounded-full bg-gray-100 px-2 py-0.5 text-[11px] text-gray-500"
            >
              <el-icon :size="11"><Lock /></el-icon>
              <span>已审核锁定</span>
            </span>
          </div>
          <div class="mt-1 flex items-center gap-2 text-xs text-gray-500">
            <span class="truncate" :title="`${entryIndex + 1}. ${entry.category}`">
              {{ entryIndex + 1 }}. {{ entry.category }}
            </span>
            <span class="shrink-0 rounded bg-gray-100 px-1.5 py-0.5 text-[11px] text-gray-600">
              {{ statusText }}
            </span>
          </div>
        </div>
        <button
          type="button"
          class="shrink-0 rounded-lg p-1 text-gray-400 transition-colors hover:bg-gray-100 hover:text-gray-700"
          aria-label="关闭"
          @click="$emit('close')"
        >
          <el-icon :size="16"><Close /></el-icon>
        </button>
      </div>

      <!-- 表单主体 -->
      <div class="thin-scroll min-h-0 flex-1 overflow-y-auto pt-5 pr-1">
        <el-form label-width="76px" label-position="left" class="space-y-1">
          <el-form-item label="可选附件">
            <div
              class="flex w-full items-center justify-between gap-2 rounded-lg border border-dashed border-gray-200 bg-gray-50/60 px-3 py-1.5 text-xs"
            >
              <div class="min-w-0 flex-1">
                <span v-if="attUploading" class="text-blue-600">上传附件中…</span>
                <div v-else-if="entry.attachmentName" class="flex min-w-0 items-center gap-1.5">
                  <el-icon :size="14" class="shrink-0 text-blue-600"><Paperclip /></el-icon>
                  <span class="truncate font-medium text-gray-800" :title="entry.attachmentName">
                    {{ entry.attachmentName }}
                  </span>
                  <button
                    v-if="!isReadonly"
                    type="button"
                    class="shrink-0 text-gray-400 hover:text-red-500"
                    @click="$emit('clear-attachment', entry)"
                  >
                    移除
                  </button>
                </div>
                <span v-else class="text-gray-400">未上传附件</span>
              </div>
              <label
                v-if="!isReadonly && !attUploading"
                class="shrink-0 cursor-pointer rounded-lg border border-gray-200 bg-white px-2.5 py-1 text-xs leading-tight text-gray-700 hover:bg-gray-50"
              >
                上传附件
                <input type="file" class="hidden" @change="onFilePicked" />
              </label>
            </div>
          </el-form-item>

          <el-form-item label="提供人">
            <el-input
              :model-value="entry.provider"
              placeholder="选填，如：张三"
              :disabled="isReadonly"
              maxlength="100"
              @update:model-value="(val) => emitField('provider', val)"
            />
          </el-form-item>

          <el-form-item label="提供时间">
            <el-date-picker
              :model-value="entry.providerTime"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="选择日期"
              style="width: 100%"
              :disabled="isReadonly"
              @update:model-value="(val) => emitField('providerTime', val || '')"
            />
          </el-form-item>

          <el-form-item label="备注">
            <el-input
              :model-value="entry.description"
              type="textarea"
              :autosize="{ minRows: 4, maxRows: 8 }"
              resize="none"
              placeholder="选填备注"
              :disabled="isReadonly"
              maxlength="2000"
              @update:model-value="(val) => emitField('description', val)"
            />
          </el-form-item>
        </el-form>
      </div>
    </div>

    <template #footer>
      <div class="flex items-center justify-between gap-2 border-t border-gray-100 pt-3">
        <div class="flex items-center gap-2">
          <template v-if="totalCount > 1">
            <el-button size="small" :disabled="!canPrev" @click="$emit('prev')">
              ‹ 上一项
            </el-button>
            <el-button size="small" :disabled="!canNext" @click="$emit('next')">
              下一项 ›
            </el-button>
          </template>
          <span v-else class="text-xs text-gray-400">
            {{ isReadonly ? '当前仅支持查看' : '修改实时同步至当前草稿' }}
          </span>
        </div>
        <el-button size="small" type="primary" @click="$emit('close')">
          完成
        </el-button>
      </div>
    </template>
  </el-drawer>
</template>

<script setup>
import { computed } from 'vue'
import { Close, Lock, Paperclip } from '@element-plus/icons-vue'

const STATUS_LABEL_MAP = {
  '-1': '待上传',
  '0': '已取得',
  '1': '空缺',
  '2': '不涉及',
  '3': '其他'
}

const props = defineProps({
  visible: { type: Boolean, default: false },
  entry: { type: Object, default: null },
  entryIndex: { type: Number, default: 0 },
  totalCount: { type: Number, default: 0 },
  submitting: { type: Boolean, default: false },
  attUploading: { type: Boolean, default: false },
  canPrev: { type: Boolean, default: false },
  canNext: { type: Boolean, default: false }
})

const emit = defineEmits([
  'close',
  'prev',
  'next',
  'update-field',
  'pick-attachment',
  'clear-attachment'
])

const isReadonly = computed(() => Boolean(props.entry?.locked || props.submitting))

const statusText = computed(() => {
  const key = String(props.entry?.notApplicable ?? -1)
  return STATUS_LABEL_MAP[key] || '待上传'
})

function emitField(field, value) {
  if (!props.entry || isReadonly.value) return
  emit('update-field', { entry: props.entry, field, value })
}

function onFilePicked(e) {
  const file = e.target.files?.[0]
  e.target.value = ''
  if (file && props.entry) {
    emit('pick-attachment', { entry: props.entry, file })
  }
}
</script>
