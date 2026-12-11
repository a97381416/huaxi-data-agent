/**
 * /api/traces/* 独立链路追踪接口封装（计划 §2.2）：
 * 会话列表（一行 = 一个会话窗口）/ 单问完整执行链路详情 / 单轮完整上下文懒加载。
 * 权限由后端保证：管理员查全员，普通用户强制本人（越权 40301，由拦截器统一弹错）。
 */
import request from '@/api/request'

/** 会话链路列表（服务端分页）：q/agentCode/hasApi/hasError/hasHitl/page/size */
export function fetchTraceConversations(params) {
  return request.get('/api/traces/conversations', { params, timeout: 60000 })
}

/** 单次提问完整执行链路（含子智能体递归分轮与外部 HTTP 报文）；无权/不存在由拦截器 reject */
export function fetchTraceSessionDetail(sessionId) {
  return request.get(`/api/traces/sessions/${encodeURIComponent(sessionId)}`, { timeout: 60000 })
}

/** 单轮完整上下文懒加载（inputData/outputData/think 等重字段） */
export function fetchTraceRoundDetail(traceId) {
  return request.get(`/api/traces/rounds/${traceId}`, { timeout: 60000 })
}
