/**
 * 工具语义辅助（从 ChatView.vue 抽取复用）：中文短名映射、图标/分类、
 * 以及链路追踪页共用的展示格式化（耗时 / Tokens / 时间戳拆分 / cURL 构建）。
 */

/** 业务工具的中文短名（未收录的回退原始名） */
export const TOOL_LABELS = {
  call_data_analysis: '数据分析专员',
  call_declarant_fill: '资料填报专员',
  call_reviewer_workflow: '审核审批专员',
  call_declarant_resubmit: '驳回重提专员',
  listmydrafts: '查我的草稿',
  listphasetree: '查阶段树',
  listfillnodes: '查填报节点',
  listmyprojects: '查我的项目',
  fillfileentry: '填报条目',
  stagedraft: '暂存草稿',
  submitledgerforreview: '发起提审',
  resubmitledger: '重新提审',
  partialapproveledger: '部分通过',
  listreviewoptions: '查审核人',
  listcoauditoptions: '查会签人',
  cancelconfirm: '取消确认',
  ask_user_question: '需求澄清提问',
  confirm_plan: '执行计划确认',
  open_fill_locator: '打开填报定位卡',
  open_fill_form: '打开填报向导卡',
  prefill_fill_form: 'AI预填表单',
  getreviewdetail: '查审核详情',
  gettaskdetail: '查任务详情',
  listmytasks: '查我的待办',
  listreviewtasks: '查待审任务',
  approvetask: '审核通过',
  rejecttask: '审核驳回',
  mypermissions: '查我的权限',
  executesql: '执行查询',
  listtables: '查表清单',
  describetables: '查表结构',
  validatesql: '校验 SQL',
  verifysql: '验证 SQL',
  calculate: '计算',
  currenttime: '取当前时间',
  tracefirstappear: '溯源首现',
  traceoverview: '溯源总览',
  traceround: '溯源单轮',
  tool_search: '搜索工具',
  context_reload: '取回上下文',
  tavily_search: '联网搜索',
  skill: '加载技能'
}

/** 工具中文名（小写归一后查表） */
export function toolLabel(name) {
  const key = (name || '').toLowerCase()
  return TOOL_LABELS[key] || name || 'unknown'
}

/**
 * 工具分类（详情页图标与徽标配色用）：
 * llm / sql / dbmeta / api / hitl / subagent / search / context / other
 */
export function toolCategory(toolName, type) {
  if (type === 'hitl') return 'hitl'
  if (type === 'subagent') return 'subagent'
  const n = (toolName || '').toLowerCase()
  if (n.startsWith('call_')) return 'subagent'
  if (n === 'executesql') return 'sql'
  if (n === 'listtables' || n === 'describetables') return 'dbmeta'
  if (n === 'validatesql' || n === 'verifysql') return 'sql'
  if (['listmydrafts', 'listphasetree', 'listfillnodes', 'listmyprojects', 'fillfileentry',
    'stagedraft', 'submitledgerforreview', 'resubmitledger', 'partialapproveledger',
    'listreviewoptions', 'listcoauditoptions', 'getreviewdetail', 'gettaskdetail',
    'listmytasks', 'listreviewtasks', 'approvetask', 'rejecttask', 'mypermissions',
    'prefill_fill_form', 'open_fill_locator', 'open_fill_form'].includes(n)) return 'api'
  if (['tavily_search', 'tool_search'].includes(n)) return 'search'
  if (['context_reload', 'skill', 'tracefirstappear', 'traceoverview', 'traceround'].includes(n)) return 'context'
  return 'other'
}

/** 节点类型图标（emoji 字符 + Tailwind 配色类，对齐原型 v6） */
export function nodeIcon(type, toolName) {
  switch (type) {
    case 'user':
      return { ch: '❓', cls: 'bg-blue-100 text-blue-700' }
    case 'llm':
      return { ch: '🧠', cls: 'bg-indigo-100 text-indigo-700' }
    case 'answer':
      return { ch: '💬', cls: 'bg-emerald-100 text-emerald-600' }
    case 'hitl':
      return { ch: '⏸', cls: 'bg-amber-100 text-amber-600' }
    case 'subagent':
      return { ch: '🤖', cls: 'bg-blue-100 text-blue-700' }
    case 'api':
      return { ch: '🌐', cls: 'bg-cyan-100 text-cyan-600' }
    default: {
      const cat = toolCategory(toolName, type)
      if (cat === 'sql') return { ch: '🗄', cls: 'bg-violet-100 text-violet-600' }
      if (cat === 'dbmeta') return { ch: '📋', cls: 'bg-violet-100 text-violet-600' }
      if (cat === 'api') return { ch: '🔌', cls: 'bg-violet-100 text-violet-600' }
      if (cat === 'search') return { ch: '🔍', cls: 'bg-violet-100 text-violet-600' }
      if (cat === 'context') return { ch: '📦', cls: 'bg-violet-100 text-violet-600' }
      return { ch: '🔧', cls: 'bg-violet-100 text-violet-600' }
    }
  }
}

/** 耗时格式化：ms / s / m 自动换算；null 显示占位符 */
export function fmtDuration(ms, placeholder = '—') {
  if (ms == null) return placeholder
  const n = Number(ms)
  if (!Number.isFinite(n)) return placeholder
  if (n < 1000) return Math.round(n) + 'ms'
  // 先取整总秒再拆分分秒，避免 Math.round(s%60) 溢出成 "39m60s"
  const totalSec = Math.round(n / 1000)
  const m = Math.floor(totalSec / 60)
  const s = totalSec % 60
  if (m === 0) {
    const sec = n / 1000
    return sec.toFixed(2).replace(/\.00$/, '') + 's'
  }
  return `${m}m${s}s`
}

/** Tokens 格式化：k / M */
export function fmtTokens(n) {
  if (n == null) return '—'
  if (n >= 1000000) return (n / 1000000).toFixed(1).replace(/\.0$/, '') + 'M'
  if (n >= 1000) return (n / 1000).toFixed(1).replace(/\.0$/, '') + 'k'
  return String(n)
}

/** 相对起点偏移：+3.06s / +120ms（瀑布刻度头用） */
export function fmtOffset(ms) {
  if (ms == null) return '-'
  if (ms < 1000) return `+${Math.round(ms)}ms`
  return `+${(ms / 1000).toFixed(2)}s`
}

/**
 * 时间戳拆分（后端统一 `YYYY-MM-DD HH:mm:ss.SSS`）：拆成日期与时刻两行展示。
 * 非 null 入参原样拆；null 返回占位。
 */
export function splitTimestamp(ts) {
  if (!ts) return { date: '—', time: '—', full: '—' }
  const idx = ts.indexOf(' ')
  if (idx < 0) return { date: ts, time: '', full: ts }
  return { date: ts.slice(0, idx), time: ts.slice(idx + 1), full: ts }
}

/** 会话/节点状态 → 中文与语义色（完成绿/进行中黄/失败红/已中断灰） */
export function statusTag(status) {
  switch (status) {
    case 'completed':
      return { label: '完成', cls: 'bg-emerald-50 text-emerald-600 border border-emerald-100' }
    case 'running':
      return { label: '进行中', cls: 'bg-amber-50 text-amber-600 border border-amber-100' }
    case 'error':
      return { label: '失败', cls: 'bg-red-50 text-red-600 border border-red-200' }
    case 'interrupted':
      return { label: '已中断', cls: 'bg-gray-100 text-gray-500 border border-gray-200' }
    default:
      return { label: status || '—', cls: 'bg-gray-100 text-gray-500 border border-gray-200' }
  }
}

/** 参与子智能体 agentCode → 中文短名与胶囊配色（语义色，对齐原型） */
export const AGENT_META = {
  'data-analysis': { label: '数据分析', cls: 'bg-blue-50 text-blue-700 border border-blue-100' },
  'declarant-fill': { label: '资料填报', cls: 'bg-emerald-50 text-emerald-600 border border-emerald-100' },
  'reviewer-workflow': { label: '审核审批', cls: 'bg-violet-50 text-violet-600 border border-violet-100' },
  'declarant-workflow': { label: '驳回重提', cls: 'bg-amber-50 text-amber-600 border border-amber-100' },
  router: { label: '仅主路由', cls: 'bg-gray-100 text-gray-500 border border-gray-200' }
}

export function agentMeta(code) {
  return AGENT_META[code] || { label: code, cls: 'bg-gray-100 text-gray-500 border border-gray-200' }
}

/** 子智能体 code → 全名（详情页汇总卡标题） */
export function agentFullName(code) {
  const map = {
    'data-analysis': '数据分析专员',
    'declarant-fill': '资料填报专员',
    'reviewer-workflow': '审核审批专员',
    'declarant-workflow': '驳回重提专员'
  }
  return map[code] || code || '子智能体'
}

/**
 * 由（已脱敏的）请求信息构建 cURL 命令。
 * reqHeaders 支持 Object 或 JSON 字符串；queryParams 同理。
 */
export function buildCurl(api) {
  const headers = asObject(api?.reqHeaders)
  const query = asObject(api?.queryParams)
  let url = api?.url || ''
  if (query && Object.keys(query).length && !url.includes('?')) {
    const qs = Object.entries(query)
      .filter(([, v]) => v != null)
      .map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(v)}`)
      .join('&')
    if (qs) url += (url.includes('?') ? '&' : '?') + qs
  }
  const hdrs = Object.entries(headers || {})
    .map(([k, v]) => `-H "${k}: ${v}"`)
    .join(' ')
  const body = api?.reqBody ? ` -d '${String(api.reqBody).replace(/\n\s*/g, '')}'` : ''
  return `curl -X ${api?.method || 'GET'} "${url}"${hdrs ? ' ' + hdrs : ''}${body}`
}

/** 宽松解析：Object 原样返回；JSON 字符串尝试 parse；失败返回 null */
export function asObject(value) {
  if (value == null) return null
  if (typeof value === 'object') return value
  if (typeof value === 'string' && value.trim()) {
    try {
      return JSON.parse(value)
    } catch {
      return null
    }
  }
  return null
}
