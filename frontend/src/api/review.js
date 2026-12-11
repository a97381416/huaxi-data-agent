import request from '@/api/request'

/**
 * 审核工作台前端直调接口（后端强制从登录态取 userId/token/tenant，前端不传身份）。
 */

/** 右侧选人抽屉：按部门 / 姓名关键字分页查人 */
export function fetchCoauditUsers({ deptId, keyword, pageNo, pageSize } = {}) {
  const params = {}
  if (deptId) params.deptId = deptId
  if (keyword) params.keyword = keyword
  if (pageNo) params.pageNo = pageNo
  if (pageSize) params.pageSize = pageSize
  return request.get('/api/review/coaudit/users', { params })
}

/** 右侧选人抽屉：按需获取部门清单（未完成预审或预审中场景下直审兜底） */
export function fetchCoauditDepts() {
  return request.get('/api/review/coaudit/depts')
}

/**
 * 快轨：刷新待办任务队列（不经 LLM，直出 REVIEW_TODO_LIST v3 + pagination 载荷；兼容 v2 后端）。
 * 用于分屏工作台队列「↻ 刷新」、筛选、搜索与服务端翻页，避开对话轮次。
 * @param {string} [keyword] 任务标题/项目名/批次号/提交人关键字
 * @param {string} [filter] 维度筛选：all | risk | resubmit | overdue | special | unprechecked
 * @param {{pageNo?:number, pageSize?:number, sort?:string}} [options] 分页与排序参数
 */
export function fetchPrecheckTodoList(keyword, filter, options = {}) {
  const params = {}
  if (keyword) params.keyword = keyword
  if (filter && filter !== 'all') params.filter = filter
  if (options?.sort) params.sort = options.sort
  if (options?.pageNo) params.pageNo = options.pageNo
  if (options?.pageSize) params.pageSize = options.pageSize
  return request.get('/api/review/precheck/todo-list', { params })
}

/**
 * 快轨：查询单任务预审进度与最新体检载荷（预审中轮询 / 状态同步）。
 * @param {string} taskId 任务 ID
 * @param {boolean} triggerOnDemand 尚未预审时是否自动入队（轮询场景传 false 只读）
 */
export function fetchPrecheckDetail(taskId, triggerOnDemand = true) {
  return request.get('/api/review/precheck/detail', {
    params: { taskId, triggerOnDemand },
    silentError: true
  })
}

/**
 * 快轨：创建 L3 终签确认卡（替代经 LLM 二次转述）。
 * 后端强校验（归属/漂移/角色/退回意见/特殊流程下级人选），409=TASK_DRIFTED 由调用方锁定卡片。
 * @param {{conversationId:string, taskId:string, action:string, overallOpinion:string,
 *          rowDecisions:Array, nextApproverIds:Array, finishFlow:boolean,
 *          rejectTarget:string, targetNodeName:string}} data
 */
export function prepareFastReviewSubmit(data) {
  return request.post('/api/review/precheck/prepare-submit', data)
}
