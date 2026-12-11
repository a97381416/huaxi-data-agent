# 01 · 知识库独立建库与 MCP 服务计划（`real-know-engine`）

> **所属项目**：`D:\work\llmetor-manage\real-know-engine`（独立知识库引擎 · Spring Boot 3.5.6 + Java 21 + MySQL + ES 8 + LangChain4j，端口 `8019`）  
> **版本**：v2.1（零业务加列元数据架构 + 全文档上传自动切卡 + Apache POI 本地转 MD + 优先落地填报标准试点）  
> **上级总纲**：[华西RAG引入Agent计划.md](../华西RAG引入Agent计划.md) ｜ **原料规范**：[华西独立知识库建设与原料规范.md](../华西独立知识库建设与原料规范.md)  
> **源材料目录**：`D:\work\zrkj-huaxi\code\huaxi-data-agent\docs\知识库\整理好的文档`  
> **核心特征**：**完全脱离 `huaxi-data-agent` 独立开发、独立灌库、独立调试、独立验收**；**零业务表列侵入**；业务侧**只维护全文档、由引擎自动切块绑码**；验收通过后直接向 Agent 交付已就绪的 MCP Streamable HTTP 端点与 5 大华西专库。

---

## 一、目标、核心设计升级与阶段划分

### 1.1 本版关键架构共识（v2.1 拍板）

1. **零业务字段侵入（通用元数据过滤架构）**：
   - **MySQL 侧**：`kb_doc`、`kb_chunk` **不新增任何业务专用列**，切片级所有业务元数据（`bizCode`/`categoryCode`/`bizType`/`stage`/`targetRole`/`sectionPath` 等）统一复用 `kb_chunk` 既有列 `metadata_json`；`kb` 表仅追加 1 个引擎通用字段 `kb_code`（或配置映射）供 MCP 稳定定位专库。
   - **ES 侧**：`kb_chunk` 索引**不新增零散业务顶层字段**，保留原 `metadataJson` 兼容旧链路，仅平滑增量追加 **1 个 ES 8 原生 `flattened` 类型的通用 `metadata` 容器字段**。写入时把 `metadata_json` 解析为对象写入 `metadata`，天然支持对任意动态 key 做毫秒级倒排索引精确过滤（`term`/`terms`），永不发生 mapping 爆炸。
2. **全文档上传自动切块（业务维护极简闭环）**：
   - 不把 Word 离线拆成 162 个零散 `.md` 文档。业务侧永远只维护 **1 份标准全文档（1 条 `kb_doc`）**，通过覆盖上传触发知识库解析管线全自动完成「**本地 POI 转结构化 MD → 复用现有标题层级切片器切出完整标准卡 → 后置元数据增强器自动过滤过渡碎片并绑定 `categoryCode` → 原子清理重建 MySQL/ES 切片**」，天然支持新增、修改、删除类别的自动同步。
3. **三路并行检索能力（精确直查 + 纯语义 + 过滤后语义）**：
   - 同一条 ES 切片同时拥有 `metadata(flattened)` + `vector(dense_vector)` + `content(ik_max_word)`，运行时按入参自由走精确直查短路（`<50ms`）、纯 KNN+BM25 语义混合检索、或 `metadata` 预过滤后再语义混合检索，且精确未命中自动降级语义兜底。
4. **单库样板先行，再扩全量 5 库**：
   - 优先以 [154个文件类别填报标准与范本库.docx](../整理好的文档/154个文件类别填报标准与范本库.docx)（实收 162 类，与 [文档类别的填写标准.json](../文档类别的填写标准.json) 名称 **162/162 精确匹配**）跑通 `huaxi_fill_standard` 专库端到端全链路，验证无误后横向铺开至其余 4 个华西专库。

### 1.2 阶段划分

本计划在 `real-know-engine` 仓库内分 **3 个递进阶段** 闭环交付：

| 阶段 | 阶段名称 | 核心产出 | 独立验收方式 | 状态 |
|---|---|---|---|---|
| **KB-1** | 全文档解析切片升级、通用元数据底盘与纯检索服务 | `WordPoiProcessServiceImpl` 本地转 MD、复用并修复 `MarkdownHeaderParentTextSplitter`、`ChunkMetadataEnricher` 后置绑码、ES `metadata(flattened)` 增量 mapping、`KnowledgeRetrieveService` 三姿势纯检索（零 Chat LLM） | 后端单测 + 真实 `.docx` 转换切片干跑 + Service 级 ES 集成测试（精确直查 <50ms、混合召回+BGE 精排） | ⬜ 待开始 |
| **KB-2** | MCP Server（Streamable HTTP）暴露与协议联调 | 引入 `mcp-core:1.1.0`、`/mcp` 无状态 Servlet 端点、Bearer/X-Api-Key 鉴权 Filter、暴露 `kb_search` / `kb_get_fill_standard` / `kb_list_spaces` 3 个工具 | 单测 + `curl` JSON-RPC 2.0 脚本 + MCP Inspector 交互实测 + `McpClient` 集成自测 | ⬜ 待开始 |
| **KB-3** | 填报标准单库试点验收 → 其余 4 库灌数与 30 题评测 | **KB-3a**：`huaxi_fill_standard` 全文档上传、162 卡切分绑码与覆盖增删改闭环验收；**KB-3b**：其余 5 份文档入 4 库 + 30 题黄金检索冒烟集直打 `/mcp` | 切片完整性抽检 + 覆盖更新回归测试 + 评测脚本直打 `/mcp` 验收 Top3 ≥ 90% 且零串台 | ⬜ 待开始 |

---

## 二、阶段一（KB-1）：全文档解析切片升级、通用元数据底盘与纯检索服务

### 2.1 目标与约束
- **不破坏**现有 `real-know-engine` 的前端问答 SSE 管线、ACL 权限过滤、评测中心、参数实验及已有 PDF（MinerU）解析能力。
- **MySQL 零业务加列、ES 零业务硬编码字段**：仅通过通用 `metadata_json` → ES `metadata(flattened)` 实现任意业务元数据精确过滤与组合检索。
- **纯检索编排零 Chat LLM 消耗**：`KnowledgeRetrieveService` 只走 ES 过滤 / KNN + BM25 + 父子回溯 + RRF + BGE 精排，严禁调用任何对话大模型。

### 2.2 全文档解析 → 标题切分 → 元数据增强管线设计

以首个试点文档 `154个文件类别填报标准与范本库.docx` 为例（经核对 `word/styles.xml`：H1=6个、H2=52个、H3=178个含162张填报卡、TOC目录=9行、卡片纯文本 496~701 字全部 <1000 字），端到端数据流如下：

```text
用户维护【1份 Word 全文档】（新增/修改/删除类别后直接覆盖上传，文档列表始终只有 1 条 kb_doc）
                                       |
                                       v
┌──────────────────────────────────────────────────────────────────────────────┐
│ Step 1: WordPoiProcessServiceImpl（本地 Apache POI，mineru.word-mode=poi）    │
│  · 读取 word/styles.xml 的 outlineLvl & styleName，纯本地 <200ms 零外网依赖    │
│  · 封面碎行（第一个 heading 前） & toc 1/2 目录样式 ──► 直接跳过丢弃           │
│  · heading 1 / 2 / 3 ───────────────────────────────► 精准输出 # / ## / ###   │
│  · 原生 Word 表格 ──────────────────────────────────► 精准输出标准 MD 表格    │
│  · 内嵌示意图（可选）───────────────────────────────► 上传 MinIO 写直链/忽略  │
└──────────────────────────────────────┬───────────────────────────────────────┘
                                       | 干净结构化 Markdown（存 MinIO 供预览）
                                       v
┌──────────────────────────────────────────────────────────────────────────────┐
│ Step 2: 复用现有 MarkdownHeaderParentTextSplitter（按标题层级切分）           │
│  · 库级配置：splitMode="按标题层级", titleLevel=3, chunkSize=1500, parentChild=0│
│  · 标题栈（headerStack）自动为每块写入 title / subtitle / subsubtitle         │
│  · 162 张卡（500~1000字）全部 <=1500 整卡不腰斩；超长汇总表自动走父子分段保底 │
│  · 修复源码1处Bug：无正文父标题合并子标题时同步更新 metadata 避免丢 subsubtitle│
└──────────────────────────────────────┬───────────────────────────────────────┘
                                       | List<TextSegment>（自带三级标题路径）
                                       v
┌──────────────────────────────────────────────────────────────────────────────┐
│ Step 3: 新增可插拔后置器 ChunkMetadataEnricher（挂在 DocumentSplitService）   │
│  · 过滤容器型 H1/H2 下的短过渡碎块（如 <50字“本阶段共14项材料...”），不污 ES  │
│  · 完整保留实心内容型 H1/H2（如“暂缺与不涉及怎么选”“自查清单”“常见疑问”）   │
│  · 自动识别填报卡（subsubtitle 匹配 "第(\d+)类\s+(.+)" 或显式 [code:xxx]）：   │
│     - 提取 categoryName & stage（来自 subtitle）                              │
│     - 按字典映射补齐 categoryCode / bizCode（162/162 精确命中）               │
│     - 写入 metadata：bizCode, categoryCode, categoryName, stage,             │
│                      bizType, targetRole, sectionPath                        │
│     - 正文顶部补面包屑：【项目前期手续 > 第7类 立项批复（file_100001_002_3）】│
└──────────────────────────────────────┬───────────────────────────────────────┘
                                       |
                                       v
┌──────────────────────────────────────────────────────────────────────────────┐
│ Step 4: 原子覆盖重建落库（同一 docId 下先清旧 chunk & ES 向量，再批量落库）   │
│  · MySQL kb_chunk：不加业务列，元数据全存已有列 metadata_json                 │
│  · ES kb_chunk：仅增 1 个通用 flattened 字段 metadata（自动为动态 key 建索引）│
└──────────────────────────────────────────────────────────────────────────────┘
```

#### 1) Word 转 MD 选型与实现（`WordPoiProcessServiceImpl`）
- 项目 `pom.xml` 已自带 `org.apache.poi:poi-ooxml:5.4.1` 与 `poi-scratchpad:5.4.1`，**零新增第三方依赖**。
- 新增 `com.knowengine.kb.pipeline.convert.impl.WordPoiProcessServiceImpl`（`@ConditionalOnProperty(prefix = "mineru", name = "word-mode", havingValue = "poi", matchIfMissing = true)`），与现有 `WordApiProcessServiceImpl`（`havingValue = "api"`）互斥切换，PDF 依然由 `PdfApiProcessServiceImpl` 走 MinerU 处理：
  - 遍历 `XWPFDocument.getBodyElements()` 按原文顺序处理段落与表格；
  - 通过样式定义（`styles.xml` 的 `outlineLvl` 或 `Heading 1~6` / `标题 1~6`）准确映射 `#` ~ `######`；
  - 识别 `toc` / `目录` 样式直接跳过；跳过文档首个标题前的无意义封面碎行；
  - 将 `XWPFTable` 原生转为标准 Markdown 表格（处理单元格内换行与竖线转义），杜绝跨页表格断裂；
  - 兼容 `.doc`（若遇到老格式用 HWPF 降级或提示另存为 `.docx`）。
- 同步在 `application.yml` 将 `mineru.word-mode` 默认切换为 `poi`（可随时按配置切回 `api`）。

#### 2) 现有标题切分器复用与 1 处小 Bug 修复
- **直接复用** `com.knowengine.kb.pipeline.split.splitter.MarkdownHeaderParentTextSplitter`：
  - **修复缺陷**：`aggregateLinesToChunks()` 中当上一段以 `#` 开头且层级浅于当前段、执行“标题贴正文”合并时，同步将 `last.setMetadata(line.getMetadata())`（保留最深层标题路径），防止“无正文父标题 + 子标题”组合丢失 `subsubtitle`。
  - **超长保护**：`huaxi_fill_standard` 库配 `splitMode = "按标题层级"`、`titleLevel = 3`、`chunkSize = 1500`、`parentChild = 0`，既保证 162 张标准卡全部整卡保留，又能让超过 1500 字的汇总大表自动触发内置父子分段（父段 `skipEmbedding=1`，子段指向 `parentChunkId`）。

#### 3) 可插拔后置处理器 `ChunkMetadataEnricher`（及文档覆盖更新支持）
- 在 `DocumentSplitService#split(Long docId)` 中，紧跟 `splitter.split(...)` / `ParentChildPostProcessor` 之后增加后置增强链 `ChunkMetadataEnricher`（按知识库 `kbCode` 或通用规则策略路由，对其他老知识库默认透传零影响）：
  - **过渡碎块过滤器**：丢弃无表格且剥去标题行后正文 `< 50` 字的容器型过渡导语块（如“本节按统一栏目编写...”“本阶段共 14 项材料...”），避免污染 ES 向量空间；同时完整保留有实质内容的实心 H1/H2（如第一章各节、第四章自查清单、第五章常见疑问）。
  - **元数据提取与字典映射**：
    - 支持两种绑码来源（优先级从高到低）：① 标题或卡片首行显式标注 `[code:file_xxx]`（方便未来业务人员新增第 163 类时直接自维护）；② 按类别名称自动查可热加载的类别编码字典（初始加载华西 162 类 `category_code` 映射表，后续支持接口/配置刷新）；
    - 将提取结果写入 `TextSegment.metadata()`：`bizCode`、`categoryCode`、`categoryName`、`stage`、`bizType`、`targetRole`、`sectionPath`、`cardNo` 等；
    - `DocumentSplitService#persistChunks` 原有逻辑已自动将全部 `metadata` 序列化写入 `kb_chunk.metadata_json`！
  - **文档覆盖更新端点**：在现有文档管理能力上补充/完善“按 `docId` 或 `(kbCode, docName)` 覆盖上传新版本文件并自动触发 `CONVERT → SPLIT → VECTOR_STORE`”的闭环（先删旧 `kb_chunk` + ES `removeByDocId`，再写入新切片并重新向量化，确保增/删/改类别一键原子生效）。

### 2.3 数据与 ES 索引变更清单（零业务加列）

```text
+----------------------------------+       +---------------------------------------------+
|        MySQL: kb_chunk           |       |           ES Index: kb_chunk                |
|  (零新增业务列！直接复用现成列)    |       |  (零新增业务顶层列！仅增1个通用 flattened)   |
+----------------------------------+       +---------------------------------------------+
| id            (雪花ID)            | ----> | _id / chunkId  (keyword)                    |
| doc_id                           | ----> | documentId     (keyword)                    |
| title                            | ----> | title          (keyword)                    |
| content                          | ----> | content        (text, ik_max_word 分词)      |
| enabled                          | ----> | enabled / docEnabled (integer)              |
| metadata_json (TEXT, 已有字段!)   | --+   | vector         (dense_vector, 余弦相似度)    |
|  '{"bizCode":"file_100001_002_3",|   |   | metadataJson   (text, index:false 兼容旧版)  |
|    "categoryCode":"file_..._3",  |   +-> | metadata       (flattened, 自动建倒排索引!)  |
|    "bizType":"FILL_STANDARD",    |       |   ├─ metadata.bizCode       -> 精确 term    |
|    "stage":"项目前期手续",       |       |   ├─ metadata.categoryCode  -> 精确 term    |
|    "targetRole":"DECLARANT",     |       |   ├─ metadata.bizType       -> 精确 term    |
|    "sectionPath":"第二章>..."}'  |       |   ├─ metadata.stage         -> 精确 term    |
+----------------------------------+       |   └─ metadata.<未来任意key> -> 零改造支持！  |
                                           +---------------------------------------------+
```

1. **MySQL 变更（极简幂等 DDL）**：
   - `kb` 表追加 **1 个通用列**：`kb_code VARCHAR(64) NULL` + 唯一索引 `uk_kb_code`（老知识库可为 NULL 不影响存量；华西 5 大专库填固定编码）。
   - `kb_doc` 表：**不新增任何列**！
   - `kb_chunk` 表：**不新增任何列**！完全复用现有 `metadata_json` 存储全部切片级与业务级元数据。
2. **Elasticsearch `kb_chunk` Mapping 增量更新**：
   - 在 `VectorStoreServiceImpl#ensureIndex()` 中：
     - 新建索引时增加 `.properties("metadata", p -> p.flattened(f -> f))`；
     - 已存在索引时自动执行幂等 `PUT /kb_chunk/_mapping` 追加 `metadata`（`flattened`）字段，**无需删索引重建**。
   - 在 `VectorStoreServiceImpl#indexOperation(...)` 写入 ES 文档时：
     - 继续写入 `metadataJson` 字符串（保持老代码 100% 兼容）；
     - 同步将 `seg.getMetadataJson()` 反序列化为 `Map<String, Object>` 写入 `source.put("metadata", metadataMap)`（若 `kb.kbCode` 非空可一并补入 `metadata.kbCode`）。

### 2.4 三姿势纯检索架构与核心后端改造清单

```text
                            用户 / Agent 经 MCP 发起检索
                                     |
          +--------------------------+--------------------------+
          |                          |                          |
          v                          v                          v
  【姿势 A：精确 code 直查】   【姿势 B：纯自然语言语义问】 【姿势 C：元数据过滤 + 语义检索】
  例：填报页点“📖 标准”       例：“立项批复怎么填写？”     例：“前期手续里哪类要签到表？”
  条件：categoryCode 非空     条件：仅传 query             条件：query + metadata filter
          |                          |                          |
          v                          v                          v
  ES 精确直查短路通道          KNN 语义向量 + BM25 关键词     ES Pre-Filter 先筛 metadata
  filter:                      (全专库混合召回 + 父子回溯)    (stage/bizType/targetRole)
   term(kbId)                                                 再在子集内跑 KNN + BM25
   term(metadata.bizCode)            |                          |
  跳过 Embedding & 精排！            v                          v
          |                    RRF 融合 + BGE 精排            RRF 融合 + BGE 精排
          v                          |                          |
   < 50ms 毫秒级直出唯一卡            v                          v
   (若未命中自动降级姿势 B)     TopK 高相关片段 + 引用路径     高精准范围命中 + 引用路径
```

- **涉及现有文件**：
  - `com.knowengine.kb.kb.entity.Kb`（仅新增通用 `kbCode` 字段）
  - `com.knowengine.kb.pipeline.convert.impl.WordPoiProcessServiceImpl`（新增本地 POI `.docx → MD` 实现，`mineru.word-mode=poi`）
  - `com.knowengine.kb.pipeline.split.splitter.MarkdownHeaderParentTextSplitter`（修复无正文父标题合并子标题时覆盖 `metadata` 的 1 处小 Bug）
  - `com.knowengine.kb.pipeline.split.DocumentSplitService`（切片后挂载可插拔 `ChunkMetadataEnricher`）
  - `com.knowengine.kb.pipeline.vector.VectorStoreServiceImpl`（mapping 增量追加 `metadata(flattened)` + 写入时把 `metadataJson` 反序列化写入 `metadata`）
  - `com.knowengine.splitter.ai.rag.entity.RetrievalRequest`（扩展支持 `List<Long> kbIds` 与通用 `Map<String, Object> metadataFilters`——支持单值精确匹配与 `List` 多值 `terms` 匹配，例如 `targetRole -> ["DECLARANT", "ALL"]`）
  - `com.knowengine.splitter.ai.rag.service.data.KnowledgeElasticsearchRetrievalService`：
    - 在 `enabledFilter` 中支持多 `kbId` `terms` 过滤 + 通用 `metadata.<key>` 精确 `term`/`terms` 过滤（同时作用于 KNN `filter` 与 BM25 `filter`）；
    - 新增按 `kbId + metadata.bizCode`（兼容 `metadata.categoryCode`）精确直查 ES 方法，跳过 Embedding 与精排直接返回整卡；
    - 在 `toContent` 中把 ES `source.get("metadata")` 透传进 LangChain4j `Content` 的 `Metadata`，供上层组装出参引用。
- **新增核心类**：
  - `com.knowengine.kb.pipeline.split.enricher.ChunkMetadataEnricher`（及填报标准卡/案例卡/制度/FAQ 策略实现 + 过滤短过渡碎块逻辑）
  - `com.knowengine.mcp.retrieve.KnowledgeRetrieveService`（纯检索编排核心服务，零 Chat LLM）：
    - `search(KbSearchQuery)`：解析 `kbCodes → kbIds` → 组装 `metadataFilters`（如 `bizCode`、`bizType`、`stage`、`targetRole -> [role, "ALL"]` 及扩展 `filters`）→ 调 `KnowledgeElasticsearchRetrievalService`（KNN + BM25 + 父子回溯）→ 复用 `RrfReranker` + `BgeModelReranker` / `FusionRerankStrategy` → 计算 `lowConfidence` → 生成 `ragTraceId` 落盘（`source=MCP_RETRIEVE`）→ 返回统一结构化结果。
    - `getFillStandard(categoryCode, categoryName, includeCases, caseTopK)`：
      1. 定位 `huaxi_fill_standard` 专库；
      2. 若 `categoryCode` 非空，优先走 **姿势 A：ES `term(kbId) + term(metadata.bizCode=categoryCode) + term(enabled=1) + term(docEnabled=1)` 精确直查短路**（`<50ms` 返回完整标准卡，零串台）；
      3. 若精确未命中或仅传 `categoryName`，自动降级 **姿势 B：`huaxi_fill_standard` 混合检索 + 精排取 Top1**；
      4. 若 `includeCases=true`，同步以标准卡 `categoryCode` + 类别名称检索 `huaxi_casebook`（优先 `metadata.categoryCode` 过滤 + 语义补充）召回 Top `caseTopK` 同类驳回/批注案例卡。
    - `listSpaces()`：查询 `status=1` 且 `kb_code IS NOT NULL` 的专库清单及文档/切片聚合数。
  - **文档覆盖上传/重刷端点**（供管理端页面与 KB-3 自动化脚本复用）：支持按 `(kbCode, docName)` 幂等覆盖上传原始 `.docx/.xlsx/.md` 文件并自动重走全管线，同步清理旧切片与旧向量。

### 2.5 KB-1 任务 Checklist
- [ ] 执行极简 MySQL 增量 DDL（仅 `kb.kb_code` + 唯一索引，`kb_doc`/`kb_chunk` 不加业务列）；
- [ ] 实现 `WordPoiProcessServiceImpl`（`mineru.word-mode=poi`），用真实 `154个文件类别填报标准与范本库.docx` 实测转换产出干净 `#/##/###` 与 Markdown 表格、无封面无目录；
- [ ] 修复 `MarkdownHeaderParentTextSplitter` 无正文父标题合并 metadata 隐患，并实现 `ChunkMetadataEnricher`（去短过渡碎块 + 填报标准 162 类自动绑 `categoryCode`/`bizCode`/`stage` + 正文路径面包屑）；
- [ ] 更新 `VectorStoreServiceImpl` 增量追加 ES `metadata(flattened)` mapping 并在写入时自动透传 `metadata` 对象；
- [ ] 扩展 `KnowledgeElasticsearchRetrievalService` 支持多 `kbIds`、通用 `metadata.<key>` 过滤与 `metadata.bizCode` 精确直查短路；
- [ ] 实现 `KnowledgeRetrieveService`（覆盖 A/B/C 三姿势检索、精确未命中自动降级语义、复用 RRF+BGE、`ragTraceId` 落库，确认零 Chat LLM 调用）；
- [ ] 补齐文档覆盖上传自动重刷接口及 `WordPoiProcessServiceTest` / `KnowledgeRetrieveServiceTest` 单测与 ES 集成测试。

---

## 三、阶段二（KB-2）：MCP Server（Streamable HTTP）暴露与独立调试

### 3.1 技术选型（零冲突、协议版本锁死）
- `real-know-engine` 基于 Spring Boot 3.5.6 + LangChain4j 1.11.0，**不引入 Spring AI 全家桶**，避免与 LangChain4j 产生任何 Bean/依赖冲突。
- 直接在 `real-know-engine/backend/pom.xml` 引入与 `huaxi-data-agent` **完全一致的官方 MCP Java SDK**：
  ```xml
  <dependency>
      <groupId>io.modelcontextprotocol.sdk</groupId>
      <artifactId>mcp-core</artifactId>
      <version>1.1.0</version>
  </dependency>
  ```
- 采用 **`HttpServletStatelessServerTransport`（Stateless Streamable HTTP）** 通过 Spring Boot `ServletRegistrationBean` 挂载到 `/mcp`：
  - 天然无状态，避免多节点 `Mcp-Session-Id` 漂移与重启后客户端旧 Session 失效问题；
  - 与 `huaxi-data-agent` 侧 `HttpClientStreamableHttpTransport`（同为 `mcp-core:1.1.0`）100% 协议兼容。

### 3.2 MCP 服务端模块设计与改造清单

- **新增配置段（`application.yml` / `application-local.yml`）**：
  ```yaml
  rke:
    mcp:
      enabled: true
      endpoint: /mcp
      api-key: ${RKE_MCP_API_KEY:}        # 真实密钥配在 application-local.yml 或环境变量
      allowed-origins: "*"                # 内网服务调用可按需放宽或配置白名单
      default-top-k: 5
      low-confidence-threshold: 0.35
  ```
- **新增代码包 `com.knowengine.mcp`**：
  1. `McpServerProperties`：绑定 `rke.mcp.*` 配置；
  2. `McpApiKeyAuthFilter` + `FilterRegistrationBean`（拦截 `/mcp`）：
     - 从 `Authorization: Bearer <token>` 或 `X-Api-Key: <token>` 提取密钥，采用常量时间比对（`MessageDigest.isEqual`）；
     - `api-key` 未配置时启动告警且默认拒访（防裸奔）；鉴权失败返回 HTTP `401` 标准 JSON 错误体；
     - 同步在 `SaTokenConfig` 的 `excludePathPatterns` 显式加入 `/mcp`，保持鉴权边界清晰；
  3. `KnowledgeMcpToolSpecs`：构建 3 个 `McpServerFeatures.SyncToolSpecification`（严格对齐总纲第三章契约，保持外部入参/出参零破坏性兼容）：
     - `kb_search`（支持 `query`、`kbCodes`、`bizCode`、`bizType`、`targetRole`、`filters` 可选通用元数据过滤、`topK`、`minScore`）
     - `kb_get_fill_standard`（明确 `categoryCode` / `categoryName` / `includeCases` / `caseTopK` Schema）
     - `kb_list_spaces`（无必填参数）
     - 所有 Tool Handler 统一捕获业务/ES 异常，返回 `CallToolResult(isError=true, content=友好错误JSON)`，不泄露堆栈；
  4. `McpServerConfig`：
     - 构造 `HttpServletStatelessServerTransport.builder().messageEndpoint("/mcp").securityValidator(...).build()`（⚠️ 显式配置 `ServerTransportSecurityValidator`，防止内网 IP/Docker 服务名请求被默认 DNS-Rebinding 校验拦截）；
     - 使用 `McpServer.sync(transport).serverInfo("real-know-engine-mcp", "1.0.0").capabilities(ServerCapabilities.builder().tools(false).build()).tools(...).build()` 注册工具；
     - 通过 `ServletRegistrationBean` 挂载 `/mcp` Servlet。

### 3.3 KB-2 独立调试与协议验证方案（完全不依赖 Agent）

1. **鉴权测试（`curl` / MockMvc）**：
   - 无 Header 调 `POST http://localhost:8019/mcp` → 必返 HTTP `401`；
   - 错误 Bearer Token → 必返 HTTP `401`；
   - 正确 `Authorization: Bearer <key>` 或 `X-Api-Key: <key>` → 正常进入 MCP 协议栈。
2. **标准 MCP JSON-RPC 2.0 握手与工具列表验证**：
   - `initialize` 请求：返回 `serverInfo.name = "real-know-engine-mcp"` 与 `capabilities.tools`；
   - `tools/list` 请求：准确返回 `kb_search`、`kb_get_fill_standard`、`kb_list_spaces` 三个工具及完整 `inputSchema`；
   - `tools/call` 请求：分别调用 3 个工具，校验响应为合规 `content[0].type="text"` 且 JSON 反序列化完全符合总纲契约。
3. **MCP Inspector 可视化联调 + Java `McpClient` 集成自测**：
   - 启动 `npx @modelcontextprotocol/inspector`（选择 Streamable HTTP，填 `http://localhost:8019/mcp` 与 Bearer Header），人工点测三个工具的入参表单与返回 JSON；
   - 在 `real-know-engine` 的 `src/test` 中直接用 `mcp-core:1.1.0` 的 `HttpClientStreamableHttpTransport` 编写端到端 `McpServerIntegrationTest`，验证 `initialize → listTools → callTool` 全链路跑通。

### 3.4 KB-2 任务 Checklist
- [ ] `pom.xml` 引入 `io.modelcontextprotocol.sdk:mcp-core:1.1.0`，确认与 LangChain4j 无依赖冲突且项目正常启动；
- [ ] 实现 `McpApiKeyAuthFilter` 并在 `SaTokenConfig` 放行 `/mcp`；
- [ ] 实现 `McpServerConfig`（无状态 Streamable HTTP + `SecurityValidator` 适配）与 `KnowledgeMcpToolSpecs`（3 个工具）；
- [ ] 通过 `McpServerIntegrationTest`（官方 `HttpClientStreamableHttpTransport` 自测）+ MCP Inspector 实测验收。

---

## 四、阶段三（KB-3）：填报标准单库试点 → 全量 5 库灌数与检索评测

采用 **“KB-3a 单库样板先行验收 → KB-3b 其余 4 库横向推广 + 30 题黄金评测”** 两步走策略，风险最小、反馈最快。

### 4.1 KB-3a（首个试点）：`huaxi_fill_standard` 填报标准全文档闭环

- **目标文档**：[154个文件类别填报标准与范本库.docx](../整理好的文档/154个文件类别填报标准与范本库.docx)（直接以 **1 份全文档**上传，不拆成 162 个零散 `.md` 文件）。
- **字典映射来源**：[文档类别的填写标准.json](../文档类别的填写标准.json)（实测 162 项标题与 JSON `name` **162/162 100% 精确匹配**）。
- **专库配置**：
  - `kb_code = "huaxi_fill_standard"`
  - `splitMode = "按标题层级"`、`titleLevel = 3`、`chunkSize = 1500`、`parentChild = 0`
- **试点验收项（全部通过后再扩其他 4 库）**：
  1. **文档列表整洁度**：该库下仅 **1 条 `kb_doc`**，自动切出约 **180~190 个高质量 `kb_chunk`**（162 张完整填报标准卡 + 第一章通用规则 + 第三章 16 张业务表说明 + 第四/五章自查与常见疑问；无封面碎块、无目录块、无过渡废话块）；
  2. **绑定完整性**：162 张填报卡的 `metadata_json` 与 ES `metadata` 中 `categoryCode` / `bizCode` 映射率 **100%**，抽检底部的“关键要素示例” Markdown 表格完整不断裂；
  3. **三姿势实测**：
     - 姿势 A：调 `kb_get_fill_standard(categoryCode="file_100001_002_3")` → `<50ms` 精准直出「第 7 类 立项批复」整卡，零串台；
     - 姿势 B：调 `kb_search(query="立项批复怎么填写？")` 与 `kb_search(query="暂缺和不涉及怎么选？")` → Top1 分别精准命中对应标准卡与第一章第 4 节；
     - 姿势 C：调 `kb_search(query="哪类材料需要附签到表", filters={"stage": "项目前期手续"})` → 精准限定前期手续范围内命中会议纪要类；
  4. **全文档运维回归**：模拟在 Word 中**修改 1 类文案 + 新增 1 类 + 删除 1 类**后重新覆盖上传，验证旧切片自动清除、新切片与新 `code` 立即生效、被删类别检索不到任何残留。

### 4.2 KB-3b（全量扩展）：其余 5 份源文档 → 4 大专库入库规则

同样遵循“**业务维护原文档 + 引擎解析切块 + 统一写入 `metadata(flattened)`**”原则：

| 专库 `kbCode` | 源文档（整文档维护） | 自动切分与元数据增强规则 | 推荐切片参数与核心 `metadata` 键 |
|---|---|---|---|
| `huaxi_fill_standard` *(KB-3a 试点)* | `154个文件类别填报标准与范本库.docx` | POI 转 MD（去封面/目录）→ 按 H3 整卡切分 → 自动匹配 162 类 `categoryCode` + 保留通用章节 | `按标题层级(level=3, size=1500)`；`bizCode`/`categoryCode`/`stage`/`bizType=FILL_STANDARD\|FILL_GUIDE_GENERAL`/`targetRole` |
| `huaxi_casebook` | `脱敏沉淀的驳回批注预警案例库.docx` | POI 转 MD → 按案例标题层级切分为**一案例一切片**（整卡保留“现象→根因→整改→示范话术”），增强器提取案例编号（`R-*`/`A-*`/`W-*`）与关联 `categoryCode`/`issueType` | `按标题层级(size=1500)`；`bizCode=caseId`/`categoryCode`/`issueType`/`bizType=CASE_REJECT\|CASE_ANNOTATION\|CASE_WARNING` |
| `huaxi_policy` | `集团工程项管制度与红头文件.docx` | POI 转 MD（章→节→条）→ 开启父子分块，每切片前置路径头 `[《办法》>第三章>第十二条]`；审批矩阵表格完整保留 | `按标题层级 + parentChild=1`；`bizCode=条文号`/`bizType=POLICY`/`sectionPath` |
| `huaxi_metric_guide` | `业务指标口径与业务表填报说明.docx` | POI 转 MD → 按指标主题小节切分，保护 Markdown 表格不断裂 | `按标题层级(size=1500)`；`bizCode=主题码`/`bizType=METRIC_GUIDE` |
| `huaxi_manual_faq` | `华西项管工程项目管理平台1.0培训手册.docx` + `平台FAQ文档.xlsx` | 培训手册走 POI 按“角色×任务”整块切分并标注 `targetRole`；Excel FAQ 复用现有 `ExcelProcessServiceImpl` 增强为单条一卡 QA 切片（标准问+相似问+标准答+出处） | 手册 `按标题层级(size=1500)`，FAQ 单条一卡；`bizCode=任务码\|FAQ-xxx`/`bizType=MANUAL\|FAQ`/`targetRole` |

### 4.3 运维与自动化评测脚本（`scripts/kb-ingest/`）
- 不再做“拆碎成 162 个零散 md 文件”的一次性脏脚本，而是提供轻量可重复运维与评测工具集：
  1. `sync_docs_to_rke.py`：一键创建/初始化 5 大华西专库（固定 `kb_code` 与切片参数），并将 6 份原始 Word/Excel **整文档覆盖上传**到 `real-know-engine`，轮询等待 `VECTOR_STORED` 并输出入库汇总与 `categoryCode` 映射率审计报告；
  2. `eval_mcp_smoke.py`：加载 **30 题黄金检索冒烟集**（5 大专库 × 每库 6 题，覆盖精确编码查、模糊简称查、阶段预过滤+语义查、口语 FAQ 查、短 PM 驳回意见查案例、红头制度条款查、反例无命中拒答测试），**直接通过 MCP `/mcp` 的 `tools/call` 发起评测**，输出命中率、耗时分布、低分边界报告与错题清单。

### 4.4 KB-3 任务 Checklist
- [ ] **KB-3a**：在 `real-know-engine` 创建 `huaxi_fill_standard` 专库，上传 1 份原始 `154个文件类别填报标准与范本库.docx` 全文档，验证 162 张标准卡完整度、100% 绑码率、A/B/C 三姿势检索及覆盖更新增删改闭环；
- [ ] **KB-3b**：配置其余 4 大华西专库并上传其余 5 份原始文档完成全量向量化；
- [ ] 在 `real-know-engine` 前端切片管理页抽检 5 个库的切片完整性（表格无断裂、标准卡无串台、无目录/过渡垃圾块、FAQ 一问一答清晰）；
- [ ] 整理 30 题黄金检索冒烟集（含 3~5 题库外无答案拒答用例），运行 `eval_mcp_smoke.py` 直打 `/mcp` 并调优各库 `topK` / `minScore` / `fusion-floor`。

---

## 五、本计划最终验收门禁（交付给 Agent 前的准出标准）

1. **架构与维护门禁**：
   - MySQL `kb_doc`/`kb_chunk` **零业务专用加列**，ES `kb_chunk` 仅增通用 `metadata(flattened)` 容器字段；
   - `huaxi_fill_standard` 保持 **1 份全文档**形态，实测 Word 增/删/改类别后重新覆盖上传能自动同步生效且无残留脏切片。
2. **协议与鉴权门禁**：
   - 无 Key / 错 Key 访问 `/mcp` 100% 返回 HTTP `401`；
   - `McpServerIntegrationTest`（使用 `io.modelcontextprotocol.sdk:mcp-core:1.1.0` 客户端）与 MCP Inspector 均能稳定调用 `kb_list_spaces`、`kb_get_fill_standard`、`kb_search`，且全程**零 Chat LLM Token 消耗**。
3. **数据质量门禁**：
   - 5 大专库全部 `VECTOR_STORED`，162 类标准卡 `categoryCode` 映射率 100% 审计确认，不同类别间**零串台**、表格不断裂；
   - `kb_get_fill_standard(categoryCode=...)` 精确直查平均响应耗时 **< 50ms**，且自然语言提问（如“立项批复怎么填”）同步可由语义+BM25 混合检索精准命中。
4. **检索效果门禁**：
   - 30 题黄金冒烟集经 MCP `tools/call` 实测：**Top3 命中率 ≥ 90%**，库外无关问题正确标记 `lowConfidence = true`；
   - 每次 MCP 检索都在 `real-know-engine` 侧生成可追溯的 `ragTraceId`。
5. **交付物清单**：
   - 已部署运行的 `real-know-engine` MCP 端点 URL（如 `http://<host>:8019/mcp`）与测试/生产 `Bearer Token`；
   - 一键同步与评测脚本 `scripts/kb-ingest/` 及 30 题黄金评测报告；
   - 回写 [华西RAG引入Agent计划.md](../华西RAG引入Agent计划.md) 状态看板中「01 知识库独立建库与 MCP 服务计划」为 ✅ 已完成。
