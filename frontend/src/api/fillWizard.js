import request from '@/api/request'

/**
 * 资料填报向导前端直调接口（不经 LLM，不写 agentx_monitor_trace）
 * 统一通过请求头携带 X-Conversation-Id / X-Decision-Id 用于服务端日志串联。
 */
function buildHeaders(conversationId, decisionId) {
  const headers = {}
  if (conversationId) headers['X-Conversation-Id'] = String(conversationId)
  if (decisionId) headers['X-Decision-Id'] = String(decisionId)
  return headers
}

/** 定位卡第 1 步：获取项目列表与草稿列表 */
export function getLocatorProjects({ includeDrafts = true, conversationId = '', decisionId = '', silentError = true } = {}) {
  return request.get('/api/fill/locator/projects', {
    params: { includeDrafts },
    headers: buildHeaders(conversationId, decisionId),
    silentError
  })
}

/** 定位卡第 2 步：获取一级大阶段列表 */
export function getLocatorPhases({ projectId, conversationId = '', decisionId = '', silentError = true }) {
  return request.get('/api/fill/locator/phases', {
    params: { projectId },
    headers: buildHeaders(conversationId, decisionId),
    silentError
  })
}

/** 定位卡第 3 步：获取二级子阶段列表 */
export function getLocatorSubStages({ projectId, phaseId, conversationId = '', decisionId = '', silentError = true }) {
  return request.get('/api/fill/locator/sub-stages', {
    params: { projectId, phaseId },
    headers: buildHeaders(conversationId, decisionId),
    silentError
  })
}

/** 节点卡：拉取子阶段节点进度清单 */
export function getFillNodes({ projectId, subStageId, conversationId = '', decisionId = '', silentError = true }) {
  return request.get('/api/fill/nodes', {
    params: { projectId, subStageId },
    headers: buildHeaders(conversationId, decisionId),
    silentError
  })
}

/** 表单卡：拉取单节点类别填报初始数据 */
export function getFillForm({ projectId, subStageId, nodeId, conversationId = '', decisionId = '', silentError = true }) {
  return request.get('/api/fill/form', {
    params: { projectId, subStageId, nodeId },
    headers: buildHeaders(conversationId, decisionId),
    silentError
  })
}

/** 表单卡：直写入库暂存（直接复用后端 FillPatchMerger 与暂存服务；卡片内展示错误条故 silentError 防重复弹 Toast） */
export function submitFillForm(data, { conversationId = '', decisionId = '', silentError = true } = {}) {
  return request.post('/api/fill/form/submit', data, {
    headers: buildHeaders(conversationId, decisionId || data?.decisionId),
    silentError
  })
}

/** 表单卡：上传文件后直调后端解析正文/图片并润色摘要（silentError 默认 true，失败时优雅降级不阻断上传） */
export function polishFillSummary(
  { file, category, nodeName = '', projectName = '', templateSummary = '' },
  { conversationId = '', decisionId = '', silentError = true } = {}
) {
  const fd = new FormData()
  fd.append('file', file)
  fd.append('category', category || '')
  if (nodeName) fd.append('nodeName', nodeName)
  if (projectName) fd.append('projectName', projectName)
  if (templateSummary) fd.append('templateSummary', templateSummary)
  return request.post('/api/fill/form/polish-summary', fd, {
    headers: {
      ...buildHeaders(conversationId, decisionId),
      'Content-Type': 'multipart/form-data'
    },
    timeout: 90000,
    silentError
  })
}
