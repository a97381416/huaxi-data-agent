<template>
  <div class="flex min-h-0 flex-1 flex-col overflow-hidden">
    <!-- 顶栏：返回队列 + 暂存切回 + 上/下一条 + 左侧查证保持徽标 -->
    <div class="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-gray-100 bg-gray-50 px-5 py-2 text-xs">
      <div class="flex min-w-0 flex-wrap items-center gap-2">
        <button
          type="button"
          class="inline-flex items-center gap-1 rounded-lg border border-gray-200 bg-white px-2.5 py-1 font-medium text-gray-800 hover:border-blue-600 hover:text-blue-600"
          @click="store.backToQueue()"
        >← 待办队列（{{ store.todoCount }}）</button>
        <button
          v-for="p in store.parkedTasks"
          :key="p.taskId"
          type="button"
          class="inline-flex items-center gap-1 rounded-lg border border-amber-200 bg-amber-50 px-2 py-1 font-medium text-amber-700 hover:opacity-90"
          @click="openTask(p.taskId)"
        >⏸ 切回暂存：{{ p.shortName }}</button>
      </div>
      <div class="flex items-center gap-1.5">
        <span v-if="sideQueryActive" class="mr-1 inline-flex items-center rounded-full border border-emerald-200 bg-emerald-50 px-2 py-0.5 font-medium text-emerald-600">🛡 左侧查证中 · 草稿已保持</span>
        <span v-if="store.lastAiHint[store.activeTaskId]" class="mr-1 inline-flex items-center rounded-full border border-blue-200 bg-blue-50 px-2 py-0.5 font-medium text-blue-600">✨ {{ store.lastAiHint[store.activeTaskId] }}</span>
        <button
          type="button"
          :disabled="!prevTaskId"
          class="rounded-lg border border-gray-200 bg-white px-2 py-1 text-gray-800 disabled:cursor-not-allowed disabled:opacity-40"
          :class="prevTaskId ? 'cursor-pointer hover:border-blue-600' : ''"
          @click="prevTaskId && openTask(prevTaskId)"
        >‹ 上一条</button>
        <button
          type="button"
          :disabled="!nextTaskId"
          class="rounded-lg border border-gray-200 bg-white px-2 py-1 text-gray-800 disabled:cursor-not-allowed disabled:opacity-40"
          :class="nextTaskId ? 'cursor-pointer hover:border-blue-600' : ''"
          @click="nextTaskId && openTask(nextTaskId)"
        >下一条 ›</button>
      </div>
    </div>

    <!-- 首次载入骨架（仅无基础数据时显示） -->
    <div v-if="!detail" class="flex min-h-0 flex-1 items-center justify-center">
      <div class="flex items-center gap-2 text-sm text-gray-400">
        <el-icon :size="16" class="is-loading"><Loading /></el-icon>
        正在载入审核详情…
      </div>
    </div>

    <template v-else>
      <!-- 头部：任务标题 + 流程/节点标签 + 元数据 + 无阻塞后台预审状态条 -->
      <div class="shrink-0 space-y-2.5 border-b border-gray-100 bg-white px-5 pb-2.5 pt-3.5">
        <div class="flex flex-wrap items-center gap-2">
          <h2 class="m-0 min-w-0 break-words text-base font-semibold text-gray-900">{{ basic.title || '审核任务详情' }}</h2>
          <span
            class="shrink-0 rounded border px-2 py-0.5 text-xs font-medium"
            :class="isSpecial ? 'border-purple-200 bg-purple-50 text-purple-600' : 'border-gray-200 bg-gray-50 text-gray-500'"
          >{{ isSpecial ? '特殊流程' : '常规流程' }}</span>
          <span v-if="currentNodeName" class="shrink-0 rounded border border-blue-100 bg-blue-50 px-2 py-0.5 text-xs font-medium text-blue-600">{{ currentNodeName }}</span>
          <span v-if="isOverdue" class="shrink-0 rounded border border-red-200 bg-red-50 px-2 py-0.5 text-xs font-medium text-red-600">超期 {{ waitingDays }} 天</span>
        </div>
        <div class="flex flex-wrap items-center gap-x-3 gap-y-0.5 text-xs text-gray-500">
          <span v-if="basic.initiatorName">提交人 <b class="font-medium text-gray-700">{{ basic.initiatorName }}</b></span>
          <span v-if="basic.createTime" class="font-mono">{{ basic.createTime }}</span>
          <button
            v-if="basic.docNumber"
            type="button"
            class="font-mono text-gray-500 hover:text-blue-600"
            title="点击复制批次号"
            @click="copyDocNumber"
          >批次 {{ basic.docNumber }} ⧉</button>
        </div>

        <!-- 预审状态条（仅资料台账任务展示；所有状态均不阻塞下方全貌人工审核） -->
        <template v-if="docLedger">
          <!-- 首次拉取中 -->
          <div v-if="precheckLoading" class="flex items-center gap-2 rounded-lg border border-gray-100 bg-gray-50 px-3 py-2 text-xs text-gray-500">
            <el-icon :size="13" class="is-loading"><Loading /></el-icon>
            <span>正在拉取文件类别全貌与预审状态…</span>
          </div>
          <!-- 排队 / 运行中：后台无阻塞进度条（无「不等了」跳转按钮） -->
          <div v-else-if="precheckRunning" class="rounded-lg border border-blue-100 bg-blue-50/80 px-3.5 py-2 text-xs">
            <div class="flex flex-wrap items-center gap-2">
              <span class="inline-block h-3.5 w-3.5 shrink-0 animate-spin rounded-full border-2 border-blue-600 border-t-transparent"></span>
              <span class="min-w-0 flex-1 font-medium text-gray-800">
                <template v-if="precheckStatus === 'QUEUED'">
                  已加入后台 AI 预审队列（共 {{ displayTotalEntries }} 份原件）· 后台运行不阻塞，您可直接审核下方全部文件类别
                </template>
                <template v-else>
                  AI 正在后台核验本单 {{ displayTotalEntries }} 份申报原件（{{ precheck.doneEntries || 0 }}/{{ displayTotalEntries }}）· 不阻塞操作，您可直接下方人工审核
                </template>
              </span>
              <span v-if="aiDoneCount > 0" class="shrink-0 rounded-full border border-blue-200 bg-white px-2 py-0.5 text-[11px] font-medium text-blue-600">
                已亮灯 {{ aiDoneCount }}/{{ displayTotalEntries }}
              </span>
            </div>
            <div class="mt-1.5 h-1 w-full overflow-hidden rounded-full bg-blue-100">
              <div
                class="h-full rounded-full bg-blue-600 transition-all duration-300"
                :style="{ width: `${runningProgressPercent}%` }"
              />
            </div>
          </div>
          <!-- 完成态：守恒体检条 -->
          <div v-else-if="precheckDone" class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-gray-100 bg-gray-50 px-3 py-2 text-xs">
            <div class="flex flex-wrap items-center gap-2">
              <span class="font-semibold text-gray-800">AI 预审体检</span>
              <span class="inline-flex items-center gap-1 rounded-full border border-emerald-200 bg-emerald-50 px-2 py-0.5 font-medium text-emerald-600"><span class="h-1.5 w-1.5 rounded-full bg-emerald-500"></span>正常 {{ precheck.greenCount || 0 }}</span>
              <span class="inline-flex items-center gap-1 rounded-full border border-amber-200 bg-amber-50 px-2 py-0.5 font-medium text-amber-600"><span class="h-1.5 w-1.5 rounded-full bg-amber-500"></span>预警 {{ precheck.yellowCount || 0 }}</span>
              <span class="inline-flex items-center gap-1 rounded-full border border-red-200 bg-red-50 px-2 py-0.5 font-medium text-red-600"><span class="h-1.5 w-1.5 rounded-full bg-red-500"></span>异常 {{ precheck.redCount || 0 }}</span>
            </div>
            <span class="text-gray-500">
              共 {{ totalEntries }} 项已完成核验 · <b class="text-emerald-600">通过 {{ passCount }}</b> / <b :class="rejectCount ? 'text-red-600' : ''">退回 {{ rejectCount }}</b>
              <template v-if="canJudge && undecidedRows.length"> · <b class="text-amber-600">待定 {{ undecidedRows.length }}</b></template>
            </span>
          </div>
          <!-- 失败 / 取消态：降级纯人工全貌 + 可重试 -->
          <div v-else-if="precheckFailed" class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-200 bg-amber-50/70 px-3 py-2 text-xs text-amber-800">
            <span class="min-w-0 flex-1 break-words">
              ⚠ AI 预审本次未完成{{ precheck.errorMessage ? `（${precheck.errorMessage}）` : '' }} · 已加载全部文件类别全貌，可直接人工审核
            </span>
            <button
              type="button"
              class="shrink-0 rounded-md border border-amber-300 bg-white px-2.5 py-1 text-[11px] font-medium text-amber-700 hover:bg-amber-50 disabled:opacity-50"
              :disabled="retryingPrecheck"
              @click="retryPrecheck"
            >{{ retryingPrecheck ? '正在入队…' : '↻ 重新预审' }}</button>
          </div>
          <!-- NONE：尚未预审 -->
          <div v-else class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-gray-200 bg-gray-50 px-3 py-2 text-xs text-gray-600">
            <div class="flex min-w-0 items-center gap-2">
              <span class="shrink-0 rounded border border-gray-200 bg-white px-2 py-0.5 font-medium text-gray-600">尚未预审</span>
              <span class="min-w-0 truncate">已呈现全部文件类别全貌，您可直接人工审核</span>
            </div>
            <button
              v-if="pendingRows.length"
              type="button"
              class="shrink-0 rounded-md border border-blue-200 bg-white px-2.5 py-1 text-[11px] font-medium text-blue-600 hover:bg-blue-50 disabled:opacity-50"
              :disabled="retryingPrecheck"
              @click="retryPrecheck"
            >{{ retryingPrecheck ? '正在启动…' : '启动 AI 预审' }}</button>
          </div>
        </template>
      </div>

      <!-- Tab 栏 -->
      <div class="flex shrink-0 items-center gap-1 overflow-x-auto whitespace-nowrap border-b border-gray-100 bg-gray-50/60 px-5">
        <button
          v-for="t in tabs"
          :key="t.key"
          type="button"
          class="border-b-2 px-3 py-2 text-xs transition-colors"
          :class="activeTab === t.key ? 'border-blue-600 font-semibold text-blue-600' : 'border-transparent text-gray-500 hover:text-gray-800'"
          @click="activeTab = t.key"
        >{{ t.label }}</button>
      </div>

      <!-- 主体（独立滚动） -->
      <div class="thin-scroll min-h-0 flex-1 overflow-y-auto px-5 py-4">
        <!-- 任务漂移锁定条 -->
        <div v-if="store.lockedTasks[taskId]" class="mb-3 flex flex-wrap items-center justify-between gap-2 rounded-xl border border-red-200 bg-red-50 p-3 text-xs text-red-700">
          <span class="min-w-0 flex-1 break-words">⛔ {{ store.lockedTasks[taskId] }}</span>
          <button
            v-if="nextTaskId"
            type="button"
            class="shrink-0 rounded-lg border border-red-300 bg-white px-2.5 py-1 font-semibold text-red-600 hover:bg-red-50"
            @click="openTask(nextTaskId)"
          >审下一条 →</button>
        </div>

        <!-- Tab 1：文件核验与判定 -->
        <template v-if="activeTab === 'files'">
          <!-- 仅首次加载返回前展示骨架 -->
          <div v-if="precheckLoading" class="space-y-3">
            <div v-for="i in 3" :key="i" class="animate-pulse space-y-2 rounded-xl border border-gray-100 bg-gray-50 p-4">
              <div class="h-3 w-1/3 rounded bg-gray-200"></div>
              <div class="h-2 w-2/3 rounded bg-gray-200"></div>
            </div>
          </div>

          <!-- 非资料台账类通用任务 -->
          <div v-else-if="!docLedger" class="space-y-3 rounded-xl border border-blue-100 bg-blue-50/50 p-4 text-xs text-gray-700">
            <div class="font-semibold text-gray-900">ℹ 通用审批任务（无资料台账文件类别）</div>
            <p class="m-0 leading-relaxed text-gray-600">
              本任务不关联资料台账附件清单，仅支持总体审批意见（通过或驳回）。请切换到「审批进度与日志」或「台账基础信息」核对背景后，直接在底栏填写意见并提交。
            </p>
          </div>

          <div v-else-if="!allLedgerRows.length" class="rounded-xl border border-dashed border-gray-200 py-12 text-center text-xs text-gray-500">
            <el-empty description="本单暂无可核验的文件条目" :image-size="70" />
          </div>

          <div v-else class="space-y-3">
            <!-- 场景 3：手审中途预审刚刚完成通知条（保序不覆盖已改行） -->
            <div
              v-if="draft.aiCompletionNotice && !draft.aiCompletionNotice.dismissed"
              class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-blue-200 bg-blue-50/80 px-3.5 py-2.5 text-xs text-blue-900"
            >
              <div class="min-w-0 flex-1 space-y-0.5">
                <div class="font-semibold">
                  ✨ AI 预审已完成：🟢 正常 {{ draft.aiCompletionNotice.green }} · 🟡 预警 {{ draft.aiCompletionNotice.yellow }} · 🔴 异常 {{ draft.aiCompletionNotice.red }}
                </div>
                <div class="text-[11px] text-blue-700">
                  已保留您的 {{ draft.aiCompletionNotice.touchedCount }} 项手动修改，当前列表顺序未变动
                </div>
              </div>
              <div class="flex shrink-0 flex-wrap items-center gap-1.5">
                <button
                  v-if="hasUnfilledAiRows"
                  type="button"
                  class="rounded-md border border-blue-300 bg-white px-2.5 py-1 text-[11px] font-medium text-blue-700 hover:bg-blue-50"
                  @click="store.fillUntouchedWithAi(taskId)"
                >一键填充未填项</button>
                <button
                  type="button"
                  class="rounded px-1.5 py-0.5 text-blue-400 hover:bg-blue-100 hover:text-blue-700"
                  title="收起提示"
                  @click="store.dismissAiCompletionNotice(taskId)"
                >✕</button>
              </div>
            </div>

            <!-- 风险速览（未完成预审时自动置顶关键业务提醒，如空缺/上次退回） -->
            <div v-if="!precheckDone && visibleRisks.length" class="space-y-1 rounded-xl border border-amber-200/80 bg-amber-50/70 px-3.5 py-2.5 text-xs text-amber-800">
              <div v-for="(r, ri) in visibleRisks" :key="ri" class="flex items-start gap-1.5 leading-relaxed">
                <span class="shrink-0">⚠</span>
                <span class="min-w-0 break-words">{{ r }}</span>
              </div>
            </div>

            <!-- 本节点无待审但存在历史已归档条目提示 -->
            <div v-if="!pendingRows.length" class="rounded-xl border border-blue-100 bg-blue-50/60 px-3.5 py-2.5 text-xs text-blue-800">
              ℹ 本节点暂无须逐条判定的条目（其余条目已于往期节点通过或尚未上传），可在下方浏览完整文件类别后直接在底栏提交总体结论。
            </div>

            <!-- 统一归档节点分组渲染（固定：归档分组 + 详览，不再提供切换工具条） -->
            <div class="space-y-3">
              <div
                v-for="section in displaySections"
                :key="section.key"
                class="overflow-hidden rounded-xl border border-gray-200 bg-white"
              >
                <!-- 归档节点分组头 -->
                <button
                  type="button"
                  class="flex w-full flex-wrap items-center justify-between gap-2 border-b border-gray-100 bg-gray-50/90 px-3.5 py-2 text-left transition-colors hover:bg-gray-100/80"
                  @click="toggleGroup(section.key)"
                >
                  <span class="flex min-w-0 items-center gap-1.5 text-xs font-semibold text-gray-800">
                    <span class="inline-block w-3 text-[10px] text-gray-400 transition-transform" :class="groupOpen[section.key] ? '' : '-rotate-90'">▾</span>
                    <span class="truncate">{{ section.nodeName }}</span>
                  </span>
                  <span class="flex shrink-0 flex-wrap items-center gap-1.5 text-[11px] text-gray-500">
                    <span>共 {{ section.items.length }} 项</span>
                    <span v-if="section.pendingCount < section.items.length" class="rounded bg-blue-50 px-1.5 py-0.5 text-[10px] font-medium text-blue-600">待审 {{ section.pendingCount }}</span>
                    <span v-if="section.vacantCount > 0" class="rounded bg-amber-50 px-1.5 py-0.5 text-[10px] font-medium text-amber-700">空缺 {{ section.vacantCount }}</span>
                    <span v-if="section.returnedCount > 0" class="rounded bg-red-50 px-1.5 py-0.5 text-[10px] font-medium text-red-600">退回 {{ section.returnedCount }}</span>
                    <span v-if="section.undecidedCount > 0" class="rounded bg-amber-100 px-1.5 py-0.5 text-[10px] font-semibold text-amber-700">待判定 {{ section.undecidedCount }}</span>
                  </span>
                </button>

                <!-- 条目卡片列表 -->
                <div v-show="groupOpen[section.key]" class="space-y-2.5 p-3">
                  <template v-for="item in section.items" :key="itemKey(item)">
                    <!-- 只读全貌项（往期已通过 / 待上传） -->
                    <div
                      v-if="!item.pending"
                      class="space-y-1.5 rounded-xl border border-gray-200/80 bg-gray-50/70 px-3.5 py-2.5 text-xs"
                    >
                      <div class="flex flex-wrap items-center justify-between gap-2">
                        <div class="flex min-w-0 flex-1 flex-wrap items-center gap-1.5">
                          <span class="shrink-0 rounded bg-gray-200/70 px-1.5 py-0.5 text-[10px] font-medium text-gray-600">只读</span>
                          <span class="min-w-0 break-words font-semibold text-gray-800">{{ item.category || '—' }}</span>
                          <span v-if="item.categoryCode" class="shrink-0 rounded bg-white px-1.5 py-0.5 font-mono text-[10px] text-gray-500">{{ item.categoryCode }}</span>
                          <span class="shrink-0 rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] text-gray-600">{{ item.statusLabel }}</span>
                        </div>
                        <span class="shrink-0 text-[11px] text-gray-400">
                          {{ item.statusLabel === '待上传' ? '待上传 · 不在待审范围' : '往期已通过 · 本次只读' }}
                        </span>
                      </div>
                      <div class="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-gray-600">
                        <a
                          v-if="item.fileUrl"
                          :href="item.fileUrl"
                          target="_blank"
                          rel="noopener"
                          class="font-medium text-blue-600 hover:underline"
                        >📎 原件：{{ item.fileName || '查看原件' }}</a>
                        <span v-else class="text-gray-400">{{ item.notApplicable === 2 ? '原件：不涉及' : '原件：无' }}</span>
                        <span v-if="item.summary" class="min-w-0 flex-1 truncate text-gray-500" :title="item.summary">摘要：{{ item.summary }}</span>
                        <button type="button" class="ml-auto shrink-0 text-blue-600 hover:underline" @click="openCompare(item)">完整对照 ▸</button>
                      </div>
                    </div>

                    <!-- 本节点可审待审项 -->
                    <div
                      v-else
                      :id="`review-item-${item.rowNo}`"
                      class="space-y-2.5 rounded-xl border p-3.5 transition-all"
                      :class="[
                        rowCardClass(item),
                        isFlashing(item.rowNo) ? 'ai-flash border-blue-600' : '',
                        (judgeErrors[item.rowNo] || opinionErrors[item.rowNo]) ? 'ring-1 ring-red-400' : ''
                      ]"
                    >
                      <!-- 条目头：编号、类别、编码、状态、AI 核验状态、人工判定切换 -->
                      <div class="flex flex-wrap items-start justify-between gap-2">
                        <div class="min-w-0 flex-1 space-y-1">
                          <div class="flex flex-wrap items-center gap-1.5 text-xs">
                            <span class="shrink-0 font-mono text-gray-400">#{{ item.rowNo }}</span>
                            <span class="min-w-0 break-words text-sm font-semibold text-gray-900">{{ item.category || '—' }}</span>
                            <span v-if="item.categoryCode" class="shrink-0 rounded border border-gray-200 bg-gray-50 px-1.5 py-0.5 font-mono text-[10px] text-gray-500">{{ item.categoryCode }}</span>
                            <span v-if="item.statusLabel" class="shrink-0 rounded border px-1.5 py-0.5 text-[11px]" :class="statusBadgeClass(item.statusLabel)">{{ item.statusLabel }}</span>
                            <span v-if="item.returned" class="shrink-0 rounded border border-amber-200 bg-amber-50 px-1.5 py-0.5 text-[11px] font-medium text-amber-700">上次退回</span>
                            <span v-if="item.isConfidential" class="shrink-0 rounded bg-amber-50 px-1.5 py-0.5 text-[10px] text-amber-700">涉密 · 人工抽查</span>

                            <!-- AI 灯色 / 渐进核验状态 -->
                            <span v-if="item.hasAiResult" class="inline-flex shrink-0 items-center gap-1 rounded-full border px-2 py-0.5 text-[11px] font-medium" :class="lightBadgeClass(item.lightColor)">
                              <span class="h-1.5 w-1.5 rounded-full" :class="lightDotClass(item.lightColor)"></span>AI {{ lightLabel(item.lightColor) }}
                            </span>
                            <span v-else-if="precheckRunning" class="inline-flex shrink-0 items-center gap-1 rounded-full border border-blue-200 bg-blue-50 px-2 py-0.5 text-[11px] text-blue-600">
                              <el-icon :size="10" class="is-loading"><Loading /></el-icon>AI 核验中…
                            </span>
                            <span v-else-if="precheckFailed" class="shrink-0 rounded-full border border-amber-200 bg-amber-50 px-2 py-0.5 text-[11px] text-amber-700">
                              预审未完成
                            </span>
                            <span v-else class="shrink-0 rounded-full border border-gray-200 bg-gray-50 px-2 py-0.5 text-[11px] text-gray-500">
                              待 AI 核验
                            </span>

                            <span v-if="item.tagText" class="shrink-0 rounded px-1.5 py-0.5 text-[10px]" :class="tagLevelClass(item.tagLevel)">{{ item.tagText }}</span>
                            <span v-if="isFlashing(item.rowNo)" class="shrink-0 rounded bg-blue-100 px-2 py-0.5 text-[10px] font-semibold text-blue-600">✨ 已按左侧指令更新</span>
                            <span v-else-if="rowState(item.rowNo)?.userTouched" class="shrink-0 rounded border border-indigo-200 bg-indigo-50 px-1.5 py-0.5 text-[10px] font-medium text-indigo-600">✎ 已人工判定</span>
                          </div>

                          <!-- 原件 / 补充附件（完整对照入口移至下方「原始填报摘要」右上角「更多」） -->
                          <div class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs">
                            <a
                              v-if="item.fileUrl"
                              :href="item.fileUrl"
                              target="_blank"
                              rel="noopener"
                              class="inline-flex items-center gap-1 font-medium text-blue-600 hover:underline"
                            >📎 原件：{{ item.fileName || '查看原件' }}</a>
                            <span v-else-if="Number(item.notApplicable) === 2" class="text-gray-400">原件：不涉及</span>
                            <span v-else class="font-medium text-red-500">原件：未上传</span>
                            <a
                              v-if="item.extraAttachmentUrl"
                              :href="item.extraAttachmentUrl"
                              target="_blank"
                              rel="noopener"
                              class="inline-flex items-center gap-1 font-medium text-amber-600 hover:underline"
                            >📎 补充附件：{{ item.extraAttachmentName || '查看附件' }}</a>
                          </div>
                        </div>

                        <!-- 逐条判定（PM 角色；1A 下空缺/上次退回初始待定 pass === null） -->
                        <div v-if="canJudge && judged(item.rowNo) !== undefined" class="flex shrink-0 items-center gap-1.5">
                          <span
                            v-if="judged(item.rowNo) === null"
                            class="rounded border px-1.5 py-0.5 text-[10px] font-semibold"
                            :class="judgeErrors[item.rowNo] ? 'border-red-300 bg-red-50 text-red-600' : 'border-amber-200 bg-amber-50 text-amber-700'"
                          >待人工判定</span>
                          <div
                            class="inline-flex overflow-hidden rounded-lg border bg-white text-xs"
                            :class="judgeErrors[item.rowNo] ? 'border-red-300' : 'border-gray-200'"
                          >
                            <button
                              type="button"
                              class="px-2.5 py-1 font-medium transition-colors"
                              :class="judged(item.rowNo) === true ? 'bg-emerald-50 font-semibold text-emerald-600' : 'text-gray-500 hover:bg-gray-50'"
                              @click="onJudgeClick(item.rowNo, true)"
                            >✓ 通过</button>
                            <button
                              type="button"
                              class="border-l border-gray-200 px-2.5 py-1 font-medium transition-colors"
                              :class="judged(item.rowNo) === false ? 'bg-red-50 font-semibold text-red-600' : 'text-gray-500 hover:bg-gray-50'"
                              @click="onJudgeClick(item.rowNo, false)"
                            >✕ 退回</button>
                          </div>
                        </div>
                        <span
                          v-else-if="!canJudge && item.hasAiResult && judged(item.rowNo) !== null && judged(item.rowNo) !== undefined"
                          class="shrink-0 rounded border px-2 py-0.5 text-[11px] font-medium"
                          :class="judged(item.rowNo) ? 'border-emerald-200 bg-emerald-50 text-emerald-600' : 'border-red-200 bg-red-50 text-red-600'"
                        >
                          {{ judged(item.rowNo) ? 'AI 建议正常' : 'AI 检出异常' }}
                        </span>
                      </div>

                      <!-- 文件类别完整详情结构（详览模式，常显） -->
                      <div class="grid grid-cols-1 gap-2 text-xs sm:grid-cols-2">
                        <!-- 左栏：原始填报全貌（业务原表字段）；右上角「更多」打开完整对照 -->
                        <div class="space-y-1.5 rounded-lg border border-gray-100 bg-gray-50/70 px-3 py-2 leading-relaxed">
                          <div class="flex items-start justify-between gap-2">
                            <div class="min-w-0">
                              <span class="font-semibold text-gray-500">原始填报摘要：</span>
                              <span class="break-words text-gray-800">{{ item.summary || '—' }}</span>
                            </div>
                            <button
                              type="button"
                              class="shrink-0 rounded bg-blue-50 px-1.5 py-0.5 text-[11px] font-medium text-blue-600 transition-colors hover:bg-blue-100"
                              @click="openCompare(item)"
                            >更多 ▸</button>
                          </div>
                          <div class="flex flex-wrap gap-x-3 gap-y-0.5 text-[11px] text-gray-600">
                            <span><span class="text-gray-400">提供人/时间：</span>{{ joinNonEmpty([item.provider, item.providerTime], ' · ') || '—' }}</span>
                            <span><span class="text-gray-400">申报人备注：</span>{{ item.remark || '—' }}</span>
                          </div>
                          <div v-if="item.returned || item.lastPmOpinion" class="text-[11px]">
                            <span class="text-gray-400">上次 PM 意见：</span>
                            <span :class="item.returned ? 'font-medium text-amber-700' : 'text-gray-700'">{{ item.lastPmOpinion || '—' }}</span>
                          </div>
                        </div>

                        <!-- 右栏：AI 核验依据 / 人工核对参考 / 场景3冲突提醒 -->
                        <div class="space-y-1.5 rounded-lg border border-gray-100 bg-white px-3 py-2 leading-relaxed">
                          <template v-if="item.hasAiResult">
                            <div>
                              <b class="text-blue-600">🤖 AI 核验依据：</b>
                              <span class="break-words text-gray-800">{{ item.evidence || '—' }}</span>
                            </div>
                            <!-- 场景 3 冲突提示：人工选了通过，但 AI 检出红灯 -->
                            <div
                              v-if="canJudge && rowState(item.rowNo)?.userTouched && judged(item.rowNo) === true && item.lightColor === 'RED'"
                              class="flex flex-wrap items-center justify-between gap-1.5 rounded border border-red-200 bg-red-50/70 px-2 py-1 text-[11px] text-red-700"
                            >
                              <span>⚠ 复核提醒：AI 检出异常，您当前判定通过</span>
                              <button
                                type="button"
                                class="shrink-0 rounded border border-red-300 bg-white px-1.5 py-0.5 font-semibold text-red-600 hover:bg-red-50"
                                @click="onAdoptAi(item)"
                              >采纳 AI 改为退回</button>
                            </div>
                          </template>
                          <template v-else-if="!canJudge">
                            <div>
                              <span class="font-semibold text-gray-500">✎ PM 审核意见：</span>
                              <span class="break-words text-gray-800">{{ item.lastPmOpinion || item.pmOpinion || '—（暂无逐条 PM 意见）' }}</span>
                            </div>
                          </template>
                          <template v-else>
                            <div class="text-gray-500">
                              <span class="font-semibold text-gray-600">人工核对指引：</span>
                              <span v-if="precheckRunning">AI 正在后台核验原件，您可对照左侧填报信息与原件链接直接判定。</span>
                              <span v-else-if="item.returned">本条目上次被退回，请重点核对是否已按「上次 PM 意见」完成补正。</span>
                              <span v-else-if="Number(item.notApplicable) === 1">本条目申报为「空缺」，请核对是否有受理回执佐证；若放行或退回均须写明意见。</span>
                              <span v-else>暂无 AI 核验记录，请查阅上方原件与左侧填报摘要后做出判定。</span>
                            </div>
                          </template>
                        </div>
                      </div>

                      <!-- 逐条意见输入（PM 角色） -->
                      <div v-if="canJudge" class="space-y-1 text-xs">
                        <div class="flex flex-wrap items-center gap-2">
                          <span class="shrink-0 font-medium" :class="judged(item.rowNo) === false ? 'text-red-600' : (Number(item.notApplicable) !== 0 ? 'text-amber-700' : 'text-gray-500')">
                            {{ opinionLabel(item) }}
                          </span>
                          <input
                            :value="rowOpinion(item.rowNo)"
                            type="text"
                            class="min-w-[200px] flex-1 rounded-lg border bg-white px-2.5 py-1.5 text-xs outline-none focus:border-blue-400"
                            :class="(opinionError(item.rowNo) || judgeErrors[item.rowNo]) ? 'border-red-300' : 'border-gray-200'"
                            :placeholder="opinionPlaceholder(item)"
                            @input="onRowOpinionInput(item.rowNo, $event.target.value)"
                          />
                        </div>
                        <div v-if="judgeErrors[item.rowNo] || opinionError(item.rowNo)" class="pl-16 text-[11px] text-red-500">
                          {{ judgeErrors[item.rowNo] || opinionError(item.rowNo) }}
                        </div>
                      </div>
                    </div>
                  </template>
                </div>
              </div>
            </div>
          </div>
        </template>

        <!-- Tab 2：审批进度与日志 -->
        <template v-else-if="activeTab === 'logs'">
          <div class="space-y-4 text-xs">
            <div v-if="chain.length" class="grid grid-cols-1 gap-2.5 sm:grid-cols-3">
              <div
                v-for="(n, idx) in chain"
                :key="idx"
                class="space-y-1 rounded-xl border p-3"
                :class="chainDone(n) ? 'border-emerald-200 bg-emerald-50/60' : chainCurrent(n) ? 'border-2 border-blue-200 bg-blue-50/60' : 'border-gray-100 bg-gray-50'"
              >
                <div class="flex items-center justify-between font-semibold">
                  <span class="min-w-0 truncate">{{ idx + 1 }}. {{ n.nodeName || n.step }}</span>
                  <span class="shrink-0 font-normal text-gray-500">{{ chainDone(n) ? '已完成' : chainCurrent(n) ? '当前' : '待流转' }}</span>
                </div>
                <div class="text-gray-700">{{ n.assigneeNames || n.assignee || n.actor || '—' }}</div>
                <div v-if="n.time" class="font-mono text-gray-400">{{ n.time }}</div>
              </div>
            </div>

            <div v-if="auditLogs.length" class="relative space-y-3 pl-5 before:absolute before:bottom-2 before:left-[7px] before:top-2 before:w-[2px] before:bg-gray-200">
              <div v-for="(log, li) in auditLogs" :key="li" class="relative">
                <span class="absolute -left-5 top-2 h-3.5 w-3.5 rounded-full border-2 border-white" :class="logDotClass(log.statusType)"></span>
                <div class="space-y-1.5 rounded-xl border border-gray-100 bg-gray-50 p-3">
                  <div class="flex flex-wrap items-center justify-between gap-2">
                    <div class="min-w-0">
                      <b class="text-gray-800">{{ log.node || '—' }}</b>
                      <span v-if="log.assignee" class="text-gray-600"> · {{ log.assignee }}</span>
                      <span class="ml-1 rounded border px-1.5 py-0.5" :class="logBadgeClass(log)">{{ log.actionLabel || log.status || '—' }}</span>
                    </div>
                    <span class="shrink-0 font-mono text-gray-400">{{ log.time || '—' }}</span>
                  </div>
                  <div v-if="log.opinion" class="text-gray-600">{{ log.opinion }}</div>
                  <div v-if="log.returnedDetails?.length" class="space-y-1 rounded-lg border border-red-100 bg-red-50/70 p-2.5">
                    <div class="font-semibold text-red-600">当时退回明细：</div>
                    <div v-for="(d, di) in log.returnedDetails" :key="di" class="text-gray-600">• {{ d }}</div>
                  </div>
                </div>
              </div>
            </div>
            <el-empty v-if="!chain.length && !auditLogs.length" description="暂无审批链与轨迹信息" :image-size="70" />
          </div>
        </template>

        <!-- Tab 3：台账基础信息 -->
        <template v-else>
          <div class="space-y-4 text-xs">
            <div class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
              <div v-for="f in basicFields" :key="f.label" class="rounded-xl bg-gray-50 p-3">
                <div class="text-gray-400">{{ f.label }}</div>
                <div class="mt-1 break-all font-medium text-gray-800" :class="f.mono ? 'font-mono' : ''">{{ f.value || '—' }}</div>
              </div>
            </div>
            <div class="rounded-xl border border-blue-100 bg-blue-50/60 p-3.5 leading-relaxed text-gray-700">
              <b>流转规则说明：</b>{{ flowRuleText }}
            </div>
          </div>
        </template>
      </div>

      <!-- 常驻底栏（始终可操作，预审中也不锁定） -->
      <footer v-if="!isSubmitted" class="shrink-0 space-y-2.5 border-t border-gray-100 bg-gray-50 px-5 py-3 text-xs">
        <!-- 特殊流程末位：下级安排 + 选人框 -->
        <div v-if="showApproverRow" class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-gray-200 bg-white px-3 py-2">
          <div class="flex flex-wrap items-center gap-3">
            <span class="font-semibold text-gray-800">下级安排：</span>
            <label class="inline-flex cursor-pointer items-center gap-1">
              <input v-model="draft.nextMode" type="radio" value="assign" class="accent-blue-600" @change="store.setNextMode(taskId, 'assign')" />
              <span>指定会签人</span>
            </label>
            <label v-if="basic.canFinish" class="inline-flex cursor-pointer items-center gap-1">
              <input v-model="draft.nextMode" type="radio" value="finish" class="accent-blue-600" @change="store.setNextMode(taskId, 'finish')" />
              <span>直接办结</span>
            </label>
          </div>
          <div v-if="draft.nextMode === 'assign'" class="flex flex-wrap items-center gap-1.5">
            <template v-if="draft.selectedApprovers.length">
              <span
                v-for="u in draft.selectedApprovers"
                :key="u.userId"
                class="inline-flex items-center gap-1 rounded-full border border-blue-200 bg-blue-50 px-2 py-0.5 text-blue-700"
              >
                {{ u.nickname }}<span v-if="u.deptName" class="text-blue-400">·{{ u.deptName }}</span>
                <button type="button" class="text-blue-400 hover:text-red-500" @click="removeApprover(u.userId)">✕</button>
              </span>
            </template>
            <span v-else class="font-medium text-amber-600">尚未选择会签人</span>
            <button
              type="button"
              class="inline-flex items-center gap-1 rounded-lg border border-dashed border-blue-600 bg-blue-50 px-2.5 py-0.5 font-semibold text-blue-600 hover:opacity-90"
              @click="approverVisible = true"
            >👥 选择/调整审批人（{{ draft.selectedApprovers.length }}）▸</button>
          </div>
        </div>

        <!-- 汇总意见 / 整单驳回必填输入框 + 流向说明 -->
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div class="flex min-w-0 flex-1 flex-wrap items-center gap-2">
            <span class="shrink-0 font-semibold" :class="draft.action === 'reject' ? 'text-red-600' : 'text-gray-800'">
              {{ draft.action === 'reject' ? '驳回原因*：' : '汇总意见：' }}
            </span>
            <input
              v-if="editingOverall || draft.action === 'reject'"
              v-refocus="editingOverall"
              :value="draft.overallOpinion"
              type="text"
              :placeholder="draft.action === 'reject' ? '请填写整单退回原因与修改要求（必填）' : '请输入总体审批意见'"
              class="min-w-[220px] max-w-md flex-1 rounded-md border bg-white px-2.5 py-1 text-xs outline-none"
              :class="overallError ? 'border-red-400' : 'border-blue-600'"
              @input="onOverallInput($event.target.value)"
              @blur="editingOverall = false"
            />
            <template v-else>
              <span class="min-w-0 max-w-[380px] truncate text-gray-800" :title="draft.overallOpinion">{{ draft.overallOpinion || '（未填写）' }}</span>
              <button type="button" class="text-blue-600 hover:underline" @click="editingOverall = true">微调</button>
            </template>
            <span v-if="overallError" class="text-[11px] text-red-500">{{ overallError }}</span>
          </div>
          <span class="min-w-0 text-gray-500">
            {{ nextDesc }}
            <span v-if="canJudge && draft.action !== 'reject' && undecidedRows.length" class="ml-1 font-medium text-amber-600">
              · 尚有 {{ undecidedRows.length }} 项待判定
            </span>
          </span>
        </div>

        <!-- 刹车按钮 + 连审开关 + 主提交 -->
        <div class="flex flex-wrap items-center justify-between gap-2 border-t border-gray-100 pt-1.5">
          <div class="flex flex-wrap items-center gap-2.5">
            <button
              v-if="draft.action !== 'reject'"
              type="button"
              class="rounded-lg border border-red-200 bg-red-50 px-3 py-1.5 font-medium text-red-600 hover:opacity-90"
              :disabled="store.isLocked"
              @click="onForceReject"
            >退回修改</button>
            <button
              v-else
              type="button"
              class="rounded-lg border border-gray-200 bg-white px-3 py-1.5 text-gray-700"
              @click="onCancelForceReject"
            >取消整单退回</button>
          </div>
          <button
            type="button"
            class="rounded-lg px-4 py-2 font-semibold shadow-sm disabled:cursor-not-allowed disabled:opacity-50"
            :class="draft.action === 'reject' ? 'bg-red-600 text-white hover:brightness-110' : 'bg-blue-600 text-white hover:brightness-110'"
            :disabled="precheckLoading || store.isLocked || submitting"
            @click="onSubmit"
          >
            {{ primaryBtnLabel }} →
          </button>
        </div>
      </footer>

      <!-- 已提交留痕底栏 -->
      <footer v-else class="flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-gray-100 bg-gray-50 px-5 py-3 text-xs">
        <span class="font-medium text-emerald-600">✓ 已完成提交：{{ store.submitted[taskId]?.actionTitle }}</span>
        <div class="flex items-center gap-2">
          <button type="button" class="rounded-lg border border-gray-200 bg-white px-3 py-1.5 font-medium" @click="store.backToQueue()">返回待办队列</button>
          <button
            v-if="nextTaskId"
            type="button"
            class="rounded-lg bg-blue-600 px-3.5 py-1.5 font-semibold text-white hover:brightness-110"
            @click="openTask(nextTaskId)"
          >继续审下一条（{{ store.todoCount }}）→</button>
        </div>
      </footer>

      <!-- 完整对照弹窗（左右对照 + 翻阅 + 当场改判） -->
      <ReviewExtraFieldsDrawer
        v-model="compareVisible"
        v-model:index="compareIndex"
        :items="compareList"
        :task-title="basic.title || ''"
        :can-judge="canJudge && !store.isLocked"
        :pass-map="passMap"
        @judge="onCompareJudge"
      />

      <!-- 下级会签选人抽屉 -->
      <ReviewApproverPickerDrawer
        v-model="approverVisible"
        :recommended="precheck.recommendedApprovers || []"
        :depts="precheck.depts || []"
        :selected-ids="draft.selectedApprovers.map((u) => u.userId)"
        @confirm="onApproversConfirm"
      />
    </template>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Loading } from '@element-plus/icons-vue'
import { collectAiItemsFromPrecheck, useReviewWorkbenchStore } from '@/stores/reviewWorkbench'
import { fetchPrecheckDetail } from '@/api/review'
import ReviewExtraFieldsDrawer from './ReviewExtraFieldsDrawer.vue'
import ReviewApproverPickerDrawer from './ReviewApproverPickerDrawer.vue'

const props = defineProps({
  /** 左侧正在流式输出（无关对话/查数时右侧显示「草稿已保持」） */
  sideQueryActive: { type: Boolean, default: false }
})
const emit = defineEmits(['fast-submit'])

const store = useReviewWorkbenchStore()

const activeTab = ref('files')
const editingOverall = ref(false)
const overallError = ref('')
const groupOpen = reactive({})
const compareVisible = ref(false)
const compareIndex = ref(0)
const approverVisible = ref(false)
const submitting = ref(false)
const retryingPrecheck = ref(false)
const opinionErrors = reactive({})
const judgeErrors = reactive({})

const taskId = computed(() => String(store.activeTaskId || ''))
const detail = computed(() => store.activeDetail)
const basic = computed(() => detail.value?.basicInfo || {})
const precheck = computed(() => detail.value?.precheck || {})
const docLedger = computed(() => detail.value?.docLedger !== false)

const draft = computed(() => store.drafts[taskId.value] || {
  action: 'approve',
  overallOpinion: '',
  rowDecisions: {},
  nextMode: 'assign',
  selectedApprovers: [],
  dirty: 0,
  aiCompletionNotice: null
})

const isSpecial = computed(() => basic.value.flowType === 'special')
const isSubmitted = computed(() => Boolean(store.submitted[taskId.value]))
const canJudge = computed(() => Boolean(basic.value.pmOpinion) && docLedger.value && !store.isLocked && !isSubmitted.value)

const precheckStatus = computed(() => String(precheck.value.status || ''))
const precheckLoading = computed(() => precheckStatus.value === 'LOADING')
const precheckRunning = computed(() => ['QUEUED', 'RUNNING'].includes(precheckStatus.value))
const precheckFailed = computed(() => ['FAILED', 'CANCELLED'].includes(precheckStatus.value))

const focusItems = computed(() => (Array.isArray(precheck.value.focusItems) ? precheck.value.focusItems : []))
const normalItems = computed(() => (Array.isArray(precheck.value.normalItems) ? precheck.value.normalItems : []))
const aiItems = computed(() => collectAiItemsFromPrecheck(precheck.value))

const precheckDone = computed(() =>
  ['DONE', 'PARTIAL_DONE'].includes(precheckStatus.value)
  && (focusItems.value.length + normalItems.value.length > 0
    || Number(precheck.value.greenCount || 0) + Number(precheck.value.yellowCount || 0) + Number(precheck.value.redCount || 0) > 0)
)

/** 合并 nodes 全貌骨架与已产出的 AI 核验条目（兼顾无 nodes 的历史载荷） */
const unifiedNodeGroups = computed(() => {
  const aiByEntry = new Map()
  const aiByRow = new Map()
  for (const r of aiItems.value) {
    if (r.entryId) aiByEntry.set(String(r.entryId), r)
    if (Number(r.rowNo) > 0) aiByRow.set(Number(r.rowNo), r)
  }

  const rawNodes = Array.isArray(detail.value?.nodes) ? detail.value.nodes : []
  if (rawNodes.length) {
    const hasPendingFlag = rawNodes.some((g) => (g.items || []).some((it) => typeof it?.pending === 'boolean'))
    let seq = 0
    return rawNodes.map((group, gi) => {
      const nodeName = group.nodeName || '文件填报'
      const key = String(group.nodeId || `${nodeName}-${gi}`)
      const items = (group.items || []).map((it) => {
        seq++
        const isPending = hasPendingFlag ? it.pending === true : Number(it.rowNo) > 0
        const ai = (it.entryId && aiByEntry.get(String(it.entryId)))
          || (isPending && Number(it.rowNo) > 0 ? aiByRow.get(Number(it.rowNo)) : null)
        return {
          ...it,
          ...(ai || {}),
          _seq: seq,
          groupName: it.groupName || nodeName,
          pending: isPending,
          hasAiResult: Boolean(ai),
          lightColor: ai?.lightColor || it.lightColor || '',
          lastPmOpinion: it.lastPmOpinion || ai?.lastPmOpinion || it.pmOpinion || ''
        }
      })
      return { key, nodeName, defaultOpen: group.defaultOpen, items }
    })
  }

  // 兜底：若载荷仅含 precheck 明细不含 nodes，按 groupName 分组
  if (!aiItems.value.length) return []
  const byGroup = new Map()
  aiItems.value.forEach((r, idx) => {
    const gn = r.groupName || '文件填报'
    if (!byGroup.has(gn)) byGroup.set(gn, [])
    byGroup.get(gn).push({
      ...r,
      _seq: idx + 1,
      groupName: gn,
      pending: Number(r.rowNo) > 0,
      hasAiResult: true
    })
  })
  return [...byGroup.entries()].map(([nodeName, items], gi) => ({
    key: `${nodeName}-${gi}`,
    nodeName,
    defaultOpen: true,
    items
  }))
})

const allLedgerRows = computed(() => unifiedNodeGroups.value.flatMap((g) => g.items))
const pendingRows = computed(() => allLedgerRows.value.filter((r) => r.pending && Number(r.rowNo) > 0))
const aiDoneCount = computed(() => pendingRows.value.filter((r) => r.hasAiResult).length)

const totalEntries = computed(() => {
  const t = Number(precheck.value.totalEntries || 0)
  return t > 0 ? t : pendingRows.value.length
})
const displayTotalEntries = computed(() => totalEntries.value || pendingRows.value.length || '…')
const runningProgressPercent = computed(() => {
  const total = Number(precheck.value.totalEntries || pendingRows.value.length || 0)
  const done = Number(precheck.value.doneEntries || 0)
  if (!total) return precheckStatus.value === 'RUNNING' ? 12 : 6
  return Math.min(100, Math.max(6, Math.round((done / total) * 100)))
})

const passCount = computed(() => pendingRows.value.filter((r) => judged(r.rowNo) === true).length)
const rejectRows = computed(() => pendingRows.value.filter((r) => judged(r.rowNo) === false))
const rejectCount = computed(() => rejectRows.value.length)
const undecidedRows = computed(() => pendingRows.value.filter((r) => judged(r.rowNo) === null))

const hasUnfilledAiRows = computed(() =>
  pendingRows.value.some((r) => {
    const cur = rowState(r.rowNo)
    return cur && (cur.pass === null || (!cur.userTouched && !cur.updatedByVoice))
  })
)

/** 归档节点分组视图（固定分组展示，不做筛选/平铺重排） */
const displaySections = computed(() => {
  const out = []
  for (const g of unifiedNodeGroups.value) {
    if (!g.items.length) continue
    out.push({
      key: g.key,
      nodeName: g.nodeName,
      items: g.items,
      pendingCount: g.items.filter((r) => r.pending).length,
      vacantCount: g.items.filter((r) => r.statusLabel === '空缺').length,
      returnedCount: g.items.filter((r) => r.returned).length,
      undecidedCount: canJudge.value ? g.items.filter((r) => r.pending && judged(r.rowNo) === null).length : 0
    })
  }
  return out
})

const compareList = computed(() => displaySections.value.flatMap((s) => s.items))

const visibleRisks = computed(() => {
  const list = Array.isArray(detail.value?.risks) ? detail.value.risks : []
  return list.filter((r) => !String(r || '').startsWith('特殊流程：通过后需指定下级会签审批人'))
})

// 分组默认展开（空缺/退回/少条目自动全展开，让用户一眼看到全貌）
watch(unifiedNodeGroups, (groups) => {
  const expandAll = allLedgerRows.value.length <= 25
  for (const g of groups) {
    if (g.key in groupOpen) continue
    const hasFocus = g.defaultOpen || g.items.some((r) => r.returned || r.statusLabel === '空缺' || r.lightColor === 'RED' || r.lightColor === 'YELLOW')
    groupOpen[g.key] = expandAll || hasFocus || groups.length === 1
  }
}, { immediate: true })

const chain = computed(() => (Array.isArray(detail.value?.chain) ? detail.value.chain : []))
const auditLogs = computed(() => (Array.isArray(detail.value?.auditLogs) ? detail.value.auditLogs : []))
const currentNodeName = computed(() =>
  basic.value.currentNodeName
  || chain.value.find((n) => !chainDone(n))?.nodeName
  || (basic.value.pmOpinion ? 'PM审核' : '部门/领导审核')
)

const waitingDays = computed(() => Number(basic.value.waitingDays || 0))
const isOverdue = computed(() => waitingDays.value >= 7)

const tabs = computed(() => [
  { key: 'files', label: docLedger.value ? `文件核验与判定（${pendingRows.value.length}）` : '审批事项说明' },
  { key: 'logs', label: `审批进度与日志（${auditLogs.value.length}）` },
  { key: 'basic', label: '台账基础信息' }
])

const basicFields = computed(() => {
  const b = basic.value
  return [
    { label: '所属项目', value: b.projectName },
    { label: '项目编号', value: b.projectCode, mono: true },
    { label: '阶段/环节', value: b.stageName },
    { label: '所属部门', value: b.deptName },
    { label: '提交人', value: b.initiatorName },
    { label: '台账状态', value: b.ledgerStatusLabel },
    { label: '流程类型', value: isSpecial.value ? '特殊流程' : '常规流程' },
    { label: '当前节点', value: currentNodeName.value },
    { label: '会签位置', value: b.isLastInNode ? '本节点最后一位' : '还有他人未审' },
    { label: '创建时间', value: b.createTime, mono: true },
    { label: '任务 ID', value: taskId.value, mono: true },
    { label: '批次号', value: b.docNumber, mono: true }
  ]
})

const flowRuleText = computed(() => {
  if (isSpecial.value) {
    return basic.value.canFinish
      ? '特殊流程本节点末位，且具备终结权限：可直接办结定稿，也可指定下一级部门会签。'
      : '特殊流程：审批通过时必须指定下一级审批人（部门会签）。'
  }
  const next = chain.value.find((n) => !chainDone(n))
  return `常规流程：系统按预设链条自动流转，通过后进入「${next?.nodeName || '下一节点'}」，无需手动选人。`
})

const showApproverRow = computed(() =>
  isSpecial.value
  && basic.value.isLastInNode
  && draft.value.action === 'approve'
  && !isSubmitted.value
)

const prevTaskId = computed(() => {
  const idx = store.queueItems.findIndex((it) => String(it.taskId) === taskId.value)
  if (idx <= 0) return ''
  return String(store.queueItems[idx - 1].taskId)
})
const nextTaskId = computed(() => {
  const idx = store.queueItems.findIndex((it) => String(it.taskId) === taskId.value)
  if (idx < 0 || idx >= store.queueItems.length - 1) return ''
  return String(store.queueItems[idx + 1].taskId)
})

const nextDesc = computed(() => {
  if (draft.value.action === 'reject') return `整单退回发起人（${basic.value.initiatorName || '申报人'}）`
  if (rejectCount.value > 0) return `退回发起人补正 ${rejectCount.value} 项`
  if (showApproverRow.value) {
    return draft.value.nextMode === 'finish'
      ? '直接办结定稿，台账归档'
      : `转交会签：${draft.value.selectedApprovers.map((u) => `${u.nickname}（${u.deptName}）`).join('、') || '请指定审批人'}`
  }
  const next = chain.value.find((n) => !chainDone(n))
  return `通过后自动流转至「${next?.nodeName || '下一节点'}」`
})

const primaryBtnLabel = computed(() => {
  if (draft.value.action === 'reject') return '确认整单退回'
  if (rejectCount.value > 0) return `确认部分通过并退回（${rejectCount.value} 项）`
  if (showApproverRow.value) {
    return draft.value.nextMode === 'finish'
      ? '审批通过并办结定稿'
      : `审批通过并转交会签（${draft.value.selectedApprovers.length} 人）`
  }
  return '提交本节点通过'
})

const passMap = computed(() => {
  const out = {}
  for (const [rowNo, d] of Object.entries(draft.value.rowDecisions || {})) {
    out[rowNo] = d.pass
  }
  return out
})

// ── 草稿读写 ──

function rowState(rowNo) {
  return draft.value.rowDecisions?.[rowNo] || null
}

function judged(rowNo) {
  const d = draft.value.rowDecisions?.[rowNo]
  if (!d || Number(rowNo) <= 0) return undefined
  if (d.pass === null) return null
  return d.pass !== false
}

function rowOpinion(rowNo) {
  const d = draft.value.rowDecisions?.[rowNo]
  return d?.opinion ?? ''
}

function onRowOpinionInput(rowNo, value) {
  store.setRowOpinion(taskId.value, rowNo, value)
  delete opinionErrors[rowNo]
}

function onOverallInput(value) {
  store.setOverallOpinion(taskId.value, value)
  overallError.value = ''
}

const AGREE_PHRASES = new Set(['通过', '通过。', '同意', '同意。', '部分通过。', '资料已复核，通过'])
const AGREE_RE = /^(同意|通过|同意通过|无异议|审核通过|核验通过|ok|pass)[。！!.\s]*$/i
function isAgreePhrase(text) {
  const t = String(text || '').trim()
  return !t || AGREE_PHRASES.has(t) || AGREE_RE.test(t)
}

function onJudgeClick(rowNo, pass) {
  delete judgeErrors[rowNo]
  if (!pass && isAgreePhrase(rowOpinion(rowNo))) {
    store.setRowOpinion(taskId.value, rowNo, '')
    opinionErrors[rowNo] = '退回项必须填写具体退回原因与补正要求'
  } else if (pass) {
    delete opinionErrors[rowNo]
  }
  store.setRowJudge(taskId.value, rowNo, pass)
}

function onAdoptAi(item) {
  delete judgeErrors[item.rowNo]
  delete opinionErrors[item.rowNo]
  store.adoptAiForRow(taskId.value, item.rowNo, item)
}

function opinionError(rowNo) {
  return opinionErrors[rowNo] || ''
}

function opinionLabel(item) {
  if (judged(item.rowNo) === false) return '退回原因*：'
  if (Number(item.notApplicable) !== 0) return '审核说明*：'
  return '逐条意见：'
}

function opinionPlaceholder(item) {
  const state = judged(item.rowNo)
  if (state === false) return '请填写具体退回原因与补正要求（必填）'
  if (Number(item.notApplicable) !== 0) return '空缺/不涉及项若通过须填写原因说明（必填）'
  if (state === null) return '请先在右上角判定「通过」或「退回」，再确认意见'
  return item.hasAiResult ? 'AI 已预填，可微调后提交' : '默认：资料已复核，通过（可直接修改）'
}

function validateBeforeSubmit() {
  if (draft.value.action === 'reject') {
    if (!String(draft.value.overallOpinion || '').trim()) {
      overallError.value = '请填写整单退回原因'
      ElMessage.warning('整体驳回必须填写具体退回原因')
      return false
    }
    return true
  }

  let firstBadRow = null
  let firstMsg = ''

  if (canJudge.value) {
    for (const r of pendingRows.value) {
      const state = judged(r.rowNo)
      if (state === null) {
        judgeErrors[r.rowNo] = '请先判定「通过」或「退回」'
        if (!firstBadRow) {
          firstBadRow = r.rowNo
          firstMsg = '还有重点条目（空缺/上次退回）待人工判定，请先确认「通过」或「退回」'
        }
        continue
      }
      const text = String(rowOpinion(r.rowNo) || '').trim()
      if (state === false && (!text || isAgreePhrase(text))) {
        opinionErrors[r.rowNo] = '退回项必须填写具体退回原因与补正要求'
        if (!firstBadRow) {
          firstBadRow = r.rowNo
          firstMsg = '退回项意见不能为空或同意话术，请补充具体原因与补正要求'
        }
      } else if (state === true && Number(r.notApplicable) !== 0 && !text) {
        opinionErrors[r.rowNo] = '空缺/不涉及项按通过处理时，必须填写说明意见'
        if (!firstBadRow) {
          firstBadRow = r.rowNo
          firstMsg = '空缺/不涉及项按通过处理时，请补充原因说明'
        }
      } else {
        delete opinionErrors[r.rowNo]
      }
    }
  }

  if (firstBadRow != null) {
    ElMessage.warning(firstMsg)
    activeTab.value = 'files'
    ensureRowVisibleAndScroll(firstBadRow)
    return false
  }
  return true
}

function ensureRowVisibleAndScroll(rowNo) {
  const ownerGroup = unifiedNodeGroups.value.find((g) => g.items.some((it) => it.pending && Number(it.rowNo) === Number(rowNo)))
  if (ownerGroup) groupOpen[ownerGroup.key] = true
  scrollToRow(rowNo)
}

// ── 样式辅助 ──

function itemKey(item) {
  return item.entryId || (item.pending ? `p-${item.rowNo}` : `a-${item._seq}`)
}
function statusBadgeClass(label) {
  if (label === '空缺') return 'border-red-200 bg-red-50 text-red-600'
  if (label === '已取得') return 'border-emerald-200 bg-emerald-50 text-emerald-600'
  return 'border-gray-200 bg-gray-50 text-gray-500'
}
function rowCardClass(item) {
  const c = String(item.lightColor || '').toUpperCase()
  if (c === 'RED') return 'border-red-200 bg-red-50/40'
  if (c === 'YELLOW') return 'border-amber-200 bg-amber-50/40'
  if (!item.hasAiResult && (item.returned || item.statusLabel === '空缺')) {
    return 'border-amber-200 bg-amber-50/30'
  }
  return 'border-gray-200/80 bg-white shadow-sm'
}
function lightBadgeClass(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'RED') return 'border-red-200 bg-red-50 text-red-600'
  if (c === 'YELLOW') return 'border-amber-200 bg-amber-50 text-amber-600'
  return 'border-emerald-200 bg-emerald-50 text-emerald-600'
}
function lightDotClass(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'RED') return 'bg-red-500'
  if (c === 'YELLOW') return 'bg-amber-500'
  return 'bg-emerald-500'
}
function lightLabel(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'RED') return '异常'
  if (c === 'YELLOW') return '预警'
  return '正常'
}
function tagLevelClass(level) {
  if (level === 'red') return 'bg-red-100 text-red-600'
  if (level === 'green') return 'bg-emerald-100 text-emerald-600'
  return 'bg-amber-100 text-amber-700'
}
function isFlashing(rowNo) {
  const ts = store.flashRows[taskId.value]?.[rowNo]
  return Boolean(ts)
}

// ── 审批链/日志 ──

function chainDone(n) {
  return n.status === '已通过' || n.status === 'done'
}
function chainCurrent(n) {
  return n.status === '待审' || n.status === 'current'
}
function logDotClass(statusType) {
  if (statusType === 'returned') return 'border-red-500 bg-red-500'
  if (statusType === 'current') return 'border-blue-500 bg-blue-500'
  return 'border-emerald-500 bg-emerald-500'
}
function logBadgeClass(log) {
  if (log.statusType === 'returned') return 'border-red-200 bg-red-50 text-red-600'
  if (log.statusType === 'current') return 'border-blue-200 bg-blue-50 font-semibold text-blue-600'
  return 'border-emerald-200 bg-emerald-50 text-emerald-600'
}

// ── 交互 ──

function toggleGroup(key) {
  groupOpen[key] = !groupOpen[key]
}

function openCompare(item) {
  const key = itemKey(item)
  const idx = compareList.value.findIndex((r) => itemKey(r) === key)
  compareIndex.value = idx >= 0 ? idx : 0
  compareVisible.value = true
}

function onCompareJudge({ rowNo, pass }) {
  onJudgeClick(rowNo, pass)
}

function removeApprover(userId) {
  store.setSelectedApprovers(taskId.value, draft.value.selectedApprovers.filter((u) => u.userId !== userId))
}

function onApproversConfirm(users) {
  store.setSelectedApprovers(taskId.value, users)
}

function onForceReject() {
  store.setOverallAction(taskId.value, 'reject')
  overallError.value = ''
  editingOverall.value = true
  if (AGREE_RE.test(String(draft.value.overallOpinion || '').trim())) {
    store.setOverallOpinion(taskId.value, '材料需补充完善后重新提交审核。')
  }
}

function onCancelForceReject() {
  overallError.value = ''
  const nextAction = rejectCount.value > 0 ? 'partial' : 'approve'
  store.setOverallAction(taskId.value, nextAction)
  if (String(draft.value.overallOpinion || '').trim() === '材料需补充完善后重新提交审核。') {
    store.setOverallOpinion(taskId.value, nextAction === 'partial' ? '部分通过。' : '通过。')
  }
}

async function retryPrecheck() {
  if (retryingPrecheck.value || !taskId.value) return
  retryingPrecheck.value = true
  try {
    await store.loadDetail(taskId.value, true)
  } finally {
    retryingPrecheck.value = false
  }
}

async function copyDocNumber() {
  try {
    await navigator.clipboard.writeText(String(basic.value.docNumber || ''))
    ElMessage.success('批次号已复制')
  } catch {
    /* 剪贴板不可用时静默 */
  }
}

/** 前端防呆 → 通过后交 ChatView 走 prepare-submit 唤起 L3 终签 */
function onSubmit() {
  if (submitting.value || precheckLoading.value) return
  if (!validateBeforeSubmit()) return
  if (showApproverRow.value && draft.value.nextMode === 'assign' && !draft.value.selectedApprovers.length) {
    ElMessage.warning('请至少选择 1 位下级会签人，或改为直接办结定稿')
    approverVisible.value = true
    return
  }

  const rowDecisionsPayload = (basic.value.pmOpinion && draft.value.action !== 'reject')
    ? pendingRows.value.map((r) => {
      const d = draft.value.rowDecisions[r.rowNo] || {}
      const pass = d.pass !== false
      let opinion = String(d.opinion || '').trim()
      if (pass && Number(r.notApplicable) === 0 && !opinion) {
        opinion = '资料已复核，通过'
      }
      return {
        rowNo: r.rowNo,
        entryId: r.entryId || '',
        category: r.category || '',
        pass,
        opinion
      }
    })
    : []

  submitting.value = true
  emit('fast-submit', {
    taskId: taskId.value,
    title: basic.value.title,
    draft: {
      action: draft.value.action,
      overallOpinion: draft.value.overallOpinion,
      rowDecisions: rowDecisionsPayload,
      nextApproverIds: showApproverRow.value && draft.value.nextMode === 'assign'
        ? draft.value.selectedApprovers.map((u) => u.userId)
        : [],
      finishFlow: showApproverRow.value && draft.value.nextMode === 'finish',
      rejectTarget: 'originator',
      targetNodeName: ''
    },
    _done: () => { submitting.value = false }
  })
}

// ── 预审中自动轮询（2.5s；完成/失败/卸载自动停） ──

let pollTimer = null
let pollFailures = 0
const POLL_MAX_FAILURES = 8
watch(precheckRunning, (running) => {
  if (running) startPolling()
  else stopPolling()
}, { immediate: true })

function startPolling() {
  if (pollTimer) return
  pollFailures = 0
  pollTimer = setInterval(async () => {
    const id = taskId.value
    if (!id) return stopPolling()
    try {
      const data = await fetchPrecheckDetail(id, false)
      pollFailures = 0
      const pc = data?.precheck
      if (!pc) return
      store.ingestDetailPayload({ ...store.details[id], ...data, taskId: id }, { open: false })
      if (['DONE', 'PARTIAL_DONE', 'FAILED', 'CANCELLED'].includes(String(pc.status || ''))) {
        stopPolling()
      }
    } catch (e) {
      const msg = String(e?.message || '')
      if (msg.includes('404')) {
        store.lockTask(id, '任务已不在待审列表（可能已被撤回或他人办结），已锁定防脏写')
        stopPolling()
        return
      }
      pollFailures++
      if (pollFailures >= POLL_MAX_FAILURES) stopPolling()
    }
  }, 2500)
}
function stopPolling() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}
onBeforeUnmount(stopPolling)
watch(taskId, () => {
  stopPolling()
  activeTab.value = 'files'
  overallError.value = ''
  for (const k of Object.keys(groupOpen)) delete groupOpen[k]
  for (const k of Object.keys(opinionErrors)) delete opinionErrors[k]
  for (const k of Object.keys(judgeErrors)) delete judgeErrors[k]
})

// ── 对话微调定位闪烁 ──

watch(() => store.pendingScrollRow, (rowNo) => {
  if (rowNo == null) return
  activeTab.value = 'files'
  ensureRowVisibleAndScroll(rowNo)
  store.pendingScrollRow = null
})

function scrollToRow(rowNo) {
  setTimeout(() => {
    const el = document.getElementById(`review-item-${rowNo}`)
    if (el) el.scrollIntoView({ behavior: 'smooth', block: 'center' })
  }, 80)
}

function openTask(id) {
  store.openTask(id)
}

function joinNonEmpty(arr, sep) {
  return arr.filter(Boolean).join(sep)
}

/** 输入框按条件自动聚焦指令 */
const vRefocus = {
  mounted(el, binding) {
    if (binding.value !== false) el.focus()
  },
  updated(el, binding) {
    if (binding.value && !binding.oldValue) el.focus()
  }
}
</script>

<style scoped>
.ai-flash {
  animation: review-pulse-ring 1.3s ease-out;
}
@keyframes review-pulse-ring {
  0% { box-shadow: 0 0 0 0 rgba(37, 99, 235, 0.5); }
  70% { box-shadow: 0 0 0 7px transparent; }
  100% { box-shadow: 0 0 0 0 transparent; }
}
</style>
