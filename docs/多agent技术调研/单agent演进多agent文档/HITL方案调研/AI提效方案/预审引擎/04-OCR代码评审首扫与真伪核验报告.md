# 04 - OCR 代码评审首扫与真伪核验报告

> 日期：2026-12-04　工具：open-code-review v1.14.8（`ocr` CLI）　模型：GLM-5.3-Flash（智谱 Coding 端点）
> OCR 会话 ID：`7e0a5b1a-4f11-4e84-ad4a-38281e7b4d7a`

## 1. 本次扫描概况

| 项 | 值 |
|---|---|
| 命令 | `ocr scan --path <4个文件> --background "<预审引擎业务背景>"` |
| 范围 | `ReviewRuleService.java`(1269行) / `SealAndOcrEngine.java`(809行) / `EntryPrecheckPipeline.java`(658行) / `ReviewRuleManageView.vue`(1505行)，共 +4241 行新增代码 |
| 产出 | 34 条评论：**high 9 / medium 11 / low 14** |
| 消耗 | ~61.6 万 token（输入 50.8 万 + 输出 10.8 万），11 分 59 秒 |
| 后续核验 | 20 条 high/medium 逐条人工读代码核验：**17 条完全属实，3 条部分属实，0 条误报** |

复跑/导出命令（完整结果可随时重看）：

```bash
ocr session comments 7e0a5b1a-4f11-4e84-ad4a-38281e7b4d7a          # 只看评论
ocr session comments --severity critical,high 7e0a5b1a-4f11-4e84-ad4a-38281e7b4d7a
ocr session export 7e0a5b1a-4f11-4e84-ad4a-38281e7b4d7a -o review.html
ocr viewer                                                          # 浏览器可视化复盘
```

## 2. 真伪核验判定表（20 条 high/medium）

### SealAndOcrEngine.java（6 条，全部属实）

| ID | 位置 | 判定 | 关键证据 |
|---|---|---|---|
| H1 | :287 | ✅ | 红线 2 用 `noneMatch`（288）、红线 1 用 `anyMatch`（254）；seals 的 pageNo 经 `asInt(0)` 解析零过滤（594），VLM 幻觉页码/0 页码时两红线对同一坏输入行为完全相反 |
| H2 | :451 | ✅（比报告更严重） | `anyBatchFullMatch` 短路后 `finalMissing` 保持空（456-457），合并逻辑只在 else 分支（461-482）；PASSED 分支还硬编码 `missingTargets(List.of())`（408）二次抹掉缺章事实 |
| H3 | :539 | ✅ | 541 行双向 `contains`，归一化仅 `trim()`（537），无最小长度约束；OCR 截断出的泛化短名（"有限公司"）可反向命中长目标名 |
| M1 | :690 | ✅* | 691/694 直接拼接零中和，存在提示注入面；*输入源为规则配置（管理员可编辑），威胁等级取决于规则编辑权限边界 |
| M2 | :566 | ✅ | pageTexts 只滤 `>0`（569），seals 完全不滤（594）；幻觉页码可污染最终 OCR 正文 |
| M3 | :119 | ✅* | 选页上限全来自 `opts`（KeyPageSelector:82-83），编排层无本地截断，`HARD_MAX_IMAGES_PER_BATCH=4` 只管单批（161）；*Javadoc 原文是"默认选页上限"，比 OCR 引述的"硬兜底"温和，但结构性缺口属实 |

### ReviewRuleService.java（6 条，全部属实）

| ID | 位置 | 判定 | 关键证据 |
|---|---|---|---|
| H4 | :517 | ✅ | `GenericRule.level` 无默认值无判空（dto:26），`Set.of.contains(null)` NPE（517）；1084/1087 同样裸奔（Jackson 显式 null 覆盖字段默认值）；文件内 1112-1113、1120-1122 已有正确判空范式可参照 |
| H5 | :594 | ✅ | `extractGeneratedId` 两分支返回 null（1019-1021、1028），597 行 `id.equals` NPE；596 行单条回读走全表 `listSuggestions("ALL")` |
| H6 | :326 | ✅ | `parseConfig` 失败静默返回空配置（1132-1135），publishRule 326 行据此把空快照写入生效列并置 ENABLED（336-344） |
| H7 | :1009 | ✅ | `BIGSERIAL`/`ON CONFLICT`/`ILIKE`/`::text`/`ADD COLUMN IF NOT EXISTS`（98、120、127、167、195、229、464、534）全部不受 `postgres` 标志保护；`detectPostgres` 吞异常返回 false（1013-1015）；构造器内同步执行 DDL 无事务 |
| M4 | :269 | ✅ | 269 行接受任意 scopeType；230、621、737、760、802 全硬编码 `'GLOBAL'/'*'`——非 GLOBAL 规则成列表不可见、永不生效的僵尸数据 |
| M5 | :546 | ✅ | listSuggestions 无 LIMIT 无 WHERE（548-552）内存过滤（555）；listRules 同模式且每行带两个相关子查询 |

### EntryPrecheckPipeline.java（4 条，全部属实）

| ID | 位置 | 判定 | 关键证据 |
|---|---|---|---|
| H8 | :241 | ✅ | 空 url 时 `failureReason=null` → `isSuccess()=true`（HuaxiFileFetchService:45-47、77），守卫漏掉"成功但文件列表为空"，占位 MD5 继续查缓存/解析抛 NPE |
| M6 | :431 | ✅ | 占位 `MD5_EMPTY`/`MD5_CONFIDENTIAL` 写入缓存键（431、129、170）；`findEntryCache` 无 status/docMode 过滤（PrecheckCacheStore:58-60），历史降级行可被跨状态命中 |
| M7 | :463 | ✅ | 缓存回放裸 `parseLong`（463）vs `toOutcome` 用 `parseLongSafe`（482、636 有现成方法），非数字 entry_id 把缓存命中错降级为 PIPELINE_ERROR |
| M9 | :400 | ✅ | inspectWithRule 用 `isValidJson` 短路（321-322），missingLevelOf 无条件 `fixJson`（401）；中文智能引号被 fixQuotes 破坏后验章 YELLOW 而缺章裁决 RED，两阶段矛盾 |
| M8 | :239 | ✅ | 签名 `(fileUrlCsv, fileNameCsv)`（HuaxiFileFetchService:73），两处调用都误传 `(url, url)`（240、188-189），文件名变完整 URL 污染 evidence/日志 |

### ReviewRuleManageView.vue（3 条，1 属实 2 部分属实）

| ID | 判定 | 说明 |
|---|---|---|
| H9 | ⚠️ 部分属实 | 两步写入无原子性、create 成功不回填 editingDetail、失败不清理 pendingPayload/不刷新列表/弹窗卡死——全真；**但"重复建规则"不会发生**：后端有前置查重（ReviewRuleService:273-279）+ 唯一索引 uk_agentx_review_rule_code_scope（125-126）双防线，真实后果是重试永远收"编码已存在"报错卡在弹窗；失败有 request.js 全局 toast，并非完全静默 |
| M10 | ⚠️ 部分属实 | 前端采纳路径确实缺格式/存在性/名称三项校验（对比创建路径 collectPayload:1151 有格式校验）；**后端 adoptSuggestion 确实不查主平台 doc_file_category 表**（仅查自身 agentx_review_rule，619-622）——自造编码建出的规则永不命中，此双端缺口真实；但"空名称/非法格式落库"会被后端 normalizeName（1052-1061）/normalizeCode（1041-1050 + CODE_PATTERN）拦截，不会发生 |
| M11 | ✅ | 前端 payload 无版本戳（collectPayload:1172-1180）、API 无版本参数、后端 UPDATE 仅按 id 全量覆盖 draft_config（304-309）；`lockRule` 的 FOR UPDATE 悲观锁只能串行化同瞬间事务，防不了跨"用户思考时间"的丢失更新 |

## 3. 对 OCR 工具本身的评估

- **无幻觉**：20/20 条发现的代码事实全部存在，行号抽查无一漂移；
- **定位准**：全部锚到具体行，带 diff 形式修复建议；
- **会核实再报**：模型主动 `code_search`/`file_read` 验证过部分跨文件事实（如后端强制 G1、下发 max_version）；
- **短板**：只看代码不看运行时防线（唯一索引、全局 toast、后端兜底校验），3/20 条的影响面判断过头。**结论：OCR 输出必须经人工核验后再排修复，不能直接当结论**——这符合官方"高精度、低召回、第一道筛子"的定位。

## 4. 修复优先级（已确认，尚未动工）

1. **第一批（验章正确性，业务核心）**：H1 + H2 + H3 + M2 —— SealAndOcrEngine，缺章误放行/误否决属数据完整性风险
2. **第二批（用户可触发的崩溃与静默错误发布）**：H4 + H5 + H6 —— ReviewRuleService
3. **第三批（缓存污染链，需一起修）**：H8 + M6 + M7 + M8 —— EntryPrecheckPipeline 同一条链
4. **第四批（结构性/排期项）**：H7（Flyway 迁移 DDL）、M4（scope 链路补全或入口固定）、M5（筛选分页下推 SQL）、M11（乐观锁需动表结构）、M10（采纳校验补齐）、M1（提示词中和）、M9（统一 JSON 解析路径）

另有 14 条 low（注释与实现漂移、冗余代码、硬编码文案等）未逐一核验，可用 `ocr session comments 7e0a5b1a…` 重看。

## 5. 环境备忘（复跑环境）

- 安装：`npm install -g @alibaba-group/open-code-review`（v1.14.8，Git 2.45.1 / Node 22 均满足前置）
- 配置（写入 `~/.opencodereview/config.json`）：provider=`z-ai`，URL 覆盖为智谱 Coding 端点 `https://open.bigmodel.cn/api/coding/paas/v4`，model=`GLM-5.3-Flash`，Key 复用 ZCode `~/.zcode/v2/provider_config.json` 中"海方-glm"条目的 Key；`language=Chinese`
- 经验：`ocr review --preview` / `ocr scan --preview` 先验证范围再跑；规则文件 `include` 绕不过用户 `exclude`（`exclude:["**"]` 会清空一切）；对新增文件，`ocr scan --path <文件>` 等价于 diff 审查且可精确圈范围
