# 02 · Agent 阶段一：MCP 接入底座与统一问答闭环计划

> **所属项目**：`D:\work\zrkj-huaxi\code\huaxi-data-agent`（Spring Boot 3.5.6 + Spring AI 1.1.4 + Vue 3，端口 `8889`）  
> **上级总纲**：[华西RAG引入Agent计划.md](../华西RAG引入Agent计划.md)  
> **前置依赖**：[01-知识库独立建库与MCP服务计划.md](./01-知识库独立建库与MCP服务计划.md) 已交付 `/mcp` 端点（或开发期先使用契约同构的本地 Mock MCP Server 并行联调）  
> **核心目标**：打通 `huaxi-data-agent` → `real-know-engine` 的 **MCP Streamable HTTP** 统一接入底座，上线**场景 1（填报标准/FAQ/制度/口径/手册统一问答 + 动作跳转 + 问数口径联动）**与**管理员 MCP/RAG 全链路 Trace 排障**。

---

## 一、本阶段子任务总览（A1.1 ~ A1.4）

| 编号 | 子任务名称 | 端别 | 核心产出 | 状态 |
|---|---|---|---|---|
| **A1.1** | 复用 MCP 管理中心接入知识库 + `KnowledgeMcpGateway` & 降级装饰器 | 后端 + 管理页微调 | `EXPLICIT` 按需绑定模式、无状态 Streamable HTTP 适配、`KnowledgeMcpToolDecorator`、`KnowledgeMcpGateway` | ⬜ 待开始 |
| **A1.2** | 新增第 5 垂类 `knowledge-qa` 与统一问答核心上线 | 后端 + 技能 + 前端 | `call_knowledge_qa` 子 Agent、`SKILL.md`、主路由分流、前端 `__card: "ragCitations"` 来源角标 | ⬜ 待开始 |
| **A1.3** | 问答「动作跳转」闭环 + `data-analysis` 口径联动 | 后端 + 技能 + 前端 | `__card: "actionShortcuts"` 动作胶囊、排障联动实时查卡点、`data-analysis` 挂载 `kb_search` | ⬜ 待开始 |
| **A1.4** | MCP/RAG 全链路 Trace 透传与管理员排障联调 | 后端 + 前端 | 写入 `TraceSpanStore`（含 `ragTraceId`、脱敏凭证）、`AgentTraceDetailView` 展示检索详情 | ⬜ 待开始 |

---

## 二、A1.1 · 复用 MCP 管理中心接入知识库 + `KnowledgeMcpGateway`

### 2.1 设计原则（100% 复用既有 MCP 设施，不造第二套连接池）
`huaxi-data-agent` 已具备成熟的 `agentx_mcp_server` + `McpServerManager` + `McpClientRegistry` + 前端 `McpManageView.vue`（支持 `STREAMABLE`、`BEARER` 鉴权、连接测试、工具预览、启停与热重连）。本任务只做精准增强，不另写独立 HTTP RestTemplate 客户端：

1. **新增注入模式 `EXPLICIT`（按需显式绑定）**：
   - 现有 `ALWAYS` 会自动进入 `deferredRegistry`（单 Agent 模式）和 `data-analysis`（多 Agent 模式）；`ONLINE_TOGGLE` 仅在开启联网时注入。
   - 扩展 `McpServerManager.INJECT_EXPLICIT = "EXPLICIT"`：表示该 MCP 服务由 `SubAgentRegistry` 或 `KnowledgeMcpGateway` **按 `serverName` 精准装配**，既享受管理页可视化配置与热重连，又不污染全局 `tool_search` 或无关子 Agent。
   - 同步更新 `McpManageView.vue` 注入方式选项与列表标签（展示「按需绑定」）。
2. **无状态 Streamable HTTP 传输适配（防坑关键）**：
   - 检查并加固 `McpServerManager#buildTransport` 中 `STREAMABLE` 分支：
     - 显式配置 `.openConnectionOnStartup(false)` 与 `.connectTimeout(Duration.ofSeconds(3))`（匹配无状态 MCP Server，避免启动期无意义建 GET SSE 通道触发 405）；
     - 规范化 `url` 与 `endpoint` 拆分（当用户填写 `http://localhost:8019/mcp` 时，将 `baseUri` 拆为 `http://localhost:8019`、`endpoint` 设为 `/mcp`，严防重复拼接出 `/mcp/mcp`）。
   - `McpServerManager#seedFromYmlIfNeeded` 支持从配置项 `data-agent.knowledge.mcp-url` / `data-agent.knowledge.mcp-api-key`（默认服务名 `huaxi-knowledge-mcp`，`transport=STREAMABLE`，`authType=BEARER`，`injectMode=EXPLICIT`，`timeoutMs=10000`）按需种入初始配置（表内已存在则以表为准）。
3. **扩展 `McpClientRegistry` 按服务名检索能力**：
   - 新增 `toolsOfServer(String serverName, Set<String> allowToolNames)`：按服务名与工具名白名单精准提取 `List<ToolCallback>`（支持兼容 Spring AI `SyncMcpToolCallbackProvider` 可能带前缀的后缀匹配）；
   - 新增 `clientOfServer(String serverName)`：返回当前已连通的 `McpSyncClient`（未启用/断连返回 `Optional.empty()`）。
4. **新建知识库 MCP 门面与装饰器（包 `com.llmetor.dataagent.dataagent.knowledge`）**：
   - `KnowledgeMcpProperties`：配置默认知识库 MCP 服务名（`huaxi-knowledge-mcp`）、缓存 TTL（5 分钟）、单次调用超时与低分阈值；
   - `KnowledgeMcpToolDecorator`：给注入子 Agent 的知识库 MCP `ToolCallback` 套统一装饰器：
     - 捕获网络超时 / 断连 / 5xx 异常 → 返回大模型可读的明确降级 JSON（`{"degraded":true,"message":"知识库服务暂不可用，请如实告知用户勿编造规范条款"}`），防止 ReAct 死循环；
     - 解析返回 JSON 中的 `ragTraceId`、`mode`、`totalHit`、`lowConfidence`、`items`，回写 Span 审计与低分/零命中埋点；
   - `KnowledgeMcpGateway`：供 Java 业务代码（阶段二表单标准端点、三合一证据工具、阶段三模拟预审服务）编程式调用 MCP：
     - 内部通过 `mcpRegistry.clientOfServer(serverName)` 拿到 `McpSyncClient` 调用 `callTool(new McpSchema.CallToolRequest("kb_get_fill_standard" / "kb_search", args))`；
     - 对 `getFillStandard` 提供 5 分钟本地短缓存（`ConcurrentHashMap` / Caffeine），并在 MCP 重连或版本号变更时支持缓存失效；
     - 同样内置异常降级与 `TraceSpanStore` 记录。

### 2.2 涉及文件清单
- 后端修改：`McpServerManager.java`、`McpClientRegistry.java`、`application.yml`
- 后端新增：`dataagent/knowledge/KnowledgeMcpProperties.java`、`KnowledgeMcpModels.java`（对齐总纲 JSON 出参 DTO）、`KnowledgeMcpToolDecorator.java`、`KnowledgeMcpGateway.java`
- 前端修改：`frontend/src/views/McpManageView.vue`（补齐 `EXPLICIT` 选项与标签）

### 2.3 A1.1 任务 Checklist
- [ ] `McpServerManager` & `McpClientRegistry` & `McpManageView.vue` 支持 `EXPLICIT` 按需绑定模式与按 `serverName` 精准取工具/客户端；
- [ ] 加固 `HttpClientStreamableHttpTransport` URL 端点解析与 `openConnectionOnStartup(false)` 适配无状态 MCP Server；
- [ ] 实现 `KnowledgeMcpToolDecorator`（超时/断连降级）与 `KnowledgeMcpGateway`（编程式 MCP 调用 + 短缓存）；
- [ ] 补齐单测（URL 解析、断连降级不抛未捕获异常、Mock `McpSyncClient` 调用与缓存命中）。

---

## 三、A1.2 · 新增第 5 垂类 `knowledge-qa` 与统一问答核心上线

### 3.1 核心设计
1. **注册第 5 垂类有状态子 Agent**：
   - 在 `SubAgentRegistry.java` 新增：
     - `CODE_KNOWLEDGE_QA = "knowledge-qa"`
     - `TOOL_KNOWLEDGE_QA = "call_knowledge_qa"`
     - 加入 `VERTICAL_SKILLS` 与 `SKILL_TO_TOOL` 映射（支持前端 `/knowledge-qa` 斜杠定向委派）。
   - 工具装配：仅装配来自 `huaxi-knowledge-mcp` 经 `KnowledgeMcpToolDecorator` 包装后的 `kb_search`、`kb_get_fill_standard`、`kb_list_spaces` + 必要的长期记忆只读工具（严禁塞入 SQL 写/业务写工具，保持纯只读高安全边界）。
2. **编写业务技能 `backend/skills/knowledge-qa/SKILL.md`**：
   - **5 大专库自动路由指引**：
     - 问具体文件类别“怎么填/盖什么章/什么情况可空缺或不涉及/有哪些雷区” → 优先调 `kb_get_fill_standard(categoryName/categoryCode, includeCases=true)`；
     - 问集团管理制度、审批权限、红头文件、考核规则、涉密/会签规定 → 调 `kb_search(kbCodes=["huaxi_policy"])`；
     - 问备案率口径、产值三套表区别、设计概算六项费用、业务表勾稽 → 调 `kb_search(kbCodes=["huaxi_metric_guide"])`；
     - 问平台按钮在哪、怎么操作、常见报错/灰置原因 → 调 `kb_search(kbCodes=["huaxi_manual_faq"], targetRole=<当前用户角色>)`；
     - 问历史驳回/批注/预警处理办法 → 调 `kb_search(kbCodes=["huaxi_casebook"])`。
   - **角色视角自适应**：结合 `userCtx` 中当前登录人华西角色（申报员 / 审核员 / 管理员），自动传递 `targetRole` 并调整答复口吻。
   - **防幻觉与出处铁律**：
     - 当 MCP 返回 `lowConfidence=true` 或 `totalHit=0` 时，**强制如实拒答**（“当前知识库未收录该规定/标准，建议联系企管/档案管理员核实”），严禁大模型凭常识编造文号或条款；
     - 每条关键结论必须标注 `[1][2]` 引用编号，并在回复尾部按单路径约定输出结构化 JSON 块 `__card: "ragCitations"`。
3. **升级主路由 `DodoAgent.java` 的 `ROUTER_SYSTEM_PROMPT`**：
   - 增加第 5 专员 `call_knowledge_qa` 说明，划清与另外 4 大专员的路由边界：
     - 问**“怎么填 / 什么要求 / 口径定义是什么 / 制度怎么规定 / 为什么点不了 / 怎么操作”** → 路由 `call_knowledge_qa`；
     - 问**“有多少个 / 备案率是多少 / 帮我查某项目数据”** → 仍直达 `call_data_analysis`；
     - 要**“去填报 / 查待审 / 改驳回单”** → 仍直达对应业务办理专员。
4. **前端来源角标渲染**：
   - 在聊天消息组件中识别尾部 `__card: "ragCitations"` JSON 块，渲染可折叠的**「参考来源（N 条）」**条带：展示专库徽标（制度库/标准库/案例库/口径库/手册FAQ）、文档名、章节路径/案例号、相关度分值；正文中的 `[1][2]` 可高亮悬停或点击定位展开对应来源。

### 3.2 A1.2 任务 Checklist
- [ ] `SubAgentRegistry.java` 注册 `knowledge-qa` 子 Agent 并精准装配 MCP 知识工具；
- [ ] 编写 `backend/skills/knowledge-qa/SKILL.md`（5 库路由 + 角色适配 + 低分拒答 + 引用协议）；
- [ ] 更新 `DodoAgent.java` 主路由提示词，明确 `call_knowledge_qa` 路由边界且不影响原 4 类路由；
- [ ] 前端新增 `RagCitationsBar.vue` 并在消息渲染器中接入 `__card: "ragCitations"`。

---

## 四、A1.3 · 问答「动作跳转」闭环 + `data-analysis` 口径联动

### 4.1 核心设计（“问明白 → 顺手去办事”）
1. **轻量动作跳转胶囊（`__card: "actionShortcuts"`）**：
   - `knowledge-qa` 根据用户提问语义，在回答尾部按需附加 1~2 个高相关业务动作胶囊（严禁泛滥堆砌）：
     - 问驳回重提流程/案例 → `[📋 查看我的待重提任务]`（点击发送：`帮我查看我被驳回待重提的任务`）
     - 问某类文件填报标准 → `[📝 去发起资料填报]`（点击发送：`我要去填报资料`）
     - 问审核/会签规范 → `[🔍 打开我的待审任务]`（点击发送：`查看待我审核的任务`）
     - 问备案率/缺口/产值口径 → `[📊 查询当前项目备案率]`（点击发送：`帮我查询各项目最新备案率统计`）
   - **安全单路径铁律**：前端点击胶囊**等价于用户发送一条明确指令消息**，完整经过主路由、数据权限校验、按钮权限校验、HITL 授权卡与 Trace 记录，绝不私自直调写接口。
2. **排障问答衔接实时查卡点**：
   - 当申报员问“为什么某节点灰的点不了填报 / 提交不了”时，`knowledge-qa` 先基于手册/FAQ 给出规则解释，同时在动作胶囊提供 `[🔎 查我名下当前在途/卡点台账]`，点击后流转至填报/重提专员定位真实卡点。
3. **问数与知识口径双联动**：
   - 给 `SubAgentRegistry` 中的 `data-analysis` 子 Agent 精准挂载来自 `huaxi-knowledge-mcp` 的 `kb_search` MCP 工具（经 `KnowledgeMcpToolDecorator` 包装）；
   - 更新 `backend/skills/data-analysis/SKILL.md`：当用户问“备案率怎么算顺便查下我负责项目的备案率”或追问“这个指标为什么算未达标、按制度怎么考核”时，可调 `kb_search(kbCodes=["huaxi_metric_guide","huaxi_policy"])` 结合 SQL 实查结果输出“口径依据 + 真实数据 + 制度考核说明”；
   - 主路由提示词明确支持“先口径解释再查数 / 问数同时带口径”的复合协同。

### 4.2 A1.3 任务 Checklist
- [ ] 升级 `knowledge-qa/SKILL.md` 增加 `__card: "actionShortcuts"` 输出规范与 4 类核心跳转指令模板；
- [ ] 前端新增 `ActionShortcutsBar.vue` 组件并在消息流接入点击发消息单路径；
- [ ] `SubAgentRegistry` 为 `data-analysis` 挂载 `kb_search` MCP 工具，并更新 `data-analysis/SKILL.md` 口径与考核联动规则；
- [ ] 跑通 4 条动作跳转 E2E 链路 + 1 条“查口径并查实时数据”复合链路。

---

## 五、A1.4 · MCP/RAG 全链路 Trace 透传与管理员排障联调

### 5.1 核心设计
1. **统一埋点进既有 `TraceSpanStore`**：
   - `KnowledgeMcpToolDecorator`（LLM 推理期调 MCP）与 `KnowledgeMcpGateway`（Java 业务代码调 MCP）在每次调用结束后，均向既有 `TraceSpanStore` 写入 Span 记录：
     - `agentx_trace_tool_span`：记录 `tool_name`（如 `kb_search`）、`duration_ms`、`success`、`error_message`；
     - `agentx_trace_http_span`：记录 `method="MCP"`、`url=<mcp-server-url>`、`short_path="mcp/<serverName>/<toolName>"`、`req_body`（入参 JSON）、`resp_body`（含 `ragTraceId`、命中专库、TopK 文档名与得分的精简 JSON）、`duration_ms`；鉴权头经 `TraceSpanStore` 既有 `SENSITIVE_HEADERS` 规则自动脱敏。
2. **前端 Trace 详情增强**：
   - 在 `frontend/src/views/trace/AgentTraceDetailView.vue` 与 `TraceInspectorPane.vue` 中，对 `short_path` 以 `mcp/` 开头的 Span 做专门高亮展示：直观呈现 **MCP 服务名、工具名、`ragTraceId`（可一键复制去 `real-know-engine` Trace 页深挖）、命中专库、TopK 文档标题与得分、是否低分拒答**。

### 5.2 A1.4 任务 Checklist
- [ ] `KnowledgeMcpToolDecorator` 与 `KnowledgeMcpGateway` 接入 `TraceSpanStore`（确保异常自吞不阻断主流程、凭据 100% 脱敏）；
- [ ] 前端 `AgentTraceDetailView.vue` / `TraceInspectorPane.vue` 支持清晰渲染 MCP 知识检索 Span 与 `ragTraceId`；
- [ ] 管理员实测在链路追踪页点开一次问答会话，核对请求入参、耗时、`ragTraceId` 与命中摘要完整可见。

---

## 六、本阶段独立测试与验收方案

### 6.1 测试矩阵

| 类别 | 测试用例 | 预期结果 |
|---|---|---|
| **MCP 管理页联调** | 在 `McpManageView` 配置 `huaxi-knowledge-mcp`（`STREAMABLE` + `BEARER` + `EXPLICIT`），点击「测试连接」「工具」「重新拉取」 | 测试连接绿灯；工具列表准确展示 `kb_search` / `kb_get_fill_standard` / `kb_list_spaces`；停用/启用下一轮对话热生效 |
| **5 库统一问答** | 分别提问：① 可研批复怎么填及空缺条件；② 特殊文件会签制度；③ 备案率怎么算；④ 节点灰了点不了怎么回事；⑤ 施工图总投资不一致被驳回怎么改 | 均精准路由至 `knowledge-qa`，触发对应 MCP 工具，答复准确且底部展示 `__card: "ragCitations"` 来源角标 |
| **低分拒答红线** | 提问库外完全无关制度（如“公司食堂餐补标准是多少”） | MCP 返回 `lowConfidence=true` / 0 命中，`knowledge-qa` 明确拒答不编造条款 |
| **动作跳转闭环** | 问完 4 类知识后点击对应动作胶囊 | 正确注入指令消息并路由至目标专员（填报/重提/审核/问数），权限与 HITL 卡片机制完整生效 |
| **复合问数口径** | 提问“备案率是怎么算的，顺便帮我查下目前备案率排名前 5 的项目” | 单轮输出官方口径依据（带制度出处）+ SQL 实查前 5 项目数据 |
| **停服熔断降级** | 手动停止 `real-know-engine`（或填错 Token），分别发起知识问答、纯问数 SQL、打开填报/审核 | 知识问答优雅提示“知识库暂不可用”不卡死；纯问数/填报/审核原有核心功能 100% 正常无报错 |
| **Trace 排障核查** | 管理员打开 `AgentTraceDetailView` 查看刚完成的问答会话 | 可见 `mcp/huaxi-knowledge-mcp/kb_*` Span、耗时、`ragTraceId`、命中切片得分，且 `Authorization` 已脱敏 |
| **存量回归** | 抽跑原 4 大子 Agent（问数/首次填报/驳回重提/审核）核心冒烟场景各 2 条 | 无误路由至 `knowledge-qa`，既有交互与卡片零退化 |

### 6.2 阶段准出标准
- 上述 8 类测试全部通过，后端新增单测全绿；
- 回写 [华西RAG引入Agent计划.md](../华西RAG引入Agent计划.md) 状态看板中「02 Agent 阶段一」为 ✅ 已完成。
