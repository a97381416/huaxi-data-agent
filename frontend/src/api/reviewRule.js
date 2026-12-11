import request from '@/api/request'

/**
 * AI 预审规则管理接口（《规则管理》拆分方案）。
 * 特殊规则库 / 版本发布回退 / 通用底线规则 / 空缺默认策略 / 规则建议转正。
 */

export function listReviewRules(params) {
  return request.get('/api/review/rules', { params })
}

export function getReviewRule(id) {
  return request.get(`/api/review/rules/${id}`)
}

export function createReviewRule(payload) {
  return request.post('/api/review/rules', payload)
}

export function updateReviewRule(id, payload) {
  return request.put(`/api/review/rules/${id}`, payload)
}

export function discardReviewRuleDraft(id) {
  return request.delete(`/api/review/rules/${id}/draft`)
}

export function publishReviewRule(id, note) {
  return request.post(`/api/review/rules/${id}/publish`, { note })
}

export function toggleReviewRule(id, enabled) {
  return request.put(`/api/review/rules/${id}/status`, null, { params: { enabled } })
}

export function rollbackReviewRuleVersion(id, version) {
  return request.post(`/api/review/rules/${id}/versions/${version}/rollback`)
}

export function deleteReviewRuleVersion(id, version) {
  return request.delete(`/api/review/rules/${id}/versions/${version}`)
}

export function deleteReviewRule(id) {
  return request.delete(`/api/review/rules/${id}`)
}

export function listReviewCategories(q) {
  return request.get('/api/review/rules/categories', { params: { q } })
}

// ── 通用底线规则 / 空缺默认策略 ──
export function getGenericRuleConfig() {
  return request.get('/api/review/rules/generic')
}

export function saveGenericRuleConfig(payload) {
  return request.put('/api/review/rules/generic', payload)
}

// ── 规则建议 ──
export function listRuleSuggestions(status) {
  return request.get('/api/review/rules/suggestions', { params: { status } })
}

export function adoptRuleSuggestion(id, payload) {
  return request.post(`/api/review/rules/suggestions/${id}/adopt`, payload)
}

export function ignoreRuleSuggestion(id) {
  return request.post(`/api/review/rules/suggestions/${id}/ignore`)
}

// ── 预审引擎消费（前端暂未使用，保留统一出口） ──
export function fetchEffectiveRules(codes) {
  return request.get('/api/review/rules/effective', { params: { codes } })
}

export function fetchRuleVersionMap() {
  return request.get('/api/review/rules/version-map')
}
