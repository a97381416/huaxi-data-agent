<template>
  <div
    :id="`hitl-card-${card.decisionId}`"
    class="relative overflow-hidden transition-all duration-200"
    :class="[
      inSidebar ? 'rounded-lg border border-gray-200/80 bg-white' : 'rounded-xl border border-gray-200/80 bg-white shadow-sm',
      highlighted ? 'ring-2 ring-blue-300/70 border-blue-200' : ''
    ]"
    @dragover.prevent="onCardDragOver"
    @dragleave="onCardDragLeave"
    @drop.prevent="onDropCardFiles"
  >
    <!-- 1. 活跃待处理态 -->
    <template v-if="isPendingActive">
      <!-- 极简顶栏 + 2px 进度底线 -->
      <div class="bg-white">
        <div class="flex items-center justify-between gap-3 px-4 py-2.5">
          <div class="min-w-0 flex-1">
            <div class="truncate text-sm font-semibold text-gray-900" :title="formMeta.nodeName || '资料节点'">
              {{ formMeta.nodeName || '资料节点' }}
            </div>
            <div class="mt-0.5 flex items-center gap-1.5 text-[11px] text-gray-400">
              <span class="min-w-0 truncate" :title="breadcrumbText">{{ breadcrumbText }}</span>
              <span v-if="formMeta.docNumber" class="shrink-0 font-mono text-gray-400">
                · {{ formMeta.docNumber }}
              </span>
            </div>
          </div>

          <div class="flex shrink-0 items-center gap-2.5">
            <span
              class="font-mono text-xs font-medium"
              :class="progressPercent === 100 ? 'text-emerald-600' : 'text-gray-500'"
            >
              {{ completedCount }} / {{ entries.length }}
            </span>
            <el-button
              size="small"
              plain
              title="支持点击或直接将多个文件拖入卡片批量上传并润色摘要"
              :disabled="isSubmitting || isLoading"
              @click="triggerBatchPicker"
            >
              <el-icon class="mr-1"><Paperclip /></el-icon>
              <span>批量上传</span>
            </el-button>
            <input
              ref="batchInputRef"
              type="file"
              multiple
              class="hidden"
              @change="onBatchFilesPicked"
            />
          </div>
        </div>

        <div class="h-0.5 w-full bg-gray-100">
          <div
            class="h-full transition-all duration-300"
            :class="progressPercent === 100 ? 'bg-emerald-500' : 'bg-blue-600'"
            :style="{ width: `${progressPercent}%` }"
          />
        </div>
      </div>

      <!-- 本地草稿恢复条 -->
      <div
        v-if="pendingDraftRestore"
        class="flex items-center justify-between gap-2 border-b border-blue-100 bg-blue-50 px-4 py-1.5 text-xs text-blue-700"
      >
        <span class="min-w-0 flex-1 truncate">
          检测到本地有未暂存的草稿修改（{{ formatDraftTime(pendingDraftRestore.savedAt) }}），是否恢复？
        </span>
        <div class="flex shrink-0 items-center gap-2">
          <el-button size="small" link type="primary" @click="restoreLocalDraft">恢复</el-button>
          <el-button size="small" link @click="discardLocalDraft">丢弃</el-button>
        </div>
      </div>

      <!-- AI 预填反馈条 -->
      <div
        v-if="aiPrefillBannerCount > 0"
        class="flex items-center justify-between gap-2 border-b border-blue-100 bg-blue-50/80 px-4 py-1.5 text-xs text-blue-700"
      >
        <span class="inline-flex items-center gap-1.5">
          <el-icon :size="13"><MagicStick /></el-icon>
          <span>已智能预填 {{ aiPrefillBannerCount }} 项，核对无误后点击「暂存」即可入库</span>
        </span>
        <el-button size="small" link type="primary" :disabled="isSubmitting" @click="undoLastAiPrefill">
          撤销本次预填
        </el-button>
      </div>

      <!-- 提交失败错误条 -->
      <div
        v-if="formState === 'SUBMIT_ERROR' && submitErrorMsg"
        class="flex items-center gap-2 border-b border-red-200 bg-red-50 px-4 py-2 text-xs text-red-700"
      >
        <el-icon :size="14" class="shrink-0 text-red-500"><WarningFilled /></el-icon>
        <span class="min-w-0 flex-1 break-words">{{ submitErrorMsg }}</span>
      </div>

      <!-- 主体工作区：宽屏左右分栏（左目录 + 右固定表单），窄侧边栏自动降级为顶下拉切换 -->
      <div
        v-loading="formState === 'LOADING'"
        class="flex flex-col"
        :class="inSidebar ? '' : 'md:h-[min(380px,46vh)] md:flex-row'"
      >
        <!-- 窄侧边栏模式（方案 B 降级）：顶部步进 + 下拉选类别 -->
        <div
          v-if="inSidebar && entries.length > 0"
          class="flex items-center gap-1.5 border-b border-gray-100 bg-gray-50/70 px-2.5 py-2"
        >
          <el-button
            size="small"
            plain
            :disabled="!canStepInFiltered(-1)"
            @click="stepInFiltered(-1)"
          >
            ‹
          </el-button>
          <el-select
            :model-value="activeEntryKey"
            size="small"
            class="min-w-0 flex-1"
            placeholder="选择资料类别"
            @update:model-value="focusRow"
          >
            <el-option
              v-for="item in filteredEntries"
              :key="item.row.entryKey"
              :label="`${item.originIndex + 1}. ${item.row.category}（${collapsedStatusText(item.row)}）`"
              :value="item.row.entryKey"
            />
          </el-select>
          <el-button
            size="small"
            plain
            :disabled="!canStepInFiltered(1)"
            @click="stepInFiltered(1)"
          >
            ›
          </el-button>
        </div>

        <!-- 宽屏模式（方案 A 主推）：左侧浅灰独立滚动目录（支持 2 行折行与拖拽上传） -->
        <div
          v-if="!inSidebar"
          class="flex w-full shrink-0 flex-col border-b border-gray-100 bg-gray-50/70 md:w-[36%] md:border-r md:border-b-0"
        >
          <!-- 按需筛选条（仅超过 5 项时显示） -->
          <div
            v-if="entries.length > 5"
            class="flex shrink-0 items-center gap-3 border-b border-gray-200/60 px-3 py-2 text-xs"
          >
            <button
              v-for="tab in filterTabs"
              :key="tab.value"
              type="button"
              class="inline-flex items-center gap-1 transition-colors"
              :class="filterMode === tab.value
                ? 'font-medium text-blue-600'
                : 'text-gray-500 hover:text-gray-800'"
              @click="setFilterMode(tab.value)"
            >
              <span>{{ tab.label }}</span>
              <span class="font-mono text-[11px]" :class="filterMode === tab.value ? 'text-blue-500' : 'text-gray-400'">
                {{ tab.count }}
              </span>
            </button>
          </div>

          <!-- 目录列表 -->
          <div
            ref="entriesContainerRef"
            class="thin-scroll max-h-48 flex-1 space-y-1 overflow-y-auto p-2 md:max-h-none"
          >
            <div
              v-for="item in filteredEntries"
              :key="item.row.entryKey"
              :data-entry-key="item.row.entryKey"
              class="cursor-pointer rounded-lg px-2.5 py-2 transition-all select-none"
              :class="navItemClass(item.row)"
              @click="focusRow(item.row.entryKey)"
              @dragover.stop.prevent="onRowDragOver(item.row)"
              @dragleave.stop="(e) => onRowDragLeave(e, item.row)"
              @drop.stop.prevent="(e) => onDropOnRow(e, item.row)"
            >
              <div class="flex items-start gap-2">
                <!-- 语义状态点 -->
                <el-icon
                  v-if="isRowDoneIcon(item.row)"
                  :size="14"
                  class="mt-0.5 shrink-0 text-emerald-600"
                >
                  <CircleCheckFilled />
                </el-icon>
                <el-icon
                  v-else-if="isRowWarnIcon(item.row)"
                  :size="14"
                  class="mt-0.5 shrink-0 text-amber-500"
                >
                  <WarningFilled />
                </el-icon>
                <span
                  v-else-if="Number(item.row.notApplicable) === 2"
                  class="mt-0.5 inline-flex h-3.5 w-3.5 shrink-0 items-center justify-center text-xs font-bold text-gray-400"
                >
                  —
                </span>
                <span
                  v-else
                  class="mt-0.5 h-3.5 w-3.5 shrink-0 rounded-full border transition-colors"
                  :class="activeEntryKey === item.row.entryKey ? 'border-blue-500 bg-blue-50' : 'border-gray-300 bg-white'"
                />

                <div class="min-w-0 flex-1">
                  <div
                    class="line-clamp-2 text-[13px] leading-snug"
                    :class="[
                      activeEntryKey === item.row.entryKey
                        ? 'font-semibold text-blue-600'
                        : Number(item.row.notApplicable) === 2
                          ? 'font-normal text-gray-500'
                          : 'font-medium text-gray-700'
                    ]"
                    :title="item.row.category"
                  >
                    {{ item.originIndex + 1 }}. {{ item.row.category }}
                  </div>

                  <div class="mt-1 flex items-center justify-between gap-1.5 text-[11px]">
                    <span
                      v-if="rowDragOverKey === item.row.entryKey && !item.row.locked"
                      class="font-medium text-blue-600"
                    >
                      松手上传到此项
                    </span>
                    <span
                      v-else-if="rowPolishing(item.row.entryKey)"
                      class="font-medium text-blue-600"
                    >
                      AI 润色摘要中…
                    </span>
                    <span
                      v-else-if="item.row.fileName"
                      class="min-w-0 truncate text-gray-400"
                      :title="item.row.fileName"
                    >
                      {{ item.row.fileName }}
                    </span>
                    <span v-else class="text-gray-400">
                      {{ collapsedStatusText(item.row) }}
                    </span>

                    <div class="flex shrink-0 items-center gap-1">
                      <span
                        v-if="item.row._aiPrefilled"
                        class="rounded bg-blue-50 px-1 py-px text-[10px] text-blue-600"
                      >
                        AI
                      </span>
                      <span
                        v-if="item.row.locked"
                        class="rounded bg-gray-200/80 px-1 py-px text-[10px] text-gray-500"
                      >
                        锁
                      </span>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- 右侧固定表单区（永不跳动，切换左侧类别仅刷新内容） -->
        <div class="flex min-w-0 flex-1 flex-col bg-white">
          <template v-if="activeFilteredItem">
            <!-- 表单头部 -->
            <div class="flex items-center justify-between gap-2 border-b border-gray-100 px-4 py-2.5">
              <div class="flex min-w-0 flex-1 items-center gap-2">
                <span
                  class="truncate text-sm font-semibold text-gray-900"
                  :title="`${activeFilteredItem.originIndex + 1}. ${activeFilteredItem.row.category}`"
                >
                  {{ activeFilteredItem.originIndex + 1 }}. {{ activeFilteredItem.row.category }}
                </span>
                <span
                  v-if="activeFilteredItem.row._aiPrefilled"
                  class="inline-flex shrink-0 items-center gap-1 rounded-full bg-blue-50 px-2 py-0.5 text-[11px] text-blue-600"
                >
                  <el-icon :size="11"><MagicStick /></el-icon>
                  <span>AI润色</span>
                </span>
                <span
                  v-if="activeFilteredItem.row.locked"
                  class="inline-flex shrink-0 items-center gap-1 rounded-full bg-gray-100 px-2 py-0.5 text-[11px] text-gray-500"
                >
                  <el-icon :size="11"><Lock /></el-icon>
                  <span>已审核锁定</span>
                </span>
              </div>

              <span
                class="inline-flex shrink-0 items-center gap-1 whitespace-nowrap text-xs font-medium"
                :class="rowStatusBadge(activeFilteredItem.row).cls"
              >
                <el-icon :size="12"><component :is="rowStatusBadge(activeFilteredItem.row).icon" /></el-icon>
                <span>{{ rowStatusBadge(activeFilteredItem.row).text }}</span>
              </span>
            </div>

            <!-- 表单主体 -->
            <div class="thin-scroll flex-1 space-y-3.5 overflow-y-auto px-4 py-3.5">
              <!-- 状态：轻分段胶囊组 -->
              <div class="flex flex-wrap items-center gap-3 text-xs">
                <span class="w-10 shrink-0 text-gray-400">状态</span>
                <div class="flex flex-wrap items-center gap-1.5">
                  <button
                    v-for="opt in STATUS_OPTIONS"
                    :key="opt.value"
                    type="button"
                    :disabled="activeFilteredItem.row.locked || isSubmitting"
                    class="rounded-md border px-2.5 py-1 text-xs transition-colors"
                    :class="[
                      activeFilteredItem.row.notApplicable === opt.value
                        ? 'border-blue-200 bg-blue-50 font-medium text-blue-600'
                        : 'border-gray-200 bg-white text-gray-600 hover:bg-gray-50',
                      activeFilteredItem.row.locked || isSubmitting ? 'cursor-not-allowed opacity-60' : 'cursor-pointer'
                    ]"
                    @click="onStatusChange(activeFilteredItem.row, opt.value)"
                  >
                    {{ opt.label }}
                  </button>
                </div>
              </div>

              <!-- 文件区 -->
              <div
                v-if="showMainFileArea(activeFilteredItem.row)"
                class="flex items-start gap-3 text-xs"
                data-role="main-file-area"
              >
                <span class="w-10 shrink-0 pt-1.5 text-gray-400">文件</span>
                <div class="min-w-0 flex-1 space-y-1">
                  <div
                    v-if="rowUploading(activeFilteredItem.row.entryKey) || activeFilteredItem.row.fileName"
                    class="flex items-center justify-between gap-2 rounded-lg bg-gray-50 px-3 py-1.5"
                  >
                    <span v-if="rowUploading(activeFilteredItem.row.entryKey)" class="text-blue-600">
                      正在上传主文件…
                    </span>
                    <template v-else>
                      <div class="flex min-w-0 flex-1 items-center gap-2">
                        <el-icon :size="14" class="shrink-0 text-blue-600"><Document /></el-icon>
                        <span class="truncate font-medium text-gray-800" :title="activeFilteredItem.row.fileName">
                          {{ activeFilteredItem.row.fileName }}
                        </span>
                        <button
                          v-if="!activeFilteredItem.row.locked && !isSubmitting"
                          type="button"
                          class="shrink-0 text-gray-400 hover:text-red-500"
                          @click="clearMainFile(activeFilteredItem.row)"
                        >
                          移除
                        </button>
                        <button
                          v-if="activeFilteredItem.row._prevBeforeUpload && !activeFilteredItem.row.locked && !isSubmitting"
                          type="button"
                          class="shrink-0 text-blue-600 hover:underline"
                          @click="undoUploadSwitch(activeFilteredItem.row)"
                        >
                          撤销
                        </button>
                      </div>
                      <label
                        v-if="!activeFilteredItem.row.locked && !isSubmitting"
                        class="shrink-0 cursor-pointer text-xs text-blue-600 hover:underline"
                      >
                        更换文件
                        <input
                          type="file"
                          class="hidden"
                          @change="(e) => onPickMainFile(e, activeFilteredItem.row)"
                        />
                      </label>
                    </template>
                  </div>

                  <div
                    v-else
                    class="flex items-center justify-between gap-2 rounded-lg border border-dashed border-gray-200 bg-gray-50/60 px-3 py-2 transition-colors hover:border-blue-300"
                    @dragover.stop.prevent
                    @drop.stop.prevent="(e) => onDropMainFile(e, activeFilteredItem.row)"
                  >
                    <span class="truncate text-gray-400">拖拽文件到此，或点击右侧选择</span>
                    <label
                      v-if="!activeFilteredItem.row.locked && !isSubmitting"
                      class="shrink-0 cursor-pointer rounded-md border border-gray-200 bg-white px-2.5 py-1 text-xs text-gray-700 hover:bg-gray-50"
                    >
                      选择文件
                      <input
                        type="file"
                        class="hidden"
                        @change="(e) => onPickMainFile(e, activeFilteredItem.row)"
                      />
                    </label>
                  </div>

                  <div
                    v-if="activeFilteredItem.row.notApplicable === 0 && !activeFilteredItem.row.fileUrl"
                    class="inline-flex items-center gap-1 text-[11px] text-amber-600"
                  >
                    <el-icon :size="12"><WarningFilled /></el-icon>
                    <span>已取得必须上传主文件，否则无法提审</span>
                  </div>
                </div>
              </div>

              <!-- 摘要 -->
              <div class="flex items-start gap-3 text-xs">
                <span class="w-10 shrink-0 pt-1.5 text-gray-400">摘要</span>
                <div class="min-w-0 flex-1 space-y-1">
                  <el-input
                    v-model="activeFilteredItem.row.summary"
                    type="textarea"
                    :autosize="{ minRows: 3, maxRows: 5 }"
                    size="small"
                    resize="none"
                    :disabled="activeFilteredItem.row.locked || isSubmitting"
                    :placeholder="summaryPlaceholder(activeFilteredItem.row.notApplicable)"
                    maxlength="2000"
                    @input="onSummaryEdited(activeFilteredItem.row)"
                  />
                  <div
                    v-if="rowPolishing(activeFilteredItem.row.entryKey)"
                    class="inline-flex items-center gap-1 text-[11px] text-blue-600"
                  >
                    <el-icon :size="11"><MagicStick /></el-icon>
                    <span>AI 正在解析文件内容并润色摘要…</span>
                  </div>
                </div>
              </div>
            </div>

            <!-- 表单内底栏：更多字段 + 上一项/下一项 -->
            <div class="flex items-center justify-between gap-2 border-t border-gray-50 px-4 py-2 text-xs">
              <button
                type="button"
                class="inline-flex items-center gap-1 pl-[52px] transition-colors"
                :class="filledExtraLabels(activeFilteredItem.row).length > 0 || activeExtraEntryKey === activeFilteredItem.row.entryKey
                  ? 'font-medium text-blue-600'
                  : 'text-gray-500 hover:text-blue-600'"
                @click="openExtraDrawer(activeFilteredItem.row.entryKey)"
              >
                <span
                  v-if="filledExtraLabels(activeFilteredItem.row).length > 0"
                  class="h-1.5 w-1.5 rounded-full bg-blue-600"
                />
                <span>更多字段</span>
                <span v-if="filledExtraLabels(activeFilteredItem.row).length > 0" class="font-mono text-[11px]">
                  ({{ filledExtraLabels(activeFilteredItem.row).length }})
                </span>
                <el-icon :size="12"><ArrowRight /></el-icon>
              </button>

              <div v-if="filteredEntries.length > 1" class="flex items-center gap-3">
                <el-button
                  size="small"
                  link
                  :disabled="!canStepInFiltered(-1)"
                  @click="stepInFiltered(-1)"
                >
                  ‹ 上一项
                </el-button>
                <el-button
                  size="small"
                  link
                  type="primary"
                  :disabled="!canStepInFiltered(1)"
                  @click="stepInFiltered(1)"
                >
                  下一项 ›
                </el-button>
              </div>
            </div>
          </template>

          <!-- 空筛选结果态 -->
          <div
            v-else-if="formState !== 'LOADING'"
            class="flex flex-1 flex-col items-center justify-center gap-2 p-6 text-center text-xs text-gray-500"
          >
            <span>{{ filterMode === 'pending' ? '当前节点所有类别均已处理完成' : '暂无符合当前筛选条件的类别' }}</span>
            <el-button size="small" link type="primary" @click="setFilterMode('all')">
              查看全部 ({{ entries.length }})
            </el-button>
          </div>
        </div>
      </div>

      <!-- 极简底栏：左清（剩余标为空缺 | 标为不涉及），右存（取消 | 暂存） -->
      <div class="flex flex-wrap items-center justify-between gap-2 border-t border-gray-100 bg-white px-4 py-2.5">
        <div v-if="remainingPendingCount > 0" class="flex items-center gap-1.5 text-xs text-gray-400">
          <span>剩余 {{ remainingPendingCount }} 项：</span>
          <el-button
            size="small"
            link
            :disabled="isSubmitting || isLoading"
            @click="markRemainingAs(1)"
          >
            标为空缺
          </el-button>
          <span class="text-gray-200">|</span>
          <el-button
            size="small"
            link
            :disabled="isSubmitting || isLoading"
            @click="markRemainingAs(2)"
          >
            标为不涉及
          </el-button>
        </div>
        <div v-else />

        <div class="flex items-center gap-2">
          <span v-if="polishingKeys.size > 0" class="inline-flex items-center gap-1 text-[11px] text-blue-600">
            <el-icon :size="11"><MagicStick /></el-icon>
            <span>后台润色中 ({{ polishingKeys.size }})</span>
          </span>
          <el-button
            size="small"
            :disabled="isSubmitting"
            @click="handleCancel"
          >
            取消
          </el-button>
          <el-button
            size="small"
            type="primary"
            :loading="isSubmitting"
            :disabled="isSubmitting || isUploading || isLoading || formState === 'BATCH_MATCHING'"
            @click="handleSubmit"
          >
            暂存
          </el-button>
        </div>
      </div>

      <!-- 卡片级拖拽文件悬浮蒙层（平时零占位） -->
      <div
        v-if="cardDragOver && !rowDragOverKey"
        class="pointer-events-none absolute inset-0 z-10 flex flex-col items-center justify-center gap-1.5 rounded-xl border-2 border-dashed border-blue-400 bg-blue-50/90 text-blue-700 backdrop-blur-[1px]"
      >
        <el-icon :size="24"><UploadFilled /></el-icon>
        <span class="text-sm font-medium">松开鼠标，自动匹配对应类别并润色摘要</span>
        <span class="text-xs text-blue-500">支持一次拖入多个 PDF / Word / 图片</span>
      </div>

      <!-- 批量上传匹配弹窗 -->
      <FillBatchUploadDialog
        :visible="batchDialogVisible"
        :files="batchFiles"
        :entries="entries"
        @close="closeBatchDialog"
        @applied="onBatchApplied"
      />

      <!-- 右侧扩展字段抽屉 -->
      <FillExtraFieldsDrawer
        :visible="Boolean(activeExtraEntry)"
        :entry="activeExtraEntry"
        :entry-index="activeExtraIndex"
        :total-count="entries.length"
        :submitting="isSubmitting"
        :att-uploading="activeExtraEntry ? attUploading(activeExtraEntry.entryKey) : false"
        :can-prev="activeExtraIndex > 0"
        :can-next="activeExtraIndex >= 0 && activeExtraIndex < entries.length - 1"
        @close="closeExtraDrawer"
        @prev="stepExtraDrawer(-1)"
        @next="stepExtraDrawer(1)"
        @update-field="onExtraFieldUpdate"
        @pick-attachment="onPickAttachmentForEntry"
        @clear-attachment="clearAttachment"
      />
    </template>

    <!-- 2. 已结束留痕条 -->
    <div
      v-else
      class="flex gap-2 text-xs text-gray-600"
      :class="inSidebar ? 'items-start px-2.5 py-2 leading-relaxed' : 'items-center px-4 py-2.5'"
    >
      <el-icon v-if="card.status === 'ANSWERED'" :size="14" class="shrink-0 text-emerald-600" :class="inSidebar ? 'mt-0.5' : ''"><CircleCheckFilled /></el-icon>
      <el-icon v-else :size="14" class="shrink-0 text-gray-400" :class="inSidebar ? 'mt-0.5' : ''"><Clock /></el-icon>
      <span
        v-if="card.status === 'ANSWERED'"
        class="min-w-0 flex-1"
        :class="inSidebar ? 'break-words' : 'truncate'"
      >
        已暂存「{{ formMeta.nodeName || card.targetSummary }}」（批次 {{ card.answerJson?.docNumber || '草稿' }}）
      </span>
      <span v-else-if="isExpired" :class="inSidebar ? 'min-w-0 flex-1 break-words' : ''">该填报表单卡已过期，重开节点后可恢复本地草稿</span>
      <span v-else-if="card.status === 'SUPERSEDED'" :class="inSidebar ? 'min-w-0 flex-1 break-words' : ''">该填报表单卡已被新对话取代</span>
      <span v-else :class="inSidebar ? 'min-w-0 flex-1 break-words' : ''">已取消「{{ formMeta.nodeName || card.targetSummary }}」的本次填报</span>
    </div>
  </div>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  ArrowRight,
  CircleCheckFilled,
  Clock,
  Document,
  Lock,
  MagicStick,
  Paperclip,
  UploadFilled,
  WarningFilled
} from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { decideHitlDecision } from '@/api/hitl'
import { getFillForm, polishFillSummary, submitFillForm } from '@/api/fillWizard'
import { uploadToMainPlatform } from '@/api/mainPlatform'
import { useFormDraftCache } from '@/composables/useFormDraftCache'
import FillBatchUploadDialog from '@/components/FillBatchUploadDialog.vue'
import FillExtraFieldsDrawer from '@/components/FillExtraFieldsDrawer.vue'

const STATUS_OPTIONS = [
  { value: 0, label: '已取得' },
  { value: 1, label: '空缺' },
  { value: 2, label: '不涉及' },
  { value: 3, label: '其他' }
]

const props = defineProps({
  card: { type: Object, required: true },
  highlighted: { type: Boolean, default: false },
  prefillEvent: { type: Object, default: null },
  inSidebar: { type: Boolean, default: false }
})

const emit = defineEmits(['decided', 'expired'])

const userStore = useUserStore()
const draftCache = useFormDraftCache()

// 单一互斥状态机：LOADING | EDITING | UPLOADING | BATCH_MATCHING | SUBMITTING | SAVED | CANCELLED | SUBMIT_ERROR
const baseState = ref('EDITING')
const submitErrorMsg = ref('')
const formMeta = ref(props.card?.rawPayload || {})
const entries = ref([])

const activeEntryKey = ref('')
const filterMode = ref('all') // all | pending | done
const entriesContainerRef = ref(null)
const activeExtraEntryKey = ref('')
const uploadingMainKeys = reactive(new Set())
const uploadingAttKeys = reactive(new Set())
const polishingKeys = reactive(new Set())
const manualUploadedKeys = reactive(new Set())

const TEMPLATE_PLACEHOLDER_RE = /X年|X月|X日|X{2,}|×{2,}|_{2,}/

const batchInputRef = ref(null)
const batchDialogVisible = ref(false)
const batchFiles = ref([])
const cardDragOver = ref(false)
const rowDragOverKey = ref('')

const pendingDraftRestore = ref(null)
const aiPrefillBannerCount = ref(0)
let prePrefillSnapshot = null

const isExpired = computed(() => props.card.status === 'EXPIRED')
const isPendingActive = computed(() => props.card.status === 'PENDING')

const isUploading = computed(() => uploadingMainKeys.size > 0 || uploadingAttKeys.size > 0)
const isLoading = computed(() => baseState.value === 'LOADING')
const isSubmitting = computed(() => baseState.value === 'SUBMITTING')

const formState = computed(() => {
  if (['LOADING', 'SUBMITTING', 'SAVED', 'CANCELLED', 'SUBMIT_ERROR'].includes(baseState.value)) {
    return baseState.value
  }
  if (batchDialogVisible.value) return 'BATCH_MATCHING'
  if (isUploading.value) return 'UPLOADING'
  return 'EDITING'
})

const breadcrumbText = computed(() => {
  const m = formMeta.value || {}
  return [m.projectName, m.majorPhaseName, m.subStageName].filter(Boolean).join(' › ')
})

function isRowComplete(row) {
  if (row.locked) return true
  const st = Number(row.notApplicable)
  const hasSummary = Boolean((row.summary || '').trim())
  if (st === 0) return Boolean(row.fileUrl) && hasSummary
  if (st >= 1) return hasSummary
  return false
}

const completedCount = computed(() => entries.value.filter(isRowComplete).length)
const incompleteCount = computed(() => Math.max(0, entries.value.length - completedCount.value))
const progressPercent = computed(() => {
  if (!entries.value.length) return 0
  return Math.round((completedCount.value / entries.value.length) * 100)
})
const remainingPendingCount = computed(
  () => entries.value.filter((r) => !r.locked && Number(r.notApplicable) === -1).length
)

const filterTabs = computed(() => [
  { value: 'all', label: '全部', count: entries.value.length },
  { value: 'pending', label: '待处理', count: incompleteCount.value },
  { value: 'done', label: '已完成', count: completedCount.value }
])

const filteredEntries = computed(() => {
  const indexed = entries.value.map((row, originIndex) => ({ row, originIndex }))
  if (filterMode.value === 'pending') {
    return indexed.filter((item) => !isRowComplete(item.row))
  }
  if (filterMode.value === 'done') {
    return indexed.filter((item) => isRowComplete(item.row))
  }
  return indexed
})

const activeFilteredIndex = computed(() =>
  filteredEntries.value.findIndex((item) => item.row.entryKey === activeEntryKey.value)
)

const activeFilteredItem = computed(() => {
  if (activeFilteredIndex.value >= 0) {
    return filteredEntries.value[activeFilteredIndex.value]
  }
  return filteredEntries.value[0] || null
})

function showMainFileArea(row) {
  return [-1, 0, 3].includes(Number(row.notApplicable))
}

function rowUploading(key) {
  return uploadingMainKeys.has(key)
}

function rowPolishing(key) {
  return polishingKeys.has(key)
}

function isTemplateOrEmptySummary(row) {
  if (!row) return true
  const s = String(row.summary || '').trim()
  if (!s) return true
  if (TEMPLATE_PLACEHOLDER_RE.test(s)) return true
  if (Number(row.notApplicable) === -1 && row._initialSummary && s === String(row._initialSummary).trim()) {
    return true
  }
  return false
}

function attUploading(key) {
  return uploadingAttKeys.has(key)
}

const activeExtraIndex = computed(() =>
  entries.value.findIndex((r) => r.entryKey === activeExtraEntryKey.value)
)
const activeExtraEntry = computed(() =>
  activeExtraIndex.value >= 0 ? entries.value[activeExtraIndex.value] : null
)

watch(isPendingActive, (active) => {
  if (!active) activeExtraEntryKey.value = ''
})

function scrollRowIntoView(key) {
  if (!key) return
  nextTick(() => {
    const container = entriesContainerRef.value
    if (!container) return
    const targetEl = Array.from(container.children).find(
      (el) => el.dataset?.entryKey === key
    )
    targetEl?.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
  })
}

function focusRow(key) {
  activeEntryKey.value = key
  scrollRowIntoView(key)
}

function setFilterMode(mode) {
  filterMode.value = mode
  nextTick(() => {
    const list = filteredEntries.value
    if (!list.length) {
      activeEntryKey.value = ''
      return
    }
    const stillVisible = list.some((item) => item.row.entryKey === activeEntryKey.value)
    if (!stillVisible) {
      focusRow(list[0].row.entryKey)
    }
  })
}

function canStepInFiltered(delta) {
  const idx = activeFilteredIndex.value
  if (idx < 0) return false
  const next = idx + delta
  return next >= 0 && next < filteredEntries.value.length
}

function stepInFiltered(delta) {
  const idx = activeFilteredIndex.value
  if (idx < 0) return
  const target = filteredEntries.value[idx + delta]
  if (target) focusRow(target.row.entryKey)
}

/** 左侧目录选中态：柔和白底微浮起块（无生硬粗蓝线） */
function navItemClass(row) {
  if (rowDragOverKey.value === row.entryKey && !row.locked) {
    return 'bg-blue-50 ring-1 ring-blue-300'
  }
  if (activeEntryKey.value === row.entryKey) {
    return 'bg-white shadow-sm ring-1 ring-gray-200/80'
  }
  return 'hover:bg-white/60'
}

function isRowDoneIcon(row) {
  if (row.locked) return true
  const st = Number(row.notApplicable)
  if (st === 2) return false
  return isRowComplete(row)
}

function isRowWarnIcon(row) {
  if (row.locked) return false
  const st = Number(row.notApplicable)
  if (st === -1) return false
  return !isRowComplete(row)
}

function collapsedStatusText(row) {
  if (row.locked) return '已通过'
  const st = Number(row.notApplicable)
  if (st === -1) return '待上传'
  if (st === 2) return '不涉及'
  if (st === 0 && !row.fileUrl) return '缺主文件'
  if (!String(row.summary || '').trim()) return '缺摘要'
  if (st === 1) return '空缺'
  return '已完成'
}

function filledExtraLabels(row) {
  const labels = []
  if (row.attachmentName) labels.push('附件')
  if (String(row.provider || '').trim()) labels.push('提供人')
  if (row.providerTime) labels.push('提供时间')
  if (String(row.description || '').trim()) labels.push('备注')
  return labels
}

function openExtraDrawer(key) {
  focusRow(key)
  activeExtraEntryKey.value = key
}

function closeExtraDrawer() {
  activeExtraEntryKey.value = ''
}

function stepExtraDrawer(delta) {
  const nextIdx = activeExtraIndex.value + delta
  if (nextIdx < 0 || nextIdx >= entries.value.length) return
  const nextRow = entries.value[nextIdx]
  if (filterMode.value !== 'all' && !filteredEntries.value.some((i) => i.row.entryKey === nextRow.entryKey)) {
    filterMode.value = 'all'
  }
  focusRow(nextRow.entryKey)
  activeExtraEntryKey.value = nextRow.entryKey
}

function onExtraFieldUpdate({ entry, field, value }) {
  if (!entry || entry.locked || isSubmitting.value) return
  entry[field] = value
  onFieldEdited()
}

function rowStatusBadge(row) {
  if (row.locked) return { text: '已通过', cls: 'text-emerald-600', icon: CircleCheckFilled }
  const st = Number(row.notApplicable)
  if (st === -1) return { text: '待上传', cls: 'text-gray-400', icon: Clock }
  if (st === 0 && !row.fileUrl) return { text: '缺主文件', cls: 'text-amber-600', icon: WarningFilled }
  if (!String(row.summary || '').trim()) return { text: '缺摘要', cls: 'text-amber-600', icon: WarningFilled }
  return { text: '已完成', cls: 'text-emerald-600', icon: CircleCheckFilled }
}

function summaryPlaceholder(st) {
  if (Number(st) === 1) return '请说明空缺原因及预计补齐时间...'
  if (Number(st) === 2) return '请说明本项目不涉及的原因...'
  if (Number(st) === 3) return '请输入其他情况说明...'
  return '请输入资料摘要...'
}

function focusDefaultEntry() {
  const firstPending = entries.value.find((r) => !isRowComplete(r))
  if (firstPending) {
    activeEntryKey.value = firstPending.entryKey
    return
  }
  activeEntryKey.value = entries.value[0]?.entryKey || ''
}

function initEntries(rawList) {
  entries.value = (rawList || []).map((item) => ({
    ...item,
    notApplicable: item.notApplicable ?? -1,
    fileUrl: item.fileUrl || '',
    fileName: item.fileName || '',
    attachmentUrl: item.attachmentUrl || '',
    attachmentName: item.attachmentName || '',
    summary: item.summary || '',
    description: item.description || '',
    provider: item.provider || '',
    providerTime: item.providerTime || '',
    _initialSummary: item.summary || '',
    _manualSummaryEdited: false,
    _aiPrefilled: false,
    _prevBeforeUpload: null
  }))
  focusDefaultEntry()
}

onMounted(async () => {
  if (!isPendingActive.value) return
  const payload = props.card?.rawPayload || {}
  if (Array.isArray(payload.entries) && payload.entries.length) {
    initEntries(payload.entries)
    baseState.value = 'EDITING'
  } else if (payload.projectId && payload.subStageId && payload.nodeId) {
    baseState.value = 'LOADING'
    try {
      const fresh = await getFillForm({
        projectId: payload.projectId,
        subStageId: payload.subStageId,
        nodeId: payload.nodeId,
        conversationId: props.card.conversationId,
        decisionId: props.card.decisionId
      })
      if (fresh) {
        formMeta.value = fresh
        initEntries(fresh.entries)
      }
      baseState.value = 'EDITING'
    } catch (err) {
      submitErrorMsg.value = err?.message || '加载节点表单失败'
      baseState.value = 'SUBMIT_ERROR'
    }
  }

  const uid = userStore.userId || userStore.user?.id || 'anon'
  const nodeId = formMeta.value?.nodeId
  const cached = draftCache.loadDraft(uid, nodeId)
  if (cached && Array.isArray(cached.entries) && cached.entries.length) {
    pendingDraftRestore.value = cached
  }
})

onBeforeUnmount(() => {
  draftCache.cancelPendingSave()
})

function persistDraft() {
  const uid = userStore.userId || userStore.user?.id || 'anon'
  const nodeId = formMeta.value?.nodeId
  if (!nodeId) return
  draftCache.saveDraftDebounced(uid, nodeId, entries.value)
}

function formatDraftTime(ts) {
  if (!ts) return ''
  const d = new Date(ts)
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

function restoreLocalDraft() {
  const cached = pendingDraftRestore.value
  if (!cached || !Array.isArray(cached.entries)) return
  const byKey = new Map(cached.entries.map((e) => [e.entryKey, e]))
  entries.value.forEach((row) => {
    if (row.locked) return
    const saved = byKey.get(row.entryKey)
    if (saved) {
      row.notApplicable = saved.notApplicable ?? row.notApplicable
      row.fileUrl = saved.fileUrl ?? row.fileUrl
      row.fileName = saved.fileName ?? row.fileName
      row.attachmentUrl = saved.attachmentUrl ?? row.attachmentUrl
      row.attachmentName = saved.attachmentName ?? row.attachmentName
      row.summary = saved.summary ?? row.summary
      row.description = saved.description ?? row.description
      row.provider = saved.provider ?? row.provider
      row.providerTime = saved.providerTime ?? row.providerTime
    }
  })
  pendingDraftRestore.value = null
  focusDefaultEntry()
  ElMessage.success('已恢复本地草稿')
}

function discardLocalDraft() {
  const uid = userStore.userId || userStore.user?.id || 'anon'
  draftCache.clearDraft(uid, formMeta.value?.nodeId)
  pendingDraftRestore.value = null
}

function onStatusChange(row, nextVal) {
  if (row.locked || isSubmitting.value) return
  row.notApplicable = nextVal
  row._prevBeforeUpload = null
  if (baseState.value === 'SUBMIT_ERROR') {
    baseState.value = 'EDITING'
    submitErrorMsg.value = ''
  }
  persistDraft()
}

function onFieldEdited() {
  if (baseState.value === 'SUBMIT_ERROR') {
    baseState.value = 'EDITING'
    submitErrorMsg.value = ''
  }
  persistDraft()
}

function onSummaryEdited(row) {
  if (row) {
    row._manualSummaryEdited = true
    row._aiPrefilled = false
  }
  onFieldEdited()
}

const polishTokens = new Map()

/** 非阻塞后台解析文件并润色摘要（支持防旧请求覆写与不覆盖手工修改） */
function schedulePolishForRow(row, file) {
  if (!row || !file || row.locked) return
  if (!isTemplateOrEmptySummary(row)) return
  row._manualSummaryEdited = false
  const summarySnapshot = row.summary
  const token = (polishTokens.get(row.entryKey) || 0) + 1
  polishTokens.set(row.entryKey, token)
  polishingKeys.add(row.entryKey)

  polishFillSummary(
    {
      file,
      category: row.category || '',
      nodeName: formMeta.value?.nodeName || '',
      projectName: formMeta.value?.projectName || '',
      templateSummary: row._initialSummary || row.summary || ''
    },
    {
      conversationId: props.card.conversationId || '',
      decisionId: props.card.decisionId || '',
      silentError: true
    }
  )
    .then((res) => {
      if (polishTokens.get(row.entryKey) !== token) return
      const polished = String(res?.summary || '').trim()
      if (polished && !row._manualSummaryEdited && row.summary === summarySnapshot) {
        row.summary = polished
        row._aiPrefilled = true
        persistDraft()
      }
    })
    .catch(() => null)
    .finally(() => {
      if (polishTokens.get(row.entryKey) === token) {
        polishingKeys.delete(row.entryKey)
      }
    })
}

async function uploadMainForRow(row, file) {
  if (!file || row.locked || isSubmitting.value) return
  uploadingMainKeys.add(row.entryKey)
  schedulePolishForRow(row, file)

  try {
    const url = await uploadToMainPlatform(file)
    const prevSt = Number(row.notApplicable)
    if (prevSt === -1 || prevSt === 1 || prevSt === 2) {
      row._prevBeforeUpload = {
        notApplicable: prevSt,
        fileUrl: row.fileUrl,
        fileName: row.fileName
      }
      row.notApplicable = 0
    }
    row.fileUrl = url
    row.fileName = file.name
    manualUploadedKeys.add(row.entryKey)
    persistDraft()
  } catch (err) {
    ElMessage.error(err?.message || '上传失败')
  } finally {
    uploadingMainKeys.delete(row.entryKey)
  }
}

function onPickMainFile(e, row) {
  const file = e.target.files?.[0]
  e.target.value = ''
  if (file) uploadMainForRow(row, file)
}

function onDropMainFile(e, row) {
  const file = e.dataTransfer?.files?.[0]
  if (file) uploadMainForRow(row, file)
}

function onCardDragOver(e) {
  if (!isPendingActive.value || isSubmitting.value || isLoading.value) return
  if (e.dataTransfer?.types?.includes('Files')) {
    cardDragOver.value = true
  }
}

function onCardDragLeave(e) {
  if (e.currentTarget && !e.currentTarget.contains(e.relatedTarget)) {
    cardDragOver.value = false
  }
}

function onDropCardFiles(e) {
  cardDragOver.value = false
  rowDragOverKey.value = ''
  if (!isPendingActive.value || isSubmitting.value || isLoading.value) return
  const picked = Array.from(e.dataTransfer?.files || [])
  if (!picked.length) return
  batchFiles.value = picked
  batchDialogVisible.value = true
}

function onRowDragOver(row) {
  cardDragOver.value = false
  if (row.locked || isSubmitting.value) return
  rowDragOverKey.value = row.entryKey
}

function onRowDragLeave(e, row) {
  if (e.currentTarget && !e.currentTarget.contains(e.relatedTarget)) {
    if (rowDragOverKey.value === row.entryKey) {
      rowDragOverKey.value = ''
    }
  }
}

function onDropOnRow(e, row) {
  cardDragOver.value = false
  rowDragOverKey.value = ''
  if (row.locked || isSubmitting.value) return
  const files = Array.from(e.dataTransfer?.files || [])
  if (!files.length) return
  if (files.length === 1) {
    focusRow(row.entryKey)
    uploadMainForRow(row, files[0])
    return
  }
  batchFiles.value = files
  batchDialogVisible.value = true
}

function clearMainFile(row) {
  row.fileUrl = ''
  row.fileName = ''
  row._prevBeforeUpload = null
  manualUploadedKeys.delete(row.entryKey)
  persistDraft()
}

function undoUploadSwitch(row) {
  if (!row._prevBeforeUpload) return
  row.notApplicable = row._prevBeforeUpload.notApplicable
  row.fileUrl = row._prevBeforeUpload.fileUrl
  row.fileName = row._prevBeforeUpload.fileName
  row._prevBeforeUpload = null
  manualUploadedKeys.delete(row.entryKey)
  persistDraft()
}

async function uploadAttachmentForRow(row, file) {
  if (!file || !row || row.locked || isSubmitting.value) return
  uploadingAttKeys.add(row.entryKey)
  try {
    const url = await uploadToMainPlatform(file)
    row.attachmentUrl = url
    row.attachmentName = file.name
    onFieldEdited()
  } catch (err) {
    ElMessage.error(err?.message || '附件上传失败')
  } finally {
    uploadingAttKeys.delete(row.entryKey)
  }
}

function onPickAttachmentForEntry({ entry, file }) {
  uploadAttachmentForRow(entry, file)
}

function clearAttachment(row) {
  if (!row || row.locked || isSubmitting.value) return
  row.attachmentUrl = ''
  row.attachmentName = ''
  onFieldEdited()
}

function triggerBatchPicker() {
  if (isSubmitting.value || isLoading.value) return
  batchInputRef.value?.click()
}

function onBatchFilesPicked(e) {
  const picked = Array.from(e.target.files || [])
  e.target.value = ''
  if (!picked.length) return
  batchFiles.value = picked
  batchDialogVisible.value = true
}

function closeBatchDialog() {
  batchDialogVisible.value = false
  batchFiles.value = []
}

function onBatchApplied(appliedList) {
  const byKey = new Map(entries.value.map((r) => [r.entryKey, r]))
  const appliedRows = []
  for (const item of appliedList) {
    const row = byKey.get(item.entryKey)
    if (!row || row.locked) continue
    if (item.shouldPolish && item.file) {
      schedulePolishForRow(row, item.file)
    }
    row.fileUrl = item.fileUrl
    row.fileName = item.fileName
    if (Number(row.notApplicable) === -1 || Number(row.notApplicable) === 1 || Number(row.notApplicable) === 2) {
      row.notApplicable = 0
    }
    manualUploadedKeys.add(row.entryKey)
    appliedRows.push(row)
  }
  if (appliedRows.length > 0) {
    const needReview = appliedRows.find((r) => !isRowComplete(r)) || appliedRows[0]
    focusRow(needReview.entryKey)
  }
  persistDraft()
}

/** 将所有未锁定且仍处于待上传(-1)的条目批量标记为空缺(1)或不涉及(2) */
function markRemainingAs(targetStatus) {
  const meta = targetStatus === 1
    ? { label: '空缺', defaultSummary: '该项资料暂缺，后续补充' }
    : { label: '不涉及', defaultSummary: '本项目不涉及该项资料' }

  let changed = 0
  entries.value.forEach((row) => {
    if (!row.locked && Number(row.notApplicable) === -1) {
      const canFillDefault = !String(row.summary || '').trim() || isTemplateOrEmptySummary(row)
      row.notApplicable = targetStatus
      if (canFillDefault) {
        row.summary = meta.defaultSummary
      }
      changed++
    }
  })

  if (changed > 0) {
    persistDraft()
    if (filterMode.value === 'pending') {
      const next = filteredEntries.value[0]
      activeEntryKey.value = next ? next.row.entryKey : ''
    }
    ElMessage.success(`已将剩余 ${changed} 项置为「${meta.label}」`)
  }
}

// 场景 4：监听 SSE FILL_FORM_PREFILL（EDITING 或 SUBMIT_ERROR 态生效；SUBMITTING/SAVED/CANCELLED 丢弃防竞态；绝不自动提交）
watch(
  () => props.prefillEvent,
  (evt) => {
    if (!evt || evt.decisionId !== props.card.decisionId) return
    if (!['EDITING', 'SUBMIT_ERROR'].includes(formState.value)) return
    if (baseState.value === 'SUBMIT_ERROR') {
      baseState.value = 'EDITING'
      submitErrorMsg.value = ''
    }
    const items = Array.isArray(evt.items) ? evt.items : []
    if (!items.length) return

    prePrefillSnapshot = entries.value.map((r) => ({ ...r }))
    const byKey = new Map(entries.value.map((r) => [r.entryKey, r]))
    const touchedKeys = []

    for (const patch of items) {
      const row = byKey.get(patch.entryKey)
      if (!row || row.locked) continue
      if ((patch.field === 'fileUrl' || patch.field === 'fileName') && manualUploadedKeys.has(row.entryKey)) {
        continue
      }
      row[patch.field] = patch.value
      row._aiPrefilled = true
      if (!touchedKeys.includes(row.entryKey)) {
        touchedKeys.push(row.entryKey)
      }
    }

    if (touchedKeys.length > 0) {
      aiPrefillBannerCount.value = touchedKeys.length
      focusRow(touchedKeys[0])
      persistDraft()
    }
  }
)

function undoLastAiPrefill() {
  if (!prePrefillSnapshot) return
  entries.value = prePrefillSnapshot.map((r) => ({ ...r }))
  prePrefillSnapshot = null
  aiPrefillBannerCount.value = 0
  focusDefaultEntry()
  persistDraft()
}

async function handleSubmit() {
  if (isSubmitting.value || isUploading.value || isLoading.value) return
  baseState.value = 'SUBMITTING'
  submitErrorMsg.value = ''
  try {
    const commandId = `cmd_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
    const payloadEntries = entries.value.map((r) => ({
      entryKey: r.entryKey,
      id: r.id || null,
      nodeId: r.nodeId,
      category: r.category,
      notApplicable: r.notApplicable,
      fileUrl: r.fileUrl || '',
      fileName: r.fileName || '',
      attachmentUrl: r.attachmentUrl || '',
      attachmentName: r.attachmentName || '',
      summary: r.summary || '',
      description: r.description || '',
      provider: r.provider || '',
      providerTime: r.providerTime || ''
    }))
    const resp = await submitFillForm(
      {
        decisionId: props.card.decisionId,
        commandId,
        revision: props.card.revision,
        projectId: formMeta.value.projectId,
        subStageId: formMeta.value.subStageId,
        nodeId: formMeta.value.nodeId,
        entries: payloadEntries
      },
      {
        conversationId: props.card.conversationId,
        decisionId: props.card.decisionId,
        silentError: true
      }
    )
    const uid = userStore.userId || userStore.user?.id || 'anon'
    draftCache.clearDraft(uid, formMeta.value?.nodeId)
    baseState.value = 'SAVED'
    emit('decided', resp)
  } catch (err) {
    const msg = err?.message || '暂存失败，请核对后重试'
    if (msg.includes('EXPIRED')) {
      emit('expired', props.card.decisionId)
    }
    submitErrorMsg.value = msg
    baseState.value = 'SUBMIT_ERROR'
  }
}

async function handleCancel() {
  if (isSubmitting.value) return
  baseState.value = 'SUBMITTING'
  submitErrorMsg.value = ''
  try {
    const commandId = `cmd_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
    const resp = await decideHitlDecision(
      props.card.decisionId,
      {
        option: 'CANCEL_FILL_FORM',
        revision: props.card.revision,
        commandId
      },
      { silentError: true }
    )
    baseState.value = 'CANCELLED'
    emit('decided', resp)
  } catch (err) {
    const msg = err?.message || '取消失败'
    if (msg.includes('EXPIRED')) {
      emit('expired', props.card.decisionId)
    }
    submitErrorMsg.value = msg
    baseState.value = 'SUBMIT_ERROR'
  }
}
</script>
