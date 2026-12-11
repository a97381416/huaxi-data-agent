<template>
  <div class="flex h-full flex-col gap-3 overflow-hidden p-4">
    <!-- 页头：标题 + 刷新 -->
    <div class="flex shrink-0 items-center justify-between gap-3">
      <div class="min-w-0">
        <h1 class="m-0 text-[17px] font-semibold text-gray-900">
          {{ userStore.isAdmin ? '链路追踪（按会话）' : '我的链路追踪' }}
        </h1>
        <p class="m-0 mt-0.5 text-xs text-gray-400">
          一行 = 一个完整对话会话；点击行首 ▸ 可展开该会话内的每次提问（Q1/Q2…），直达对应提问的每轮执行链路{{
            userStore.isAdmin ? '' : '（仅展示您本人会话）'
          }}
        </p>
      </div>
      <el-button :icon="Refresh" size="small" @click="load(true)">刷新</el-button>
    </div>

    <!-- 筛选条 -->
    <div class="flex shrink-0 flex-wrap items-center gap-x-3.5 gap-y-2.5 rounded-xl border border-gray-100 bg-white px-3.5 py-3 shadow-sm">
      <label class="flex items-center gap-1.5 text-xs text-gray-500">
        关键词
        <el-input
          v-model="filters.q"
          clearable
          placeholder="搜提问内容 / 会话ID / 用户 / API路径…"
          style="width: 240px"
          @keyup.enter="load(true)"
          @clear="load(true)"
        />
      </label>
      <label class="flex items-center gap-1.5 text-xs text-gray-500">
        子智能体
        <el-select v-model="filters.agentCode" clearable placeholder="全部智能体" style="width: 160px" @change="load(true)">
          <el-option label="🤖 数据分析专员" value="data-analysis" />
          <el-option label="🤖 资料填报专员" value="declarant-fill" />
          <el-option label="🤖 审核审批专员" value="reviewer-workflow" />
          <el-option label="🤖 驳回重提专员" value="declarant-workflow" />
          <el-option label="仅主路由（无子Agent）" value="_none" />
        </el-select>
      </label>
      <el-checkbox v-model="filters.hasApi" @change="load(true)">含外部 API 调用</el-checkbox>
      <el-checkbox v-model="filters.hasError" @change="load(true)">含报错/重试</el-checkbox>
      <el-checkbox v-model="filters.hasHitl" @change="load(true)">含人工交互</el-checkbox>
      <el-button size="small" @click="resetFilters">重置</el-button>
    </div>

    <!-- 会话表 -->
    <div v-loading="loading" class="thin-scroll min-h-0 flex-1 overflow-auto rounded-xl border border-gray-100 bg-white shadow-sm">
      <el-empty v-if="!loading && rows.length === 0" description="暂无符合条件的执行链路" :image-size="70" class="py-16" />
      <table v-else class="w-full border-collapse text-[12.5px]">
        <thead>
          <tr class="sticky top-0 z-10 bg-gray-50 text-left text-xs font-semibold text-gray-500">
            <th class="w-9 border-b border-gray-200 px-3 py-2.5"></th>
            <th class="w-[202px] border-b border-gray-200 px-3 py-2.5">会话时间（起止）</th>
            <th v-if="userStore.isAdmin" class="w-[108px] border-b border-gray-200 px-3 py-2.5">提问人</th>
            <th class="min-w-[250px] border-b border-gray-200 px-3 py-2.5">会话主题 / 提问次数</th>
            <th class="w-[225px] border-b border-gray-200 px-3 py-2.5">参与子智能体</th>
            <th class="w-[165px] border-b border-gray-200 px-3 py-2.5">执行构成（工具 / API / 异常）</th>
            <th class="w-[70px] border-b border-gray-200 px-3 py-2.5">状态</th>
            <th class="w-[126px] border-b border-gray-200 px-3 py-2.5">累计耗时与分布</th>
            <th class="w-[72px] border-b border-gray-200 px-3 py-2.5">Tokens</th>
            <th class="w-[105px] border-b border-gray-200 px-3 py-2.5">操作</th>
          </tr>
        </thead>
        <tbody>
          <template v-for="row in rows" :key="row.conversationId">
            <!-- 会话主行：点击整行展开/收起子问题；不放「查看链路」按钮 -->
            <tr
              class="cursor-pointer hover:bg-slate-50"
              :class="row.status === 'error' ? 'bg-red-50/40' : ''"
              @click="toggleExpand(row.conversationId)"
            >
              <td class="border-b border-gray-100 px-3 py-2.5 align-middle">
                <span class="inline-flex h-[22px] w-[22px] items-center justify-center rounded-md font-mono text-xs text-gray-500">
                  {{ expanded.has(row.conversationId) ? '▾' : '▸' }}
                </span>
              </td>
              <td class="border-b border-gray-100 px-3 py-2.5 align-middle font-mono">
                <div class="text-[11px] text-gray-800">{{ safeTs(row.startAt).full }}</div>
                <div class="mt-0.5 text-[10.5px] text-gray-400">→ {{ safeTs(row.endAt).full }}</div>
              </td>
              <td v-if="userStore.isAdmin" class="border-b border-gray-100 px-3 py-2.5 align-middle text-gray-600">
                {{ row.userName || row.userId || '—' }}
              </td>
              <td class="border-b border-gray-100 px-3 py-2.5 align-middle">
                <div class="flex items-center gap-1.5">
                  <span class="shrink-0 rounded-full border border-blue-100 bg-blue-50 px-1.5 py-px text-[11px] font-medium text-blue-700">共 {{ row.questionCount }} 问</span>
                  <span class="line-clamp-1 font-semibold leading-snug text-gray-900" :title="row.title">{{ row.title || '(无标题会话)' }}</span>
                </div>
                <div class="mt-0.5 font-mono text-[10.5px] text-gray-400">{{ row.conversationId }}</div>
                <div v-if="row.firstError" class="mt-0.5 line-clamp-1 text-[11.5px] text-red-600" :title="row.firstError">❌ {{ row.firstError }}</div>
              </td>
              <td class="border-b border-gray-100 px-3 py-2.5 align-middle">
                <div class="flex flex-wrap gap-1">
                  <span v-if="!row.subAgents?.length" class="rounded-full border border-gray-200 bg-gray-100 px-1.5 py-px text-[11px] text-gray-500">仅主路由</span>
                  <span
                    v-for="a in row.subAgents || []"
                    :key="a.agentCode"
                    class="rounded-full px-1.5 py-px text-[11px]"
                    :class="agentMeta(a.agentCode).cls"
                    :title="`内部 ${a.stepCount} 步${a.errorCount ? ` · ${a.errorCount} 处报错` : ''}${a.apiCount ? ` · ${a.apiCount} API` : ''}${a.hitlCount ? ' · 含人工交互' : ''}`"
                  >
                    🤖 {{ agentMeta(a.agentCode).label }} · {{ a.stepCount }}步{{ a.errorCount ? ' ↻' : '' }}
                  </span>
                </div>
              </td>
              <td class="border-b border-gray-100 px-3 py-2.5 align-middle">
                <div class="flex flex-wrap gap-1">
                  <span class="rounded-full border border-gray-200 bg-slate-100 px-1.5 py-px text-[11px] text-slate-600">🔧 {{ row.toolCount }} 工具</span>
                  <span v-if="row.apiCount" class="rounded-full border border-cyan-100 bg-cyan-50 px-1.5 py-px text-[11px] text-cyan-600">🌐 {{ row.apiCount }} API</span>
                  <span v-if="row.errorCount" class="rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">❌ {{ row.errorCount }} 异常</span>
                  <span v-if="row.hitlCount" class="rounded-full border border-amber-100 bg-amber-50 px-1.5 py-px text-[11px] text-amber-600">⏸ HITL</span>
                </div>
              </td>
              <td class="border-b border-gray-100 px-3 py-2.5 align-middle">
                <span class="rounded-full px-1.5 py-px text-[11px]" :class="statusTag(row.status).cls">{{ statusTag(row.status).label }}</span>
              </td>
              <td class="border-b border-gray-100 px-3 py-2.5 align-middle">
                <div class="font-mono font-semibold text-gray-800">{{ fmtDuration(row.durationMs) }}</div>
                <div class="mt-1 flex h-[5px] w-[105px] overflow-hidden rounded-full bg-gray-100">
                  <div class="bg-blue-500" :style="{ width: pct(row.timingBars?.llmPct) + '%' }"></div>
                  <div class="bg-violet-500" :style="{ width: pct(row.timingBars?.toolPct) + '%' }"></div>
                  <div class="bg-cyan-500" :style="{ width: pct(row.timingBars?.apiPct) + '%' }"></div>
                  <div class="bg-amber-500" :style="{ width: pct(row.timingBars?.hitlPct) + '%' }"></div>
                </div>
              </td>
              <td class="border-b border-gray-100 px-3 py-2.5 align-middle font-mono text-gray-600">
                {{ fmtTokens((row.promptTokens || 0) + (row.completionTokens || 0)) }}
              </td>
              <td class="border-b border-gray-100 px-3 py-2.5 align-middle text-[11.5px] text-gray-400">
                {{ expanded.has(row.conversationId) ? '收起 ▴' : '展开提问 ▾' }}
              </td>
            </tr>

            <!-- 展开的子问题行：严格拉满全部列，最右端「查看链路 →」 -->
            <template v-if="expanded.has(row.conversationId)">
              <tr
                v-for="s in row.sessions || []"
                :key="s.sessionId"
                class="sub-q-row cursor-pointer bg-slate-50 hover:bg-blue-50"
                @click="openDetail(row.conversationId, s.sessionId)"
              >
                <td class="border-b border-gray-100 px-3 py-2"></td>
                <td class="border-b border-gray-100 px-3 py-2 align-middle font-mono text-[10.5px] text-gray-500">
                  <div>{{ safeTs(s.startAt).full }}</div>
                  <div class="text-gray-400">→ {{ safeTs(s.endAt).full }}</div>
                </td>
                <td v-if="userStore.isAdmin" class="border-b border-gray-100 px-3 py-2"></td>
                <td :colspan="middleColSpan" class="border-b border-gray-100 px-3 py-2 align-middle">
                  <div class="flex flex-wrap items-center gap-2">
                    <span class="shrink-0 rounded bg-blue-100 px-1.5 py-px text-[10.5px] font-bold text-blue-700">Q{{ s.seq }}</span>
                    <span class="min-w-0 flex-1 truncate font-medium text-gray-800" :title="s.question">{{ s.question }}</span>
                    <span class="shrink-0 rounded-full border border-gray-200 bg-slate-100 px-1.5 py-px text-[11px] text-slate-600">主 {{ s.rounds }} 轮{{ s.subRounds ? ` + 子 ${s.subRounds} 轮` : '' }}</span>
                    <span v-if="s.apiCount" class="shrink-0 rounded-full border border-cyan-100 bg-cyan-50 px-1.5 py-px text-[11px] text-cyan-600">🌐 {{ s.apiCount }} API</span>
                    <span v-if="s.errorCount" class="shrink-0 rounded-full border border-red-200 bg-red-50 px-1.5 py-px text-[11px] text-red-600">❌ {{ s.errorCount }} 报错</span>
                    <span class="shrink-0 font-mono text-gray-600">{{ fmtDuration(s.durationMs) }}</span>
                    <span class="shrink-0 font-mono text-[10.5px] text-gray-400">{{ fmtTokens((s.promptTokens || 0) + (s.completionTokens || 0)) }}</span>
                  </div>
                </td>
                <td class="border-b border-gray-100 px-3 py-2 text-right align-middle">
                  <el-button
                    size="small"
                    type="primary"
                    plain
                    @click.stop="openDetail(row.conversationId, s.sessionId)"
                  >
                    查看链路 →
                  </el-button>
                </td>
              </tr>
            </template>
          </template>
        </tbody>
      </table>
    </div>

    <!-- 分页 -->
    <div class="flex shrink-0 items-center justify-end">
      <el-pagination
        v-model:current-page="page"
        :page-size="size"
        :total="total"
        background
        layout="prev, pager, next, jumper"
        @current-change="load(false)"
      />
    </div>
  </div>
</template>

<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Refresh } from '@element-plus/icons-vue'
import { fetchTraceConversations } from '@/api/trace'
import { useUserStore } from '@/stores/user'
import { agentMeta, fmtDuration, fmtTokens, splitTimestamp, statusTag } from '@/utils/toolSemantics'

const route = useRoute()
const router = useRouter()
const userStore = useUserStore()

const loading = ref(false)
const rows = ref([])
const total = ref(0)
const page = ref(1)
const size = 20
const expanded = ref(new Set())

const filters = reactive({
  q: String(route.query.q || ''),
  agentCode: String(route.query.agentCode || ''),
  hasApi: route.query.hasApi === '1',
  hasError: route.query.hasError === '1',
  hasHitl: route.query.hasHitl === '1'
})

/** 子问题行中间列的 colspan（与主表总列数严格对齐：展开列 + 时间列 [+ 提问人列] + 按钮列之外的余量） */
const middleColSpan = computed(() => (userStore.isAdmin ? 6 : 6))

function pct(v) {
  const n = Number(v)
  return Number.isFinite(n) && n > 0 ? n : 0
}

function safeTs(ts) {
  return splitTimestamp(ts)
}

function resetFilters() {
  filters.q = ''
  filters.agentCode = ''
  filters.hasApi = false
  filters.hasError = false
  filters.hasHitl = false
  page.value = 1
  load(false)
}

function toggleExpand(convId) {
  const next = new Set(expanded.value)
  if (next.has(convId)) next.delete(convId)
  else next.add(convId)
  expanded.value = next
}

function openDetail(conversationId, sessionId) {
  router.push({ path: `/traces/${conversationId}`, query: { sessionId } })
}

/** 筛选同步 URL query（勾选即查） */
function syncQuery() {
  const q = {}
  if (filters.q) q.q = filters.q
  if (filters.agentCode) q.agentCode = filters.agentCode
  if (filters.hasApi) q.hasApi = '1'
  if (filters.hasError) q.hasError = '1'
  if (filters.hasHitl) q.hasHitl = '1'
  router.replace({ query: q }).catch(() => {})
}

async function load(resetPage) {
  if (resetPage) page.value = 1
  loading.value = true
  syncQuery()
  try {
    const data = await fetchTraceConversations({
      q: filters.q || undefined,
      agentCode: filters.agentCode || undefined,
      hasApi: filters.hasApi || undefined,
      hasError: filters.hasError || undefined,
      hasHitl: filters.hasHitl || undefined,
      page: page.value - 1,
      size
    })
    rows.value = data?.items || []
    total.value = data?.total || 0
    // 默认展开第一个多问会话，引导发现子问题行
    if (page.value === 1 && expanded.value.size === 0) {
      const first = rows.value.find((r) => (r.sessions || []).length > 1)
      if (first) expanded.value = new Set([first.conversationId])
    }
  } finally {
    loading.value = false
  }
}

watch(
  () => route.query,
  (q) => {
    if (route.path !== '/traces') return
    filters.q = String(q.q || '')
    filters.agentCode = String(q.agentCode || '')
    filters.hasApi = q.hasApi === '1'
    filters.hasError = q.hasError === '1'
    filters.hasHitl = q.hasHitl === '1'
  }
)

onMounted(() => load(false))
</script>

<style scoped>
.sub-q-row td:first-child {
  padding: 8px 12px;
}
</style>
