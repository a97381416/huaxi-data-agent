<template>
  <div class="flex min-h-0 min-w-0 flex-1 flex-col bg-white">
    <!-- 头部：标题 + 类型徽标 + 报错冒泡 + 完整时间带 + 自适应 Tabs -->
    <div class="shrink-0 border-b border-gray-100 px-4 pt-3.5">
      <div class="flex flex-wrap items-center gap-2">
        <span class="text-[14.5px] font-semibold text-gray-900">
          {{ entryKind === 'sub' ? `🤖 ${node.name || agentFullName(node.agentCode)}` : node.verb || node.toolName || '步骤明细' }}
        </span>
        <span v-if="entryKind === 'api'" class="rounded-full border border-cyan-100 bg-cyan-50 px-1.5 py-px text-[11px] font-medium text-cyan-600">🌐 外部 HTTP API</span>
        <span v-else-if="node.toolName" class="rounded-full border border-violet-100 bg-violet-50 px-1.5 py-px font-mono text-[11px] text-violet-600">{{ node.toolName }}</span>
        <span v-else class="rounded-full border border-gray-200 bg-gray-100 px-1.5 py-px text-[11px] text-gray-500">{{ typeLabel }}</span>
        <span v-if="node.status === 'error'" class="rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">❌ 失败</span>
        <span v-if="apiErrCount > 0 && entryKind !== 'api'" class="rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">❌ 含 {{ apiErrCount }} 次 API 报错</span>
        <span v-if="entryKind === 'sub' && subErrorCount > 0" class="rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">❌ 含 {{ subErrorCount }} 处报错</span>
        <span v-if="node.attemptNo > 1" class="rounded-full border border-amber-100 bg-amber-50 px-1.5 py-px text-[11px] text-amber-600">第 {{ node.attemptNo }} 次尝试</span>
        <el-button v-if="entryKind === 'sub'" size="small" type="primary" plain class="!ml-auto" @click="$emit('enter-sub', node)">
          进入子链路 →
        </el-button>
      </div>

      <!-- 完整时间带：完整起止 + 纯耗时 + tok -->
      <div class="mt-2 mb-2 flex flex-wrap items-center gap-3 font-mono text-[11.5px] text-gray-500">
        <span class="inline-flex items-center gap-1.5 rounded-md border border-gray-200 bg-gray-50 px-2 py-0.5">
          🕒 {{ safeTs(node.startAt).full }} <span class="text-gray-400">→</span> {{ safeTs(node.endAt).full }}
        </span>
        <span class="inline-flex items-center gap-1.5 rounded-md border border-gray-200 bg-gray-50 px-2 py-0.5">
          ⏱ 耗时 <b class="text-gray-800">{{ legacy && (node.type === 'tool' || entryKind === 'api') ? '—' : fmtDuration(node.durationMs) }}</b>
        </span>
        <span v-if="node.promptTokens != null" class="inline-flex items-center gap-1.5 rounded-md border border-gray-200 bg-gray-50 px-2 py-0.5">
          🪙 {{ node.promptTokens }} / {{ node.completionTokens }} tok
        </span>
        <span v-if="entryKind === 'api' && node.httpStatus != null" class="inline-flex items-center gap-1.5 rounded-md border px-2 py-0.5" :class="Number(node.httpStatus) >= 400 ? 'border-red-200 bg-red-50 text-red-600' : 'border-emerald-100 bg-emerald-50 text-emerald-600'">
          HTTP {{ node.httpStatus }} {{ node.statusText || '' }}
        </span>
      </div>

      <!-- 自适应 Tabs -->
      <div class="mt-1 flex items-center gap-1">
        <button
          v-for="t in tabs"
          :key="t.k"
          type="button"
          class="relative border-none bg-transparent px-2.5 py-1.5 text-[12.5px] font-medium text-gray-500 hover:text-gray-900"
          :class="activeTab === t.k ? 'font-semibold !text-blue-600' : ''"
          @click="activeTab = t.k"
        >
          {{ t.lbl }}
          <span v-if="activeTab === t.k" class="absolute inset-x-1.5 bottom-0 h-0.5 rounded-full bg-blue-600"></span>
        </button>
      </div>
    </div>

    <!-- 内容区 -->
    <div class="thin-scroll min-h-0 flex-1 overflow-y-auto px-4 pb-6 pt-3.5">
      <!-- ============ API 节点 ============ -->
      <template v-if="entryKind === 'api'">
        <template v-if="activeTab === 'api_pair'">
          <div class="flex flex-col gap-3">
            <div class="flex items-center gap-2 rounded-lg bg-gray-900 px-2.5 py-2 font-mono text-[11.5px] text-gray-100">
              <span class="shrink-0"><MethodBadge :method="node.method" /></span>
              <span class="min-w-0 flex-1 truncate" :title="node.url">{{ node.url }}</span>
              <button
                type="button"
                class="shrink-0 rounded-md border border-white/20 bg-white/10 px-2 py-1 text-[11px] text-white hover:bg-white/20"
                @click="copyCurl"
              >
                📋 复制 cURL
              </button>
            </div>

            <JsonViewer
              v-if="node.reqBody"
              :raw="node.reqBody"
              title="📤 请求参数（JSON Body）"
              :truncated="Boolean(node.reqTruncated)"
              max-height="260px"
            />
            <div v-else class="overflow-hidden rounded-lg border border-gray-200 bg-white">
              <div class="flex items-center justify-between border-b border-gray-100 bg-gray-50 px-3 py-1.5 text-xs font-semibold text-gray-700">
                <span>📤 请求参数（Query Params）</span>
                <button
                  type="button"
                  class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] font-medium text-blue-600 hover:border-blue-300 hover:bg-blue-50"
                  @click="copyText(JSON.stringify(asObject(node.queryParams) || {}, null, 2), '已复制请求参数')"
                >
                  复制
                </button>
              </div>
              <div v-if="!hasQuery" class="px-3 py-3 text-center text-xs text-gray-400">（无 Query 参数）</div>
              <table v-else class="kv-table">
                <tbody>
                  <tr v-for="(v, k) in asObject(node.queryParams) || {}" :key="k">
                    <td class="kv-k">{{ k }}</td>
                    <td class="kv-v">{{ v }}</td>
                  </tr>
                </tbody>
              </table>
            </div>

            <JsonViewer
              :raw="node.respBody"
              :title="`📥 响应正文（HTTP ${node.httpStatus ?? '—'} · 耗时 ${legacy ? '—' : fmtDuration(node.durationMs)}）`"
              :truncated="Boolean(node.respTruncated)"
              :is-error="isErrStatus"
              empty-text="（无响应正文）"
              max-height="420px"
            />

            <div v-if="node.errorMessage" class="rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-xs text-red-700">
              {{ node.errorMessage }}
            </div>
          </div>
        </template>

        <template v-else-if="activeTab === 'api_req'">
          <div class="flex flex-col gap-3">
            <div>
              <div class="mb-1 flex items-center justify-between text-[11.5px] font-semibold text-gray-500">
                <span>请求地址</span>
                <button type="button" class="rounded-md bg-transparent px-1.5 py-0.5 text-xs font-medium text-blue-600 hover:bg-blue-50" @click="copyCurl">复制为 cURL</button>
              </div>
              <pre class="code-box">{{ node.method }} {{ node.url }}</pre>
            </div>

            <div>
              <div class="mb-1 text-[11.5px] font-semibold text-gray-500">Request Headers（Token / Cookie 等敏感头已自动脱敏）</div>
              <table class="kv-table">
                <tbody>
                  <tr v-for="(v, k) in asObject(node.reqHeaders) || {}" :key="k">
                    <td class="kv-k">{{ k }}</td>
                    <td class="kv-v">{{ v }}</td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div v-if="hasQuery">
              <div class="mb-1 text-[11.5px] font-semibold text-gray-500">Query Parameters</div>
              <table class="kv-table">
                <tbody>
                  <tr v-for="(v, k) in asObject(node.queryParams)" :key="k">
                    <td class="kv-k">{{ k }}</td>
                    <td class="kv-v">{{ v }}</td>
                  </tr>
                </tbody>
              </table>
            </div>

            <JsonViewer
              :raw="node.reqBody"
              title="Request Body"
              :truncated="Boolean(node.reqTruncated)"
              empty-text="（无 Request Body）"
              max-height="420px"
            />
          </div>
        </template>

        <template v-else-if="activeTab === 'api_resp'">
          <div class="flex flex-col gap-3">
            <div>
              <div class="mb-1 flex items-center justify-between text-[11.5px] font-semibold text-gray-500">
                <span>Response Headers</span>
                <span class="rounded-full border px-1.5 py-px font-mono text-[11px]" :class="isErrStatus ? 'border-red-200 bg-red-50 text-red-600' : 'border-emerald-100 bg-emerald-50 text-emerald-600'">HTTP {{ node.httpStatus }} {{ node.statusText }}</span>
              </div>
              <table class="kv-table">
                <tbody>
                  <tr v-for="(v, k) in asObject(node.respHeaders) || {}" :key="k">
                    <td class="kv-k">{{ k }}</td>
                    <td class="kv-v">{{ v }}</td>
                  </tr>
                </tbody>
              </table>
            </div>

            <JsonViewer
              :raw="node.respBody"
              title="Response Body"
              :truncated="Boolean(node.respTruncated)"
              :is-error="isErrStatus"
              empty-text="（无响应正文）"
              max-height="460px"
            />
          </div>
        </template>
      </template>

      <!-- ============ 子智能体汇总 ============ -->
      <template v-else-if="entryKind === 'sub'">
        <template v-if="activeTab === 'sub_steps'">
          <div class="mb-2 flex items-center justify-between">
            <span class="text-xs text-gray-500">点击任意步骤将自动切入「{{ node.name || agentFullName(node.agentCode) }}」全宽时间轴并定位：</span>
            <el-button size="small" type="primary" @click="$emit('enter-sub', node)">进入子链路全宽查看 →</el-button>
          </div>
          <div class="flex flex-col gap-1.5">
            <div
              v-for="st in flatSubSteps"
              :key="st.id"
              class="cursor-pointer rounded-[9px] border px-2.5 py-2"
              :class="stepIsErr(st) ? 'border-red-200 bg-red-50/60' : 'border-gray-200 bg-white'"
              @click="$emit('jump', st.id)"
            >
              <div class="flex flex-wrap items-center gap-1.5">
                <span class="font-mono text-[11px] text-gray-400">{{ safeTs(st.startAt).full }}</span>
                <span class="font-semibold text-gray-900">{{ st.verb || toolLabel(st.toolName) }}</span>
                <span v-if="st.apiCount" class="rounded-full border border-cyan-100 bg-cyan-50 px-1.5 py-px text-[11px] text-cyan-600">🌐 {{ st.apiCount }} API</span>
                <span v-if="st.status === 'error'" class="rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">❌ 执行失败</span>
                <span v-if="st.apiErrorCount > 0" class="rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">❌ 含 {{ st.apiErrorCount }} 次 API 报错</span>
                <span class="ml-auto font-mono text-[11px] text-gray-500">{{ legacy && st.type === 'tool' ? '—' : fmtDuration(st.durationMs) }}</span>
              </div>
              <div class="mt-0.5 text-[11.5px]" :class="stepIsErr(st) ? 'text-red-600' : 'text-gray-500'">{{ st.summary }}</div>
            </div>
          </div>
        </template>
        <template v-else-if="activeTab === 'result'">
          <JsonViewer :raw="subRawResult" title="返回给主路由的结果" empty-text="（无返回记录）" max-height="460px" />
        </template>
        <template v-else-if="activeTab === 'params'">
          <JsonViewer :raw="subRawArgs" title="主路由传入的委派参数" empty-text="（无参数）" max-height="460px" />
        </template>
      </template>

      <!-- ============ 常规节点（user / llm / answer / tool / hitl） ============ -->
      <template v-else>
        <template v-if="activeTab === 'result'">
          <!-- 模型输出 / 最终回答 -->
          <template v-if="node.type === 'answer' || node.type === 'llm'">
            <div class="mb-1 flex items-center justify-between text-[11.5px] font-semibold text-gray-500">
              <span>{{ node.type === 'answer' ? '最终回答正文' : (isErrStep ? '❌ 报错原文' : '模型输出') }}</span>
              <div class="flex items-center gap-1.5">
                <div v-if="stepResultText && !isErrStep" class="inline-flex rounded border border-gray-200 bg-white p-0.5 text-[11px] font-normal">
                  <button
                    type="button"
                    class="rounded px-1.5 py-px"
                    :class="textMode === 'pretty' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
                    @click="textMode = 'pretty'"
                  >
                    美化
                  </button>
                  <button
                    type="button"
                    class="rounded px-1.5 py-px"
                    :class="textMode === 'raw' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
                    @click="textMode = 'raw'"
                  >
                    原文
                  </button>
                </div>
                <button type="button" class="rounded-md bg-transparent px-1.5 py-0.5 text-xs font-medium text-blue-600 hover:bg-blue-50" @click="copyText(stepResultText, '已复制内容')">复制</button>
              </div>
            </div>
            <div v-if="stepResultText && !isErrStep && textMode === 'pretty'" class="rounded-lg border border-emerald-100 bg-white px-3.5 py-2.5">
              <div class="report-md report-md--compact" v-html="renderPrettyMarkdown(stepResultText)"></div>
            </div>
            <pre v-else class="code-box" :class="{ 'err-box': isErrStep, 'answer-box': !isErrStep }">{{ stepResultText || '（无输出内容）' }}</pre>
          </template>

          <!-- 用户提问 -->
          <template v-else-if="node.type === 'user'">
            <div class="mb-1 text-[11.5px] font-semibold text-gray-500">用户提问原文</div>
            <pre class="code-box answer-box">{{ node.question || '—' }}</pre>
            <template v-if="deltaMessages.length">
              <div class="mb-1 mt-3 text-[11.5px] font-semibold text-gray-500">本轮增量消息（{{ deltaMessages.length }} 条）</div>
              <table class="kv-table">
                <tbody>
                  <tr v-for="(m, i) in deltaMessages" :key="i">
                    <td class="kv-k" style="width: 90px">{{ m.role || 'message' }}</td>
                    <td class="kv-v" style="white-space: pre-wrap">{{ m.preview || m.content || '' }}</td>
                  </tr>
                </tbody>
              </table>
            </template>
          </template>

          <!-- ★ executeSql：本页签仅保留完整输出与模型提示（SQL 与查询结果见「SQL 明细」页签） ★ -->
          <template v-else-if="isExecuteSqlTool">
            <div class="flex flex-col gap-3">
              <!-- 执行结果（工具原始完整返回：成功有数据时默认折叠，其余默认展开） -->
              <div
                class="overflow-hidden rounded-lg border bg-white"
                :class="isSqlRawError ? 'border-red-200' : 'border-gray-200'"
              >
                <div
                  class="flex flex-wrap items-center justify-between gap-2 border-b px-3 py-1.5"
                  :class="isSqlRawError ? 'border-red-100 bg-red-50/70' : 'border-gray-100 bg-gray-50'"
                >
                  <button
                    type="button"
                    class="flex items-center gap-1.5 text-left text-xs font-semibold"
                    :class="isSqlRawError ? 'text-red-700' : 'text-gray-700'"
                    @click="sqlRawExpanded = !sqlRawExpanded"
                  >
                    <span class="font-mono text-[11px] text-gray-400">{{ sqlRawExpanded ? '▾' : '▸' }}</span>
                    <span>执行结果（完整输出与模型提示）</span>
                    <span v-if="sqlParsed.warningNote" class="rounded-full border border-amber-200 bg-amber-50 px-1.5 py-px text-[10.5px] font-medium text-amber-700">
                      含截断/重查提示
                    </span>
                  </button>
                  <div class="flex items-center gap-1.5">
                    <div class="inline-flex rounded border border-gray-200 bg-white p-0.5 text-[11px]">
                      <button
                        type="button"
                        class="rounded px-1.5 py-px"
                        :class="sqlRawMode === 'unwrapped' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
                        @click="sqlRawMode = 'unwrapped'; sqlRawExpanded = true"
                      >
                        解包文本
                      </button>
                      <button
                        type="button"
                        class="rounded px-1.5 py-px"
                        :class="sqlRawMode === 'raw' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
                        @click="sqlRawMode = 'raw'; sqlRawExpanded = true"
                      >
                        落库原文
                      </button>
                    </div>
                    <button
                      type="button"
                      class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] font-medium text-blue-600 hover:border-blue-300 hover:bg-blue-50"
                      @click="copyText(sqlRawMode === 'raw' ? sqlParsed.rawOriginal : sqlParsed.rawUnwrapped, '已复制执行结果')"
                    >
                      复制
                    </button>
                  </div>
                </div>
                <div v-if="sqlRawExpanded" class="thin-scroll max-h-[300px] overflow-auto">
                  <pre
                    class="m-0 whitespace-pre-wrap break-words px-3 py-2.5 font-mono text-[11.5px] leading-relaxed"
                    :class="isSqlRawError ? 'bg-red-50/30 text-red-800' : 'bg-gray-50/50 text-gray-700'"
                  >{{ (sqlRawMode === 'raw' ? sqlParsed.rawOriginal : sqlParsed.rawUnwrapped) || '（无返回记录）' }}</pre>
                </div>
              </div>
            </div>
          </template>

          <!-- validateSql / verifySql 专用视图 -->
          <template v-else-if="isValidateSqlTool">
            <div class="flex flex-col gap-3">
              <div
                class="flex items-center gap-1.5 rounded-lg border px-3 py-2 text-xs font-medium"
                :class="validateParsed.passed ? 'border-emerald-200 bg-emerald-50 text-emerald-700' : 'border-red-200 bg-red-50 text-red-700'"
              >
                <span>{{ validateParsed.passed ? '✅ SQL 安全校验通过' : '❌ SQL 安全校验未通过' }}</span>
              </div>
              <SqlCodeBlock
                v-if="validateParsed.safeSql || validateParsed.inputSql"
                :sql="validateParsed.safeSql || validateParsed.inputSql"
                :compare-sql="validateParsed.safeSql ? validateParsed.inputSql : ''"
                :rewritten="validateParsed.sqlRewritten"
                :title="validateParsed.safeSql ? '安全 SQL（已校验通过）' : '待校验 SQL'"
                :is-error="!validateParsed.passed"
              />
              <JsonViewer
                :raw="validateParsed.rawUnwrapped"
                title="执行结果原文"
                :is-error="!validateParsed.passed"
                empty-text="（无返回记录）"
              />
            </div>
          </template>

          <!-- 其他普通工具（自动解包 JSON / Markdown） -->
          <template v-else>
            <JsonViewer
              v-if="genericNormalized.jsonValue"
              :raw="stepResultText"
              :title="node.status === 'error' ? '❌ 报错返回（JSON）' : '✅ 执行返回（JSON）'"
              :is-error="node.status === 'error'"
              empty-text="（无返回记录）"
              max-height="460px"
            />
            <div
              v-else
              class="overflow-hidden rounded-lg border bg-white"
              :class="node.status === 'error' ? 'border-red-200' : 'border-gray-200'"
            >
              <div
                class="flex flex-wrap items-center justify-between gap-2 border-b px-3 py-1.5"
                :class="node.status === 'error' ? 'border-red-100 bg-red-50/70' : 'border-gray-100 bg-gray-50'"
              >
                <div class="flex items-center gap-1.5">
                  <span class="text-xs font-semibold" :class="node.status === 'error' ? 'text-red-700' : 'text-gray-700'">
                    {{ node.status === 'error' ? '❌ 报错原文' : '✅ 执行返回' }}
                  </span>
                  <span v-if="genericNormalized.layers > 0" class="rounded bg-amber-50 px-1.5 py-px text-[10.5px] text-amber-600">
                    已解包 {{ genericNormalized.layers }} 层编码
                  </span>
                </div>
                <div class="flex items-center gap-1.5">
                  <div v-if="genericNormalized.text" class="inline-flex rounded border border-gray-200 bg-white p-0.5 text-[11px]">
                    <button
                      type="button"
                      class="rounded px-1.5 py-px"
                      :class="textMode === 'pretty' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
                      @click="textMode = 'pretty'"
                    >
                      美化
                    </button>
                    <button
                      type="button"
                      class="rounded px-1.5 py-px"
                      :class="textMode === 'raw' ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:text-gray-800'"
                      @click="textMode = 'raw'"
                    >
                      原文
                    </button>
                  </div>
                  <button
                    type="button"
                    class="rounded border border-gray-200 bg-white px-1.5 py-0.5 text-[11px] font-medium text-blue-600 hover:border-blue-300 hover:bg-blue-50"
                    @click="copyText(textMode === 'raw' ? stepResultText : genericNormalized.text, '已复制返回内容')"
                  >
                    复制
                  </button>
                </div>
              </div>

              <div v-if="!genericNormalized.text" class="px-3 py-5 text-center text-xs text-gray-400">
                （无返回记录）
              </div>
              <div v-else-if="textMode === 'pretty' && looksLikeMarkdown(genericNormalized.text)" class="thin-scroll max-h-[460px] overflow-auto px-3.5 py-2.5">
                <div class="report-md report-md--compact" v-html="renderPrettyMarkdown(genericNormalized.text)"></div>
              </div>
              <pre
                v-else
                class="thin-scroll m-0 max-h-[460px] overflow-auto whitespace-pre-wrap break-words px-3 py-2.5 font-mono text-[11.5px] leading-relaxed"
                :class="node.status === 'error' ? 'bg-red-50/30 text-red-800' : 'bg-slate-50/50 text-gray-800'"
              >{{ textMode === 'raw' ? stepResultText : genericNormalized.text }}</pre>
            </div>
          </template>
        </template>

        <!-- ★ executeSql「SQL 明细」页签：状态摘要 + 执行的 SQL + SQL 查询结果 ★ -->
        <template v-else-if="activeTab === 'sql'">
          <div class="flex flex-col gap-3">
            <!-- 状态摘要条 -->
            <div
              v-if="sqlParsed.state !== SQL_PARSE_STATES.FALLBACK_RAW"
              class="flex flex-wrap items-center justify-between gap-2 rounded-lg border px-3 py-2 text-xs"
              :class="sqlBannerCls"
            >
              <div class="flex min-w-0 items-center gap-1.5 font-medium">
                <span>{{ sqlBannerIcon }}</span>
                <span class="truncate">{{ sqlParsed.statusText }}</span>
              </div>
              <div class="flex shrink-0 items-center gap-1.5">
                <span v-if="sqlParsed.unwrapLayers > 0" class="rounded bg-white/80 px-1.5 py-px text-[10.5px] text-gray-500">
                  已解包 {{ sqlParsed.unwrapLayers }} 层编码
                </span>
              </div>
            </div>

            <!-- 执行的 SQL -->
            <SqlCodeBlock
              v-if="displaySqlText"
              :sql="displaySqlText"
              :compare-sql="sqlParsed.inputSql"
              :rewritten="sqlParsed.sqlRewritten"
              :badge="sqlParsed.state === SQL_PARSE_STATES.BLOCKED ? '未实际执行' : ''"
              :is-error="sqlParsed.state === SQL_PARSE_STATES.BLOCKED || sqlParsed.state === SQL_PARSE_STATES.FAILED"
            />

            <!-- SQL 查询结果（表格或空结果态；拦截/失败态隐藏） -->
            <SqlResultTable
              v-if="sqlParsed.state === SQL_PARSE_STATES.SUCCESS_ROWS || sqlParsed.state === SQL_PARSE_STATES.SUCCESS_EMPTY"
              :columns="sqlParsed.columns"
              :rows="sqlParsed.rows"
              :total-rows="sqlParsed.totalRows"
              :empty="sqlParsed.state === SQL_PARSE_STATES.SUCCESS_EMPTY"
            />
          </div>
        </template>

        <template v-else-if="activeTab === 'child_apis'">
          <div class="mb-2 text-xs text-gray-500">
            本工具共发起 <b>{{ apis.length }}</b> 次外部 HTTP 请求，点击任意一条查看完整 Request/Response 报文：
          </div>
          <div class="flex flex-col gap-2">
            <div
              v-for="a in apis"
              :key="a.id"
              class="cursor-pointer rounded-xl border px-3 py-2.5"
              :class="a.status === 'error' ? 'border-red-200 bg-red-50/60' : 'border-cyan-100 bg-cyan-50/40'"
              @click="$emit('jump', a.id)"
            >
              <div class="flex items-center gap-1.5">
                <MethodBadge :method="a.method" />
                <span class="min-w-0 flex-1 truncate font-mono text-[12px] font-semibold text-gray-900">{{ a.shortPath }}</span>
                <span class="rounded border px-1 py-px font-mono text-[11px]" :class="Number(a.httpStatus) >= 400 ? 'border-red-200 bg-red-50 text-red-600' : 'border-emerald-100 bg-emerald-50 text-emerald-600'">{{ a.httpStatus }}</span>
                <span class="font-mono text-[11.5px] text-gray-600">{{ legacy ? '—' : fmtDuration(a.durationMs) }}</span>
              </div>
              <div class="mt-1 text-[11.5px] text-gray-500">{{ a.summary || a.url }}</div>
              <div class="mt-1 font-mono text-[10.5px] text-gray-400">🕒 {{ safeTs(a.startAt).full }} → {{ safeTs(a.endAt).full }} · 点击查看报文 ▸</div>
            </div>
          </div>
        </template>

        <template v-else-if="activeTab === 'params'">
          <JsonViewer
            :raw="rawArgsText"
            :title="node.type === 'llm' ? '模型发起的调用决策' : node.type === 'user' ? '用户提问原文' : '工具调用入参'"
            empty-text="（无参数）"
            max-height="460px"
          />
        </template>

        <template v-else-if="activeTab === 'think'">
          <div class="mb-1 flex items-center justify-between text-[11.5px] font-semibold text-gray-500">
            <span>深度思考过程（Reasoning）</span>
            <span v-if="node.thinkDurationMs != null" class="font-normal text-gray-400">思考耗时 {{ fmtDuration(node.thinkDurationMs) }}</span>
          </div>
          <pre v-if="thinkText" class="code-box think-box">{{ thinkText }}</pre>
          <div v-else class="rounded-lg border border-dashed border-gray-200 bg-gray-50 px-6 py-6 text-center text-xs text-gray-400">本轮未开启深度思考或无思考内容。</div>
        </template>

        <template v-else-if="activeTab === 'context'">
          <div v-if="!contextLoaded" class="rounded-xl border border-dashed border-gray-200 bg-gray-50 px-5 py-5 text-center">
            <div class="mb-2 text-xs text-gray-600">本轮完整输入上下文{{ contextSizeHint }}（按需懒加载，避免大报文拖慢页面）</div>
            <el-button size="small" type="primary" :loading="contextLoading" @click="loadContext">加载完整上下文明细</el-button>
          </div>
          <template v-else>
            <div class="mb-1 flex items-center justify-between text-[11.5px] font-semibold text-gray-500">
              <span>本轮完整输入上下文</span>
              <button type="button" class="rounded-md bg-transparent px-1.5 py-0.5 text-xs font-medium text-blue-600 hover:bg-blue-50" @click="copyText(contextText, '已复制完整上下文')">复制</button>
            </div>
            <pre class="code-box">{{ contextText }}</pre>
          </template>
        </template>
      </template>
    </div>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import MethodBadge from './TraceMethodBadge.vue'
import JsonViewer from '@/components/JsonViewer.vue'
import SqlCodeBlock from '@/components/SqlCodeBlock.vue'
import SqlResultTable from '@/components/SqlResultTable.vue'
import '@/assets/report-markdown.css'
import { renderReportMarkdown } from '@/utils/reportMarkdown'
import { normalizeJsonText } from '@/utils/jsonText'
import { SQL_PARSE_STATES, parseExecuteSqlTrace, parseValidateSqlTrace } from '@/utils/sqlTraceParser'
import {
  agentFullName,
  asObject,
  buildCurl,
  fmtDuration,
  splitTimestamp,
  toolLabel
} from '@/utils/toolSemantics'
import { fetchTraceRoundDetail } from '@/api/trace'

const props = defineProps({
  /** 当前选中节点（llm/answer/tool/hitl/api/subagent 汇总/user 起点均可） */
  node: { type: Object, required: true },
  /** 节点呈现形态：api | sub | step */
  entryKind: { type: String, required: true },
  /** 历史数据降级（hasSpanTiming=false）：工具/API 耗时显示「—」 */
  legacy: { type: Boolean, default: false }
})

defineEmits(['enter-sub', 'jump'])

const activeTab = ref('')
const contextLoading = ref(false)
const contextLoaded = ref(false)
const contextText = ref('')
let contextSeq = 0

// 右侧正文局部呈现态（切节点时自动复位）
const sqlRawExpanded = ref(true) // 默认展开
const sqlRawMode = ref('unwrapped')
const textMode = ref('pretty')

const safeTs = (ts) => splitTimestamp(ts)
const isErrStatus = computed(() => Number(props.node?.httpStatus) >= 400 || props.node?.status === 'error')

const apis = computed(() => (Array.isArray(props.node?.apis) ? props.node.apis : []))
const apiErrCount = computed(() => apis.value.filter((a) => a.status === 'error').length || Number(props.node?.apiErrorCount) || 0)

const deltaMessages = computed(() => (Array.isArray(props.node?.deltaMessages) ? props.node.deltaMessages : []))

const flatSubSteps = computed(() => {
  const sub = props.node
  if (Array.isArray(sub?.steps)) return sub.steps
  const out = []
  for (const r of sub?.rounds || []) {
    for (const st of r.steps || []) out.push(st)
  }
  return out
})

const subErrorCount = computed(() => {
  const sub = props.node
  if (Number.isFinite(Number(sub?.errorCount))) return Number(sub.errorCount)
  let n = 0
  for (const st of flatSubSteps.value) {
    if (st.status === 'error') n++
    n += (st.apis || []).filter((a) => a.status === 'error').length
  }
  return n
})

const stepIsErr = (st) => st.status === 'error' || (st.apis || []).some((a) => a.status === 'error') || Number(st.apiErrorCount) > 0

const subRawResult = computed(() => props.node?.rawResult ?? props.node?.result ?? '')
const subRawArgs = computed(() => props.node?.rawArgs ?? props.node?.task ?? '')
const rawArgsText = computed(() => props.node?.rawArgs ?? (props.node?.type === 'user' ? props.node?.question : '') ?? '')

/** llm/answer 输出字段按后端 VO（llmOutput/llmThink），兼容旧命名 */
const stepResultText = computed(() => {
  const n = props.node
  if (n?.type === 'answer' || n?.type === 'llm') {
    const text = n.llmOutput ?? n.answerMd ?? n.outputData ?? n.rawResult ?? ''
    return text
  }
  if (n?.rawResult != null) return String(n.rawResult)
  if (n?.outputData != null) return String(n.outputData)
  return ''
})

/** 工具类型判定 */
const lowerToolName = computed(() => (props.node?.toolName || '').toLowerCase())
const isExecuteSqlTool = computed(() => props.entryKind === 'step' && lowerToolName.value === 'executesql')
const isValidateSqlTool = computed(
  () => props.entryKind === 'step' && (lowerToolName.value === 'validatesql' || lowerToolName.value === 'verifysql')
)

const sqlParsed = computed(() => {
  if (!isExecuteSqlTool.value) {
    return { state: SQL_PARSE_STATES.FALLBACK_RAW, columns: [], rows: [] }
  }
  return parseExecuteSqlTrace(props.node?.rawArgs, stepResultText.value)
})

const validateParsed = computed(() => {
  if (!isValidateSqlTool.value) return {}
  return parseValidateSqlTrace(props.node?.rawArgs, stepResultText.value)
})

const displaySqlText = computed(() => sqlParsed.value.executedSql || sqlParsed.value.inputSql || '')
const isSqlRawError = computed(
  () => sqlParsed.value.state === SQL_PARSE_STATES.BLOCKED || sqlParsed.value.state === SQL_PARSE_STATES.FAILED || props.node?.status === 'error'
)

const sqlBannerCls = computed(() => {
  if (sqlParsed.value.state === SQL_PARSE_STATES.BLOCKED) return 'border-amber-200 bg-amber-50 text-amber-800'
  if (sqlParsed.value.state === SQL_PARSE_STATES.FAILED) return 'border-red-200 bg-red-50 text-red-700'
  return 'border-emerald-200 bg-emerald-50 text-emerald-700'
})

const sqlBannerIcon = computed(() => {
  if (sqlParsed.value.state === SQL_PARSE_STATES.BLOCKED) return '⚠'
  if (sqlParsed.value.state === SQL_PARSE_STATES.FAILED) return '❌'
  return '✅'
})

const genericNormalized = computed(() => normalizeJsonText(stepResultText.value))

function looksLikeMarkdown(text) {
  return /(^|\n)\s*(#{1,4}\s|[-*]\s|\|.+\||```|【[^】]+】)/m.test(text || '')
}

function renderPrettyMarkdown(text) {
  return renderReportMarkdown(text)
}

/** 错误判定：status=error 或 llm 节点 success=false */
const isErrStep = computed(() => props.node?.status === 'error' || props.node?.success === false)
const thinkText = computed(() => props.node?.llmThink ?? props.node?.think ?? '')

const hasQuery = computed(() => {
  const q = asObject(props.node?.queryParams)
  return q && Object.keys(q).length > 0
})

const contextSizeHint = computed(() => {
  const chars = Number(props.node?.inputChars)
  return Number.isFinite(chars) && chars > 0 ? `约 ${(chars / 1024).toFixed(1)} KB` : ''
})

const typeLabel = computed(() => {
  switch (props.node?.type) {
    case 'user':
      return '提问起点'
    case 'llm':
      return '模型决策'
    case 'answer':
      return '最终回答'
    case 'tool':
      return '工具调用'
    case 'hitl':
      return '人工交互'
    default:
      return '步骤'
  }
})

/** 自适应 Tabs（对齐原型 v6：API 三页签 / 子智能体三页签 / 常规自适应） */
const tabs = computed(() => {
  const n = props.node
  if (props.entryKind === 'api') {
    return [
      { k: 'api_pair', lbl: '请求与响应概览' },
      { k: 'api_req', lbl: 'Request 完整请求' },
      { k: 'api_resp', lbl: 'Response 完整响应' }
    ]
  }
  if (props.entryKind === 'sub') {
    return [
      { k: 'sub_steps', lbl: `内部步骤清单 (${flatSubSteps.value.length})` },
      { k: 'result', lbl: '返回给主路由的结果' },
      { k: 'params', lbl: '委派任务入参' }
    ]
  }
  const list = [{ k: 'result', lbl: n?.type === 'answer' ? '最终回答正文' : n?.type === 'user' ? '提问原文' : '执行结果' }]
  // executeSql：SQL 与查询结果独立成页签（无可展示 SQL 时不出现）
  if (isExecuteSqlTool.value && displaySqlText.value) list.push({ k: 'sql', lbl: 'SQL 明细' })
  if (apis.value.length) list.push({ k: 'child_apis', lbl: `🌐 关联外部 API (${apis.value.length})` })
  if (n?.type !== 'answer' && n?.type !== 'user') {
    list.push({ k: 'params', lbl: n?.type === 'llm' ? '模型决策' : '调用参数' })
  }
  if (n?.type === 'llm' || n?.type === 'answer') list.push({ k: 'think', lbl: '模型思考' })
  if (n?.traceId) list.push({ k: 'context', lbl: `完整上下文${contextSizeHint.value ? ` (${contextSizeHint.value})` : ''}` })
  return list
})

// 节点切换时重置选中 Tab、懒加载上下文与局部视图态（必须在 tabs 声明之后注册）
watch(
  () => props.node?.id,
  () => {
    activeTab.value = tabs.value[0]?.k || ''
    contextSeq++
    contextLoading.value = false
    contextLoaded.value = false
    contextText.value = ''
    textMode.value = 'pretty'
    sqlRawMode.value = 'unwrapped'
    sqlRawExpanded.value = true
  },
  { immediate: true }
)

async function loadContext() {
  if (!props.node?.traceId) return
  const seq = ++contextSeq
  contextLoading.value = true
  try {
    const vo = await fetchTraceRoundDetail(props.node.traceId)
    if (seq !== contextSeq) return
    const parts = []
    if (vo?.inputData) parts.push(`【INPUT】\n${vo.inputData}`)
    if (vo?.outputData) parts.push(`【OUTPUT】\n${vo.outputData}`)
    if (vo?.think) parts.push(`【THINK】\n${vo.think}`)
    contextText.value = parts.join('\n\n') || '（无上下文记录）'
    contextLoaded.value = true
  } finally {
    if (seq === contextSeq) {
      contextLoading.value = false
    }
  }
}

async function copyText(text, successMsg) {
  try {
    await navigator.clipboard.writeText(String(text ?? ''))
    ElMessage.success(successMsg)
  } catch {
    ElMessage.error('复制失败，请手动选择文本复制')
  }
}

function copyCurl() {
  copyText(buildCurl(props.node), '已复制脱敏后的 cURL 命令')
}
</script>

<style scoped>
.code-box {
  margin: 0;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid #e5e7eb;
  background: #f3f4f6;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 11.5px;
  line-height: 1.55;
  color: #1f2937;
  white-space: pre-wrap;
  word-break: break-word;
}
.code-box.err-box {
  background: #fef2f2;
  border-color: #fecaca;
  color: #991b1b;
}
.code-box.answer-box {
  background: #fff;
  border-color: #d1fae5;
  font-family: inherit;
  font-size: 12.5px;
}
.code-box.think-box {
  background: #f8fafc;
  font-family: inherit;
  font-size: 12px;
}
.kv-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 11.5px;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  overflow: hidden;
}
.kv-table td {
  padding: 6px 10px;
  border-bottom: 1px solid #f3f4f6;
  vertical-align: top;
}
.kv-table tr:last-child td {
  border-bottom: none;
}
.kv-k {
  width: 155px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  color: #6b7280;
  background: #f9fafb;
  word-break: break-all;
}
.kv-v {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  color: #1f2937;
  word-break: break-all;
}
</style>
