<template>
  <!-- 轻锚点（产品决议 2026-12-09：审核交互统一收敛右侧分屏工作台，对话流任何版本不再渲染全量详情卡） -->
  <section v-if="anchorOnly" class="mt-2.5">
    <button
      type="button"
      class="flex w-full items-center justify-between gap-2 rounded-lg border px-3 py-2 text-left text-xs transition-colors"
      :class="locked ? 'border-red-200 bg-red-50/60' : 'border-gray-200 bg-gray-50 hover:border-blue-300'"
      @click="emit('action', { type: 'workbench-open-task', taskId, title: basic.title })"
    >
      <span class="min-w-0 truncate font-medium text-gray-800">🧾 {{ basic.title || '审核任务详情' }}</span>
      <span
        class="shrink-0 rounded-full border px-2 py-0.5 font-medium"
        :class="locked ? 'border-red-200 bg-red-50 text-red-600' : anchorBadge.cls"
      >{{ locked ? '已锁定' : anchorBadge.text }}</span>
    </button>
  </section>
  <section v-else class="mt-2.5 overflow-hidden rounded-xl border border-gray-200 bg-white shadow-sm">
    <!-- ① 极简头部：标题 + 批次 + 流程/角色标签 + 基本信息/台账全貌 -->
    <header class="border-b border-gray-100 px-4 py-2.5">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex min-w-0 flex-1 flex-wrap items-center gap-1.5">
          <span class="shrink-0 text-[15px]">🧾</span>
          <span class="min-w-0 truncate text-sm font-semibold text-gray-900" :title="basic.title">{{ basic.title || '审核任务详情' }}</span>
          <span
            v-if="isSpecial"
            class="shrink-0 rounded-md border border-purple-200 bg-purple-50 px-1.5 py-0.5 text-[11px] text-purple-600"
          >特殊流程</span>
          <span
            v-else-if="docLedger"
            class="shrink-0 rounded-md border border-gray-200 bg-gray-50 px-1.5 py-0.5 text-[11px] text-gray-500"
          >常规流程</span>
          <span v-if="docLedger" class="shrink-0 rounded-md border border-blue-100 bg-blue-50 px-1.5 py-0.5 text-[11px] text-blue-600">
            {{ basic.pmOpinion ? 'PM审核' : '部门/领导审核' }}
          </span>
        </div>
        <div class="flex shrink-0 items-center gap-1">
          <button
            type="button"
            class="rounded-md px-2 py-1 text-[11px] text-blue-600 transition-colors hover:bg-blue-50"
            @click="basicExpanded = !basicExpanded"
          >
            {{ basicExpanded ? '收起基本信息 ▴' : '基本信息 ▾' }}
          </button>
          <button
            v-if="docLedger"
            type="button"
            class="rounded-md px-2 py-1 text-[11px] text-blue-600 transition-colors hover:bg-blue-50"
            @click="openFullDrawer('basic')"
          >⤢ 台账全貌 ▸</button>
        </div>
      </div>
      <div class="mt-1 flex flex-wrap items-center gap-x-3 gap-y-0.5 text-[11px] text-gray-400">
        <span v-if="basic.docNumber">批次 <span class="font-mono text-gray-500">{{ basic.docNumber }}</span></span>
        <span v-if="basic.initiatorName">提交人 <span class="text-gray-600">{{ basic.initiatorName }}</span></span>
        <span v-if="basic.ledgerStatusLabel">台账 <span class="text-gray-600">{{ basic.ledgerStatusLabel }}</span></span>
        <span v-if="showProjectMeta">项目 <span class="text-gray-600">{{ basic.projectName }}</span></span>
        <span v-if="docLedger && !basic.isLastInNode" class="text-amber-600">会签还有他人未审</span>
      </div>
    </header>

    <!-- 展开后的完整基本信息（3 列网格，默认收起） -->
    <div v-if="basicExpanded" class="grid grid-cols-2 gap-x-4 gap-y-1.5 border-b border-gray-100 bg-gray-50/80 px-4 py-2.5 text-xs md:grid-cols-3">
      <div v-for="f in extraBasicFields" :key="f.label" class="flex min-w-0 gap-1.5">
        <span class="shrink-0 text-gray-400">{{ f.label }}：</span>
        <span class="min-w-0 truncate text-gray-700" :title="f.value">{{ f.value || '—' }}</span>
      </div>
    </div>

    <!-- 任务漂移锁定条（终签返回 TASK_DRIFTED 后显示；拟办区同步置灰） -->
    <div v-if="locked" class="flex flex-wrap items-center justify-between gap-2 border-b border-red-200 bg-red-50 px-4 py-2 text-xs text-red-700">
      <span class="min-w-0 flex-1 break-words">
        ⛔ {{ lockedReason || '任务现状已变化（已被撤回或他人办结），已锁定本卡片，主平台零脏写。' }}
      </span>
      <button
        type="button"
        class="shrink-0 rounded-md border border-red-300 bg-white px-2.5 py-1 text-[11px] font-semibold text-red-600 transition-colors hover:bg-red-50"
        @click="emit('action', { type: 'view-todo-list', taskId })"
      >⚡ 预审下一条</button>
    </div>

    <!-- AI 预审横幅：完成态（靛蓝渐变；无省时文案、无重跑按钮） -->
    <div v-if="precheckDone" class="flex flex-wrap items-center justify-between gap-2 border-b border-indigo-100 bg-gradient-to-r from-indigo-50 to-blue-50 px-4 py-2">
      <div class="flex min-w-0 flex-wrap items-center gap-2 text-xs">
        <span class="shrink-0 text-sm font-semibold text-indigo-700">🤖 AI 预审体检报告</span>
        <span class="rounded bg-emerald-100 px-1.5 py-0.5 text-[11px] font-medium text-emerald-700">🟢 正常 {{ precheck.greenCount || 0 }}</span>
        <span class="rounded bg-amber-100 px-1.5 py-0.5 text-[11px] font-medium text-amber-700">🟡 预警 {{ precheck.yellowCount || 0 }}</span>
        <span class="rounded bg-red-100 px-1.5 py-0.5 text-[11px] font-medium text-red-600">🔴 异常 {{ precheck.redCount || 0 }}</span>
        <span v-if="precheck.degradedCount > 0" class="rounded bg-orange-100 px-1.5 py-0.5 text-[11px] font-medium text-orange-600">⚙ 解析降级 {{ precheck.degradedCount }}</span>
      </div>
      <span class="shrink-0 text-[11px] text-indigo-400">{{ precheck.totalEntries || allPrecheckRows.length }} 项已自动核验</span>
    </div>

    <!-- AI 预审横幅：预审中（进度条 + 不等了按钮；自动轮询无感刷新） -->
    <div v-else-if="precheckRunning" class="border-b border-blue-100 bg-blue-50/70 px-4 py-2.5">
      <div class="flex flex-wrap items-center justify-between gap-2 text-xs text-blue-700">
        <span class="min-w-0 flex-1 truncate">
          <el-icon :size="12" class="is-loading mr-1 inline align-[-1px]"><Loading /></el-icon>
          AI 正在逐份核验附件（{{ precheck.doneEntries || 0 }}/{{ precheck.totalEntries || '…' }}），完成后自动刷新体检单…
        </span>
        <button
          type="button"
          class="shrink-0 rounded-md border border-blue-200 bg-white px-2.5 py-1 text-[11px] font-medium text-blue-600 transition-colors hover:bg-blue-50"
          @click="emit('action', { type: 'manual-review', taskId, title: basic.title })"
        >不等了，直接人工审核</button>
      </div>
      <div class="mt-1.5 h-1.5 w-full overflow-hidden rounded-full bg-blue-100">
        <div
          class="h-full rounded-full bg-blue-500 transition-all"
          :style="{ width: runningPercent + '%' }"
        ></div>
      </div>
    </div>

    <!-- 风险速览（v1 兼容；预审模式下由体检单替代） -->
    <div v-if="!isPrecheckMode && visibleRisks.length" class="space-y-1 border-b border-amber-200/70 bg-amber-50/70 px-4 py-1.5 text-xs text-amber-800">
      <div v-for="(r, ri) in visibleRisks" :key="ri" class="flex items-center gap-1.5 leading-snug">
        <span class="shrink-0">⚠️</span>
        <span class="min-w-0 break-words [&>p]:m-0 [&>p]:inline" v-html="renderMd(r)"></span>
      </div>
    </div>

    <!-- ② 预审体检单主体（v2 + 完成态专属） -->
    <template v-if="isPrecheckMode">
      <!-- 重点核验项卡片：红/黄/二次重提置顶展开 -->
      <div class="space-y-2.5 px-4 py-3">
        <div
          v-for="item in focusItems"
          :key="item.entryId || item.rowNo"
          class="rounded-lg border p-2.5 transition-colors"
          :class="[
            focusCardClass(item),
            isVoicePatched(item.rowNo) ? 'border-indigo-400 ring-1 ring-indigo-300' : ''
          ]"
        >
          <div class="flex flex-wrap items-start justify-between gap-2">
            <div class="flex min-w-0 flex-wrap items-center gap-1.5">
              <span class="shrink-0 font-mono text-xs text-gray-400">#{{ item.rowNo }}</span>
              <span class="min-w-0 break-words text-xs font-semibold text-gray-800">{{ item.category || '—' }}</span>
              <span v-if="item.tagText" class="rounded px-1.5 py-0.5 text-[10px]" :class="tagLevelClass(item.tagLevel)">{{ item.tagText }}</span>
              <span v-if="item.isConfidential" class="rounded bg-amber-50 px-1.5 py-0.5 text-[10px] text-amber-600">涉密短路 · 待人工抽查</span>
              <span v-if="item.sealDegraded" class="rounded bg-amber-50 px-1.5 py-0.5 text-[10px] text-amber-600">印章降级</span>
              <span v-if="isVoicePatched(item.rowNo)" class="rounded bg-indigo-100 px-1.5 py-0.5 text-[10px] font-medium text-indigo-600">✨ 已按指令调整</span>
            </div>
            <span class="shrink-0 rounded px-1.5 py-0.5 text-[11px] font-medium" :class="judgeLabelClass(item.rowNo)">
              {{ judgeLabelText(item.rowNo) }}
            </span>
          </div>
          <!-- 依据区：AI 原件核验 / 预填 PM 意见（历史同类驳回提示只在精修抽屉展示，卡片不放） -->
          <div class="mt-2 space-y-1.5 rounded-md border border-dashed border-gray-200 bg-white px-2.5 py-2 text-[11px] leading-relaxed">
            <div v-if="item.evidence" class="flex items-start gap-1.5">
              <span class="shrink-0 text-indigo-500">🔍</span>
              <span class="min-w-0 break-words text-gray-600"><span class="font-medium text-gray-700">AI 原件核验：</span>{{ item.evidence }}</span>
            </div>
            <div v-if="basic.pmOpinion && currentOpinion(item.rowNo)" class="flex items-start gap-1.5">
              <span class="shrink-0 text-blue-500">✍️</span>
              <span class="min-w-0 break-words text-gray-600"><span class="font-medium text-gray-700">预填 PM 意见：</span>{{ currentOpinion(item.rowNo) }}</span>
            </div>
          </div>
        </div>

        <!-- 绿灯折叠条：其余 N 项无异常（默认收起；展开后逐条可改判） -->
        <div v-if="judgableNormalItems.length" class="overflow-hidden rounded-lg border border-emerald-200 bg-emerald-50/50">
          <button
            type="button"
            class="flex w-full items-center justify-between gap-2 px-3 py-2 text-left text-xs text-emerald-800 transition-colors hover:bg-emerald-50"
            @click="normalExpanded = !normalExpanded"
          >
            <span class="min-w-0 flex-1 truncate">
              🟢 其余 {{ judgableNormalItems.length }} 项已自动核验无异常（文件齐全、文号金额一致，已预填 PM 意见）
            </span>
            <span class="shrink-0 font-medium">{{ normalExpanded ? '收起核对 ▴' : `展开核对（${judgableNormalItems.length}项）▾` }}</span>
          </button>
          <div v-if="normalExpanded" class="overflow-x-auto border-t border-emerald-100 bg-white">
            <table class="w-full table-fixed border-collapse text-xs">
              <colgroup>
                <col class="w-10" />
                <col class="w-[22%]" />
                <col class="w-[112px]" />
                <col />
                <col class="w-[26%]" />
              </colgroup>
              <tbody>
                <tr
                  v-for="row in judgableNormalItems"
                  :key="row.entryId || row.rowNo"
                  class="border-t border-gray-100 align-top"
                  :class="errorRows.has(row.rowNo) ? 'bg-red-50/50' : (isVoicePatched(row.rowNo) ? 'bg-indigo-50/40' : '')"
                >
                  <td class="px-2.5 py-1.5 font-mono text-gray-400">{{ row.rowNo }}</td>
                  <td class="px-2.5 py-1.5">
                    <div class="break-words font-medium text-gray-700">{{ row.category || '—' }}</div>
                    <span v-if="isVoicePatched(row.rowNo)" class="mt-0.5 inline-block rounded bg-indigo-100 px-1 text-[10px] text-indigo-600">✨ 已按指令调整</span>
                  </td>
                  <td class="px-2.5 py-1.5">
                    <div class="inline-flex overflow-hidden rounded-md border border-gray-200">
                      <button
                        type="button"
                        class="px-1.5 py-0.5 text-[10px]"
                        :class="(draft.rowDecisions[row.rowNo]?.pass !== false) ? 'bg-emerald-50 font-semibold text-emerald-600' : 'text-gray-400'"
                        @click="setRowJudge(row.rowNo, true)"
                      >🟢 通过</button>
                      <button
                        type="button"
                        class="px-1.5 py-0.5 text-[10px]"
                        :class="(draft.rowDecisions[row.rowNo]?.pass === false) ? 'bg-red-50 font-semibold text-red-600' : 'text-gray-400'"
                        @click="setRowJudge(row.rowNo, false)"
                      >✕ 退回</button>
                    </div>
                    <div v-if="errorRows.has(row.rowNo)" class="mt-0.5 text-[10px] text-red-500">{{ errorRows.get(row.rowNo) }}</div>
                  </td>
                  <td class="px-2.5 py-1.5 text-gray-500">
                    <div class="line-clamp-2 break-words" :title="row.summary">{{ row.summary || '—' }}</div>
                  </td>
                  <td class="px-2.5 py-1.5">
                    <input
                      :value="draft.rowDecisions[row.rowNo]?.opinion || ''"
                      type="text"
                      class="w-full rounded-md border px-2 py-1 text-[11px] outline-none focus:border-blue-400"
                      :class="errorRows.has(row.rowNo) ? 'border-red-300 bg-white' : 'border-gray-200 bg-white'"
                      placeholder="PM 意见（AI 已预填）"
                      @input="updateRowOpinion(row.rowNo, $event.target.value); errorRows.delete(row.rowNo)"
                    />
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- ✨ AI 拟办方案盒（实时联动草稿；无黄灯提示行、无蓝字操作提示行，按钮右对齐） -->
        <div class="rounded-xl border-2 border-blue-200 bg-blue-50 p-3" :class="locked ? 'pointer-events-none opacity-50' : ''">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <span class="text-sm font-semibold text-blue-700">✨ AI 拟办方案（0 空白表单录入 · 实时联动草稿）</span>
            <span class="rounded-full px-2.5 py-0.5 text-[11px] font-bold" :class="planBadgeClass">{{ planBadgeText }}</span>
          </div>
          <div class="mt-2 space-y-1 text-xs text-gray-700">
            <div class="flex items-start gap-1.5">
              <span class="shrink-0 text-blue-400">•</span>
              <span class="min-w-0 break-words">审核动作：<b>{{ planActionText }}</b>{{ planOpinion ? ` ——「${planOpinion}」` : '' }}</span>
            </div>
            <div v-if="rejectItems.length" class="flex items-start gap-1.5">
              <span class="shrink-0 text-red-400">•</span>
              <span class="min-w-0 break-words text-red-600">
                退回清单：{{ rejectItems.map((r) => `#${r.rowNo} ${r.category}`).join('；') }}
              </span>
            </div>
            <div v-if="showApproverRow" class="mt-1 flex flex-wrap items-center gap-1.5 rounded-lg border border-blue-100 bg-white px-2.5 py-1.5">
              <span class="shrink-0 text-[11px] text-gray-500">下级会签人：</span>
              <template v-if="draft.selectedApprovers.length">
                <span
                  v-for="u in draft.selectedApprovers"
                  :key="u.userId"
                  class="inline-flex items-center gap-1 rounded-full border border-blue-200 bg-blue-50 px-2 py-0.5 text-[11px] text-blue-700"
                >
                  {{ u.nickname }}<span v-if="u.deptName" class="text-blue-400">·{{ u.deptName }}</span>
                  <button type="button" class="text-blue-400 hover:text-red-500" @click="removeApprover(u.userId)">✕</button>
                </span>
              </template>
              <span v-else class="text-[11px] text-amber-600">尚未选择（审批通过前必须指定）</span>
              <button
                type="button"
                class="ml-auto text-[11px] font-medium text-blue-600 hover:underline"
                @click="approverVisible = true"
              >+ 选择/调整审批人 ▸</button>
            </div>
          </div>
          <!-- 操作栏（右对齐） -->
          <div class="mt-2.5 flex flex-wrap items-center justify-end gap-2">
            <template v-if="basic.pmOpinion">
              <el-button size="small" :disabled="locked || submitting" @click="openRefineDrawer">
                🔧 抽屉精修 {{ draft.rowCount }} 项
              </el-button>
            </template>
            <template v-else>
              <el-button size="small" :disabled="locked || submitting" @click="emit('action', { type: 'manual-review', taskId, title: basic.title })">
                🔧 退回指定节点/工作台
              </el-button>
            </template>
            <el-button
              size="small"
              type="primary"
              :loading="submitting"
              :disabled="locked"
              @click="onFastSubmit"
            >⚡ 采纳 AI 建议，直接终签 →</el-button>
          </div>
        </div>
      </div>
    </template>

    <!-- ③ 兼容主体（v1 历史消息 / 非台账 / 预审未完成）：文件填报信息保持既有渲染零破坏 -->
    <template v-else-if="docLedger">
      <div class="flex flex-wrap items-center justify-between gap-2 border-b border-gray-100 bg-gray-50/70 px-4 py-2">
        <div class="flex flex-wrap items-center gap-2 text-xs font-semibold text-gray-800">
          <span class="h-3.5 w-1 rounded-full bg-blue-600"></span>
          <span>文件填报信息</span>
          <span class="text-[11px] font-normal text-gray-500">
            <template v-if="normalizedNodes.length > 1">{{ normalizedNodes.length }} 个节点 · </template>共 {{ allRows.length }} 项 · 已取得 {{ statusCount('已取得') }} · 空缺 {{ statusCount('空缺') }} · 上次退回 {{ returnedCount }}
          </span>
        </div>
        <div class="flex items-center gap-2 text-[11px]">
          <button type="button" class="text-blue-600 hover:underline" @click="setAllNodes(true)">全部展开</button>
          <button type="button" class="text-blue-600 hover:underline" @click="setAllNodes(false)">全部收起</button>
        </div>
      </div>

      <div class="flex flex-wrap items-center gap-2 border-b border-gray-100 bg-white px-4 py-2">
        <el-input v-model="keyword" size="small" placeholder="搜索类别 / 文件 / 摘要" clearable class="w-[180px]" />
        <div class="flex flex-wrap items-center gap-1.5">
          <button
            v-for="f in fileFilters"
            :key="f.value"
            type="button"
            class="inline-flex h-6 items-center rounded-full border px-2.5 text-xs transition-colors"
            :class="activeFilter === f.value ? f.activeCls : 'border-gray-200 bg-white text-gray-600 hover:border-gray-300'"
            @click="activeFilter = f.value"
          >{{ f.label }}</button>
        </div>
      </div>

      <div class="thin-scroll min-h-[140px] max-h-[460px] space-y-2.5 overflow-y-auto px-4 py-3">
        <div
          v-for="(group, gi) in visibleGroups"
          :key="group.key"
          class="overflow-hidden rounded-lg border border-gray-200 bg-white"
        >
          <button
            type="button"
            class="flex w-full items-center justify-between gap-2 border-b border-gray-100 bg-gray-50/90 px-3 py-2 text-left transition-colors hover:bg-gray-100/80"
            @click="toggleNode(group.key)"
          >
            <span class="flex min-w-0 items-center gap-1.5 text-xs font-semibold text-gray-800">
              <span class="inline-block w-3 text-[10px] text-gray-400 transition-transform" :class="nodeOpen[group.key] ? '' : '-rotate-90'">▾</span>
              <span
                v-if="visibleGroups.length > 1"
                class="inline-flex h-4 min-w-4 shrink-0 items-center justify-center rounded bg-blue-50 px-1 font-mono text-[10px] font-medium text-blue-600"
              >{{ gi + 1 }}</span>
              <span class="truncate">{{ group.nodeName }}</span>
            </span>
            <span class="flex shrink-0 items-center gap-1.5 text-[11px] text-gray-500">
              <span v-if="group.vacant > 0" class="rounded bg-amber-50 px-1.5 py-0.5 text-[10px] font-medium text-amber-700">空缺 {{ group.vacant }}</span>
              <span v-if="group.returned > 0" class="rounded bg-red-50 px-1.5 py-0.5 text-[10px] font-medium text-red-600">退回 {{ group.returned }}</span>
              <span>共 {{ group.items.length }} 项</span>
            </span>
          </button>
          <div v-if="nodeOpen[group.key]" class="overflow-x-auto">
            <table class="w-full table-fixed border-collapse text-xs">
              <colgroup>
                <col class="w-8" />
                <col class="w-[24%]" />
                <col class="w-[68px]" />
                <col class="w-[22%]" />
                <col />
                <col class="w-16" />
              </colgroup>
              <thead>
                <tr class="border-b border-gray-100 bg-white text-left text-[11px] text-gray-400">
                  <th class="px-2.5 py-1.5 font-medium">#</th>
                  <th class="px-2.5 py-1.5 font-medium">文件类别</th>
                  <th class="px-2.5 py-1.5 font-medium">状态</th>
                  <th class="px-2.5 py-1.5 font-medium">附件</th>
                  <th class="px-2.5 py-1.5 font-medium">摘要</th>
                  <th class="px-2.5 py-1.5 text-right font-medium">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in group.items" :key="row.entryId || row.rowNo" class="border-t border-gray-100 align-top transition-colors hover:bg-blue-50/20">
                  <td class="px-2.5 py-2 font-mono text-gray-400">{{ row.rowNo }}</td>
                  <td class="px-2.5 py-2">
                    <div class="break-words font-medium text-gray-800">{{ row.category || '—' }}</div>
                    <div v-if="row.returned || row.remark || row.extraAttachmentUrl || row.lightColor" class="mt-1 flex flex-wrap gap-1">
                      <span v-if="row.lightColor" class="rounded px-1 text-[10px]" :class="lightChipClass(row.lightColor)">AI {{ lightLabel(row.lightColor) }}</span>
                      <span v-if="row.returned" class="rounded bg-red-50 px-1 text-[10px] text-red-600">上次退回</span>
                      <span v-if="row.remark" class="rounded bg-amber-50 px-1 text-[10px] text-amber-600" :title="row.remark">备注</span>
                      <span v-if="row.extraAttachmentUrl" class="rounded bg-blue-50 px-1 text-[10px] text-blue-600">补充附件</span>
                    </div>
                  </td>
                  <td class="px-2.5 py-2">
                    <span class="inline-flex rounded px-1.5 py-0.5 text-[11px]" :class="statusBadgeClass(row.statusLabel)">{{ row.statusLabel }}</span>
                  </td>
                  <td class="px-2.5 py-2">
                    <a
                      v-if="row.fileUrl"
                      :href="row.fileUrl"
                      target="_blank"
                      rel="noopener"
                      class="break-all text-blue-600 hover:underline"
                      :title="row.fileName || '原件'"
                    >📎 {{ row.fileName || '原件' }}</a>
                    <a
                      v-else-if="row.extraAttachmentUrl"
                      :href="row.extraAttachmentUrl"
                      target="_blank"
                      rel="noopener"
                      class="break-all text-amber-600 hover:underline"
                      :title="row.extraAttachmentName || '补充附件'"
                    >📎 {{ row.extraAttachmentName || '补充附件' }}</a>
                    <span v-else class="text-gray-300">—</span>
                  </td>
                  <td class="px-2.5 py-2 text-gray-600">
                    <div class="line-clamp-2 break-words" :title="row.summary">{{ row.summary || '—' }}</div>
                    <div v-if="row.pmOpinion" class="mt-0.5 line-clamp-1 text-[11px] text-blue-600" :title="row.pmOpinion">PM：{{ row.pmOpinion }}</div>
                  </td>
                  <td class="px-2.5 py-2 text-right">
                    <button type="button" class="rounded px-1.5 py-0.5 text-[11px] text-blue-600 hover:bg-blue-50" @click="openExtra(row)">更多 ▸</button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
        <el-empty v-if="!visibleGroups.length" description="没有符合条件的文件条目" :image-size="56" />
      </div>
    </template>

    <!-- ④ 审批链（默认单行）+ 轨迹（默认收起，展开后首条标注「最新轨迹」） -->
    <div class="border-t border-gray-100 bg-gray-50/50 px-4 py-2 text-[11px]">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex min-w-0 flex-1 flex-wrap items-center gap-1.5">
          <span class="mr-0.5 shrink-0 font-medium text-gray-500">审批链</span>
          <template v-for="(c, ci) in chain" :key="ci">
            <span
              class="inline-flex items-center rounded-full border px-2 py-0.5 text-[11px]"
              :class="chainClass(c.status)"
            >{{ chainIcon(c.status) }} {{ c.nodeName }}<template v-if="ci === chain.length - 1"> · 当前</template></span>
            <span v-if="ci < chain.length - 1" class="text-gray-300">→</span>
          </template>
          <span v-if="!chain.length" class="text-gray-400">暂无审批链信息</span>
        </div>
        <button
          v-if="auditLogs.length"
          type="button"
          class="shrink-0 text-[11px] text-blue-600 hover:underline"
          @click="traceExpanded = !traceExpanded"
        >
          {{ traceExpanded ? '收起轨迹 ▴' : `展开全部（${auditLogs.length}条）▾` }}
        </button>
      </div>

      <div v-if="traceExpanded && auditLogs.length" class="mt-1.5 space-y-1 border-t border-gray-100 pt-1.5">
        <div v-for="(log, li) in orderedLogs" :key="li" class="flex items-start gap-2">
          <span class="w-28 shrink-0 font-mono text-[10px] text-gray-400">{{ log.time || '—' }}</span>
          <span class="min-w-0 break-words text-gray-600">
            <template v-if="li === 0"><span class="font-medium text-gray-500">最新轨迹：</span></template>
            {{ log.node || '—' }} · {{ log.assignee || '—' }}：
            <span :class="traceStatusClass(log.status)">{{ log.status }}</span>
            <span v-if="log.opinion">——「{{ log.opinion }}」</span>
          </span>
        </div>
      </div>
    </div>

    <!-- 底部操作（仅 v1 兼容模式保留旧操作栏；预审模式由拟办盒承载） -->
    <footer v-if="!isPrecheckMode" class="flex flex-wrap items-center justify-between gap-2 border-t border-gray-100 px-4 py-2">
      <span class="text-[11px] text-gray-400">
        <template v-if="docLedger">共 {{ allRows.length }} 项文件 · 空缺 {{ statusCount('空缺') }} · 上次退回 {{ returnedCount }}</template>
        <template v-else>非资料台账类任务 · 仅支持总体意见</template>
      </span>
      <div class="flex items-center gap-2">
        <el-button v-if="docLedger" size="small" @click="openFullDrawer('basic')">⤢ 宽屏抽屉看全貌</el-button>
        <el-button type="primary" size="small" @click="emit('action', { type: 'open-workbench', taskId })">
          ✅ 开始审核这条任务
        </el-button>
      </div>
    </footer>

    <ReviewExtraFieldsDrawer
      v-model="extraVisible"
      :items="allRows"
      :index="extraIndex"
      :task-title="basic.title || ''"
      @update:index="extraIndex = $event"
    />

    <!-- 台账全貌合并抽屉（Tab：基础信息/文件填报/审批日志/🔧精修判定；精修确认后回填拟办方案并回卡片） -->
    <ReviewFullDetailDrawer
      v-model="fullVisible"
      :block="block"
      :initial-tab="fullDrawerTab"
      :refine-rows="refineRows"
      :refine-initial-decisions="refineInitialDecisions"
      @refine-confirm="onRefineConfirm"
    />

    <!-- 下级会签人选人抽屉（480px） -->
    <ReviewApproverPickerDrawer
      v-model="approverVisible"
      :recommended="precheck.recommendedApprovers || []"
      :depts="precheck.depts || []"
      :selected-ids="draft.selectedApprovers.map((u) => u.userId)"
      @confirm="onApproversConfirm"
    />
  </section>
</template>

<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Loading } from '@element-plus/icons-vue'
import ReviewExtraFieldsDrawer from './ReviewExtraFieldsDrawer.vue'
import ReviewFullDetailDrawer from './ReviewFullDetailDrawer.vue'
import ReviewApproverPickerDrawer from './ReviewApproverPickerDrawer.vue'
import { fetchPrecheckDetail } from '@/api/review'
import { renderReportMarkdown } from '@/utils/reportMarkdown'

const props = defineProps({
  block: { type: Object, required: true },
  /** PRECHECK_DRAFT_PATCH SSE 补丁（ChatView 路由后传入，按 taskId 匹配合并进草稿） */
  precheckPatchEvent: { type: Object, default: null },
  /** 当前会话 ID */
  conversationId: { type: String, default: '' },
  /** 任务漂移锁定（终签 409 / 执行 TASK_DRIFTED 后由 ChatView 置位） */
  locked: { type: Boolean, default: false },
  lockedReason: { type: String, default: '' }
})
const emit = defineEmits(['action'])

const payload = computed(() => props.block?.blockPayload || {})
const taskId = computed(() => String(payload.value.taskId || props.block?.taskId || ''))
const basic = computed(() => payload.value.basicInfo || {})
const risks = computed(() => (Array.isArray(payload.value.risks) ? payload.value.risks : []))
const nodes = computed(() => (Array.isArray(payload.value.nodes) ? payload.value.nodes : []))
const chain = computed(() => (Array.isArray(payload.value.chain) ? payload.value.chain : []))
const auditLogs = computed(() => (Array.isArray(payload.value.auditLogs) ? payload.value.auditLogs : []))
const docLedger = computed(() => payload.value.docLedger !== false)
const isSpecial = computed(() => basic.value.flowType === 'special')
const isV2 = computed(() => Number(payload.value.version || 1) >= 2)
/** 对话流轻锚点开关（产品决议 2026-12-09：审核交互统一右侧工作台；全量详情卡分支仅作回滚兜底，不再触达） */
const anchorOnly = true
const anchorBadge = computed(() => {
  const st = String(payload.value.precheck?.status || '')
  if (['QUEUED', 'RUNNING'].includes(st)) return { text: '预审中 · 点击查看 ▸', cls: 'border-blue-200 bg-blue-50 text-blue-600' }
  if (['DONE', 'PARTIAL_DONE'].includes(st)) return { text: 'AI 已预审 · 点击查看 ▸', cls: 'border-indigo-200 bg-indigo-50 text-indigo-600' }
  return { text: '点击查看 ▸', cls: 'border-blue-200 bg-blue-50 text-blue-600' }
})

/** 预审对象（轮询后原地合并，不替换整卡 payload） */
const precheck = computed(() => livePrecheck.value || payload.value.precheck || {})
const livePrecheck = ref(null)
const precheckDone = computed(() => isV2.value && docLedger.value && ['DONE', 'PARTIAL_DONE'].includes(String(precheck.value.status || '')))
const precheckRunning = computed(() => isV2.value && docLedger.value && ['QUEUED', 'RUNNING'].includes(String(precheck.value.status || '')))
/** 体检单模式：v2 + 台账 + 完成态（含 focus/normal 数据） */
const isPrecheckMode = computed(() =>
  precheckDone.value
  && (Array.isArray(precheck.value.focusItems) || Array.isArray(precheck.value.normalItems))
)

const basicExpanded = ref(false)
const traceExpanded = ref(false)
const keyword = ref('')
const activeFilter = ref('all')
const nodeOpen = reactive({})
const nodeRefs = reactive({})
const extraVisible = ref(false)
const extraIndex = ref(0)
const fullVisible = ref(false)
/** 合并抽屉默认落点（'basic'=台账全貌入口 / 'refine'=抽屉精修入口，评审决议 2026-12-08） */
const fullDrawerTab = ref('basic')
const approverVisible = ref(false)
const normalExpanded = ref(false)
const submitting = ref(false)
const errorRows = reactive(new Map())

/** 草稿状态（拟办方案实时联动；快轨终签/精修抽屉/SSE 微调共同读写） */
const draft = reactive({
  overallAction: 'approve',
  overallOpinion: '',
  rowDecisions: {}, // rowNo → { pass, opinion, updatedByVoice }
  selectedApprovers: [],
  rowCount: 0
})

// ── 预审条目 ──

const focusItems = computed(() => (Array.isArray(precheck.value.focusItems) ? precheck.value.focusItems : []))
const normalItems = computed(() => (Array.isArray(precheck.value.normalItems) ? precheck.value.normalItems : []))
const allPrecheckRows = computed(() => [...focusItems.value, ...normalItems.value])
/** 绿灯折叠区仅含可判定行（rowNo>0；rowNo=0 为缓存参考行只读） */
const judgableNormalItems = computed(() => normalItems.value.filter((r) => Number(r.rowNo) > 0))

const runningPercent = computed(() => {
  const total = Number(precheck.value.totalEntries || 0)
  const done = Number(precheck.value.doneEntries || 0)
  if (!total) return 6
  return Math.min(100, Math.max(6, Math.round((done / total) * 100)))
})

// ── 草稿初始化（体检单首次完成态时按 AI 拟办预填） ──

watch(isPrecheckMode, (mode) => {
  if (!mode) return
  initDraftFromPrecheck()
}, { immediate: true })

function initDraftFromPrecheck() {
  const pc = precheck.value
  draft.overallAction = pc.defaultOverallAction || 'approve'
  draft.overallOpinion = pc.defaultOverallOpinion || ''
  draft.rowDecisions = {}
  draft.rowCount = 0
  for (const row of allPrecheckRows.value) {
    // rowNo<=0 为未命中本节点待审行集的缓存参考行：只展示不参与判定与提交（后端按 1~N 校验）
    if (!(Number(row.rowNo) > 0)) continue
    draft.rowDecisions[row.rowNo] = {
      pass: row.defaultPass !== false,
      opinion: row.defaultOpinion || '',
      updatedByVoice: false
    }
    draft.rowCount++
  }
  draft.selectedApprovers = Array.isArray(pc.recommendedApprovers)
    ? pc.recommendedApprovers.map((u) => ({ userId: String(u.userId), nickname: u.nickname, deptName: u.deptName || '' }))
    : []
}

function currentOpinion(rowNo) {
  const d = draft.rowDecisions[rowNo]
  if (d && String(d.opinion || '').trim()) return d.opinion
  const row = allPrecheckRows.value.find((r) => r.rowNo === rowNo)
  return row?.defaultOpinion || ''
}

function isVoicePatched(rowNo) {
  return Boolean(draft.rowDecisions[rowNo]?.updatedByVoice)
}

function setRowJudge(rowNo, pass) {
  const d = draft.rowDecisions[rowNo] || { opinion: '', updatedByVoice: false }
  draft.rowDecisions[rowNo] = { ...d, pass }
  syncOverallFromRows()
}

/** 退回数归零/回升自动切换拟办动作与选人行显隐 */
function syncOverallFromRows() {
  const rejectCount = rejectItems.value.length
  if (rejectCount > 0) {
    if (draft.overallAction === 'approve') {
      draft.overallAction = 'partial'
      draft.overallOpinion = '部分通过。'
    }
  } else if (draft.overallAction === 'partial') {
    draft.overallAction = 'approve'
    draft.overallOpinion = '通过。'
  }
}

const rejectItems = computed(() =>
  allPrecheckRows.value.filter((r) => draft.rowDecisions[r.rowNo]?.pass === false)
)

const showApproverRow = computed(() =>
  isSpecial.value
  && basic.value.isLastInNode
  && draft.overallAction === 'approve'
)

const planActionText = computed(() => {
  if (draft.overallAction === 'approve') {
    return showApproverRow.value ? '审批通过（转下级会签）' : '审批通过'
  }
  if (draft.overallAction === 'partial') return '部分通过（退回补正后重提）'
  return '驳回退回发起人'
})
const planOpinion = computed(() => draft.overallOpinion || '')
const planBadgeText = computed(() => {
  if (draft.overallAction === 'approve') {
    return showApproverRow.value ? `拟办：审批通过（${draft.selectedApprovers.length} 位会签）` : `拟办：审批通过（${draft.rowCount}/0）`
  }
  if (draft.overallAction === 'partial') return `拟办：部分通过（${draft.rowCount - rejectItems.value.length}/${rejectItems.value.length}）`
  return '拟办：驳回退回发起人'
})
const planBadgeClass = computed(() => {
  if (draft.overallAction === 'approve') return 'bg-emerald-100 text-emerald-700'
  if (draft.overallAction === 'partial') return 'bg-amber-100 text-amber-700'
  return 'bg-red-100 text-red-600'
})

// ── 拟办判定标签（重点卡右上角；无「跳第 X 页预览」） ──

function judgeLabelText(rowNo) {
  // 参考行（rowNo<=0，不在本节点待审行集）只读展示
  if (!(Number(rowNo) > 0)) return '参考行 · 不在待审范围'
  const pass = draft.rowDecisions[rowNo]?.pass !== false
  if (!basic.value.pmOpinion) {
    const row = allPrecheckRows.value.find((r) => r.rowNo === rowNo)
    const red = String(row?.lightColor || '').toUpperCase() === 'RED' || pass === false
    return red ? '🔴 存在阻塞异常' : '🟡 建议复核'
  }
  return pass ? '拟办：✓ 通过' : '拟办：✕ 退回补正'
}
function judgeLabelClass(rowNo) {
  if (!(Number(rowNo) > 0)) return 'bg-gray-100 text-gray-500'
  const pass = draft.rowDecisions[rowNo]?.pass !== false
  if (!basic.value.pmOpinion) {
    const row = allPrecheckRows.value.find((r) => r.rowNo === rowNo)
    const red = String(row?.lightColor || '').toUpperCase() === 'RED' || pass === false
    return red ? 'bg-red-50 text-red-600' : 'bg-amber-50 text-amber-600'
  }
  return pass ? 'bg-emerald-50 text-emerald-600' : 'bg-red-50 text-red-600'
}

function focusCardClass(item) {
  const color = String(item.lightColor || '').toUpperCase()
  if (color === 'RED') return 'border-red-200 bg-red-50/40'
  if (color === 'YELLOW') return 'border-amber-200 bg-amber-50/40'
  return 'border-emerald-200 bg-emerald-50/30'
}
function tagLevelClass(level) {
  if (level === 'red') return 'bg-red-100 text-red-600'
  if (level === 'green') return 'bg-emerald-100 text-emerald-600'
  return 'bg-amber-100 text-amber-700'
}

// ── 精修抽屉联动 ──

const refineRows = computed(() => [
  ...focusItems.value.filter((r) => Number(r.rowNo) > 0).map((r) => ({ ...r, _zone: 'focus' })),
  ...normalItems.value.filter((r) => Number(r.rowNo) > 0).map((r) => ({ ...r, _zone: 'normal' }))
])
const refineInitialDecisions = computed(() => {
  const out = {}
  for (const [rowNo, d] of Object.entries(draft.rowDecisions)) {
    out[rowNo] = { pass: d.pass !== false, opinion: d.opinion }
  }
  return out
})

/** 打开合并抽屉：台账全貌入口落「基础信息」，抽屉精修入口直达「🔧 精修判定」Tab */
function openFullDrawer(tab = 'basic') {
  fullDrawerTab.value = tab
  fullVisible.value = true
}
function openRefineDrawer() {
  openFullDrawer('refine')
}

function onRefineConfirm({ rowDecisions }) {
  for (const rd of rowDecisions) {
    const prev = draft.rowDecisions[rd.rowNo]
    if (!prev) continue
    draft.rowDecisions[rd.rowNo] = {
      pass: rd.pass,
      opinion: rd.opinion,
      updatedByVoice: prev.updatedByVoice || false
    }
  }
  syncOverallFromRows()
  errorRows.clear()
  ElMessage.success('精修结果已回填拟办方案')
}

// ── 选人抽屉联动 ──

function removeApprover(userId) {
  draft.selectedApprovers = draft.selectedApprovers.filter((u) => u.userId !== userId)
}
function onApproversConfirm(users) {
  draft.selectedApprovers = (users || []).map((u) => ({
    userId: String(u.userId),
    nickname: u.nickname,
    deptName: u.deptName || ''
  }))
}

// ── 快轨终签（前端兜底拦截 → 交 ChatView 调 prepare-submit） ──

function onFastSubmit() {
  if (submitting.value) return
  if (showApproverRow.value && !draft.selectedApprovers.length) {
    ElMessage.warning('⚠️ 特殊流程审批通过前，请至少选择 1 位下级审批人')
    approverVisible.value = true
    return
  }
  submitting.value = true
  emit('action', {
    type: 'fast-submit',
    taskId: taskId.value,
    title: basic.value.title,
    conversationId: props.conversationId,
    draft: {
      action: draft.overallAction,
      overallOpinion: draft.overallOpinion,
      rowDecisions: allPrecheckRows.value
        .filter((r) => Number(r.rowNo) > 0)
        .map((r) => {
          const d = draft.rowDecisions[r.rowNo] || {}
          return {
            rowNo: r.rowNo,
            entryId: r.entryId || '',
            category: r.category || '',
            pass: d.pass !== false,
            opinion: String(d.opinion || '').trim()
          }
        }),
      nextApproverIds: draft.selectedApprovers.map((u) => u.userId),
      finishFlow: false,
      rejectTarget: 'originator',
      targetNodeName: ''
    },
    _done: () => { submitting.value = false }
  })
}

// ── SSE 对话微调补丁（原地合并，不重置其他行、不自动提交） ──

watch(
  () => props.precheckPatchEvent,
  (evt) => {
    if (!evt || String(evt.taskId || '') !== taskId.value) return
    if (evt.action && ['approve', 'partial', 'reject'].includes(evt.action)) {
      draft.overallAction = evt.action
      if (evt.overallOpinion) draft.overallOpinion = evt.overallOpinion
    }
    for (const p of evt.rowPatches || []) {
      const prev = draft.rowDecisions[p.rowNo] || { opinion: '', pass: true }
      draft.rowDecisions[p.rowNo] = {
        pass: typeof p.pass === 'boolean' ? p.pass : prev.pass,
        opinion: p.opinion != null && String(p.opinion).trim() ? p.opinion : prev.opinion,
        updatedByVoice: true
      }
    }
    if (Array.isArray(evt.selectedApprovers) && evt.selectedApprovers.length) {
      draft.selectedApprovers = evt.selectedApprovers.map((u) => ({
        userId: String(u.userId),
        nickname: u.nickname,
        deptName: u.deptName || ''
      }))
    }
    syncOverallFromRows()
  },
  { deep: true }
)

// ── 预审中自动轮询（2.5s；组件卸载/完成自动停） ──

let pollTimer = null

watch(precheckRunning, (running) => {
  if (running) startPolling()
  else stopPolling()
}, { immediate: true })

function startPolling() {
  if (pollTimer) return
  pollTimer = setInterval(async () => {
    try {
      const data = await fetchPrecheckDetail(taskId.value, false)
      const pc = data?.precheck
      if (!pc) return
      livePrecheck.value = pc
      if (['DONE', 'PARTIAL_DONE'].includes(String(pc.status || ''))) {
        stopPolling()
      }
    } catch {
      stopPolling()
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
watch(taskId, () => { livePrecheck.value = null })

// ── v1 兼容区（风险过滤/节点手风琴/状态徽标等既有逻辑原样保留） ──

const visibleRisks = computed(() =>
  risks.value.filter((r) => !String(r || '').startsWith('特殊流程：通过后需指定下级会签审批人'))
)

const showProjectMeta = computed(() => {
  const name = String(basic.value.projectName || '').trim()
  if (!name) return false
  return !String(basic.value.title || '').includes(name)
})

const allRows = computed(() => {
  const out = []
  for (const group of nodes.value) {
    for (const item of group.items || []) {
      out.push({ ...item, nodeName: group.nodeName })
    }
  }
  return out
})
const returnedCount = computed(() => allRows.value.filter((r) => r.returned).length)

const extraBasicFields = computed(() => {
  const b = basic.value
  return [
    { label: '所属项目', value: b.projectName },
    { label: '项目编号', value: b.projectCode },
    { label: '阶段/环节', value: b.stageName },
    { label: '所属部门', value: b.deptName },
    { label: '提交人', value: b.initiatorName },
    { label: '台账状态', value: b.ledgerStatusLabel },
    { label: '会签位置', value: b.isLastInNode ? '本节点最后一位' : '还有他人未审' },
    { label: '终结权限', value: b.canFinish ? '有（可直接办结）' : '无（须选下级）' },
    { label: '创建时间', value: b.createTime },
    { label: '任务 ID', value: taskId.value },
    { label: '填报统计', value: `已取得 ${statusCount('已取得')} · 空缺 ${statusCount('空缺')} · 不涉及 ${statusCount('不涉及')}` }
  ]
})

const fileFilters = computed(() => [
  { value: 'all', label: `全部 ${allRows.value.length}`, activeCls: 'border-blue-200 bg-blue-50 font-semibold text-blue-600' },
  { value: 'vacant', label: `空缺 ${statusCount('空缺')}`, activeCls: 'border-amber-200 bg-amber-50 font-semibold text-amber-600' },
  { value: 'returned', label: `上次退回 ${returnedCount.value}`, activeCls: 'border-red-200 bg-red-50 font-semibold text-red-600' },
  { value: 'extra', label: '有备注/附件', activeCls: 'border-gray-300 bg-gray-100 font-semibold text-gray-700' }
])

function nodeKey(group, idx) {
  return group?.nodeId || `${group?.nodeName || '文件填报'}-${idx}`
}

const normalizedNodes = computed(() =>
  nodes.value.map((group, idx) => {
    const items = Array.isArray(group.items) ? group.items : []
    return {
      key: nodeKey(group, idx),
      nodeName: group.nodeName || '文件填报',
      defaultOpen: group.defaultOpen,
      items,
      vacant: items.filter((r) => r.statusLabel === '空缺').length,
      returned: items.filter((r) => r.returned).length
    }
  })
)

const visibleGroups = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  const out = []
  for (const group of normalizedNodes.value) {
    const items = group.items.filter((row) => {
      if (activeFilter.value === 'vacant' && row.statusLabel !== '空缺') return false
      if (activeFilter.value === 'returned' && !row.returned) return false
      if (activeFilter.value === 'extra' && !row.remark && !row.extraAttachmentUrl) return false
      if (!kw) return true
      return [row.category, row.fileName, row.summary, row.pmOpinion]
        .some((v) => String(v || '').toLowerCase().includes(kw))
    })
    if (!items.length) continue
    out.push({
      key: group.key,
      nodeName: group.nodeName,
      items,
      vacant: items.filter((r) => r.statusLabel === '空缺').length,
      returned: items.filter((r) => r.returned).length
    })
  }
  return out
})

const orderedLogs = computed(() => [...auditLogs.value].reverse())

watch(normalizedNodes, () => initNodeOpen(), { immediate: true })
watch([keyword, activeFilter], ([kw, filter]) => {
  if (String(kw || '').trim() || filter !== 'all') {
    visibleGroups.value.forEach((g) => { nodeOpen[g.key] = true })
  }
})

function initNodeOpen() {
  const list = normalizedNodes.value
  const single = list.length === 1
  const anyAbnormal = list.some((g) => g.defaultOpen === true)
  const expandAllNormal = !anyAbnormal && allRows.value.length <= 12
  list.forEach((group, idx) => {
    if (group.key in nodeOpen) return
    if (single) {
      nodeOpen[group.key] = true
    } else if (group.defaultOpen === true) {
      nodeOpen[group.key] = true
    } else {
      nodeOpen[group.key] = !anyAbnormal && (expandAllNormal || idx === 0)
    }
  })
}

function statusCount(label) {
  return allRows.value.filter((r) => r.statusLabel === label).length
}
function statusBadgeClass(label) {
  if (label === '已取得') return 'bg-emerald-50 text-emerald-700'
  if (label === '空缺') return 'bg-amber-50 font-medium text-amber-700'
  if (label === '不涉及') return 'bg-gray-100 text-gray-500'
  return 'bg-gray-100 text-gray-500'
}
function lightChipClass(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'GREEN') return 'bg-emerald-50 text-emerald-600'
  if (c === 'YELLOW') return 'bg-amber-50 text-amber-600'
  if (c === 'RED') return 'bg-red-50 text-red-600'
  return 'bg-gray-100 text-gray-500'
}
function lightLabel(color) {
  const c = String(color || '').toUpperCase()
  if (c === 'GREEN') return '绿灯'
  if (c === 'YELLOW') return '黄灯'
  if (c === 'RED') return '红灯'
  return '预审'
}
function chainClass(status) {
  if (status === '已通过') return 'border-emerald-200 bg-emerald-50 text-emerald-600'
  if (status === '待审') return 'border-blue-200 bg-blue-50 font-semibold text-blue-600'
  if (status === '已驳回') return 'border-red-200 bg-red-50 text-red-600'
  return 'border-gray-200 bg-white text-gray-500'
}
function chainIcon(status) {
  if (status === '已通过') return '✓'
  if (status === '待审') return '●'
  if (status === '已驳回') return '✕'
  return '○'
}
function traceStatusClass(status) {
  if (status === '通过') return 'text-emerald-600'
  if (status === '驳回') return 'text-red-600'
  if (status === '部分通过') return 'text-amber-600'
  return 'text-gray-400'
}
function renderMd(s) {
  return renderReportMarkdown(String(s || ''))
}

/** 草稿行意见的原地更新（绿灯展开区逐行精修） */
function updateRowOpinion(rowNo, value) {
  const d = draft.rowDecisions[rowNo] || { pass: true, updatedByVoice: false }
  draft.rowDecisions[rowNo] = { ...d, opinion: value }
}
</script>
