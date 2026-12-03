import request from '@/api/request'

/**
 * 审核工作台前端直调接口（后端强制从登录态取 userId/token/tenant，前端不传身份）。
 */

/** 右侧选人抽屉：按部门 / 姓名关键字查人 */
export function fetchCoauditUsers({ deptId, keyword } = {}) {
  const params = {}
  if (deptId) params.deptId = deptId
  if (keyword) params.keyword = keyword
  return request.get('/api/review/coaudit/users', { params })
}
