# 04 · Agent 阶段三：申报员模拟预审与三角色体验运维计划

> **所属项目**：`D:\work\zrkj-huaxi\code\huaxi-data-agent`（Spring Boot 3.5.6 + Spring AI 1.1.4 + Vue 3）  
> **上级总纲**：[华西RAG引入Agent计划.md](../华西RAG引入Agent计划.md)  
> **前置依赖**：
> - [02-Agent阶段一-MCP接入与统一问答闭环计划.md](./02-Agent阶段一-MCP接入与统一问答闭环计划.md)（`KnowledgeMcpGateway` 与 Trace 埋点已就绪）
> - [03-Agent阶段二-填报与审核业务就地赋能计划.md](./03-Agent阶段二-填报与审核业务就地赋能计划.md)（建议完成，确保申报填报/重提与 MCP 协同稳定）
> **核心目标**：落地**场景 4（申报员提审前模拟预审前置排雷 + 缓存复利 + 整改复检闭环）**，并完成**三角色千人千面开屏、管理员知识盲区 Top 清单运维与跨项目联合回归评测**，实现整套 RAG×Agent 能力收官。

---

## 一、本阶段子任务总览（A3.1 ~ A3.3）

| 编号 | 子任务名称 | 端别 | 核心产出 | 状态 |
|---|---|---|---|---|
| **A3.1** | 申报员模拟预审后端引擎（复用流水线 + 缓存复利 + MCP 整改建议） | 后端 | `DeclarantPrecheckService`、`RunDeclarantPrecheckTool`、视角转译器、并发防刷限流、实时进度事件 | ⬜ 待开始 |
| **A3.2** | 模拟预审前端自查卡 &「体检 → 整改 → 增量复检 → 提审」闭环 | 前端 + 后端 | `FillNodeCard` / 重提入口按钮、`DeclarantPrecheckCard.vue` 自查体检卡、一键跳转整改与增量复检 | ⬜ 待开始 |
| **A3.3** | 三角色千人千面开屏 + 知识盲区运维 + 联合回归评测 | 前端 + 后端 | `ChatView.vue` 按角色动态开屏、知识盲区 Top 清单导出、全场景联合回归评测集 | ⬜ 待开始 |

---

## 二、A3.1 · 申报员模拟预审后端引擎（场景 4 · 后端）

### 2.1 核心架构与安全红线
1. **复用既有资产，杜绝重复建设与算力浪费**：
   - 新建 `dataagent/action/fill/DeclarantPrecheckService.java` 与 `RunDeclarantPrecheckTool.java`（并暴露供按钮直调的轻量控制层接口，如 `POST /api/fill-wizard/precheck` + SSE/轮询进度端点）；
   - 按草稿 `ledgerId`（无 `taskId`）+ 可选 `nodeId`（单节点快检，目标 3~5s）或 `entryIds`（增量复检）或全单并发全检执行；
   - **100% 复用既有 `EntryPrecheckPipeline`**（含涉密闸门、空缺/不涉及闸门、PDF/图片解析与视觉验章、G1~G5 通用规则 + `ReviewRuleReader` 已发布专属规则）以及 **`PrecheckCacheStore` 的 `agentx_review_precheck_entry` 四元组条目缓存**；
   - **缓存复利效应**：申报员模拟预审跑出绿灯且正式提审前未修改附件/字段的条目，提交后审核侧预审直接 **0ms 命中四元组缓存**，零重复 OCR/视觉大模型开销。
2. **三条不可逾越的隔离红线**：
   - **数据表隔离**：严禁写入审核侧汇总表 `agentx_review_precheck_summary`（绝不污染待审队列或审核员体检单状态）；
   - **涉密隔离**：涉密文件严格命中既有涉密闸门，绝不外发 OCR/视觉模型，直接标黄提示“涉密文件请按线下规范人工核验”；
   - **规则脱敏转译**：编写 `DeclarantPrecheckTranslator`，剥离内部审核规则 JSON、底线阈值与审核内部术语，仅输出申报员视角的通俗自查结论（红灯 = 明显问题需整改 / 黄灯 = 风险项建议复核 / 绿灯 = 符合基本要求）。
3. **MCP 知识库联动整改指导**：
   - 仅对**红灯 / 黄灯**问题条目并发调用 `KnowledgeMcpGateway.getFillStandard(categoryCode, categoryName, true, 2)`（走 MCP 协议 + 短缓存），将《填报标准卡》核心要求与同类《驳回案例》整改步骤挂载到每条风险项上；
   - 若知识库 MCP 暂不可用，降级仅展示预审流水线自身结论，绝不导致模拟预审失败。
4. **并发防刷与实时进度**：
   - 基于用户 ID + `ledgerId` 加并发互斥锁与最小重跑防抖限流（防止连续猛点拖垮视觉模型与 OCR 资源）；
   - 支持逐条目完成进度推送（如 `正在自查 4/10 项（当前：施工图审查合格书）…`）；
   - 支持驳回重提场景的 **G1 二次闭环复检**（结合历史 PM 驳回意见检验本次补正是否针对性改到位）。

### 2.2 涉及文件清单
- 复用参考：`EntryPrecheckPipeline.java`、`PrecheckCacheStore.java`、`ReviewRuleReader.java`、`KnowledgeMcpGateway.java`
- 新增：`dataagent/action/fill/DeclarantPrecheckService.java`、`DeclarantPrecheckTranslator.java`、`RunDeclarantPrecheckTool.java`、`DeclarantPrecheckDTO.java`
- 修改：`FillWizardController.java`、`SubAgentRegistry.java`（将 `runDeclarantPrecheck` 挂入 `declarant-fill` 与 `declarant-workflow`）、`backend/skills/declarant-fill/SKILL.md`、`backend/skills/declarant-workflow/SKILL.md`

### 2.3 A3.1 任务 Checklist
- [ ] 实现 `DeclarantPrecheckService`（支持单节点快检 / 整单并发全检 / 指定 `entryIds` 增量复检 + 防刷限流）；
- [ ] 对接 `EntryPrecheckPipeline` 与 `PrecheckCacheStore` 四元组缓存，确认代码与单测零触碰 `agentx_review_precheck_summary`；
- [ ] 实现 `DeclarantPrecheckTranslator` 脱敏内部审核规则，并对红/黄灯项并发经 `KnowledgeMcpGateway` 挂载 MCP 标准与案例建议；
- [ ] 支持进度事件推送与驳回重提 G1 二次复检；
- [ ] 补齐 `DeclarantPrecheckServiceTest` 单测（草稿无 `taskId`、涉密标黄不外发、不写汇总表、四元组缓存复用、防刷限流、MCP 降级）。

---

## 三、A3.2 · 模拟预审前端自查卡 &「体检 → 整改 → 增量复检 → 提审」闭环（场景 4 · 前端）

### 3.1 交互设计（遵循 D7：主动触发、非强制拦截）
1. **双入口主动触发**：
   - 在 `FillNodeCard.vue` 的「去提交审核」按钮旁增加轻量次按钮 **「🩺 提交前模拟预审」**（支持下拉选择“快速自查当前节点”或“整单全面自查”）；
   - 在驳回重提明细确认提交前，同步提供「🩺 重提前模拟复检」入口；
   - 申报员也可直接在对话中说“提审前帮我模拟预审一下这份草稿”，由 `declarant-fill` / `declarant-workflow` 调用 `runDeclarantPrecheck` 弹出同款自查卡；
   - **绝不强制拦截**：申报员随时可直接点击「去提交审核」，模拟预审始终作为增值自查助手。
2. **申报员专属「红黄绿自查体检卡」（`DeclarantPrecheckCard.vue`）**：
   - **运行中**：展示实时进度条与已完成/总条目数（`已完成 4/10 项…`），支持取消；
   - **结果态**：
     - 顶部汇总胶囊：`红灯 X 项 · 黄灯 Y 项 · 绿灯 Z 项` + 缓存复用标记；
     - **绿灯项默认折叠**减少视觉干扰，**红/黄灯项默认展开**：展示问题描述、附件页码证据、以及折叠/内联的 **MCP《填报标准》要点与同类驳回整改建议**；
     - 每条红/黄灯项附带快捷按钮 **「✏️ 去修改该节点」**（点击直接切回对应节点 `FILL_FORM` 表单卡补传附件或修改摘要）；
   - **底部闭环操作条**：
     - 修改暂存后显示 **「🔄 增量复检变动项」**（仅重跑变动条目，未改条目秒出缓存结果）；
     - 提供 **「🚀 继续提交审核」** 无缝衔接原有第 7 步提审流程（审核人选择 + HITL 授权卡）。

### 3.2 涉及文件清单
- 前端新增：`frontend/src/components/DeclarantPrecheckCard.vue`
- 前端修改：`frontend/src/components/FillNodeCard.vue`、`frontend/src/api/fillWizard.js`、`frontend/src/views/ChatView.vue`（注册自查卡渲染与跳转/复检事件回调）

### 3.3 A3.2 任务 Checklist
- [ ] 在 `FillNodeCard.vue` 与重提流程中新增非阻塞「🩺 提交前模拟预审」入口；
- [ ] 开发 `DeclarantPrecheckCard.vue`（进度反馈 + 绿灯折叠/红黄灯展开证据与 MCP 整改建议 + 快捷跳转修改）；
- [ ] 打通「发现红灯 → 跳回节点补传清晰件/改摘要暂存 → 增量复检转绿 → 一键提审」完整闭环。

---

## 四、A3.3 · 三角色千人千面开屏 + 管理员知识盲区运维 + 联合回归评测

### 4.1 三角色千人千面开屏（`ChatView.vue`）
- 改造 `ChatView.vue` 空会话欢迎区，读取当前登录用户的华西角色身份动态渲染 4~6 个高价值快捷启动胶囊（点击直接发送清晰指令）：
  - **申报员视角**：`📝 发起资料填报`、`🔧 处理被驳回待重提`、`📖 查某类文件填报标准与盖章要求`、`🩺 提审前模拟自查草稿`、`❓ 节点灰了/空缺条件 FAQ`；
  - **审核员视角（PM / 协同 / 领导）**：`🔍 查看待我审核任务`、`📑 查集团制度与特殊文件会签规范`、`📊 查在管项目备案率与风险预警`、`📜 查看我最近已办记录`；
  - **管理员视角**：`📊 全平台项目备案率与缺口总览`、`🛠️ MCP 知识库连通与工具管理`、`🧭 查看链路追踪与知识检索 Trace`、`📉 导出知识盲区 Top 清单`。

### 4.2 管理员「知识盲区 Top 清单」运维闭环
- 在阶段一 `A1.1` 的 `KnowledgeMcpToolDecorator` / `KnowledgeMcpGateway` 埋点基础上，将 **MCP 知识检索零命中（`totalHit=0`）、低分拒答（`lowConfidence=true`）或工具降级失败** 的记录轻量持久化到监控表（如 `agentx_knowledge_gap_log`：记录 `id`、`conversation_id`、`rag_trace_id`、`user_role`、`mcp_tool`、`kb_codes`、`query_text`、`hit_count`、`max_score`、`gap_type(ZERO_HIT/LOW_SCORE/DEGRADED)`、`created_at`，构造时幂等建表，失败自吞不阻断主流程）。
- 在管理员监控/运维接口提供聚合查询与 CSV 导出（按时间范围与 `gap_type` 筛选、按高频问题聚类排序 TopN，每条可点跳对应 `AgentTraceDetailView` 复盘现场），形成 **“线上问不到 → 盲区清单导出 → 补充至 `real-know-engine` FAQ/案例库 → 脚本增量重刷”** 的持续进化闭环。

### 4.3 跨项目联合回归评测集
- 在 `scripts/eval/`（或复用 `huaxi-data-agent` 既有 `agent-eval` 评测框架）沉淀跨项目联合回归集（建议 ≥ 25 条端到端场景用例），覆盖：
  1. 5 大专库统一问答 + 出处角标 + 低分拒答红线；
  2. 4 类动作跳转 + 问数口径联动；
  3. 填报表单 `📖 标准` + 空缺合规预填 + 驳回 PM 意见翻译；
  4. 审核三合一不冲草稿 + 带依据退回意见回填 + 特殊文件会签推荐；
  5. 申报员模拟预审（红黄绿判定、涉密标黄、增量复检、不写汇总表）+ MCP 断连降级韧性。

### 4.4 A3.3 任务 Checklist
- [ ] 升级 `ChatView.vue` 空会话欢迎区实现三角色千人千面快捷工作台胶囊；
- [ ] 落地 `agentx_knowledge_gap_log` 幂等落库、管理员盲区 Top 清单查询与导出能力；
- [ ] 沉淀并跑通跨项目联合回归评测集，输出整体验收报告。

---

## 五、本阶段独立测试与全项目收官验收方案

### 5.1 测试矩阵

| 类别 | 测试用例 | 预期结果 |
|---|---|---|
| **模拟预审隔离性** | 对草稿 `ledgerId`（无 `taskId`）执行模拟预审，检查数据库 `agentx_review_precheck_summary` 与 `agentx_review_precheck_entry` | 预审正常返回结果；`agentx_review_precheck_summary` **零新增/零改动**；`agentx_review_precheck_entry` 正确写入条目缓存 |
| **涉密安全闸门** | 草稿中包含标记 `is_confidential = true` 的条目执行模拟预审 | 涉密条目直接标黄提示线下人工核验，日志与 Trace 确认未发起外部 OCR/视觉调用 |
| **缓存复利验证** | 模拟预审跑通且 3 条绿灯未改 → 正式提交审核 → 审核员打开该任务体检单 | 审核侧对这 3 条未改条目 **0ms 复用四元组缓存**，不重复触发 OCR/视觉模型 |
| **端到端整改复检** | 模拟预审检出红灯（如缺章/模糊扫描件）→ 点「去修改该节点」补传清晰件暂存 → 点「增量复检」→ 点「继续提交审核」 | 增量复检仅重跑改动项且成功转绿；未改项秒回；提审顺利走完审核人选择与 HITL 授权 |
| **并发防刷与降级** | 连续快速双击模拟预审；以及停止 `real-know-engine` 后发起模拟预审 | 并发请求被限流拦截提示“正在自查中”；知识库停服时预审照常出红黄绿灯，仅不附带标准卡文案 |
| **三角色开屏** | 分别用申报员、审核员、管理员真实账号登录进入新会话 | 各自看到对应角色专属开屏胶囊，无越权业务入口 |
| **知识盲区闭环** | 故意提 3 个库外问题触发低分/零命中，管理员查看并导出知识盲区 Top 清单 | 3 条记录准确上榜，附 `ragTraceId` 与角色标签，支持导出并跳转 Trace 详情 |
| **联合回归评测** | 运行全量跨项目回归评测集 | 核心通过率达标，原 4 大业务零回归缺陷 |

### 5.2 全项目收官准出标准
- 本阶段全部测试矩阵通过，联合回归评测集通过；
- 回写 [华西RAG引入Agent计划.md](../华西RAG引入Agent计划.md) 状态看板全部 4 个子计划为 ✅ 已完成。
