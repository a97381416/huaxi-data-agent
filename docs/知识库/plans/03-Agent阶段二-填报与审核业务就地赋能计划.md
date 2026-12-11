# 03 · Agent 阶段二：填报与审核业务就地赋能计划

> **所属项目**：`D:\work\zrkj-huaxi\code\huaxi-data-agent`（Spring Boot 3.5.6 + Spring AI 1.1.4 + Vue 3）  
> **上级总纲**：[华西RAG引入Agent计划.md](../华西RAG引入Agent计划.md)  
> **前置依赖**：[02-Agent阶段一-MCP接入与统一问答闭环计划.md](./02-Agent阶段一-MCP接入与统一问答闭环计划.md) 已完成 `A1.1`（`McpClientRegistry` 按服务名装配、`KnowledgeMcpToolDecorator`、`KnowledgeMcpGateway` 就绪）  
> **核心目标**：将知识库 MCP 能力无缝嵌入**申报首次填报、驳回重提、审核审批**三大高频业务办理现场，落地**场景 2（就地防踩坑 + PM 意见翻译）**与**场景 3（三合一证据追问 + 带依据意见回填 + 特殊文件会签导航）**。

---

## 一、本阶段子任务总览（A2.1 ~ A2.3，三包解耦可独立开发与测试）

| 编号 | 子任务名称 | 目标角色 | 核心能力 | 端别 | 状态 |
|---|---|---|---|---|---|
| **A2.1** | 申报首次填报「就地防踩坑」 | 申报员 | `FillFormCard` 行内 `📖 标准` 懒加载抽屉 + 表单挂起期空缺合规判定与 `prefill_fill_form` 回填 | 前端 + 后端 + 技能 | ⬜ 待开始 |
| **A2.2** | 申报驳回重提「PM 意见翻译与整改处方」 | 申报员 | 简短 PM 驳回意见查 MCP《驳回案例库》+《填报标准》输出根因/整改步骤/合规示范话术 | 后端 + 技能 | ⬜ 待开始 |
| **A2.3** | 审核「三合一证据追问 + 带依据意见回填 + 会签导航」 | 审核员 | `QueryPrecheckEvidenceTool` 扩展三合一证据链、口述判驳条款润色回填、特殊文件会签部门与人推荐 | 后端 + 技能 | ⬜ 待开始 |

> **并行与独立测试说明**：A2.1、A2.2、A2.3 分别作用于 `declarant-fill`、`declarant-workflow`、`reviewer-workflow` 三个独立子 Agent，无代码交叉冲突，可按任意顺序逐包开发、逐包验收上线。

---

## 二、A2.1 · 申报首次填报「就地防踩坑」（场景 2 · 首次填报）

### 2.1 业务痛点与交互设计
- **痛点**：申报员在 `FILL_FORM` 表单卡里看到十几个文件类别，不清楚某类别到底要盖什么章、哪些情况合规选“空缺/不涉及”、历史常因什么细节被退回；若切去别处查文档会打断填报心流。
- **方案（D6 双入口协同）**：
  1. **表单卡片内嵌 `📖 标准` 懒加载入口（不影响开卡速度）**：
     - 后端 `FillWizardController` 新增轻量只读接口：`GET /api/fill-wizard/category-guide?categoryCode=...&categoryName=...`；
     - 内部调用 `KnowledgeMcpGateway.getFillStandard(categoryCode, categoryName, true, 2)` 经 MCP 调 `real-know-engine` 的 `kb_get_fill_standard`（精确直查 <50ms + 5 分钟 Caffeine 短缓存；知识库异常时返回温和降级提示，不影响填报暂存）；
     - 前端 `frontend/src/components/FillFormCard.vue` 每行文件类别名称右侧增加轻量 `📖 标准` 图标按钮（及对应 `frontend/src/api/fillWizard.js` 调用方法），点击在右侧弹出轻量抽屉/气泡展示 4 栏结构化要点：**① 必备要素 ② 签字盖章要求 ③ 合规空缺/不涉及条件 ④ 同类高频驳回坑 Top2**，并附原文来源标签。
  2. **表单挂起期对话协同 + 合规摘要 AI 预填**：
     - `SubAgentRegistry` 为 `declarant-fill` 精准装配 `huaxi-knowledge-mcp` 的 `kb_get_fill_standard` 与 `kb_search`（经 `KnowledgeMcpToolDecorator` 包装）；
     - 升级 `backend/skills/declarant-fill/SKILL.md`：
       - 当表单卡片打开期间，申报员口述追问（如“我们是抢险应急项目，可研批复可以选不涉及吗？帮我按规范把摘要填上”），子 Agent 先调 MCP `kb_get_fill_standard` 核验“空缺/不涉及”合规条件；
       - 合规时直接调既有 `prefill_fill_form` 把规范化的取得状态与说明摘要高亮推送到对应表单行（**严禁重开表单卡、严禁替用户直接暂存**）；
       - 不合规时明确引用标准卡条款提示风险，并给出正确填报指引。

### 2.2 涉及文件清单
- 后端：`FillWizardController.java`、`SubAgentRegistry.java`、`backend/skills/declarant-fill/SKILL.md`
- 前端：`frontend/src/api/fillWizard.js`、`frontend/src/components/FillFormCard.vue`（新增轻量标准展示抽屉/气泡组件 `CategoryGuideDrawer.vue`）

### 2.3 A2.1 任务 Checklist
- [ ] `FillWizardController` 实现 `GET /api/fill-wizard/category-guide`（经 `KnowledgeMcpGateway` 调 MCP `kb_get_fill_standard` + 短缓存 + 降级）；
- [ ] 前端 `FillFormCard.vue` 类别行增加 `📖 标准` 按钮与懒加载四栏标准 + Top2 高频雷区视图；
- [ ] `SubAgentRegistry` 为 `declarant-fill` 装配 `kb_get_fill_standard` / `kb_search` MCP 工具；
- [ ] 更新 `declarant-fill/SKILL.md` 挂起期空缺/不涉及合规判定与 `prefill_fill_form` 协同规范。

---

## 三、A2.2 · 申报驳回重提「PM 意见翻译与整改处方」（场景 2 · 驳回重提）

### 3.1 业务痛点与交互设计
- **痛点**：PM 退回意见往往极其简短口语化（如“金额对不上重传”“盖章不全”“缺受理回执”），新人申报员看不懂具体错在哪、该补哪份材料、重提说明怎么写才能一次过审。
- **方案**：
  1. `SubAgentRegistry` 为 `declarant-workflow` 精准装配 `huaxi-knowledge-mcp` 的 `kb_search` 与 `kb_get_fill_standard`（经 `KnowledgeMcpToolDecorator` 包装）；
  2. 升级 `backend/skills/declarant-workflow/SKILL.md`：
     - 拉取被驳回台账明细（`getTaskDetail`）后，针对带有简短/模糊 PM 驳回意见的条目（或用户主动问“这条被驳回怎么改”时），调用 MCP `kb_search(kbCodes=["huaxi_casebook"], query="<类别名> + <PM驳回意见>", targetRole="DECLARANT")` 及必要时 `kb_get_fill_standard`；
     - 在被驳回明细表下方，逐条给出结构化**「整改处方」**：
       - **可能根因**（命中案例编号，如 `[案例 R-08]`）
       - **1-2-3 整改步骤**（可执行动作清单）
       - **合规说明示范话术**（可直接采纳填入重提摘要）
     - 无高置信案例命中时不强行套案例，仅结合《填报标准》给出核对项；
     - 衔接既有上传槽位与增量暂存，申报员说“按你给的示范话术写到第 2 项摘要里并暂存”时，无缝完成修改与重提（仍经既有 HITL 授权卡确认）。

### 3.2 涉及文件清单
- 后端：`SubAgentRegistry.java`、`backend/skills/declarant-workflow/SKILL.md`

### 3.3 A2.2 任务 Checklist
- [ ] `SubAgentRegistry` 为 `declarant-workflow` 装配 `kb_search` / `kb_get_fill_standard` MCP 工具；
- [ ] 升级 `declarant-workflow/SKILL.md` 定义 PM 意见翻译触发条件、整改处方输出格式与低分不强套防线；
- [ ] 验证“拉被驳明细 → 输出整改处方 → 采纳示范话术写摘要 → 上传替换件 → 暂存/重提”全闭环。

---

## 四、A2.3 · 审核「三合一证据追问 + 带依据意见回填 + 特殊文件会签导航」（场景 3）

### 4.1 业务痛点与交互设计
- **痛点**：审核员（PM / 协同部门 / 领导）在审单中途常需同时核查“这份附件第几页怎么写的”“以前同类退回怎么判的”“集团制度/填报标准是怎么要求的”；判驳时需要写专业、带依据、申报员看得懂的退回意见；遇到特殊文件还要核对必会签部门与具体审批人。
- **方案（严守“原地只读不冲草稿”红线）**：
  1. **升级 `QueryPrecheckEvidenceTool` 为三合一只读证据链**：
     - 原参数 `queryType` 扩展为：`evidence`（附件原文页码）| `history`（历史同类退回）| `knowledge`（MCP 制度/标准/批注案例）| `all`（三合一并发聚合）；
     - 当 `queryType` 为 `knowledge` 或 `all` 时，内部经 `KnowledgeMcpGateway` 调 MCP：
       - 若有条目 `categoryCode`/`categoryName`，调 `kb_get_fill_standard` 拉标准卡；
       - 同时按追问焦点调 `kb_search(kbCodes=["huaxi_policy","huaxi_casebook"], targetRole="REVIEWER")`；
     - 返回带 `[附件第X页]`、`[历史退回]`、`[制度/标准出处]` 清晰标注的结构化只读证据，**严格不发新卡片、不重置右侧预审体检单或人工工作台草稿**。
  2. **口述判驳要点 → 带依据退回意见生成并回填高亮**：
     - `SubAgentRegistry` 为 `reviewer-workflow` 精准装配 `huaxi-knowledge-mcp` 的 `kb_search` 与 `kb_get_fill_standard`；
     - 升级 `backend/skills/reviewer-workflow/SKILL.md`：当审核员口述口语判驳意见（如“第 3 项批复没盖章、金额也和概算对不上，帮我写成规范退回意见放进工作台”），子 Agent 调 MCP 核对对应标准与制度条款 → 润色为“事实依据 + 对应标准/制度条款 + 明确整改要求”的专业退回意见 → 调既有 `patchPrecheckDraft`（体检单模式）或 `prefill_review_workbench`（人工工作台模式）高亮推送回对应条目，**绝不代签提交**。
  3. **特殊文件协同会签导航**：
     - 审核员遇到标记为特殊文件（或追问“这份超概算变更文件要找哪些部门会签”）时，先调 MCP `kb_search(kbCodes=["huaxi_policy"], query="特殊文件协同会签部门分工 ...")` 明确必会签部门与条件，紧接着联动既有 `listCoauditOptions` 查出对应部门的具体可选审批人名单供审核员勾选或 `patchPrecheckDraft` 指定。

### 4.2 涉及文件清单
- 后端：`QueryPrecheckEvidenceTool.java`、`SubAgentRegistry.java`、`backend/skills/reviewer-workflow/SKILL.md`

### 4.3 A2.3 任务 Checklist
- [ ] 升级 `QueryPrecheckEvidenceTool` 扩展 `queryType = knowledge | all`，接入 `KnowledgeMcpGateway` 走 MCP 获取制度/标准/案例证据；
- [ ] `SubAgentRegistry` 为 `reviewer-workflow` 装配 `kb_search` / `kb_get_fill_standard` MCP 工具；
- [ ] 升级 `reviewer-workflow/SKILL.md`：三合一追问不冲草稿、口述判驳润色回填、特殊文件会签规范联动 `listCoauditOptions`；
- [ ] 补齐 `QueryPrecheckEvidenceToolTest` 单测（验证 `knowledge`/`all` 模式及 MCP 异常降级不破坏原有 `evidence`/`history` 输出）。

---

## 五、本阶段独立测试与验收方案

### 5.1 分包测试矩阵

| 归属子包 | 测试用例 | 预期结果 |
|---|---|---|
| **A2.1 填报防踩坑** | 1. 打开任意项目节点的 `FILL_FORM` 表单卡，记录开卡耗时 | 开卡耗时无明显增加（不预拉全部类别标准） |
| **A2.1 填报防踩坑** | 2. 点击某行右侧 `📖 标准` 按钮；5 分钟内再次点击同一类别 | 首次 <300ms 展示准确四栏标准 + Top2 高频坑（精确对齐 `categoryCode`，零串台）；二次命中本地短缓存毫秒返回 |
| **A2.1 填报防踩坑** | 3. 表单挂起期对话问“我们项目满足抢险豁免，第 2 项能否选不涉及？帮我填下规范摘要” | 调 MCP 核验条件后调 `prefill_fill_form` 高亮预填，未重开表单、未擅自暂存 |
| **A2.1 降级** | 4. 停止 `real-know-engine` 后点击 `📖 标准` 并点表单「暂存」 | 抽屉温和提示“知识库暂不可用”，表单填报与暂存入库 100% 不受影响 |
| **A2.2 驳回重提** | 5. 用真实含简短驳回意见（如“总投资与概算不符”）的被驳单测试重提流程 | 准确命中《驳回案例库》同类错题卡，输出“根因 + 1-2-3 整改步骤 + 示范话术”，采纳后可顺利完成暂存/重提 |
| **A2.3 审核三合一** | 6. 审单体检卡已做部分人工勾选调整后，对话追问“第 2 项按集团制度是否必须盖审批章？原文第几页有落款？” | 走 `queryPrecheckEvidence(queryType="all")` 返回附件页码 + 制度依据，**右侧体检单草稿零重置、未重发新卡** |
| **A2.3 意见回填** | 7. 口述“第 3 项图审没签字且金额不对，帮我写个正式退回意见填到第 3 项” | 结合标准条款润色意见，经 `patchPrecheckDraft` / `prefill_review_workbench` 高亮回填到第 3 项，不触发终签 |
| **A2.3 会签导航** | 8. 打开含特殊文件待审任务，问“这个变更文件按规定要给哪些部门会签？帮我列可选人” | 查《特殊文件协同会签规范》列明必会签部门，并联动 `listCoauditOptions` 给出具体审批人清单 |

### 5.2 阶段准出标准
- A2.1、A2.2、A2.3 全部测试矩阵通过，既有填报暂存/提审与审核终签回归零破坏；
- 所有 MCP 调用均在管理员 `AgentTraceDetailView` 中完整留痕；
- 回写 [华西RAG引入Agent计划.md](../华西RAG引入Agent计划.md) 状态看板中「03 Agent 阶段二」为 ✅ 已完成。
