# todo-业务审核表单-异常兜底与UI_BLOCK通用协议规范

> **关联主执行计划**：[todo-业务审核表单-非阻塞卡片与右侧抽屉改造执行计划.md](./todo-业务审核表单-非阻塞卡片与右侧抽屉改造执行计划.md)  
> **视觉基线参考**：[UI_DNA.md](../../../../UI_DNA.md)

---

## 一、`UI_BLOCK` 通用非阻塞业务卡协议规范

为避免后续每个重业务查询都重造轮子，本次将消息流内嵌非阻塞卡片沉淀为平台级 `UI_BLOCK` 协议。

### 1. SSE 报文格式（`AgentStreamEvent.Type.UI_BLOCK`）
```json
{
  "type": "UI_BLOCK",
  "conversationId": "conv_xxx",
  "sessionId": "sess_xxx",
  "toolName": "listReviewTasks",
  "toolCallId": "call_xxx",
  "blockType": "REVIEW_TODO_LIST",
  "blockPayload": {
    "version": 1,
    "summary": { "total": 56, "overdueCount": 12, "specialCount": 4 },
    "items": [
      {
        "taskId": "1894512008834129921",
        "title": "南三高速公路项目_项目前期_前期配套文件",
        "categoryLabel": "资料备案",
        "flowType": "special",
        "initiatorName": "系统管理员",
        "createTime": "2026-12-01 14:20:08",
        "waitingDays": 1,
        "overdue": false,
        "nodeType": "approval"
      }
    ]
  }
}
```

### 2. `REVIEW_DETAIL` 载荷结构契约
```json
{
  "version": 1,
  "taskId": "1894512008834129921",
  "ledgerId": "1894512008834129900",
  "docLedger": true,
  "basicInfo": {
    "title": "南三高速公路项目_项目前期_前期配套文件",
    "docNumber": "HX-2026-0089",
    "projectName": "南三高速公路项目",
    "projectCode": "PRJ-NS-2026-014",
    "stageName": "项目前期 / 前期配套文件",
    "deptName": "工程前期部",
    "ledgerStatusLabel": "审批中（二次重提）",
    "initiatorName": "系统管理员",
    "createTime": "2026-12-01 14:20:08",
    "flowType": "special",
    "pmOpinion": true,
    "isLastInNode": true,
    "canFinish": false
  },
  "risks": [
    "存在 2 项空缺，PM 审核须逐条说明原因",
    "存在 1 项上次退回条目，请核对补正情况"
  ],
  "nodes": [
    {
      "nodeId": "n1",
      "nodeName": "项目立项与可研",
      "defaultOpen": true,
      "items": [
        {
          "rowNo": 2,
          "entryId": "entry_2",
          "category": "用地批准书",
          "notApplicable": 1,
          "statusLabel": "空缺",
          "fileName": "",
          "fileUrl": "",
          "extraAttachmentName": "自然资源局受理回执.pdf",
          "extraAttachmentUrl": "https://...",
          "summary": "正式批文尚在省厅审批流程中",
          "provider": "李四（前期科）",
          "providerTime": "2026-11-29",
          "remark": "已上传受理回执作为佐证",
          "pmOpinion": "上次意见：需补充受理回执",
          "returned": false
        }
      ]
    }
  ],
  "chain": [
    { "nodeName": "发起人", "assigneeNames": "系统管理员", "status": "done" },
    { "nodeName": "PM审核", "assigneeNames": "当前用户", "status": "current" },
    { "nodeName": "下级部门会签", "assigneeNames": "通过时指定", "status": "pending" }
  ],
  "auditLogs": [
    {
      "time": "2026-12-01 14:20",
      "node": "发起人重提",
      "assignee": "系统管理员",
      "status": "重新提交",
      "opinion": "已补传盖章扫描件"
    }
  ]
}
```

### 3. 持久化与版本兼容规则
1. **随消息持久化**：每条 assistant 消息的扩展 JSON 保存 `uiBlocks: []`；历史会话回放时直接渲染，**不重新触发主后端接口**。
2. **未知类型安全降级**：`<UiBlockRenderer>` 遇到未注册的 `blockType` 或低版本字段缺失时静默跳过，不阻塞正文 Markdown 渲染，不抛出未捕获异常。
3. **非阻塞硬约束**：`UI_BLOCK` 绝不触发 `PAUSED`，绝不占用 `HitlActionDock`，绝不禁用底部输入框。

---

## 二、生产级异常与边界场景处理矩阵

| 异常分类 | 场景 | 处理规则 | 界面表现 |
|---|---|---|---|
| **页面与网络** | F5 刷新 / 切换会话 | 从会话历史 `uiBlocks` 还原列表卡与详情卡；未决 HITL 由 `PendingHitlDrawer` 恢复 | 卡片完整保留，不丢失上下文 |
| | 网络闪断 / 选人接口超时 | 选人搜索 300ms 防抖 + 请求序号丢弃旧响应；超时提示重试 | 抽屉内局部提示，不关闭工作台 |
| | 双击连点「查看详情」「开始审核」 | 按钮/行级 loading 锁，收到首个流响应或报错后释放 | 当前行 loading，其余行暂禁防重 |
| | 极端文本与双视口（`1440×900` & `1280×720`） | 宽屏抽屉 `width: min(880px, 92vw)`；主表固定列宽 + 单行截断 + `title` 悬浮 | 无横向滚动条、无按钮裁切 |
| **生命周期** | 隔天点击历史详情卡「开始审核」 | `OpenReviewWorkbenchTool` 实时重查主后端状态，拒绝用旧快照直接审批 | 返回明确漂移提示并引导刷新详情 |
| | 附件预签名 URL 过期 | 预览报错时提示用户点「刷新详情」重新获取预签名链接 | 不静默白屏 |
| | 工作台 30 分钟超时 | 沿用现有 `HitlActionDock` 倒计时与 `expired` 回调 | 工作台置灰，提示重新点「开始审核」 |
| **安全与并发** | 越权查询选人/台账 | `ReviewActionController` 强制从 `HuaxiAuthContext` 取 `userId/token/tenantId` | 越权直接拒绝 |
| | 审批瞬间他人已办结（现状漂移） | 写工具（`approveTask`/`rejectTask`/`partialApproveLedger`）服务端二次状态守卫 | 阻断执行并原样回报服务端原因 |
| | 工作台打开期间发起新对话 | 支持「收起看正文」挂起（`parked`）；开启新任务审核时自动作废旧工作台 | 草稿不丢，多工作台不串台 |

---

## 三、通用前端组件资产沉淀建议

本次新增的 2 类基础设施应按“平台通用能力”目录沉淀，供后续业务（申报进度、项目台账总览、预警处置）直接复用：
1. **`UiBlockRenderer.vue`（消息流非阻塞卡片注册表）**：后续新业务只需新增一个 `blockType` 枚举与对应 Vue 卡片组件即可接入，无需再改动 `ChatView.vue` 与 SSE 链路。
2. **`ReviewApproverPickerDrawer.vue`（右侧组织架构选人抽屉）**：保持 Props 与业务解耦（接收 `recommended`、`depts`、`selectedIds` 及查人回调），后续转办/加签/指派任务均可直接复用。
