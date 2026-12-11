import { defineStore } from 'pinia'
import { fetchPrecheckTodoList, fetchPrecheckDetail } from '@/api/review'

/**
 * 左聊右审分屏工作台（待办队列 ↔ 审核详情）会话级状态机。
 *
 * 数据来源三路汇合：
 * 1. ChatView 监听消息流 UI_BLOCK（REVIEW_TODO_LIST / REVIEW_DETAIL，version>=3）→ ingest*；
 * 2. 队列「↻ 刷新 / 筛选」→ refreshQueue() 直调 REST；
 * 3. 队列行「去审核 / 进入审核」→ openTask() 直调 REST 详情。
 *
 * 多任务生命周期：ACTIVE（当前右侧审核）→ PARKED（切走且有改动，草稿保留在 drafts）→
 * SUBMITTED（L3 终签成功）→ TASK_DRIFTED（409/终签漂移，锁定置灰）。
 * 无关对话/顺手查数绝不作废右侧状态：所有草稿按 taskId 隔离存续。
 */

const VALID_FILTERS = ['all', 'risk', 'resubmit', 'overdue', 'special', 'unprechecked']

/** 队列刷新请求序号（模块级非响应式：只用于丢弃过期响应，.latest wins） */
let refreshSeq = 0

/** 从 precheck 载荷收集已产出 AI 核验结果的条目（DONE 取重点+正常项；RUNNING/FAILED 取渐进 partialItems） */
export function collectAiItemsFromPrecheck(pc) {
  if (!pc || typeof pc !== 'object') return []
  const status = String(pc.status || '')
  const done = status === 'DONE' || status === 'PARTIAL_DONE'
  const raw = done
    ? [...(pc.focusItems || []), ...(pc.normalItems || [])]
    : (Array.isArray(pc.partialItems) ? pc.partialItems : [])
  return raw.filter((r) => Number(r?.rowNo) > 0)
}

/**
 * 提取本节点可判定的待审条目列表（优先从 nodes 取 pending=true 真实待审行，
 * 兼容无 nodes 或未标 pending 的历史载荷）。
 */
function extractPendingItemsFromPayload(payload) {
  const pc = payload?.precheck || {}
  const aiByEntry = new Map()
  const aiByRow = new Map()
  for (const r of collectAiItemsFromPrecheck(pc)) {
    if (r.entryId) aiByEntry.set(String(r.entryId), r)
    if (Number(r.rowNo) > 0) aiByRow.set(Number(r.rowNo), r)
  }

  const nodes = Array.isArray(payload?.nodes) ? payload.nodes : []
  if (nodes.length) {
    const hasPendingFlag = nodes.some((g) => (g.items || []).some((it) => typeof it?.pending === 'boolean'))
    const pendingList = []
    for (const g of nodes) {
      for (const it of g.items || []) {
        const isPending = hasPendingFlag ? it.pending === true : Number(it.rowNo) > 0
        if (!isPending || !(Number(it.rowNo) > 0)) continue
        const ai = (it.entryId && aiByEntry.get(String(it.entryId))) || aiByRow.get(Number(it.rowNo))
        pendingList.push({ ...it, ...(ai || {}), rowNo: Number(it.rowNo), pending: true })
      }
    }
    if (pendingList.length || hasPendingFlag) return pendingList
  }

  return [...(pc.focusItems || []), ...(pc.normalItems || [])]
    .filter((r) => Number(r?.rowNo) > 0)
}

/**
 * 构造单行初始草稿判定（对齐产品决议 1A）：
 * - 已命中 AI 预审：直接采纳 AI 建议（defaultPass / defaultOpinion）；
 * - 无 AI 结果（纯人工模式）且为 PM：
 *   - 「已取得」且非「上次退回」→ 默认「✓ 通过」并预填默认复核文案；
 *   - 「空缺 / 不涉及 / 其他 / 待上传 / 上次退回」→ 保持未选定（pass: null）待人工确认。
 */
function buildInitialRowDecision(row, pcRow, isPm) {
  if (pcRow) {
    return {
      pass: pcRow.defaultPass !== false,
      opinion: pcRow.defaultOpinion || '',
      updatedByVoice: false,
      userTouched: false,
      aiApplied: true
    }
  }
  if (!isPm) {
    return {
      pass: true,
      opinion: '',
      updatedByVoice: false,
      userTouched: false,
      aiApplied: false
    }
  }
  const isObtainedNormal = Number(row.notApplicable) === 0 && !row.returned
  if (isObtainedNormal) {
    const existingOp = String(row.pmOpinion || row.lastPmOpinion || '').trim()
    return {
      pass: true,
      opinion: existingOp || '资料已复核，通过',
      updatedByVoice: false,
      userTouched: false,
      aiApplied: false
    }
  }
  const existingOp = !row.returned ? String(row.pmOpinion || '').trim() : ''
  return {
    pass: null,
    opinion: existingOp,
    updatedByVoice: false,
    userTouched: false,
    aiApplied: false
  }
}

/** 由详情载荷初始化草稿（支持预审完成态 / 预审中渐进态 / 未预审纯人工态） */
function buildDraftFromPayload(payload) {
  const pc = payload?.precheck || {}
  const isPm = Boolean(payload?.basicInfo?.pmOpinion)
  const pendingRows = extractPendingItemsFromPayload(payload)
  const aiByRow = new Map()
  for (const r of collectAiItemsFromPrecheck(pc)) {
    aiByRow.set(Number(r.rowNo), r)
  }

  const rowDecisions = {}
  let rowCount = 0
  for (const row of pendingRows) {
    const rowNo = Number(row.rowNo)
    if (!(rowNo > 0)) continue
    rowDecisions[rowNo] = buildInitialRowDecision(row, aiByRow.get(rowNo), isPm)
    rowCount++
  }

  let action = pc.defaultOverallAction || ''
  let overallOpinion = pc.defaultOverallOpinion || ''
  if (!action) {
    const anyFail = Object.values(rowDecisions).some((r) => r.pass === false)
    action = anyFail ? 'partial' : 'approve'
    if (!overallOpinion) overallOpinion = anyFail ? '部分通过。' : '通过。'
  }

  return {
    action,
    overallOpinion,
    rowDecisions,
    rowCount,
    nextMode: 'assign', // 特殊流程下级安排：assign=指定会签 / finish=直接办结
    selectedApprovers: Array.isArray(pc.recommendedApprovers)
      ? pc.recommendedApprovers.map((u) => ({
        userId: String(u.userId),
        nickname: u.nickname,
        deptName: u.deptName || '',
        postName: u.postName || ''
      }))
      : [],
    dirty: 0,
    overallTouched: false,
    approversTouched: false,
    aiCompletionNotice: null,
    initialized: true
  }
}

export const useReviewWorkbenchStore = defineStore('reviewWorkbench', {
  state: () => ({
    visible: false,
    /** 窄屏（<1024px）双栏退化为单栏时的当前视图 */
    narrowPane: 'bench',
    isNarrow: false,
    /** 'queue'=待办队列视图 | 'detail'=审核详情视图 */
    view: 'queue',

    // ── 待办队列 ──
    queueVersion: 0,
    queueLoading: false,
    queueLoaded: false,
    queueSummary: { total: 0, overdueCount: 0, specialCount: 0, buckets: {}, facets: {} },
    queuePagination: { pageNo: 1, pageSize: 15, total: 0, totalPages: 1, hasMore: false, serverPaged: false },
    queueItems: [],
    queueFilter: 'all',
    queueKeyword: '',
    queueSort: 'priority', // priority | waitDesc | newest
    queueTab: 'todo', // 'todo'=待办 | 'done'=本次已审
    /** 本次已审（前端会话内累积，提交成功后移入） */
    doneList: [],

    // ── 审核详情 ──
    activeTaskId: '',
    detailLoading: false,
    /** taskId → REVIEW_DETAIL 完整载荷 */
    details: {},
    /** taskId → 草稿（跨任务暂存，切单不丢） */
    drafts: {},
    /** taskId → { rowNo: ts } 对话微调高亮闪烁 */
    flashRows: {},
    /** taskId → 左侧对话最新微调提示（顶栏 ✨ 徽标） */
    lastAiHint: {},
    /** taskId → 漂移锁定原因（409 TASK_DRIFTED） */
    lockedTasks: {},
    /** taskId → { actionTitle, time } 提交留痕 */
    submitted: {},
    /** 对话微调后待定位滚动的行号（DetailPanel 消费后清空） */
    pendingScrollRow: null
  }),

  getters: {
    todoCount: (s) => Number(s.queueSummary?.total ?? 0),
    doneCount: (s) => s.doneList.length,
    /** 暂存任务（改过草稿但已切走/返回队列），用于「⏸ 切回暂存」按钮 */
    parkedTasks(state) {
      const out = []
      for (const [taskId, draft] of Object.entries(state.drafts)) {
        if (taskId === state.activeTaskId || !(Number(draft.dirty) > 0)) continue
        if (state.submitted[taskId]) continue
        const d = state.details[taskId]
        out.push({
          taskId,
          title: d?.basicInfo?.title || d?.title || taskId,
          shortName: (d?.basicInfo?.title || taskId).slice(0, 14)
        })
      }
      return out
    },
    activeDetail(state) {
      return state.activeTaskId ? state.details[state.activeTaskId] || null : null
    },
    activeDraft(state) {
      return state.activeTaskId ? state.drafts[state.activeTaskId] || null : null
    },
    isLocked(state) {
      return Boolean(state.activeTaskId && state.lockedTasks[state.activeTaskId])
    },
    /** 队列 facets（v3 非互斥真实计数；v2 后端回退本地估算） */
    facets(state) {
      const f = state.queueSummary?.facets
      if (f && typeof f === 'object' && Object.keys(f).length) return f
      const items = state.queueItems
      const hasRisk = (it) => Number(it.redCount || 0) + Number(it.yellowCount || 0) > 0
      return {
        all: items.length,
        risk: items.filter(hasRisk).length,
        resubmit: items.filter((it) => Array.isArray(it.tags) && it.tags.includes('二次重提')).length,
        overdue: items.filter((it) => it.overdue || Number(it.waitingDays) >= 7).length,
        special: items.filter((it) => it.flowType === 'special').length,
        unprechecked: items.filter((it) => it.precheckStatus !== 'DONE').length
      }
    }
  },

  actions: {
    /** 窄屏断点监听（<1024px 单栏切换） */
    initBreakpointWatcher() {
      if (typeof window === 'undefined' || this._bpInit) return
      this._bpInit = true
      const mq = window.matchMedia('(max-width: 1023px)')
      const apply = (e) => { this.isNarrow = e.matches }
      apply(mq)
      mq.addEventListener('change', apply)
    },

    openWorkbench() {
      this.initBreakpointWatcher()
      this.visible = true
    },
    closeWorkbench() {
      this.visible = false
      this.view = this.activeTaskId ? 'detail' : 'queue'
    },

    /** 收到 UI_BLOCK(REVIEW_TODO_LIST, version>=3) 或 REST 刷新 → 同步队列与分页元信息 */
    ingestQueuePayload(payload, { open = true } = {}) {
      if (!payload || typeof payload !== 'object') return
      this.queueVersion = Number(payload.version || 0)
      const summary = payload.summary || {}
      const items = Array.isArray(payload.items) ? payload.items : []
      this.queueSummary = {
        total: Number(summary.total ?? items.length),
        overdueCount: Number(summary.overdueCount ?? 0),
        specialCount: Number(summary.specialCount ?? 0),
        buckets: summary.buckets || {},
        facets: summary.facets || {}
      }
      const pg = payload.pagination
      if (pg && typeof pg === 'object') {
        const pageSize = Math.max(1, Number(pg.pageSize || 15))
        const total = Math.max(0, Number(pg.total ?? items.length))
        const totalPages = Math.max(1, Number(pg.totalPages || Math.ceil(total / pageSize) || 1))
        const pageNo = Math.min(Math.max(1, Number(pg.pageNo || 1)), totalPages)
        this.queuePagination = {
          pageNo,
          pageSize,
          total,
          totalPages,
          hasMore: Boolean(pg.hasMore ?? pageNo < totalPages),
          serverPaged: true
        }
      } else {
        this.queuePagination = {
          pageNo: 1,
          pageSize: items.length || 15,
          total: items.length,
          totalPages: 1,
          hasMore: false,
          serverPaged: false
        }
      }
      this.queueItems = items
      this.queueLoaded = true
      const f = String(summary.initialFilter || '').toLowerCase()
      if (VALID_FILTERS.includes(f)) this.queueFilter = f
      if (open) {
        this.openWorkbench()
        this.view = 'queue'
        if (this.isNarrow) this.narrowPane = 'bench'
      }
    },

    /** 队列快轨刷新（支持服务端真分页 + 筛选 + 排序；并发时序用 seq 丢弃过期响应，.latest wins 防错位） */
    async refreshQueue({ pageNo } = {}) {
      const seq = ++refreshSeq
      const targetPage = Math.max(1, Number(pageNo ?? this.queuePagination.pageNo ?? 1))
      const pageSize = Math.max(1, Number(this.queuePagination.pageSize || 15))
      this.queueLoading = true
      try {
        const data = await fetchPrecheckTodoList(
          this.queueKeyword.trim() || undefined,
          VALID_FILTERS.includes(this.queueFilter) ? this.queueFilter : undefined,
          { pageNo: targetPage, pageSize, sort: this.queueSort || undefined }
        )
        if (seq !== refreshSeq) return // 响应期间筛选/翻页已再变：丢弃过期响应
        const keepFilter = this.queueFilter
        this.ingestQueuePayload(data, { open: false })
        this.queueFilter = keepFilter
      } catch {
        /* 拦截器已弹错 */
      } finally {
        if (seq === refreshSeq) this.queueLoading = false
      }
    },

    /** 服务端翻页 */
    async goToQueuePage(pageNo) {
      const totalPages = Math.max(1, Number(this.queuePagination.totalPages || 1))
      const target = Math.min(Math.max(1, Number(pageNo || 1)), totalPages)
      if (target === this.queuePagination.pageNo && this.queueLoaded) return
      await this.refreshQueue({ pageNo: target })
    },

    /** 收到 UI_BLOCK(REVIEW_DETAIL) 或轮询详情 → 同步详情并无损合并预审结果 */
    ingestDetailPayload(payload, { open = true } = {}) {
      const taskId = String(payload?.taskId || '')
      if (!taskId) return
      const prev = this.details[taskId] || null
      this.details[taskId] = payload
      if (!this.drafts[taskId]) {
        this.drafts[taskId] = buildDraftFromPayload(payload)
      } else {
        this.mergePrecheckIntoDraft(taskId, prev, payload)
      }
      if (open) {
        this.openWorkbench()
        this.view = 'detail'
        this.activeTaskId = taskId
        if (this.isNarrow) this.narrowPane = 'bench'
      }
    },

    /** 轮询增量/完成态合并（场景 3 草稿保护：绝不覆盖人工改判与手写意见，仅静默注入未触碰行） */
    mergePrecheckIntoDraft(taskId, prevPayload, nextPayload) {
      const d = this.drafts[taskId]
      if (!d) return
      const prevStatus = String(prevPayload?.precheck?.status || '')
      const nextPc = nextPayload?.precheck || {}
      const nextStatus = String(nextPc.status || '')
      const isPm = Boolean(nextPayload?.basicInfo?.pmOpinion)
      const pendingRows = extractPendingItemsFromPayload(nextPayload)
      const aiByRow = new Map()
      for (const r of collectAiItemsFromPrecheck(nextPc)) {
        aiByRow.set(Number(r.rowNo), r)
      }

      let count = 0
      for (const row of pendingRows) {
        const rowNo = Number(row.rowNo)
        if (!(rowNo > 0)) continue
        count++
        const pcRow = aiByRow.get(rowNo)
        const cur = d.rowDecisions[rowNo]
        if (!cur) {
          d.rowDecisions[rowNo] = buildInitialRowDecision(row, pcRow, isPm)
          continue
        }
        if (pcRow && !cur.userTouched && !cur.updatedByVoice && !cur.aiApplied) {
          cur.pass = pcRow.defaultPass !== false
          cur.opinion = pcRow.defaultOpinion || cur.opinion || ''
          cur.aiApplied = true
        }
      }
      d.rowCount = count

      const isDoneNow = nextStatus === 'DONE' || nextStatus === 'PARTIAL_DONE'
      if (isDoneNow) {
        if (d.dirty === 0 && !d.overallTouched) {
          if (nextPc.defaultOverallAction) d.action = nextPc.defaultOverallAction
          if (nextPc.defaultOverallOpinion) d.overallOpinion = nextPc.defaultOverallOpinion
        } else if (d.action !== 'reject') {
          this.syncOverallFromRows(taskId)
        }
        const wasIncomplete = prevStatus !== 'DONE' && prevStatus !== 'PARTIAL_DONE'
        if (wasIncomplete) {
          const touchedCount = Object.values(d.rowDecisions).filter((r) => r.userTouched || r.updatedByVoice).length
          if (touchedCount > 0) {
            d.aiCompletionNotice = {
              green: Number(nextPc.greenCount || 0),
              yellow: Number(nextPc.yellowCount || 0),
              red: Number(nextPc.redCount || 0),
              touchedCount,
              dismissed: false
            }
          }
        }
      }
      if (!d.approversTouched && !d.selectedApprovers.length && Array.isArray(nextPc.recommendedApprovers) && nextPc.recommendedApprovers.length) {
        d.selectedApprovers = nextPc.recommendedApprovers.map((u) => ({
          userId: String(u.userId),
          nickname: u.nickname,
          deptName: u.deptName || '',
          postName: u.postName || ''
        }))
      }
    },

    /** 队列行点击 / 锚点直达：REST 拉详情（未预审自动按需入队） */
    async openTask(taskId, { title = '' } = {}) {
      const id = String(taskId || '')
      if (!id) return
      this.openWorkbench()
      if (this.isNarrow) this.narrowPane = 'bench'
      this.view = 'detail'
      this.activeTaskId = id
      if (!this.details[id] || this.details[id]?.precheck?.status === 'LOADING') {
        // 先放占位骨架，避免详情区闪空
        this.details[id] = { taskId: id, basicInfo: { title }, precheck: { status: 'LOADING' } }
        await this.loadDetail(id, true)
      }
    },

    /** 拉取审核详情（triggerOnDemand=true 时未预审自动入队） */
    async loadDetail(taskId, triggerOnDemand = true) {
      const id = String(taskId || '')
      if (!id) return
      this.detailLoading = true
      try {
        const data = await fetchPrecheckDetail(id, triggerOnDemand)
        if (data && typeof data === 'object') this.ingestDetailPayload(data, { open: false })
      } catch {
        /* 拦截器已弹错；保留旧详情 */
      } finally {
        if (this.activeTaskId === id) this.detailLoading = false
      }
    },

    ensureDraft(taskId) {
      const id = String(taskId || '')
      if (!id) return null
      if (!this.drafts[id]) {
        this.drafts[id] = buildDraftFromPayload(this.details[id] || {})
      }
      return this.drafts[id]
    },

    // ── 草稿编辑（全部落到 drafts[taskId]，切单不丢） ──

    touch(taskId) {
      const d = this.ensureDraft(taskId)
      if (d) d.dirty++
    },

    setRowJudge(taskId, rowNo, pass) {
      const d = this.ensureDraft(taskId)
      const prev = d.rowDecisions[rowNo] || { opinion: '', updatedByVoice: false, aiApplied: false }
      d.rowDecisions[rowNo] = { ...prev, pass, userTouched: true }
      this.syncOverallFromRows(taskId)
      this.touch(taskId)
    },

    setRowOpinion(taskId, rowNo, opinion) {
      const d = this.ensureDraft(taskId)
      const prev = d.rowDecisions[rowNo] || { pass: true, updatedByVoice: false, aiApplied: false }
      d.rowDecisions[rowNo] = { ...prev, opinion, userTouched: true }
      this.touch(taskId)
    },

    /** 逐行判定联动拟办动作（退回数归零/回升自动切换 approve/partial） */
    syncOverallFromRows(taskId) {
      const d = this.drafts[taskId]
      if (!d) return
      const rejectCount = Object.values(d.rowDecisions).filter((r) => r.pass === false).length
      const curOp = String(d.overallOpinion || '').trim()
      const isBoilerplate = !curOp || curOp === '通过。' || curOp === '部分通过。' || curOp === '材料需补充完善后重新提交审核。'
      if (rejectCount > 0 && d.action === 'approve') {
        d.action = 'partial'
        if (!d.overallTouched || isBoilerplate) {
          d.overallOpinion = '部分通过。'
        }
      } else if (rejectCount === 0 && d.action === 'partial') {
        d.action = 'approve'
        if (!d.overallTouched || isBoilerplate) {
          d.overallOpinion = '通过。'
        }
      }
    },

    setOverallAction(taskId, action) {
      const d = this.ensureDraft(taskId)
      d.action = action
      this.touch(taskId)
    },

    setOverallOpinion(taskId, opinion) {
      const d = this.ensureDraft(taskId)
      d.overallOpinion = opinion
      d.overallTouched = true
      this.touch(taskId)
    },

    setNextMode(taskId, mode) {
      const d = this.ensureDraft(taskId)
      d.nextMode = mode === 'finish' ? 'finish' : 'assign'
      this.touch(taskId)
    },

    setSelectedApprovers(taskId, users) {
      const d = this.ensureDraft(taskId)
      d.selectedApprovers = (users || []).map((u) => ({
        userId: String(u.userId),
        nickname: u.nickname,
        deptName: u.deptName || '',
        postName: u.postName || ''
      }))
      d.approversTouched = true
      this.touch(taskId)
    },

    /** 单条采纳 AI 建议（用于场景 3 冲突提示快捷改判） */
    adoptAiForRow(taskId, rowNo, pcItem) {
      const d = this.ensureDraft(taskId)
      if (!d || !pcItem) return
      d.rowDecisions[rowNo] = {
        pass: pcItem.defaultPass !== false,
        opinion: pcItem.defaultOpinion || '',
        updatedByVoice: false,
        userTouched: true,
        aiApplied: true
      }
      this.syncOverallFromRows(taskId)
      this.touch(taskId)
    },

    /** 一键用 AI 预审结果填充未手审/待定条目（绝不覆盖已人工改动行） */
    fillUntouchedWithAi(taskId) {
      const d = this.drafts[taskId]
      const detail = this.details[taskId]
      if (!d || !detail) return
      const aiByRow = new Map()
      for (const r of collectAiItemsFromPrecheck(detail.precheck)) {
        aiByRow.set(Number(r.rowNo), r)
      }
      for (const [rowNoStr, cur] of Object.entries(d.rowDecisions)) {
        const pcRow = aiByRow.get(Number(rowNoStr))
        if (!pcRow) continue
        if (cur.pass === null || (!cur.userTouched && !cur.updatedByVoice)) {
          cur.pass = pcRow.defaultPass !== false
          cur.opinion = pcRow.defaultOpinion || cur.opinion || ''
          cur.aiApplied = true
        } else if (!String(cur.opinion || '').trim() && pcRow.defaultOpinion) {
          cur.opinion = pcRow.defaultOpinion
        }
      }
      this.syncOverallFromRows(taskId)
      if (d.aiCompletionNotice) d.aiCompletionNotice.dismissed = true
      this.touch(taskId)
    },

    dismissAiCompletionNotice(taskId) {
      const d = this.drafts[taskId]
      if (d?.aiCompletionNotice) d.aiCompletionNotice.dismissed = true
    },

    /** 左侧 SSE 对话微调补丁（PRECHECK_DRAFT_PATCH）原地合并 + 高亮闪烁定位 */
    applyDraftPatch(patch) {
      const taskId = String(patch?.taskId || '')
      if (!taskId || !this.details[taskId]) return
      const d = this.ensureDraft(taskId)
      if (patch.action && ['approve', 'partial', 'reject'].includes(patch.action)) {
        d.action = patch.action
        if (patch.overallOpinion) {
          d.overallOpinion = patch.overallOpinion
          d.overallTouched = true
        }
      }
      for (const p of patch.rowPatches || []) {
        const prev = d.rowDecisions[p.rowNo] || { opinion: '', pass: true, aiApplied: false }
        d.rowDecisions[p.rowNo] = {
          pass: typeof p.pass === 'boolean' ? p.pass : prev.pass,
          opinion: p.opinion != null && String(p.opinion).trim() ? p.opinion : prev.opinion,
          updatedByVoice: true,
          userTouched: true,
          aiApplied: prev.aiApplied
        }
        if (!this.flashRows[taskId]) this.flashRows[taskId] = {}
        this.flashRows[taskId][p.rowNo] = Date.now()
      }
      if (Array.isArray(patch.selectedApprovers) && patch.selectedApprovers.length) {
        d.selectedApprovers = patch.selectedApprovers.map((u) => ({
          userId: String(u.userId),
          nickname: u.nickname,
          deptName: u.deptName || '',
          postName: u.postName || ''
        }))
        d.approversTouched = true
      }
      if (typeof patch.finishFlow === 'boolean') {
        d.nextMode = patch.finishFlow ? 'finish' : 'assign'
      }
      this.syncOverallFromRows(taskId)
      this.lastAiHint[taskId] = '已按左侧指令更新'
      // 若正看着别的任务/队列，补丁静默落草稿；正在看该任务则定位闪烁行
      if (this.activeTaskId === taskId && this.view === 'detail' && patch.rowPatches?.length) {
        this.pendingScrollRow = patch.rowPatches[0].rowNo
      }
    },

    clearFlash(taskId, rowNo) {
      if (this.flashRows[taskId]) delete this.flashRows[taskId][rowNo]
    },

    /** L3 终签成功 → 移入本次已审（连审导航由调用方决定） */
    markSubmitted(taskId, { actionTitle = '', message = '' } = {}) {
      const id = String(taskId || '')
      if (!id) return
      this.submitted[id] = { actionTitle: actionTitle || message || '已提交', time: new Date().toLocaleString() }
      delete this.drafts[id]
      delete this.lockedTasks[id]
      this.queueItems = this.queueItems.filter((it) => String(it.taskId) !== id)
      const total = Number(this.queueSummary?.total ?? 0)
      if (total > 0) this.queueSummary = { ...this.queueSummary, total: total - 1 }
      this.doneList.unshift({
        taskId: id,
        title: this.details[id]?.basicInfo?.title || id,
        actionTitle: this.submitted[id].actionTitle,
        time: this.submitted[id].time
      })
    },

    /** 终签提交成功 → 右侧切回「全部待办」总览（产品决议 2026-12-09：不再自动翻入下一条详情） */
    goToAllTodos() {
      this.visible = true
      this.queueTab = 'todo'
      this.queueFilter = 'all'
      this.backToQueue()
    },

    /** 终签 409 / 执行漂移 → 锁定置灰 */
    lockTask(taskId, reason = '') {
      const id = String(taskId || '')
      if (!id) return
      this.lockedTasks[id] = reason || '任务现状已变化（已被撤回或他人办结），已锁定防脏写'
    },

    /** 返回队列（有改动自动暂存——草稿本就按 taskId 存续，无需额外动作） */
    backToQueue() {
      this.view = 'queue'
      this.activeTaskId = ''
      if (this.isNarrow) this.narrowPane = 'bench'
    },

    resetSession() {
      this.queueItems = []
      this.queueSummary = { total: 0, overdueCount: 0, specialCount: 0, buckets: {}, facets: {} }
      this.doneList = []
      this.details = {}
      this.drafts = {}
      this.flashRows = {}
      this.lastAiHint = {}
      this.lockedTasks = {}
      this.submitted = {}
      this.activeTaskId = ''
      this.view = 'queue'
      this.queueTab = 'todo'
      this.queueFilter = 'all'
      this.queueKeyword = ''
      this.queueLoaded = false
    }
  }
})
