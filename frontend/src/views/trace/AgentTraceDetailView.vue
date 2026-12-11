<template>
  <div class="flex h-full flex-col gap-3 overflow-hidden p-4">
    <!-- 加载中占位 -->
    <div v-if="loading" v-loading="true" class="flex flex-1 items-center justify-center"></div>

    <!-- 加载失败 / 无权访问：居中占位卡（拦截器已统一弹错，这里不再重复 Toast） -->
    <template v-else-if="loadError">
      <div class="flex shrink-0 items-center gap-2.5">
        <el-button size="small" @click="goBack">← 返回链路列表</el-button>
        <span class="text-[15px] font-semibold text-gray-900">执行链路追踪</span>
      </div>
      <div class="flex flex-1 flex-col items-center justify-center gap-2.5 rounded-xl border border-gray-100 bg-white text-center shadow-sm">
        <span class="flex h-[52px] w-[52px] items-center justify-center rounded-2xl bg-red-50 text-2xl">⚠</span>
        <div class="text-sm font-semibold text-gray-800">无权访问或链路明细加载失败</div>
        <div class="text-xs text-gray-400">{{ loadError }}</div>
        <div class="mt-1 flex gap-2">
          <el-button size="small" @click="goBack">返回列表</el-button>
          <el-button size="small" type="primary" @click="load">重新加载</el-button>
        </div>
      </div>
    </template>

    <!-- 无链路记录 -->
    <template v-else-if="!detail">
      <div class="flex shrink-0 items-center gap-2.5">
        <el-button size="small" @click="goBack">← 返回链路列表</el-button>
        <span class="text-[15px] font-semibold text-gray-900">执行链路追踪</span>
      </div>
      <div class="flex flex-1 items-center justify-center rounded-xl border border-gray-100 bg-white shadow-sm">
        <el-empty description="该提问暂无执行链路记录" :image-size="70" />
      </div>
    </template>

    <!-- ==================== 正常详情 ==================== -->
    <template v-else>
      <!-- 极简页头：返回 + Q 徽标 + 问题名 + sessionId + 复制 | 右侧总览开关 -->
      <div class="flex shrink-0 items-center justify-between gap-3">
        <div class="flex min-w-0 flex-1 items-center gap-2.5">
          <el-button size="small" @click="goBack">← 返回链路列表</el-button>
          <span class="shrink-0 rounded-md bg-blue-100 px-1.5 py-0.5 text-[11px] font-bold text-blue-700">Q{{ detail.seq }}</span>
          <span class="min-w-0 max-w-[640px] truncate text-[14.5px] font-semibold text-gray-900" :title="detail.question">{{ detail.question }}</span>
          <span class="shrink-0 font-mono text-[11.5px] text-gray-400">{{ detail.sessionId }}</span>
          <el-button link type="primary" size="small" class="!px-1.5" @click="copySessionId">复制</el-button>
          <span v-if="!userStore.isAdmin" class="shrink-0 rounded-full border border-gray-200 bg-gray-100 px-1.5 py-px text-[11px] text-gray-500">仅本人可见</span>
        </div>
        <div class="flex shrink-0 items-center gap-2">
          <el-button size="small" :type="showOverview ? 'primary' : 'default'" plain @click="showOverview = !showOverview">
            {{ showOverview ? '▴ 关闭链路总览' : '▾ 展开链路总览' }}
          </el-button>
        </div>
      </div>

      <!-- 链路总览卡（默认隐藏） -->
      <div v-if="showOverview" class="flex shrink-0 flex-col gap-2.5 rounded-xl border border-gray-100 bg-white px-4 py-3 shadow-sm">
        <div class="flex items-center gap-2.5">
          <span class="shrink-0 rounded-md bg-blue-100 px-1.5 py-0.5 text-[11px] font-bold text-blue-700">Q{{ detail.seq }}</span>
          <span class="min-w-0 flex-1 text-sm font-semibold leading-relaxed text-gray-900">{{ detail.question }}</span>
          <div class="flex shrink-0 items-center gap-3.5 text-xs text-gray-500">
            <span class="rounded-full px-1.5 py-px text-[11px]" :class="statusTag(detail.status).cls">{{ statusTag(detail.status).label }}</span>
            <span>轮次 <b class="text-gray-900">主 {{ detail.rootRounds }} 轮{{ detail.subRounds ? ` + 子 ${detail.subRounds} 轮` : '' }}</b></span>
            <span>外部 API <b class="text-gray-900">{{ detail.totalApiCalls }} 次</b><span v-if="detail.failedApiCalls" class="text-red-500">（{{ detail.failedApiCalls }} 失败）</span></span>
            <span>总耗时 <b class="font-mono text-gray-900">{{ fmtDuration(detail.durationMs) }}</b></span>
            <span>Tokens <b class="font-mono text-gray-900">{{ fmtTokens((detail.promptTokens || 0) + (detail.completionTokens || 0)) }}</b></span>
          </div>
        </div>
        <div class="flex flex-wrap items-center gap-4 border-t border-gray-100 pt-2 text-xs">
          <span class="inline-flex items-center gap-1.5 rounded-lg border border-gray-200 bg-gray-50 px-2 py-0.5 font-mono text-[11.5px] text-gray-700" title="本次提问从收到请求到终答落盘的精准起止时刻">
            🕒 {{ detail.startAt }} <span class="text-gray-400">→</span> {{ detail.endAt }}
          </span>
          <div class="flex min-w-[320px] flex-1 items-center gap-2.5">
            <span class="whitespace-nowrap font-semibold text-gray-500">累计耗时占比</span>
            <template v-if="legacy">
              <span class="rounded-full border border-gray-200 bg-gray-100 px-1.5 py-px text-[11px] text-gray-500">历史会话未采集单步与 API 耗时，按轮次降级展示</span>
            </template>
            <template v-else>
              <div class="flex h-2 w-[190px] shrink-0 overflow-hidden rounded-full bg-gray-100" title="蓝:模型 紫:工具 青:API 黄:人工等待">
                <div class="bg-blue-500" :style="{ width: barPct(breakdown.llmMs) + '%' }"></div>
                <div class="bg-violet-500" :style="{ width: barPct(breakdown.toolMs) + '%' }"></div>
                <div class="bg-cyan-500" :style="{ width: barPct(breakdown.apiMs) + '%' }"></div>
                <div class="bg-amber-500" :style="{ width: barPct(breakdown.hitlMs) + '%' }"></div>
              </div>
              <div class="flex flex-wrap items-center gap-2.5 text-[11.5px] text-gray-500">
                <span><i class="mr-1 inline-block h-2 w-2 rounded-full bg-blue-500"></i>模型 <b class="text-gray-800">{{ fmtDuration(breakdown.llmMs) }}</b></span>
                <span><i class="mr-1 inline-block h-2 w-2 rounded-full bg-violet-500"></i>SQL/工具 <b class="text-gray-800">{{ fmtDuration(breakdown.toolMs) }}</b></span>
                <span><i class="mr-1 inline-block h-2 w-2 rounded-full bg-cyan-500"></i>外部 API <b class="text-gray-800">{{ fmtDuration(breakdown.apiMs) }}</b></span>
                <span><i class="mr-1 inline-block h-2 w-2 rounded-full bg-amber-500"></i>人工等待 <b class="text-gray-800">{{ fmtDuration(breakdown.hitlMs) }}</b></span>
              </div>
            </template>
          </div>
        </div>
      </div>

      <!-- 历史数据降级提示条 -->
      <div v-if="legacy" class="flex shrink-0 items-center gap-2 rounded-xl border border-amber-100 bg-amber-50 px-3 py-2 text-xs text-amber-600">
        <span>ℹ</span>
        <span><b>兼容降级提示：</b>当前查看的是升级前落库的历史会话（缺少工具与 HTTP API 单步 Span），时间轴自动回退到轮次粒度。</span>
      </div>

      <!-- 主工作区 -->
      <div class="flex min-h-0 flex-1 flex-col overflow-hidden rounded-xl border border-gray-100 bg-white shadow-sm">
        <!-- 工具栏 -->
        <div class="flex shrink-0 flex-wrap items-center gap-2.5 border-b border-gray-100 px-3.5 py-2">
          <div class="flex flex-wrap items-center gap-1">
            <button
              v-for="f in FILTERS"
              :key="f.k"
              type="button"
              class="rounded-full border px-2.5 py-0.5 text-[11.5px]"
              :class="filter === f.k ? 'border-blue-500 bg-blue-50 font-semibold text-blue-700' : 'border-gray-200 bg-gray-50 text-gray-600 hover:border-blue-300 hover:text-blue-600'"
              @click="setFilter(f.k)"
            >
              {{ f.lbl }}
            </button>
          </div>
          <el-button size="small" class="!ml-1" @click="toggleAllRounds">
            {{ allCurrentRoundsExpanded ? '⊟ 折叠全部轮次' : '⊞ 展开全部轮次' }}
          </el-button>
          <div class="ml-auto flex items-center gap-1.5 rounded-lg border border-gray-200 bg-gray-50 px-2" style="height: 28px">
            <span class="text-xs text-gray-400">🔍</span>
            <input
              v-model="searchInput"
              placeholder="跨主/子链路搜工具、SQL、API路径、响应…"
              class="border-none bg-transparent text-xs text-gray-800 outline-none"
              style="width: 205px"
            />
            <template v-if="search.trim()">
              <span class="text-[11px] font-semibold text-blue-600">{{ hits.length ? `${(searchIdx % hits.length) + 1}/${hits.length}` : '0 命中' }}</span>
              <button v-if="hits.length > 1" type="button" class="rounded px-1 text-xs text-blue-600 hover:bg-blue-50" title="跳到下一个命中（自动切面包屑）" @click="nextHit">↓</button>
              <button type="button" class="rounded px-1 text-xs text-gray-400 hover:bg-gray-100" @click="clearSearch">✕</button>
            </template>
          </div>
        </div>

        <!-- 左右分栏 -->
        <div class="flex min-h-0 flex-1 overflow-hidden">
          <!-- 左栏 55%：面包屑 + 分轮时间轴 -->
          <div class="flex min-h-0 w-[55%] min-w-[460px] flex-col border-r border-gray-200 bg-white">
            <!-- 面包屑与同级切换 -->
            <div class="flex shrink-0 flex-wrap items-center gap-2 border-b border-gray-200 bg-slate-50 px-3.5 py-2">
              <template v-if="currentSub">
                <button type="button" class="rounded-md bg-blue-50 px-2 py-0.5 text-xs font-semibold text-blue-600 hover:bg-blue-100" @click="backToRoot">← 🧭 主链路全景</button>
                <span class="text-[13px] text-gray-300">/</span>
                <span class="rounded-md px-2 py-0.5 text-xs font-semibold text-gray-700">🤖 {{ currentSub.name || agentFullName(currentSub.agentCode) }}</span>
                <div class="ml-auto flex items-center gap-1">
                  <span class="mr-0.5 text-[11px] text-gray-400">切换专员：</span>
                  <button
                    v-for="s in rootSubAgents"
                    :key="s.id"
                    type="button"
                    class="rounded-md border px-2 py-0.5 text-[11.5px]"
                    :class="s.id === currentSub.id ? 'border-blue-200 bg-white font-semibold text-blue-700 shadow-sm' : 'border-transparent text-gray-500 hover:bg-slate-200/70 hover:text-gray-800'"
                    @click="enterSub(s)"
                  >
                    {{ s.name || agentFullName(s.agentCode) }}{{ s.apiCount ? ` (${s.apiCount} API)` : '' }}
                  </button>
                </div>
              </template>
              <template v-else>
                <span class="rounded-md px-2 py-0.5 text-xs font-semibold text-gray-700">🧭 主链路全景（子智能体默认收起，点卡片「进入子链路 →」全宽查看）</span>
                <div class="ml-auto flex items-center gap-1">
                  <button
                    v-for="s in rootSubAgents"
                    :key="s.id"
                    type="button"
                    class="rounded-md border border-transparent px-2 py-0.5 text-[11.5px] text-gray-500 hover:bg-slate-200/70 hover:text-gray-800"
                    @click="enterSub(s)"
                  >
                    直达：{{ s.name || agentFullName(s.agentCode) }} →
                  </button>
                </div>
              </template>
            </div>

            <!-- 表头（4 列网格） -->
            <div class="grid shrink-0 grid-cols-[102px_1fr_142px_66px] gap-2.5 border-b border-gray-100 bg-gray-50 px-3.5 py-1.5 text-[11px] font-semibold text-gray-500">
              <span>执行时刻</span>
              <span>步骤动作与一句话说明</span>
              <div class="flex justify-between font-mono text-[10px] font-medium text-gray-400">
                <span>{{ scaleLabels[0] }}</span><span>{{ scaleLabels[1] }}</span><span>{{ scaleLabels[2] }}</span><span>{{ scaleLabels[3] }}</span>
              </div>
              <span class="text-right">耗时</span>
            </div>

            <!-- 时间轴滚动区 -->
            <div class="thin-scroll min-h-0 flex-1 overflow-y-auto px-3 pb-6 pt-2.5">
              <div class="flex flex-col gap-2.5">
                <!-- 起点：收到用户提问（仅主链路） -->
                <div
                  v-if="!currentSub && passFilter(detail.userStep)"
                  :id="nodeDomId(detail.userStep.id)"
                  class="grid shrink-0 cursor-pointer grid-cols-[102px_1fr_142px_66px] items-center gap-2.5 rounded-[10px] border px-2.5 py-2 transition-colors"
                  :class="rowCls(detail.userStep)"
                  @click="selectedId = detail.userStep.id"
                >
                  <TimeCell :ts="detail.userStep.startAt" :sub-label="'起点'" />
                  <div class="min-w-0">
                    <div class="flex flex-wrap items-center gap-1.5">
                      <span class="inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-md bg-blue-100 text-[11px] text-blue-700">❓</span>
                      <span class="text-[13px] font-semibold text-gray-900">收到用户提问</span>
                    </div>
                    <div class="mt-0.5 line-clamp-2 text-xs leading-snug text-gray-500" :title="detail.question">{{ detail.question }}</div>
                  </div>
                  <div class="wf-track"><span class="pl-1 text-[10px] text-gray-400">起点</span></div>
                  <div class="text-right font-mono text-[11.5px] font-semibold text-gray-800">{{ fmtDuration(detail.userStep.durationMs, '0ms') }}</div>
                </div>

                <!-- 当前视角的分轮 -->
                <div
                  v-for="round in visibleRounds"
                  :key="round.roundKey"
                  class="shrink-0 rounded-xl border bg-[#fcfdff]"
                  :class="round.errorCount > 0 ? 'border-red-200 bg-[#fffafa]' : 'border-gray-200'"
                >
                  <!-- 轮次头 -->
                  <div
                    class="flex cursor-pointer select-none flex-wrap items-center gap-2 rounded-t-xl border-b px-2.5 py-1.5"
                    :class="[round.errorCount > 0 ? 'border-red-200 bg-red-50' : 'border-gray-200 bg-slate-100', collapsedRounds.has(round.roundKey) ? 'rounded-xl border-b-0' : '']"
                    @click="toggleRound(round.roundKey)"
                  >
                    <span class="font-mono text-[11px] text-gray-400">{{ collapsedRounds.has(round.roundKey) ? '▸' : '▾' }}</span>
                    <span
                      class="rounded-md px-1.5 py-px font-mono text-[11px] font-bold text-white"
                      :class="currentSub ? 'bg-violet-600' : round.errorCount > 0 ? 'bg-red-600' : 'bg-blue-600'"
                    >
                      {{ round.isSub ? `Sub-R${round.round}` : `第 ${round.round} 轮 · R${round.round}` }}
                    </span>
                    <span class="text-xs font-semibold text-gray-800">{{ round.title }}</span>
                    <span v-if="round.errorCount > 0" class="rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">本轮含报错</span>
                    <div class="ml-auto flex items-center gap-2.5 font-mono text-[11px] text-gray-500">
                      <span>🕒 {{ round.startAt }} → {{ round.endAt }}</span>
                      <span class="font-semibold text-gray-800">{{ fmtDuration(round.durationMs) }}</span>
                      <span v-if="round.promptTokens != null">{{ fmtTokens((round.promptTokens || 0) + (round.completionTokens || 0)) }} tok</span>
                    </div>
                  </div>

                  <!-- 轮次体 -->
                  <div v-if="!collapsedRounds.has(round.roundKey)" class="flex flex-col gap-[5px] p-[7px]">
                    <template v-for="st in round.steps || []" :key="st.id">
                      <!-- 子智能体汇总卡 -->
                      <div
                        v-if="st.type === 'subagent' && showSubCard(st)"
                        :id="nodeDomId(st.id)"
                        class="flex shrink-0 cursor-pointer flex-col gap-2 rounded-xl border border-l-4 px-3 py-2.5 transition-all"
                        :class="[
                          st.agentCode === 'reviewer-workflow' || st.agentCode === 'declarant-workflow' ? 'border-violet-100 border-l-violet-600 bg-gradient-to-b from-white to-violet-50/40' : 'border-blue-100 border-l-blue-500 bg-gradient-to-b from-white to-blue-50/40',
                          selectedId === st.id ? 'border-blue-600 shadow-[0_0_0_2px_rgba(37,99,235,0.14)]' : 'hover:border-blue-300 hover:shadow-[0_3px_10px_rgba(37,99,235,0.08)]',
                          nodeMatchesSearch(st.id) ? '!border-yellow-500 !bg-yellow-50' : ''
                        ]"
                        @click="selectedId = st.id"
                      >
                        <div class="grid grid-cols-[102px_1fr_142px_66px] items-center gap-2.5">
                          <TimeCell :ts="st.startAt" :sub-label="'子智能体'" :title="`${st.startAt} → ${st.endAt}`" />
                          <div class="min-w-0">
                            <div class="flex flex-wrap items-center gap-1.5">
                              <span class="inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-md bg-blue-100 text-[11px] text-blue-700">🤖</span>
                              <span class="text-[13px] font-semibold text-gray-900">{{ st.name || agentFullName(st.agentCode) }}</span>
                              <span class="rounded-full border px-1.5 py-px text-[11px]" :class="st.agentCode === 'reviewer-workflow' || st.agentCode === 'declarant-workflow' ? 'border-violet-100 bg-violet-50 text-violet-600' : 'border-blue-100 bg-blue-50 text-blue-700'">内部 {{ st.roundsCount }} 轮 · {{ st.toolCount }} 步</span>
                              <span v-if="st.apiCount" class="rounded-full border border-cyan-100 bg-cyan-50 px-1.5 py-px text-[11px] text-cyan-600">🌐 {{ st.apiCount }} API</span>
                              <span v-if="st.errorCount > 0" class="rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">❌ 含 {{ st.errorCount }} 处报错{{ st.retryCount ? '（已重试）' : '' }}</span>
                              <span v-if="innerHitCount(st.id)" class="rounded-full border border-amber-100 bg-amber-50 px-1.5 py-px text-[11px] text-amber-600">🔍 内部命中 {{ innerHitCount(st.id) }} 处</span>
                            </div>
                            <div class="mt-0.5 truncate text-xs text-gray-500" :title="st.task">
                              <b class="text-gray-700">任务：</b>{{ st.task }}
                            </div>
                          </div>
                          <WaterfallBar
                            :start-offset="st.startOffsetMs" :duration="st.durationMs"
                            :win-start="winStart" :win-span="winSpan"
                            :cls="st.agentCode === 'reviewer-workflow' || st.agentCode === 'declarant-workflow' ? 'wf-sub-v' : 'wf-sub'"
                            :title="`${st.startAt} → ${st.endAt}`"
                          />
                          <div class="text-right font-mono text-[11.5px] font-semibold text-gray-800">
                            {{ fmtDuration(st.durationMs) }}
                            <span class="mt-px block text-[10px] font-normal text-gray-400">{{ fmtTokens((st.promptTokens || 0) + (st.completionTokens || 0)) }} tok</span>
                          </div>
                        </div>
                        <div class="ml-[112px] flex flex-wrap items-center gap-2 border-t border-dashed border-slate-300/40 pt-2">
                          <div class="flex min-w-0 flex-1 flex-wrap items-center gap-1">
                            <template v-for="(p, pi) in miniPills(st)" :key="pi">
                              <span v-if="pi > 0" class="text-[10px] text-gray-300">→</span>
                              <span class="inline-flex items-center gap-0.5 rounded-full border bg-white px-1.5 py-px text-[11px]"
                                :class="p.kind === 'err' ? 'border-red-200 bg-red-50 text-red-600' : p.kind === 'hitl' ? 'border-amber-100 bg-amber-50 text-amber-600' : p.kind === 'api' ? 'border-cyan-100 bg-cyan-50 text-cyan-600' : 'border-gray-200 text-gray-600'">
                                {{ p.label }}
                              </span>
                            </template>
                          </div>
                          <el-button size="small" type="primary" plain @click.stop="enterSub(st)">
                            进入子链路 ({{ st.roundsCount }} 轮{{ st.apiCount ? ` · ${st.apiCount} API` : '' }}) →
                          </el-button>
                        </div>
                      </div>

                      <!-- 常规步骤行（llm / answer / tool / hitl） -->
                      <div
                        v-else-if="st.type !== 'subagent' && showStepRow(st, round)"
                        :id="nodeDomId(st.id)"
                        class="grid shrink-0 cursor-pointer grid-cols-[102px_1fr_142px_66px] items-center gap-2.5 rounded-[10px] border px-2.5 py-2 transition-colors"
                        :class="rowCls(st)"
                        @click="selectedId = st.id"
                      >
                        <TimeCell :ts="st.startAt" :sub-label="st.label" />
                        <div class="min-w-0">
                          <div class="flex flex-wrap items-center gap-1.5">
                            <span class="inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-md text-[11px]" :class="nodeIcon(st.type, st.toolName).cls">{{ nodeIcon(st.type, st.toolName).ch }}</span>
                            <span class="text-[13px] font-semibold text-gray-900">{{ st.verb || toolLabel(st.toolName) }}</span>
                            <span v-if="st.toolName" class="font-mono text-[11px] text-gray-400">{{ st.toolName }}</span>
                            <button
                              v-if="(st.apis || []).length"
                              type="button"
                              class="cursor-pointer rounded-full border border-cyan-100 bg-cyan-50 px-1.5 py-px text-[11px] text-cyan-600"
                              :title="apisExpanded(st.id) ? '点击收起外部 API 列表' : '点击展开查看外部 API 请求与响应'"
                              @click.stop="toggleApiExpand(st.id)"
                            >
                              {{ apisExpanded(st.id) ? '▾' : '▸' }} 🌐 {{ st.apis.length }} 次 API
                            </button>
                            <span v-if="st.status === 'error'" class="rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">❌ 执行失败</span>
                            <button
                              v-if="(st.apis || []).some((a) => a.status === 'error')"
                              type="button"
                              class="cursor-pointer rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600"
                              title="子级外部接口存在报错，点击展开定位"
                              @click.stop="toggleApiExpand(st.id)"
                            >
                              ❌ 含 {{ (st.apis || []).filter((a) => a.status === 'error').length }} 次 API 报错
                            </button>
                            <span v-if="st.type === 'hitl'" class="rounded-full border border-amber-100 bg-amber-50 px-1.5 py-px text-[11px] text-amber-600">人工已确认</span>
                          </div>
                          <div class="mt-0.5 truncate text-xs" :class="st.status === 'error' ? 'text-red-600' : 'text-gray-500'" :title="st.summary">
                            {{ st.summary || (st.type === 'llm' ? '模型推理决策' : '') }}
                          </div>
                        </div>
                        <WaterfallBar
                          :start-offset="st.startOffsetMs" :duration="st.durationMs"
                          :win-start="winStart" :win-span="winSpan"
                          :cls="waterfallCls(st)" :legacy="legacy && st.type === 'tool'"
                          :title="`${st.startAt} → ${st.endAt}`"
                        />
                        <div class="text-right font-mono text-[11.5px] font-semibold text-gray-800">
                          {{ legacy && st.type === 'tool' ? '—' : fmtDuration(st.durationMs) }}
                          <span v-if="st.promptTokens != null" class="mt-px block text-[10px] font-normal text-gray-400">{{ fmtTokens((st.promptTokens || 0) + (st.completionTokens || 0)) }} tok</span>
                        </div>
                      </div>

                      <!-- 外部 API 附属子行（默认收起） -->
                      <template v-if="(st.apis || []).length && apisExpanded(st.id)">
                        <div
                          v-for="a in st.apis"
                          v-show="passApiFilter(a)"
                          :key="a.id"
                          :id="nodeDomId(a.id)"
                          class="ml-6 grid shrink-0 cursor-pointer grid-cols-[102px_1fr_142px_66px] items-center gap-2.5 rounded-lg border border-l-[3px] border-dashed px-2.5 py-[7px] transition-colors"
                          :class="[
                            a.status === 'error' ? 'border-red-200 border-l-red-500 bg-red-50/50' : 'border-cyan-100 border-l-cyan-500 bg-[#f8feff]',
                            selectedId === a.id ? '!border-solid !border-blue-500 !border-l-blue-600 !bg-blue-50' : '',
                            nodeMatchesSearch(a.id) ? '!border-yellow-500' : ''
                          ]"
                          @click="selectedId = a.id"
                        >
                          <TimeCell :ts="a.startAt" :sub-label="'外部接口'" />
                          <div class="min-w-0">
                            <div class="flex flex-wrap items-center gap-1.5">
                              <span class="text-xs">🌐</span>
                              <span class="shrink-0 rounded px-1.5 py-px font-mono text-[10.5px] font-bold tracking-wide" :class="methodCls(a.method)">{{ a.method }}</span>
                              <span class="max-w-[240px] truncate font-mono text-xs font-semibold text-gray-900" :title="a.url">{{ a.shortPath }}</span>
                              <span class="rounded border px-1 py-px font-mono text-[11px]" :class="Number(a.httpStatus) >= 400 ? 'border-red-200 bg-red-50 text-red-600' : 'border-emerald-100 bg-emerald-50 text-emerald-600'">{{ a.httpStatus }} {{ a.statusText }}</span>
                              <span v-if="a.attemptNo > 1" class="rounded-full border px-1.5 py-px text-[11px]" :class="a.status === 'error' ? 'border-red-200 bg-red-50 text-red-600' : 'border-amber-100 bg-amber-50 text-amber-600'">第 {{ a.attemptNo }} 次重试 · {{ a.status === 'error' ? '失败' : '成功' }}</span>
                            </div>
                            <div class="mt-0.5 truncate text-xs" :class="a.status === 'error' ? 'text-red-600' : 'text-gray-500'">{{ a.summary || a.errorMessage || a.url }}</div>
                          </div>
                          <WaterfallBar
                            :start-offset="a.startOffsetMs" :duration="a.durationMs"
                            :win-start="winStart" :win-span="winSpan"
                            :cls="a.status === 'error' ? 'wf-err' : 'wf-api'"
                            :title="`${a.startAt} → ${a.endAt}`"
                          />
                          <div class="text-right font-mono text-[11.5px] font-semibold text-gray-800">
                            {{ legacy ? '—' : fmtDuration(a.durationMs) }}
                            <span class="mt-px block text-[10px] font-normal text-gray-400">HTTP</span>
                          </div>
                        </div>
                      </template>
                    </template>
                  </div>
                </div>

                <div v-if="timelineEmpty" class="flex flex-1 items-center justify-center py-10 text-xs text-gray-400">当前筛选条件下无匹配步骤</div>
              </div>
            </div>
          </div>

          <!-- 右栏 45%：详单面板 -->
          <TraceInspectorPane
            v-if="selectedEntry"
            :node="selectedEntry.node"
            :entry-kind="selectedEntry.kind"
            :legacy="legacy"
            @enter-sub="enterSub"
            @jump="jumpTo"
          />
          <div v-else class="flex min-w-0 flex-1 items-center justify-center text-xs text-gray-400">在左侧选择任意步骤查看明细</div>
        </div>
      </div>
    </template>
  </div>
</template>

<script setup>
import { computed, defineComponent, h, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import TraceInspectorPane from './TraceInspectorPane.vue'
import { fetchTraceSessionDetail } from '@/api/trace'
import { useUserStore } from '@/stores/user'
import {
  agentFullName,
  fmtDuration,
  fmtTokens,
  nodeIcon,
  splitTimestamp,
  statusTag,
  toolLabel
} from '@/utils/toolSemantics'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()

const FILTERS = [
  { k: 'all', lbl: '全部步骤' },
  { k: 'api', lbl: '🌐 外部 API' },
  { k: 'tool', lbl: '🔧 SQL/工具' },
  { k: 'err', lbl: '❌ 报错/重试' },
  { k: 'hitl', lbl: '⏸ 人工交互' }
]

const loading = ref(false)
const loadError = ref(null)
const detail = ref(null)
const showOverview = ref(false)
const scope = ref('root') // 'root' | 子智能体节点 id
const selectedId = ref(null)
const collapsedRounds = ref(new Set())
const expandedApis = ref(new Set())
const filter = ref('all')
const searchInput = ref('')
const search = ref('')
const searchIdx = ref(0)
let searchTimer = null

const legacy = computed(() => detail.value != null && detail.value.hasSpanTiming === false)
const breakdown = computed(() => detail.value?.breakdown || { llmMs: 0, toolMs: 0, apiMs: 0, hitlMs: 0 })

// ---------- VO 归一化：后端全局 Long→String 序列化（防雪花 ID 精度丢失），数值字段统一回数字；
// 并把 subAgent 嵌套对象拍平到步骤节点上，模板按扁平字段渲染 ----------
const NUM_ROUND_KEYS = ['round', 'errorCount', 'durationMs', 'startOffsetMs', 'endOffsetMs', 'promptTokens', 'completionTokens']
const NUM_STEP_KEYS = ['apiErrorCount', 'durationMs', 'startOffsetMs', 'endOffsetMs', 'promptTokens', 'completionTokens', 'thinkDurationMs', 'inputChars', 'hitlCount']
const NUM_API_KEYS = ['attemptNo', 'httpStatus', 'durationMs', 'startOffsetMs', 'endOffsetMs', 'reqTruncated', 'respTruncated']

function numize(obj, keys) {
  const out = { ...obj }
  for (const k of keys) {
    if (out[k] != null && out[k] !== '') out[k] = Number(out[k])
  }
  return out
}

function normApi(a) {
  return numize(a || {}, NUM_API_KEYS)
}

function normStep(st) {
  if (!st) return st
  const base = numize(st, NUM_STEP_KEYS)
  base.apis = (st.apis || []).map(normApi)
  if (st.type === 'subagent' && st.subAgent) {
    const sa = numize(st.subAgent, ['roundsCount', 'toolCount', 'apiCount', 'errorCount', 'hitlCount', 'durationMs', 'startOffsetMs', 'promptTokens', 'completionTokens'])
    return {
      ...base,
      name: agentFullName(sa.agentCode),
      agentCode: sa.agentCode,
      task: sa.task,
      status: sa.status || base.status,
      startAt: sa.startAt || base.startAt,
      endAt: sa.endAt || base.endAt,
      startOffsetMs: sa.startOffsetMs ?? base.startOffsetMs,
      durationMs: sa.durationMs ?? base.durationMs,
      roundsCount: sa.roundsCount,
      toolCount: sa.toolCount,
      apiCount: sa.apiCount,
      errorCount: sa.errorCount,
      hitlCount: sa.hitlCount,
      promptTokens: sa.promptTokens,
      completionTokens: sa.completionTokens,
      miniPills: sa.miniPills,
      rawArgs: sa.rawArgs,
      rawResult: sa.rawResult,
      rounds: (sa.rounds || []).map(normRound)
    }
  }
  return base
}

function normRound(r) {
  const out = numize(r, NUM_ROUND_KEYS)
  out.steps = (r.steps || []).map(normStep)
  return out
}

function normalizeDetail(vo) {
  if (!vo) return vo
  const out = { ...vo }
  out.rounds = (vo.rounds || []).map(normRound)
  if (out.userStep) out.userStep = { type: 'user', ...numize(out.userStep, ['startOffsetMs', 'durationMs']) }
  return out
}

// ---------- 数据加载 ----------
async function load() {
  const sessionId = String(route.query.sessionId || '')
  if (!sessionId) {
    loadError.value =('URL 缺少 sessionId 参数，请从列表页进入')
    return
  }
  loading.value = true
  loadError.value = null
  try {
    const vo = await fetchTraceSessionDetail(sessionId)
    detail.value = normalizeDetail(vo)
    // 默认态：选中「起点」、仅展开第 1 轮
    scope.value = 'root'
    filter.value = 'all'
    search.value = ''
    searchInput.value = ''
    searchIdx.value = 0
    selectedId.value = vo?.userStep?.id || null
    const keep = new Set()
    for (const r of vo?.rounds || []) {
      if (r.round > 1) keep.add(r.roundKey)
    }
    collapsedRounds.value = keep
    expandedApis.value = new Set()
  } catch (e) {
    loadError.value = e?.message || '链路明细加载失败'
    detail.value = null
  } finally {
    loading.value = false
  }
}

function goBack() {
  router.push('/traces')
}

function copySessionId() {
  navigator.clipboard?.writeText(String(detail.value?.sessionId || '')).catch(() => {})
  ElMessage.success('session_id 已复制')
}

// ---------- 视角与节点索引 ----------
/** 主链路中的子智能体汇总（scope bar 切换数据源） */
const rootSubAgents = computed(() => {
  const out = []
  for (const r of detail.value?.rounds || []) {
    for (const st of r.steps || []) {
      if (st.type === 'subagent') out.push(st)
    }
  }
  return out
})

const currentSub = computed(() => rootSubAgents.value.find((s) => s.id === scope.value) || null)

/** 当前视角下的轮次（子智能体轮次加 isSub 标记） */
const currentRounds = computed(() => {
  if (!currentSub.value) return detail.value?.rounds || []
  return (currentSub.value.rounds || []).map((r) => ({ ...r, isSub: true }))
})

/** 全量节点扁平索引：跨主/子链路搜索与跳转（起点 + 含 API + 子智能体递归） */
const allEntries = computed(() => {
  const out = []
  if (detail.value?.userStep) {
    out.push({ node: detail.value.userStep, id: detail.value.userStep.id, kind: 'step', scope: 'root', scopeLabel: '主链路', roundKey: null, subRootId: null })
  }
  const walk = (rounds, scopeId, scopeLabel, subRootId) => {
    for (const r of rounds || []) {
      for (const st of r.steps || []) {
        out.push({ node: st, id: st.id, kind: st.type === 'subagent' ? 'sub' : 'step', scope: scopeId, scopeLabel, roundKey: r.roundKey, subRootId })
        for (const a of st.apis || []) {
          out.push({ node: a, id: a.id, kind: 'api', scope: scopeId, scopeLabel: `${scopeLabel} · API`, roundKey: r.roundKey, parentToolId: st.id, subRootId })
        }
        if (st.type === 'subagent') {
          walk(st.rounds, st.id, st.name || agentFullName(st.agentCode), st.id)
        }
      }
    }
  }
  walk(detail.value?.rounds, 'root', '主链路', null)
  return out
})

const selectedEntry = computed(() => {
  const found = allEntries.value.find((e) => e.id === selectedId.value)
  if (!found) return null
  return { node: found.node, kind: found.kind }
})

/** 搜索命中 */
const hits = computed(() => {
  const q = search.value.trim().toLowerCase()
  if (!q) return []
  return allEntries.value.filter((e) => nodeHaystack(e.node).includes(q))
})

function nodeHaystack(n) {
  return [
    n.verb, n.name, n.summary, n.toolName, n.task, n.question,
    n.url, n.shortPath, n.method, String(n.httpStatus || ''),
    n.rawArgs, n.rawResult, n.reqBody, n.respBody,
    n.think, n.llmThink, n.answerMd, n.outputData, n.llmOutput
  ]
    .filter(Boolean)
    .join(' ')
    .toLowerCase()
}

function nodeMatchesSearch(id) {
  return hits.value.some((h) => h.id === id)
}

function innerHitCount(subId) {
  return hits.value.filter((h) => h.subRootId === subId && h.scope === subId).length
}

// ---------- 瀑布窗口与刻度 ----------
const winStart = computed(() => (currentSub.value ? Number(currentSub.value.startOffsetMs) || 0 : 0))
const winSpan = computed(() => {
  const span = currentSub.value ? Number(currentSub.value.durationMs) : Number(detail.value?.durationMs)
  return span > 0 ? span : 1
})

const scaleLabels = computed(() => {
  const base = safeTs(detail.value?.startAt)
  return [0, 0.25, 0.5, 0.75, 1].slice(0, 4).map((p) => {
    // 原型口径：绝对时刻的 mm:ss 片段
    const offMs = Math.round(winStart.value + winSpan.value * p)
    return offsetToMinuteSecond(base.time, offMs - winStart.value)
  })
})

/** 由起点时刻 + 偏移算 mm:ss（简单毫秒进位，不做完整日历换算） */
function offsetToMinuteSecond(startTimeText, offsetMs) {
  const m = /^(\d{2}):(\d{2}):(\d{2})/.exec(startTimeText || '')
  if (!m) return '—'
  const totalSec = Number(m[1]) * 3600 + Number(m[2]) * 60 + Number(m[3]) + Math.round(offsetMs / 1000)
  const mm = String(Math.floor(totalSec / 60) % 60).padStart(2, '0')
  const ss = String(totalSec % 60).padStart(2, '0')
  return `${mm}:${ss}`
}

const safeTs = (ts) => splitTimestamp(ts)

// ---------- 展示辅助 ----------
function rowCls(st) {
  const hasChildErr = (st.apis || []).some((a) => a.status === 'error')
  const selected = selectedId.value === st.id
  const match = nodeMatchesSearch(st.id)
  return {
    'border-blue-500 bg-blue-50 shadow-[0_0_0_2px_rgba(59,130,246,0.1)]': selected && st.status !== 'error' && !hasChildErr,
    'border-red-500 bg-red-100': selected && (st.status === 'error' || hasChildErr),
    'border-red-200 bg-[#fff8f8]': !selected && (st.status === 'error' || hasChildErr),
    'border-yellow-500 bg-yellow-50': match && !selected,
    'border-amber-200 bg-[#fffdf5]': !selected && !match && st.type === 'hitl' && st.status !== 'error' && !hasChildErr,
    'border-gray-100 bg-white hover:border-slate-300 hover:bg-[#fafcff]': !selected && !match && st.type !== 'hitl' && st.status !== 'error' && !hasChildErr
  }
}

function waterfallCls(st) {
  if (st.status === 'error') return 'wf-err'
  if (st.type === 'hitl') return 'wf-hitl'
  if (st.type === 'answer') return 'wf-answer'
  if (st.type === 'tool') return 'wf-tool'
  return 'wf-llm'
}

function methodCls(method) {
  switch ((method || '').toUpperCase()) {
    case 'GET':
      return 'bg-blue-100 text-blue-700'
    case 'POST':
      return 'bg-emerald-100 text-emerald-700'
    case 'PUT':
      return 'bg-amber-100 text-amber-700'
    case 'DELETE':
      return 'bg-red-100 text-red-700'
    default:
      return 'bg-gray-100 text-gray-600'
  }
}

function barPct(ms) {
  const total = (breakdown.value.llmMs || 0) + (breakdown.value.toolMs || 0) + (breakdown.value.apiMs || 0) + (breakdown.value.hitlMs || 0)
  if (total <= 0) return 0
  return Math.max(0, Math.round(((Number(ms) || 0) / total) * 100))
}

/** 子智能体迷你步骤胶囊：优先后端 miniPills（字符串数组，按文案推断语义色），缺省从内部步骤推导 */
function miniPills(sub) {
  if (Array.isArray(sub?.miniPills) && sub.miniPills.length) {
    return sub.miniPills.map((p) => {
      if (typeof p !== 'string') return p
      const label = p
      const kind = /报错|失败|✗|❌/.test(label) ? 'err' : /人工|HITL|⏸/.test(label) ? 'hitl' : /API|🌐/.test(label) ? 'api' : 'ok'
      return { label, kind }
    })
  }
  const steps = []
  for (const r of sub?.rounds || []) for (const st of r.steps || []) steps.push(st)
  return steps.slice(0, 5).map((st, i) => ({
    label: `${toolLabel(st.toolName) || st.verb || '步骤'} ${st.status === 'error' ? '✗' : '✓'}${i === 4 && steps.length > 5 ? ' …' : ''}`,
    kind: st.status === 'error' ? 'err' : st.type === 'hitl' ? 'hitl' : 'ok'
  }))
}

// ---------- 筛选 ----------
function passFilter(st) {
  if (!st) return filter.value === 'all'
  if (filter.value === 'all') return true
  if (filter.value === 'api') return st.type === 'api' || (st.apis || []).length > 0 || Number(st.apiCount) > 0
  if (filter.value === 'tool') return st.type === 'tool'
  if (filter.value === 'err') return st.status === 'error' || (st.apis || []).some((a) => a.status === 'error') || Number(st.errorCount) > 0 || Number(st.apiErrorCount) > 0
  if (filter.value === 'hitl') return st.type === 'hitl' || Number(st.hitlCount) > 0
  return true
}

function passApiFilter(a) {
  return filter.value === 'all' || filter.value === 'api' || (filter.value === 'err' && a.status === 'error') || nodeMatchesSearch(a.id)
}

/** 常规步骤行是否显示（含筛选 + API 展开联动） */
function showStepRow(st, round) {
  if (filter.value === 'api') {
    // API 筛选：有 API 的工具行保留（用于展开 API 行），纯 LLM/answer 隐藏（除非搜索命中）
    return (st.apis || []).length > 0 || nodeMatchesSearch(st.id)
  }
  return passFilter(st) || nodeMatchesSearch(st.id) || containsSearchHit(st)
}

function showSubCard(st) {
  if (filter.value === 'tool') return false
  return passFilter(st) || nodeMatchesSearch(st.id) || innerHitCount(st.id) > 0
}

function containsSearchHit(st) {
  if ((st.apis || []).some((a) => nodeMatchesSearch(a.id))) return true
  if (st.type === 'subagent') {
    return allEntries.value.some((e) => e.subRootId === st.id && nodeMatchesSearch(e.id))
  }
  return false
}

/** 当前筛选/搜索下至少有一个可见步骤的轮次；整轮无可见步骤时连轮次头一起隐藏，避免空壳轮次 */
const visibleRounds = computed(() =>
  currentRounds.value.filter((r) => (r.steps || []).some((st) => (st.type === 'subagent' ? showSubCard(st) : showStepRow(st, r))))
)

function setFilter(k) {
  filter.value = k
  // 主链路下点「外部 API」而主链路无 API 行时，自动切入第一个含 API 的子链路（对齐原型交互）
  if (k === 'api' && scope.value === 'root') {
    const withApi = rootSubAgents.value.find((s) => Number(s.apiCount) > 0)
    const rootHasApi = (detail.value?.rounds || []).some((r) => (r.steps || []).some((st) => st.type !== 'subagent' && (st.apis || []).length))
    if (!rootHasApi && withApi) {
      enterSub(withApi)
      ElMessage.success(`已定位至包含外部 API 调用的「${withApi.name || agentFullName(withApi.agentCode)}」`)
    }
  }
}

const timelineEmpty = computed(() => {
  if (hits.value.length && filter.value !== 'all') return false
  const userVisible = !currentSub.value && filter.value === 'all'
  return !userVisible && visibleRounds.value.length === 0
})

// ---------- 展开折叠 ----------
function toggleRound(key) {
  const next = new Set(collapsedRounds.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  collapsedRounds.value = next
}

/** 折叠/展开全部轮次只针对当前筛选下可见的轮次，避免隐藏轮次的折叠状态干扰按钮文案 */
const currentRoundKeys = computed(() => visibleRounds.value.map((r) => r.roundKey))

const allCurrentRoundsExpanded = computed(
  () => currentRoundKeys.value.length > 0 && currentRoundKeys.value.every((k) => !collapsedRounds.value.has(k))
)

function toggleAllRounds() {
  const next = new Set(collapsedRounds.value)
  if (allCurrentRoundsExpanded.value) {
    currentRoundKeys.value.forEach((k) => next.add(k))
  } else {
    currentRoundKeys.value.forEach((k) => next.delete(k))
  }
  collapsedRounds.value = next
}

function apisExpanded(toolId) {
  return expandedApis.value.has(toolId) || filter.value === 'api'
}

function toggleApiExpand(toolId) {
  const next = new Set(expandedApis.value)
  if (next.has(toolId)) next.delete(toolId)
  else next.add(toolId)
  expandedApis.value = next
}

/** 进入子链路：默认仅展开 Sub-R1、选中首步、API 全收起 */
function enterSub(subOrId) {
  const sub = typeof subOrId === 'string' ? rootSubAgents.value.find((s) => s.id === subOrId) : subOrId
  if (!sub) return
  scope.value = sub.id
  const keep = new Set()
  let first = true
  for (const r of sub.rounds || []) {
    if (first) first = false
    else keep.add(r.roundKey)
  }
  collapsedRounds.value = keep
  expandedApis.value = new Set()
  const firstStep = (sub.rounds || [])[0]?.steps?.[0]
  selectedId.value = firstStep?.id || sub.id
}

function backToRoot() {
  const prevSub = scope.value
  scope.value = 'root'
  if (prevSub && prevSub !== 'root') selectedId.value = prevSub
}

// ---------- 跳转与搜索 ----------
function jumpTo(id) {
  const entry = allEntries.value.find((e) => e.id === id)
  if (!entry) return
  scope.value = entry.scope
  const next = new Set(collapsedRounds.value)
  next.delete(entry.roundKey)
  collapsedRounds.value = next
  if (entry.parentToolId) {
    expandedApis.value = new Set([...expandedApis.value, entry.parentToolId])
  }
  selectedId.value = id
  nextTick(() => {
    const el = document.getElementById(nodeDomId(id))
    el?.scrollIntoView({ behavior: 'smooth', block: 'center' })
  })
}

function nodeDomId(id) {
  return `trace-node-${String(id).replace(/[^a-zA-Z0-9_-]/g, '_')}`
}

watch(searchInput, (val) => {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(() => {
    search.value = val
    searchIdx.value = 0
    const list = hits.value
    if (list.length) locateHit(list[0])
  }, 150)
})

function clearSearch() {
  searchInput.value = ''
  search.value = ''
  searchIdx.value = 0
}

function locateHit(entry) {
  scope.value = entry.scope
  const next = new Set(collapsedRounds.value)
  next.delete(entry.roundKey)
  collapsedRounds.value = next
  if (entry.parentToolId) {
    expandedApis.value = new Set([...expandedApis.value, entry.parentToolId])
  }
  selectedId.value = entry.id
  nextTick(() => {
    const el = document.getElementById(nodeDomId(entry.id))
    el?.scrollIntoView({ behavior: 'smooth', block: 'center' })
  })
}

function nextHit() {
  const list = hits.value
  if (!list.length) return
  searchIdx.value = (searchIdx.value + 1) % list.length
  locateHit(list[searchIdx.value])
  ElMessage.success(`已定位至第 ${searchIdx.value + 1}/${list.length} 处命中（${allEntries.value.find((e) => e.id === list[searchIdx.value].id)?.scopeLabel || ''}）`)
}

// ---------- 瀑布条与时间格（内联子组件） ----------
const WaterfallBar = defineComponent({
  name: 'WaterfallBar',
  props: {
    startOffset: { type: Number, default: 0 },
    duration: { type: Number, default: 0 },
    winStart: { type: Number, required: true },
    winSpan: { type: Number, required: true },
    cls: { type: String, default: 'wf-llm' },
    legacy: { type: Boolean, default: false },
    title: { type: String, default: '' }
  },
  setup(props) {
    return () => {
      if (props.legacy) {
        return h('div', { class: 'wf-track' }, [h('span', { class: 'pl-1 text-[10px] text-gray-400' }, '— 无单步耗时')])
      }
      if (!props.duration) {
        return h('div', { class: 'wf-track' }, [h('span', { class: 'pl-1 text-[10px] text-gray-400' }, '起点')])
      }
      const rel = props.startOffset - props.winStart
      const left = Math.max(0, Math.min(95, (rel / props.winSpan) * 100))
      const width = Math.max(3, Math.min(100 - left, (props.duration / props.winSpan) * 100))
      return h(
        'div',
        { class: 'wf-track', title: props.title },
        [h('div', { class: `wf-bar ${props.cls}`, style: { left: `${left.toFixed(1)}%`, width: `${width.toFixed(1)}%` } })]
      )
    }
  }
})

const TimeCell = defineComponent({
  name: 'TimeCell',
  props: {
    ts: { type: String, default: '' },
    subLabel: { type: String, default: '' },
    title: { type: String, default: '' }
  },
  setup(props) {
    const parts = splitTimestamp(props.ts)
    return () =>
      h(
        'div',
        { class: 'font-mono text-[11px] leading-tight text-gray-500', title: props.title || props.ts },
        [
          h('div', { class: 'text-[10px] text-gray-400' }, parts.date),
          h('div', { class: 'font-medium text-gray-800' }, parts.time),
          props.subLabel ? h('div', { class: 'text-[10px] text-gray-400' }, props.subLabel) : null
        ]
      )
  }
})

// ---------- 生命周期 ----------
onMounted(() => load())

watch(
  () => [route.query.sessionId, route.params.conversationId],
  () => {
    if (route.path.startsWith('/traces/')) load()
  }
)

onBeforeUnmount(() => clearTimeout(searchTimer))
</script>

<style scoped>
/* 瀑布刻度轨道：1px 网格底纹（对齐原型） */
.wf-track {
  position: relative;
  height: 18px;
  border-radius: 4px;
  background: linear-gradient(90deg, rgba(229, 231, 235, 0.45) 1px, transparent 1px) 0 0 / 25% 100%;
  display: flex;
  align-items: center;
}
.wf-bar {
  position: absolute;
  height: 10px;
  border-radius: 9999px;
  min-width: 5px;
}
.wf-llm {
  background: #3b82f6;
}
.wf-tool {
  background: #8b5cf6;
}
.wf-api {
  background: #06b6d4;
  height: 8px;
}
.wf-err {
  background: #ef4444;
}
.wf-sub {
  background: rgba(37, 99, 235, 0.22);
  border: 1.5px solid #3b82f6;
  height: 12px;
}
.wf-sub-v {
  background: rgba(124, 58, 237, 0.18);
  border: 1.5px solid #7c3aed;
  height: 12px;
}
.wf-hitl {
  background: repeating-linear-gradient(45deg, #f59e0b, #f59e0b 4px, #fbbf24 4px, #fbbf24 8px);
}
.wf-answer {
  background: #10b981;
}
</style>
