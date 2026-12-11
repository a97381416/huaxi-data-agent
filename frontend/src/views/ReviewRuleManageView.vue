<template>
  <div class="h-full overflow-y-auto bg-gray-50 p-4">
    <div class="flex w-full flex-col gap-3">
      <!-- 页头 -->
      <div class="flex items-start justify-between gap-3">
        <div>
          <h1 class="text-[17px] font-semibold tracking-tight text-gray-900">AI 预审规则管理</h1>
          <p class="mt-0.5 text-xs text-gray-500">
            给 AI 助理维护一本随时可改、越用越准的《华西审核作业指导书》：专属规则 + 通用底线 + 历史经验三层叠加。
          </p>
        </div>
        <el-button :loading="loading" @click="refreshAll">
          <el-icon class="mr-1"><Refresh /></el-icon>刷新
        </el-button>
      </div>

      <!-- KPI -->
      <div class="grid shrink-0 grid-cols-2 gap-3 xl:grid-cols-4">
        <div class="rounded-xl border border-gray-100 bg-white px-4 py-3 shadow-sm">
          <div class="flex items-center justify-between text-xs text-gray-500">
            <span>已配特殊规则类别</span><span>📋</span>
          </div>
          <div class="mt-0.5 text-2xl font-bold leading-tight text-gray-900">{{ kpi.total }}</div>
          <div class="mt-0.5 text-xs text-gray-500">V1 全局统一生效 · 0 代码维护</div>
        </div>
        <div class="rounded-xl border border-gray-100 bg-white px-4 py-3 shadow-sm">
          <div class="flex items-center justify-between text-xs text-gray-500">
            <span>开启 VLM 视觉验章</span><span>🔴</span>
          </div>
          <div class="mt-0.5 text-2xl font-bold leading-tight text-gray-900">{{ kpi.seal }}</div>
          <div class="mt-0.5 text-xs text-gray-500">按需抽关键页，模糊件强制黄灯</div>
        </div>
        <div class="rounded-xl border border-gray-100 bg-white px-4 py-3 shadow-sm">
          <div class="flex items-center justify-between text-xs text-gray-500">
            <span>通用底线兜底规则</span><span>🛡️</span>
          </div>
          <div class="mt-0.5 text-2xl font-bold leading-tight text-gray-900">
            {{ kpi.genericEnabled }} <span class="text-sm font-medium text-gray-400">/ {{ kpi.genericTotal }} 条</span>
          </div>
          <div class="mt-0.5 text-xs text-gray-500">冷门未配置类别自动兜底生效</div>
        </div>
        <div class="rounded-xl border border-gray-100 bg-white px-4 py-3 shadow-sm">
          <div class="flex items-center justify-between text-xs text-gray-500">
            <span>全局空缺默认兜底</span><span>📭</span>
          </div>
          <div class="mt-1 text-lg font-bold leading-tight text-gray-900">{{ kpi.vacantLabel }}</div>
          <div class="mt-0.5 text-xs text-gray-500">未配专属空缺策略时按此执行</div>
        </div>
      </div>

      <!-- 主卡：页签 + 内容 -->
      <div class="overflow-hidden rounded-xl border border-gray-100 bg-white shadow-sm">
        <div class="flex flex-wrap items-center gap-1 border-b border-gray-50 px-3">
          <button
            v-for="tab in tabs"
            :key="tab.key"
            class="relative flex items-center gap-1.5 px-3 py-3 text-sm transition-colors"
            :class="activeTab === tab.key ? 'font-semibold text-blue-600' : 'font-medium text-gray-500 hover:text-gray-900'"
            @click="switchTab(tab.key)"
          >
            <span>{{ tab.label }}</span>
            <span
              v-if="tab.count !== undefined"
              class="rounded-full px-1.5 text-[11px] font-semibold"
              :class="activeTab === tab.key ? 'bg-blue-600 text-white' : 'bg-gray-100 text-gray-600'"
            >{{ tab.count }}</span>
            <span v-if="activeTab === tab.key" class="absolute inset-x-2.5 bottom-0 h-0.5 rounded-full bg-blue-600"></span>
          </button>
        </div>

        <div class="p-4">
          <!-- ==================== 特殊规则库 ==================== -->
          <section v-if="activeTab === 'special'" class="space-y-3">
            <div class="flex items-start gap-2.5 rounded-lg border border-blue-200 bg-blue-50 px-3.5 py-2.5 text-xs leading-relaxed text-blue-800">
              <span>ℹ️</span>
              <div>
                <b>V1 规则与编码比对原则：</b>规则通过<b>文件类别编码（code）</b>与华西主平台
                <span class="font-mono">doc_file_category.code</span> 精确比对（类别改名不漂移）。编辑后点击
                <b>「保存草稿」</b>不影响线上生效版本；确认无误后通过<b>「发布版本」</b>正式生效
                （vN → vN+1），并支持随时回退历史版本。
              </div>
            </div>

            <div class="flex flex-wrap items-center justify-between gap-2.5">
              <div class="flex flex-wrap items-center gap-2.5">
                <el-input
                  v-model="filters.q"
                  style="width: 280px"
                  placeholder="搜索类别编码或名称..."
                  clearable
                  :prefix-icon="Search"
                />
                <el-select v-model="filters.status" style="width: 150px">
                  <el-option label="全部状态" value="ALL" />
                  <el-option label="已启用" value="ENABLED" />
                  <el-option label="已停用" value="DISABLED" />
                  <el-option label="有待发布草稿" value="HAS_DRAFT" />
                </el-select>
                <el-select v-model="filters.vacant" style="width: 160px">
                  <el-option label="全部空缺策略" value="ALL" />
                  <el-option label="严禁空缺" value="FORBID" />
                  <el-option label="有条件放行" value="CONDITIONAL" />
                  <el-option label="允许暂缺" value="ALLOW" />
                </el-select>
              </div>
              <el-button type="primary" @click="openRuleDrawer(null)">
                <el-icon class="mr-1"><Plus /></el-icon>新增文件类别规则
              </el-button>
            </div>

            <el-table
              v-loading="loading"
              :data="filteredRules"
              row-key="id"
              stripe
              empty-text="暂无匹配的文件类别规则"
            >
              <el-table-column label="文件类别名称" min-width="190">
                <template #default="{ row }">
                  <div class="font-semibold text-gray-900">{{ row.categoryName }}</div>
                  <div class="mt-0.5 max-w-[210px] truncate text-xs text-gray-500">{{ row.firstCheckPoint || '—' }}</div>
                </template>
              </el-table-column>
              <el-table-column label="类别编码 (code)" min-width="160">
                <template #default="{ row }">
                  <span class="font-mono text-xs text-gray-600" :title="row.categoryCode">{{ row.categoryCode }}</span>
                </template>
              </el-table-column>
              <el-table-column label="必核要点" width="100">
                <template #default="{ row }">
                  <el-tag type="primary" effect="plain" size="small">{{ row.checkPointCount }} 条要点</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="视觉验章 (VLM)" width="145">
                <template #default="{ row }">
                  <el-tag v-if="row.sealEnabled" type="success" effect="plain" size="small">
                    已开启 · {{ pagesLabel(row.sealPagesHint) }}
                  </el-tag>
                  <el-tag v-else type="info" effect="plain" size="small">未开启</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="空缺容忍策略" width="120">
                <template #default="{ row }">
                  <el-tag :type="vacantTagType(row.vacantMode)" effect="plain" size="small">
                    {{ vacantShortLabel(row.vacantMode) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="生效版本与草稿状态" width="155">
                <template #default="{ row }">
                  <div class="flex flex-wrap items-center gap-1.5">
                    <el-tag v-if="row.activeVersion" type="success" effect="plain" size="small" class="font-mono">
                      ● v{{ row.activeVersion }} 生效中
                    </el-tag>
                    <el-tag v-else type="info" effect="plain" size="small">未发布</el-tag>
                    <el-tag v-if="row.hasDraft" type="warning" effect="plain" size="small">📝 待发布草稿</el-tag>
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="启用" width="64">
                <template #default="{ row }">
                  <el-switch
                    :model-value="row.status === 'ENABLED'"
                    :disabled="!row.activeVersion"
                    :title="row.activeVersion ? '切换启用/停用' : '需先发布版本后方可启用'"
                    @change="(val) => onToggleRule(row, val)"
                  />
                </template>
              </el-table-column>
              <el-table-column label="操作" width="210" fixed="right">
                <template #default="{ row }">
                  <div class="flex items-center justify-end gap-2">
                    <el-button link type="primary" size="small" @click="openRuleDrawer(row)">编辑</el-button>
                    <el-button
                      v-if="row.hasDraft || !row.activeVersion"
                      link
                      type="primary"
                      size="small"
                      @click="openPublishFromList(row)"
                    >发布</el-button>
                    <el-button
                      link
                      type="primary"
                      size="small"
                      :disabled="!row.versionCount"
                      @click="openVersionDrawer(row)"
                    >版本 ({{ row.versionCount }})</el-button>
                    <el-button link type="danger" size="small" @click="onDeleteRule(row)">删除</el-button>
                  </div>
                </template>
              </el-table-column>
            </el-table>
          </section>

          <!-- ==================== 通用底线规则 ==================== -->
          <section v-else-if="activeTab === 'generic'" class="space-y-3">
            <div class="flex items-start gap-2.5 rounded-lg border border-blue-200 bg-blue-50 px-3.5 py-2.5 text-xs leading-relaxed text-blue-800">
              <span>🛡️</span>
              <div>
                <b>什么是通用底线规则？</b>所有「已上传附件」的文件默认执行这 5 条底线。未配置特殊规则的冷门文件，
                靠这 5 条实现 <b>0 配置冷启动</b>；若某文件配置了特殊规则，同名核查项以<b>特殊规则优先覆盖</b>。
              </div>
            </div>

            <div class="overflow-hidden rounded-xl border border-gray-200">
              <div class="flex flex-wrap items-center justify-between gap-3 border-b border-gray-100 px-4 py-3">
                <div>
                  <div class="text-sm font-semibold text-gray-900">全局通用 5 项底线规则（G1 ~ G5）</div>
                  <div class="mt-0.5 text-xs text-gray-500">系统内置核心底盘 · G1 二次重提闭环为合规最高优先级，不可关闭</div>
                </div>
                <el-button type="primary" size="small" :loading="genericSaving" @click="saveGlobalConfig('通用底线规则微调已保存并立即生效')">
                  保存配置
                </el-button>
              </div>
              <el-table :data="genericConfig.genericRules" row-key="code">
                <el-table-column label="编号" width="74">
                  <template #default="{ row }">
                    <span class="font-mono text-xs font-bold text-blue-600">{{ row.code }}</span>
                  </template>
                </el-table-column>
                <el-table-column label="规则名称" width="150">
                  <template #default="{ row }">
                    <div class="font-semibold text-gray-900">{{ row.name }}</div>
                    <el-tag v-if="row.locked" type="primary" effect="plain" size="small" class="mt-1">🔒 最高优·锁定</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="大白话核查标准" min-width="300">
                  <template #default="{ row }">
                    <span class="text-gray-600">{{ row.desc }}</span>
                  </template>
                </el-table-column>
                <el-table-column label="执行通道" width="145">
                  <template #default="{ row }">
                    <el-tag type="info" effect="plain" size="small">{{ row.channel }}</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="未通过灯色" width="110">
                  <template #default="{ row }">
                    <el-tag :type="levelTagType(row.level)" effect="plain" size="small">{{ levelLabel(row.level) }}</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="状态" width="82">
                  <template #default="{ row }">
                    <el-switch v-model="row.enabled" :disabled="row.locked" />
                  </template>
                </el-table-column>
              </el-table>
            </div>
          </section>

          <!-- ==================== 空缺默认策略 ==================== -->
          <section v-else-if="activeTab === 'vacant'" class="space-y-3">
            <div class="flex items-start gap-2.5 rounded-lg border border-amber-200 bg-amber-50 px-3.5 py-2.5 text-xs leading-relaxed text-amber-800">
              <span>📭</span>
              <div>
                <b>空缺短路规则说明：</b>当申报条目状态为「空缺（未上传正式文件）」时，预审引擎直接进入本分支，
                <b>跳过正文文本比对与主件红章识别</b>。若该文件类别在「特殊规则库」中配置了专属空缺策略，优先按专属执行；
                否则按下方<b>全局默认兜底策略</b>执行。
              </div>
            </div>

            <div class="overflow-hidden rounded-xl border border-gray-200">
              <div class="flex flex-wrap items-center justify-between gap-3 border-b border-gray-100 px-4 py-3">
                <div>
                  <div class="text-sm font-semibold text-gray-900">冷门未配置类别 · 全局默认空缺兜底策略</div>
                  <div class="mt-0.5 text-xs text-gray-500">决定没有单独配过特殊规则的文件，在标为「空缺」时默认松紧口径</div>
                </div>
                <el-button type="primary" size="small" :loading="genericSaving" @click="saveGlobalConfig('全局默认空缺兜底策略已保存并立即生效')">
                  保存默认兜底策略
                </el-button>
              </div>
              <div class="grid grid-cols-1 gap-2.5 p-4 md:grid-cols-3">
                <div
                  v-for="opt in vacantOptions"
                  :key="opt.mode"
                  class="cursor-pointer rounded-lg border-[1.5px] p-3.5 transition-colors"
                  :class="genericConfig.defaultVacantMode === opt.mode
                    ? 'border-blue-600 bg-blue-50'
                    : 'border-gray-200 bg-white hover:border-blue-300'"
                  @click="genericConfig.defaultVacantMode = opt.mode"
                >
                  <div class="text-[13px] font-semibold text-gray-900">{{ opt.title }}</div>
                  <div class="mt-1 text-[11.5px] leading-snug text-gray-500">{{ opt.desc }}</div>
                </div>
              </div>
            </div>

            <div class="overflow-hidden rounded-xl border border-gray-200">
              <div class="border-b border-gray-100 px-4 py-3 text-sm font-semibold text-gray-900">3 档标准空缺策略对照表</div>
              <el-table :data="vacantOptions" row-key="mode">
                <el-table-column label="策略档位" width="140">
                  <template #default="{ row }"><b>{{ row.title }}</b></template>
                </el-table-column>
                <el-table-column label="编码" width="130">
                  <template #default="{ row }"><span class="font-mono text-xs">{{ row.mode }}</span></template>
                </el-table-column>
                <el-table-column label="判定条件" min-width="240">
                  <template #default="{ row }"><span class="text-gray-600">{{ row.condition }}</span></template>
                </el-table-column>
                <el-table-column label="输出结果" min-width="200">
                  <template #default="{ row }"><span class="text-gray-600">{{ row.result }}</span></template>
                </el-table-column>
                <el-table-column label="默认预填意见模板" min-width="260">
                  <template #default="{ row }"><span class="text-gray-600">{{ row.template }}</span></template>
                </el-table-column>
              </el-table>
            </div>
          </section>

          <!-- ==================== 规则建议 ==================== -->
          <section v-else class="space-y-3">
            <div class="flex items-start gap-2.5 rounded-lg border border-violet-200 bg-violet-50 px-3.5 py-2.5 text-xs leading-relaxed text-violet-800">
              <span>✨</span>
              <div>
                <b>AI 发现高频驳回新规律（历史经验待转正）：</b>定时聚类任务从历史退回意见中提炼高频坑点。
                管理员点「采纳到草稿」仅写入目标规则的未发布草稿（<b>不会直接判红灯</b>），确认无误后再到「特殊规则库」发布。
              </div>
            </div>

            <div class="flex flex-wrap items-center justify-between gap-2.5">
              <el-radio-group v-model="suggestionFilter" size="small">
                <el-radio-button value="ALL">全部</el-radio-button>
                <el-radio-button value="PENDING">待采纳</el-radio-button>
                <el-radio-button value="ADOPTED">已采纳</el-radio-button>
                <el-radio-button value="IGNORED">已忽略</el-radio-button>
              </el-radio-group>
              <el-button size="small" :loading="suggestionLoading" @click="loadSuggestions">刷新建议</el-button>
            </div>

            <el-empty
              v-if="!filteredSuggestions.length"
              description="暂无规则建议，等待定时聚类任务产出高频驳回规律"
              :image-size="70"
            />
            <el-table v-else :data="filteredSuggestions" row-key="id" stripe>
              <el-table-column label="文件类别" min-width="180">
                <template #default="{ row }">
                  <div class="font-semibold text-gray-900">{{ row.categoryName }}</div>
                  <div class="mt-0.5 font-mono text-xs text-gray-500">{{ row.categoryCode || '未关联编码' }}</div>
                </template>
              </el-table-column>
              <el-table-column label="高频退回要点" min-width="320">
                <template #default="{ row }">
                  <div class="text-gray-700">{{ row.patternSummary }}</div>
                  <div class="mt-1 flex items-start gap-1.5 text-xs text-gray-500">
                    <el-tag :type="levelTagType(row.suggestedPoint?.level)" effect="plain" size="small">
                      {{ row.suggestedPoint?.level === 'RED' ? '红灯' : '黄灯' }}
                    </el-tag>
                    <span>{{ row.suggestedPoint?.text }}</span>
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="近30天命中" width="100">
                <template #default="{ row }">
                  <span class="text-sm font-semibold text-red-500">{{ row.hitCount }} 次</span>
                </template>
              </el-table-column>
              <el-table-column label="样本" width="76">
                <template #default="{ row }">
                  <span class="text-xs text-gray-500">{{ row.sampleAuditIds?.length || 0 }} 条</span>
                </template>
              </el-table-column>
              <el-table-column label="状态" width="100">
                <template #default="{ row }">
                  <el-tag :type="suggestionStatusType(row.status)" effect="plain" size="small">
                    {{ suggestionStatusLabel(row.status) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="发现时间" width="140">
                <template #default="{ row }">
                  <span class="text-xs text-gray-500">{{ formatTime(row.createdAt) }}</span>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="170" fixed="right">
                <template #default="{ row }">
                  <div class="flex items-center justify-end gap-2">
                    <template v-if="row.status === 'PENDING'">
                      <el-button link type="primary" size="small" @click="openAdoptDialog(row)">采纳到草稿</el-button>
                      <el-button link type="danger" size="small" @click="onIgnoreSuggestion(row)">忽略</el-button>
                    </template>
                    <span v-else class="text-xs text-gray-400">{{ formatTime(row.handledAt) }}</span>
                  </div>
                </template>
              </el-table-column>
            </el-table>
          </section>
        </div>
      </div>
    </div>

    <!-- ==================== 规则配置抽屉 ==================== -->
    <el-drawer v-model="ruleDrawerVisible" size="740px" direction="rtl" append-to-body destroy-on-close>
      <template #header>
        <div>
          <div class="text-[15px] font-semibold text-gray-900">{{ drawerTitle }}</div>
          <div class="mt-0.5 text-xs text-gray-500">保存草稿不会直接影响线上版本；确认无误后请点击「发布版本」</div>
        </div>
      </template>

      <div v-loading="ruleDrawerLoading" class="flex min-h-0 flex-col gap-3">
        <div
          v-if="hasDraftOnEditing"
          class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-200 bg-amber-50 px-3 py-2 text-xs text-amber-800"
        >
          <span>📝 当前正在编辑未发布草稿（线上正在生效的是 v{{ editingDetail.activeVersion }}）</span>
          <el-button link type="warning" size="small" @click="onDiscardDraft">↩️ 放弃草稿，还原为线上版本</el-button>
        </div>

        <!-- 基本信息 -->
        <section class="rounded-lg border border-gray-200 p-4">
          <div class="mb-3 text-sm font-semibold text-gray-900">基本信息（通过类别编码与华西主平台精确比对）</div>
          <div class="grid grid-cols-1 gap-3 md:grid-cols-3">
            <div>
              <label class="mb-1 block text-xs font-medium text-gray-700">文件类别编码 (code) *</label>
              <el-select
                v-model="form.categoryCode"
                class="w-full"
                filterable
                allow-create
                default-first-option
                popper-class="review-cat-popper"
                :disabled="!!editingDetail"
                placeholder="选择或输入类别编码"
                @change="onCategoryCodeChange"
              >
                <el-option
                  v-for="opt in categoryOptions"
                  :key="opt.code"
                  :label="`${opt.name}（${opt.code}）`"
                  :value="opt.code"
                />
              </el-select>
              <p class="mt-1 text-[11px] leading-snug text-gray-400">
                {{ editingDetail ? '🔒 编码已锁定（作为华西主平台精确比对主键，不可修改）' : '对齐华西 doc_file_category.code，创建后锁定' }}
              </p>
            </div>
            <div>
              <label class="mb-1 block text-xs font-medium text-gray-700">文件类别名称 *</label>
              <el-input v-model="form.categoryName" placeholder="例如：立项批复" maxlength="128" />
              <p class="mt-1 text-[11px] text-gray-400">展示名称，修改不影响编码比对</p>
            </div>
            <div>
              <label class="mb-1 block text-xs font-medium text-gray-700">适用范围（V1 全局统一）</label>
              <el-input model-value="全局统一 (GLOBAL · *)" readonly />
              <p class="mt-1 text-[11px] text-gray-400">P2 可按项目板块扩展</p>
            </div>
          </div>
        </section>

        <!-- 必核要点 -->
        <section class="rounded-lg border border-gray-200 p-4">
          <div class="mb-3 flex items-center justify-between gap-2">
            <span class="text-sm font-semibold text-gray-900">① 必核内容要点（与通用底线冲突时，以本处为准）</span>
            <el-button size="small" @click="addCheckPoint">+ 新增一条要点</el-button>
          </div>
          <div class="flex flex-col gap-2">
            <div
              v-for="(cp, idx) in form.config.checkPoints"
              :key="idx"
              class="grid grid-cols-[24px_1fr_118px_88px_32px] items-center gap-2 rounded-lg border border-gray-200 bg-gray-50 px-2.5 py-2"
            >
              <div class="flex h-6 w-6 items-center justify-center rounded-md bg-blue-100 text-xs font-semibold text-blue-700">
                {{ idx + 1 }}
              </div>
              <el-input v-model="cp.text" placeholder="用大白话写清 AI 要核对什么..." maxlength="500" />
              <el-select v-model="cp.level" class="w-full">
                <el-option label="🔴 红灯退回" value="RED" />
                <el-option label="🟡 黄灯预警" value="YELLOW" />
              </el-select>
              <el-checkbox v-model="cp.needPage">报页码</el-checkbox>
              <el-button
                link
                type="danger"
                size="small"
                @click="removeCheckPoint(idx)"
              >删</el-button>
            </div>
            <div
              v-if="!form.config.checkPoints.length"
              class="rounded-lg border border-dashed border-gray-200 px-3 py-4 text-center text-xs text-gray-400"
            >
              暂无核查要点，点击右上角「+ 新增一条要点」添加
            </div>
          </div>
        </section>

        <!-- 多模态验章 -->
        <section class="rounded-lg border border-gray-200 p-4">
          <div class="mb-3 flex items-center justify-between gap-2">
            <span class="text-sm font-semibold text-gray-900">② 多模态视觉验章配置（VLM · 按需开启控成本）</span>
            <label class="flex items-center gap-2 text-xs text-gray-600">
              开启验章 <el-switch v-model="form.config.seal.enabled" />
            </label>
          </div>
          <div
            class="space-y-3"
            :class="form.config.seal.enabled ? '' : 'pointer-events-none opacity-45'"
          >
            <div class="grid grid-cols-2 gap-3">
              <div>
                <label class="mb-1 block text-xs font-medium text-gray-700">关键页抽页策略</label>
                <el-select v-model="form.config.seal.pagesHint" class="w-full">
                  <el-option label="首页 + 末 2 页（推荐）" value="FIRST_AND_LAST_2" />
                  <el-option label="仅末 2 页（合同落款常用）" value="LAST_2" />
                  <el-option label="首页 + 末页" value="FIRST_AND_LAST_1" />
                </el-select>
              </div>
              <div>
                <label class="mb-1 block text-xs font-medium text-gray-700">未检出红章判定级别</label>
                <el-select v-model="form.config.seal.missingLevel" class="w-full">
                  <el-option label="🔴 红灯（建议退回）" value="RED" />
                  <el-option label="🟡 黄灯（提醒人工复核）" value="YELLOW" />
                </el-select>
              </div>
            </div>
            <div>
              <label class="mb-1 block text-xs font-medium text-gray-700">验章目标描述（写给 VLM 看）</label>
              <el-input v-model="form.config.seal.sealTarget" placeholder="例如：自然资源部门红色圆形公章" maxlength="200" />
            </div>
            <div class="rounded-md border border-amber-200 bg-amber-50 px-3 py-2 text-xs leading-relaxed text-amber-800">
              🔒 <b>系统合规红线（不可修改）：</b>当扫描件模糊或为黑白复印件
              （<span class="font-mono">confidence = LOW/MEDIUM</span>）时，系统强制亮 <b>🟡 黄灯</b>
              交人工复核，禁止自动标绿放行。
            </div>
          </div>
        </section>

        <!-- 空缺策略 -->
        <section class="rounded-lg border border-gray-200 p-4">
          <div class="mb-3 text-sm font-semibold text-gray-900">③ “空缺”场景专属容忍策略</div>
          <div class="grid grid-cols-1 gap-2.5 md:grid-cols-3">
            <div
              v-for="opt in vacantOptions"
              :key="opt.mode"
              class="cursor-pointer rounded-lg border-[1.5px] p-3 transition-colors"
              :class="form.config.vacant.mode === opt.mode
                ? 'border-blue-600 bg-blue-50'
                : 'border-gray-200 bg-white hover:border-blue-300'"
              @click="form.config.vacant.mode = opt.mode"
            >
              <div class="text-[13px] font-semibold text-gray-900">{{ opt.title }}</div>
              <div class="mt-1 text-[11.5px] leading-snug text-gray-500">{{ opt.shortDesc }}</div>
            </div>
          </div>
          <div v-if="form.config.vacant.mode === 'CONDITIONAL'" class="mt-3 space-y-3">
            <div>
              <label class="mb-1 block text-xs font-medium text-gray-700">要求附带的佐证材料（有条件放行时必填）</label>
              <el-input
                v-model="form.config.vacant.evidenceHint"
                placeholder="例如：自然资源局受理回执（需写明预计下发时间）"
                maxlength="200"
              />
            </div>
            <div>
              <label class="mb-1 block text-xs font-medium text-gray-700">命中放行时的预填参考意见模板</label>
              <el-input
                v-model="form.config.vacant.template"
                type="textarea"
                :rows="2"
                maxlength="500"
                placeholder="例如：已核验受理回执，同意先行通过，下发后5日内补录原件。"
              />
            </div>
          </div>
        </section>
      </div>

      <template #footer>
        <div class="flex w-full flex-wrap items-center justify-between gap-3">
          <span class="text-xs text-gray-500">{{ drawerVersionHint }}</span>
          <div class="flex items-center gap-2">
            <el-button @click="ruleDrawerVisible = false">取消</el-button>
            <el-button :loading="saving" @click="saveDraft">💾 保存草稿（不发布）</el-button>
            <el-button type="primary" :loading="publishing" @click="openPublishFromDrawer">
              🚀 保存并发布 v{{ nextVersion }}
            </el-button>
          </div>
        </div>
      </template>
    </el-drawer>

    <!-- ==================== 版本管理抽屉 ==================== -->
    <el-drawer v-model="versionDrawerVisible" size="680px" direction="rtl" append-to-body>
      <template #header>
        <div>
          <div class="text-[15px] font-semibold text-gray-900">
            版本管理：{{ versionDetail ? `《${versionDetail.categoryName}》` : '' }}
          </div>
          <div class="mt-0.5 text-xs text-gray-500">
            类别编码：{{ versionDetail?.categoryCode || '—' }} · 共 {{ versionDetail?.versions?.length || 0 }} 个已发布版本 ·
            支持回退或清理历史版本
          </div>
        </div>
      </template>

      <div v-loading="versionDetailLoading" class="flex flex-col gap-3">
        <div
          v-if="versionDetail?.hasDraft"
          class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-200 bg-amber-50 px-3 py-2 text-xs text-amber-800"
        >
          <span>📝 检测到当前存在一份<b>尚未发布的草稿修改</b>（不影响下方已发布版本切换）。</span>
          <el-button type="primary" size="small" @click="openPublishFromVersionDrawer">🚀 立即发布草稿</el-button>
        </div>

        <el-empty
          v-if="versionDetail && !versionDetail.versions.length"
          description="暂无已发布版本，请先在规则编辑抽屉中发布 v1"
          :image-size="70"
        />

        <div
          v-for="ver in versionDetail?.versions || []"
          :key="ver.version"
          class="rounded-lg border-[1.5px] p-3.5 transition-colors"
          :class="ver.version === versionDetail.activeVersion
            ? 'border-green-300 bg-green-50/50'
            : 'border-gray-200 bg-white'"
        >
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex items-center gap-2">
              <span class="font-mono text-[15px] font-bold text-gray-900">v{{ ver.version }}</span>
              <el-tag v-if="ver.version === versionDetail.activeVersion" type="success" effect="plain" size="small">
                ● 当前生效中
              </el-tag>
              <el-tag v-else type="info" effect="plain" size="small">历史版本</el-tag>
            </div>
            <div class="flex flex-wrap items-center gap-2">
              <el-button
                v-if="ver.version !== versionDetail.activeVersion"
                size="small"
                type="warning"
                plain
                @click="onRollbackVersion(ver.version)"
              >↩️ 回退到此版本</el-button>
              <el-button size="small" @click="toggleSnapshot(ver.version)">查看快照</el-button>
              <el-button
                v-if="ver.version !== versionDetail.activeVersion"
                link
                type="danger"
                size="small"
                @click="onDeleteVersion(ver.version)"
              >删除版本</el-button>
            </div>
          </div>
          <div class="mt-2 flex flex-wrap gap-x-4 gap-y-1 text-xs text-gray-500">
            <span>🕒 发布时间：{{ formatTime(ver.publishedAt) }}</span>
            <span>👤 发布人：{{ ver.publishedByName || ver.publishedBy || '—' }}</span>
            <span>📌 摘要：{{ versionSummary(ver) }}</span>
          </div>
          <div class="mt-1.5 text-xs text-gray-700">
            <b>发布说明：</b>{{ ver.publishNote || '无' }}
          </div>

          <div v-if="expandedSnapshots[ver.version]" class="mt-2.5 rounded-lg border border-gray-200 bg-gray-50 p-3 text-xs text-gray-700">
            <div class="mb-1">
              <b>类别编码 (code)：</b><span class="font-mono">{{ versionDetail.categoryCode }}</span>
            </div>
            <div class="mb-1 font-semibold text-gray-900">必核要点快照：</div>
            <ol class="ml-4 list-decimal space-y-1">
              <li v-for="(cp, i) in ver.config?.checkPoints || []" :key="i">
                {{ cp.text }}
                <el-tag :type="levelTagType(cp.level)" effect="plain" size="small" class="ml-1">
                  {{ cp.level === 'RED' ? '红灯' : '黄灯' }}
                </el-tag>
              </li>
            </ol>
            <div class="mt-1.5">
              <b>验章目标：</b>{{ ver.config?.seal?.enabled ? (ver.config.seal.sealTarget || '默认红章') : '未开启' }}
            </div>
            <div v-if="ver.config?.vacant?.evidenceHint" class="mt-1">
              <b>空缺佐证要求：</b>{{ ver.config.vacant.evidenceHint }}
            </div>
          </div>
        </div>
      </div>

      <template #footer>
        <span class="text-xs text-gray-500">🔒 当前生效中的版本不可直接删除，请先回退至其他版本后再删</span>
      </template>
    </el-drawer>

    <!-- ==================== 发布版本弹窗 ==================== -->
    <el-dialog
      v-model="publishDialog.visible"
      width="460px"
      destroy-on-close
      :title="`🚀 发布新版本：${publishDialog.name} (v${publishDialog.nextVersion})`"
    >
      <div class="space-y-3 text-sm text-gray-600">
        <p class="leading-relaxed">
          即将把 <span class="font-mono text-gray-900">{{ publishDialog.code }}</span> 的当前配置正式打包发布为
          <b class="text-green-600">v{{ publishDialog.nextVersion }}</b> 并设为线上生效版本。
        </p>
        <div>
          <label class="mb-1 block text-xs font-medium text-gray-700">本次版本发布说明（选填，方便日后追溯或回退识别）</label>
          <el-input
            v-model="publishDialog.note"
            placeholder="例如：补充红线附图核查要点 / 调整空缺容忍口径"
            maxlength="500"
            @keyup.enter="confirmPublish"
          />
        </div>
      </div>
      <template #footer>
        <el-button @click="publishDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="publishing" @click="confirmPublish">
          确认发布 v{{ publishDialog.nextVersion }}
        </el-button>
      </template>
    </el-dialog>

    <!-- ==================== 采纳规则建议弹窗 ==================== -->
    <el-dialog v-model="adoptDialog.visible" width="560px" destroy-on-close title="✨ 采纳规则建议到草稿">
      <div v-if="adoptDialog.suggestion" class="space-y-3">
        <div class="rounded-lg bg-gray-50 p-3 text-xs leading-relaxed text-gray-600">
          <div>
            <b>来源：</b>{{ adoptDialog.suggestion.categoryName }}
            <span class="ml-1 font-mono">{{ adoptDialog.suggestion.categoryCode || '未关联编码' }}</span>
            · 近 30 天命中 <b class="text-red-500">{{ adoptDialog.suggestion.hitCount }}</b> 次
          </div>
          <div class="mt-1"><b>聚类摘要：</b>{{ adoptDialog.suggestion.patternSummary }}</div>
        </div>
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-gray-700">目标文件类别编码 *</label>
            <el-select
              v-model="adoptDialog.form.categoryCode"
              class="w-full"
              filterable
              allow-create
              default-first-option
              popper-class="review-cat-popper"
              placeholder="选择或输入类别编码"
              @change="onAdoptCategoryChange"
            >
              <el-option
                v-for="opt in categoryOptions"
                :key="opt.code"
                :label="`${opt.name}（${opt.code}）`"
                :value="opt.code"
              />
            </el-select>
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-gray-700">目标类别名称</label>
            <el-input v-model="adoptDialog.form.categoryName" placeholder="选择编码后自动带出" maxlength="128" />
          </div>
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium text-gray-700">核查要点（加入规则草稿）</label>
          <el-input v-model="adoptDialog.form.text" type="textarea" :rows="2" maxlength="500" />
        </div>
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-gray-700">未通过级别</label>
            <el-select v-model="adoptDialog.form.level" class="w-full">
              <el-option label="🔴 红灯退回" value="RED" />
              <el-option label="🟡 黄灯预警" value="YELLOW" />
            </el-select>
          </div>
          <div class="flex items-end pb-0.5">
            <el-checkbox v-model="adoptDialog.form.needPage">要求 AI 报页码</el-checkbox>
          </div>
        </div>
        <div class="rounded-md border border-amber-200 bg-amber-50 px-3 py-2 text-xs text-amber-800">
          采纳后仅写入目标规则的<b>未发布草稿</b>，不会立即影响预审；请到「特殊规则库」确认后再发布。
        </div>
      </div>
      <template #footer>
        <el-button @click="adoptDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="adopting" @click="confirmAdopt">确认加入草稿</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import {
  adoptRuleSuggestion,
  createReviewRule,
  deleteReviewRule,
  deleteReviewRuleVersion,
  discardReviewRuleDraft,
  getGenericRuleConfig,
  getReviewRule,
  ignoreRuleSuggestion,
  listReviewCategories,
  listReviewRules,
  listRuleSuggestions,
  publishReviewRule,
  rollbackReviewRuleVersion,
  saveGenericRuleConfig,
  toggleReviewRule,
  updateReviewRule
} from '@/api/reviewRule'

// ── 静态字典 ──
const PAGE_LABELS = {
  FIRST_AND_LAST_2: '首页 + 末2页',
  LAST_2: '仅末2页',
  FIRST_AND_LAST_1: '首页 + 末页',
  CUSTOM: '指定页码'
}
const VACANT_SHORT = {
  FORBID: '🔴 严禁空缺',
  CONDITIONAL: '🟡 有条件放行',
  ALLOW: '🟡 允许暂缺'
}
const VACANT_KPI_LABELS = {
  FORBID: 'V1 严禁空缺',
  CONDITIONAL: 'V2 有条件放行',
  ALLOW: 'V3 允许暂缺'
}
const VACANT_OPTIONS = [
  {
    mode: 'FORBID',
    title: '🔴 V1 · 严禁空缺 (保守)',
    shortDesc: '只要空缺一律红灯退回',
    desc: '只要未配置过特殊允许，空缺一律亮 🔴 红灯建议退回，必须补齐原件。',
    condition: '无论是否上传佐证或写说明，直接拦截',
    result: '🔴 红灯 · 建议退回',
    template: '该类文件为必备前置要件，不支持空缺申报，请补齐正式文件后重提。'
  },
  {
    mode: 'CONDITIONAL',
    title: '🟡 V2 · 有条件放行 (推荐默认)',
    shortDesc: '附官方佐证→黄灯；无佐证→红灯',
    desc: '附有受理回执等官方佐证 + 预计补齐时间 → 亮 🟡 黄灯交人工酌情放行；纯口头空缺无佐证 → 🔴 红灯退回。',
    condition: '检出受理回执/官方佐证且写明预计时间 → 命中；否则未命中',
    result: '命中 🟡 附条件通过；无佐证 🔴 退回',
    template: '已核验受理回执，同意先行通过，批文下发后5日内补录原件。'
  },
  {
    mode: 'ALLOW',
    title: '🟡 V3 · 允许暂缺 (宽松)',
    shortDesc: '填写说明即可黄灯通过',
    desc: '只要填写了非空缺说明即可亮 🟡 黄灯提醒通过（不建议作为全局默认）。',
    condition: '申报人填写了非空的空缺原因说明',
    result: '🟡 黄灯 · 提醒通过',
    template: '该项为可后补材料，已登记空缺说明，同意先行通过。'
  }
]
// 模板直接引用的小写别名（script setup 模板不会自动映射大写常量）
const vacantOptions = VACANT_OPTIONS
const EMPTY_POINT = () => ({ text: '', level: 'RED', needPage: true })
const EMPTY_CONFIG = () => ({
  checkPoints: [EMPTY_POINT()],
  seal: { enabled: true, pagesHint: 'FIRST_AND_LAST_2', sealTarget: '', missingLevel: 'RED' },
  vacant: { mode: 'FORBID', evidenceHint: '', template: '' }
})

// ── 页面状态 ──
const activeTab = ref('special')
const loading = ref(false)
const saving = ref(false)
const publishing = ref(false)
const genericSaving = ref(false)
const suggestionLoading = ref(false)
const adopting = ref(false)

const rules = ref([])
const suggestions = ref([])
const genericConfig = ref({
  genericRules: [],
  defaultVacantMode: 'CONDITIONAL',
  updatedBy: '',
  updatedAt: null
})
const categoryOptions = ref([])
const categoryLoading = ref(false)

const filters = reactive({ q: '', status: 'ALL', vacant: 'ALL' })
const suggestionFilter = ref('ALL')

const ruleDrawerVisible = ref(false)
const ruleDrawerLoading = ref(false)
const editingDetail = ref(null)
const form = reactive(blankForm())

const versionDrawerVisible = ref(false)
const versionDetailLoading = ref(false)
const versionDetail = ref(null)
const expandedSnapshots = reactive({})

const publishDialog = reactive({
  visible: false,
  mode: 'form',
  ruleId: null,
  code: '',
  name: '',
  nextVersion: 1,
  note: ''
})
let pendingPayload = null

const adoptDialog = reactive({
  visible: false,
  suggestion: null,
  form: { categoryCode: '', categoryName: '', text: '', level: 'RED', needPage: true }
})

const tabs = computed(() => [
  { key: 'special', label: '📋 特殊规则库', count: rules.value.length },
  { key: 'generic', label: '🛡️ 通用底线规则', count: undefined },
  { key: 'vacant', label: '📭 空缺默认策略', count: undefined },
  { key: 'suggestions', label: '✨ 规则建议', count: pendingSuggestionCount.value }
])

const filteredRules = computed(() => {
  const keyword = filters.q.trim().toLowerCase()
  return rules.value.filter((row) => {
    if (keyword) {
      const haystack = `${row.categoryName || ''} ${row.categoryCode || ''}`.toLowerCase()
      if (!haystack.includes(keyword)) return false
    }
    if (filters.status === 'ENABLED' && !(row.status === 'ENABLED' && row.activeVersion)) return false
    if (filters.status === 'DISABLED' && !(row.status === 'DISABLED' && row.activeVersion)) return false
    if (filters.status === 'HAS_DRAFT' && !row.hasDraft) return false
    if (filters.vacant !== 'ALL' && row.vacantMode !== filters.vacant) return false
    return true
  })
})

const filteredSuggestions = computed(() =>
  suggestions.value.filter((s) => suggestionFilter.value === 'ALL' || s.status === suggestionFilter.value)
)

const pendingSuggestionCount = computed(() =>
  suggestions.value.filter((s) => s.status === 'PENDING').length
)

const kpi = computed(() => {
  const enabledRules = rules.value.filter((r) => r.status === 'ENABLED' && r.activeVersion)
  const genericRules = genericConfig.value.genericRules || []
  return {
    total: rules.value.length,
    seal: enabledRules.filter((r) => r.sealEnabled).length,
    genericEnabled: genericRules.filter((g) => g.enabled).length,
    genericTotal: genericRules.length,
    vacantLabel: VACANT_KPI_LABELS[genericConfig.value.defaultVacantMode] || '—'
  }
})

const drawerTitle = computed(() =>
  editingDetail.value
    ? `编辑专属规则：《${editingDetail.value.categoryName}》（${editingDetail.value.categoryCode}）`
    : '新增文件类别特殊规则'
)

const nextVersion = computed(() => {
  if (!editingDetail.value) return 1
  const versions = editingDetail.value.versions || []
  const maxInList = versions.length ? Math.max(...versions.map((v) => v.version)) : 0
  return Math.max(maxInList, editingDetail.value.latestVersion || 0, editingDetail.value.activeVersion || 0) + 1
})

const hasDraftOnEditing = computed(
  () => Boolean(editingDetail.value?.hasDraft && editingDetail.value?.activeVersion)
)

const drawerVersionHint = computed(() => {
  if (editingDetail.value?.activeVersion) {
    return `线上生效：v${editingDetail.value.activeVersion} · 发布后将生成 v${nextVersion.value}`
  }
  if (editingDetail.value) return '当前为未发布草稿 · 发布后将生成 v1'
  return '可先保存草稿暂存，或直接发布为 v1'
})

// ── 数据加载 ──
async function loadRules() {
  loading.value = true
  try {
    rules.value = await listReviewRules()
  } finally {
    loading.value = false
  }
}

async function loadGeneric() {
  const cfg = await getGenericRuleConfig()
  genericConfig.value = {
    genericRules: cfg?.genericRules || [],
    defaultVacantMode: cfg?.defaultVacantMode || 'CONDITIONAL',
    updatedBy: cfg?.updatedBy || '',
    updatedAt: cfg?.updatedAt || null
  }
}

async function loadSuggestions() {
  suggestionLoading.value = true
  try {
    suggestions.value = await listRuleSuggestions('ALL')
  } finally {
    suggestionLoading.value = false
  }
}

async function refreshAll() {
  await Promise.all([loadRules(), loadGeneric(), loadSuggestions()])
}

async function ensureCategories() {
  if (categoryOptions.value.length || categoryLoading.value) return
  categoryLoading.value = true
  try {
    categoryOptions.value = await listReviewCategories()
  } catch {
    /* request.js 已统一提示 */
  } finally {
    categoryLoading.value = false
  }
}

onMounted(() => {
  refreshAll().catch(() => {})
})

// ── 工具与展示映射 ──
function clone(value) {
  return value == null ? null : JSON.parse(JSON.stringify(value))
}

function blankForm() {
  return { categoryCode: '', categoryName: '', config: EMPTY_CONFIG() }
}

function normalizeFormConfig(config) {
  const cfg = clone(config) || {}
  return {
    checkPoints: Array.isArray(cfg.checkPoints) && cfg.checkPoints.length
      ? cfg.checkPoints
      : [EMPTY_POINT()],
    seal: Object.assign(
      { enabled: true, pagesHint: 'FIRST_AND_LAST_2', sealTarget: '', missingLevel: 'RED' },
      cfg.seal || {}
    ),
    vacant: Object.assign(
      { mode: 'FORBID', evidenceHint: '', template: '' },
      cfg.vacant || {}
    )
  }
}

function applyDetailToForm(detail) {
  form.categoryCode = detail?.categoryCode || ''
  form.categoryName = detail?.categoryName || ''
  form.config = normalizeFormConfig(detail?.draftConfig || detail?.activeConfig || null)
  if (!form.categoryName && form.categoryCode) {
    const opt = categoryOptions.value.find((o) => o.code === form.categoryCode)
    if (opt) form.categoryName = opt.name
  }
}

function formatTime(value) {
  if (!value) return '—'
  return String(value).replace('T', ' ').slice(0, 16)
}

function pagesLabel(hint) {
  return PAGE_LABELS[hint] || hint || '—'
}

function vacantShortLabel(mode) {
  return VACANT_SHORT[mode] || mode || '—'
}

function vacantTagType(mode) {
  if (mode === 'FORBID') return 'danger'
  if (mode === 'CONDITIONAL') return 'warning'
  return 'primary'
}

function levelTagType(level) {
  return level === 'RED' ? 'danger' : 'warning'
}

function levelLabel(level) {
  return level === 'RED' ? '🔴 红灯退回' : '🟡 黄灯预警'
}

function suggestionStatusType(status) {
  if (status === 'PENDING') return 'warning'
  if (status === 'ADOPTED') return 'success'
  return 'info'
}

function suggestionStatusLabel(status) {
  if (status === 'PENDING') return '待采纳'
  if (status === 'ADOPTED') return '已采纳'
  return '已忽略'
}

function versionSummary(ver) {
  const config = ver.config || {}
  const points = config.checkPoints?.length || 0
  const seal = config.seal?.enabled ? `开启（${pagesLabel(config.seal.pagesHint)}）` : '未开启'
  const vacant = VACANT_SHORT[config.vacant?.mode]?.replace(/^[^\s]+\s/, '') || '—'
  return `${points}条要点 · 验章:${seal} · 空缺:${vacant}`
}

function switchTab(key) {
  activeTab.value = key
  if (key === 'suggestions' && !suggestions.value.length) {
    loadSuggestions().catch(() => {})
  }
}

// ── 规则抽屉 ──
async function openRuleDrawer(row) {
  editingDetail.value = null
  Object.assign(form, blankForm())
  ruleDrawerVisible.value = true
  ensureCategories()

  if (!row) return
  ruleDrawerLoading.value = true
  try {
    const detail = await getReviewRule(row.id)
    editingDetail.value = detail
    applyDetailToForm(detail)
  } catch {
    ruleDrawerVisible.value = false
  } finally {
    ruleDrawerLoading.value = false
  }
}

function onCategoryCodeChange(code) {
  const opt = categoryOptions.value.find((o) => o.code === code)
  if (opt) form.categoryName = opt.name
}

function addCheckPoint() {
  form.config.checkPoints.push(EMPTY_POINT())
}

function removeCheckPoint(index) {
  form.config.checkPoints.splice(index, 1)
}

function collectPayload() {
  const code = (form.categoryCode || '').trim()
  if (!code) {
    ElMessage.warning('请选择或填写文件类别编码（code）')
    return null
  }
  if (!/^[A-Za-z0-9._-]{2,64}$/.test(code)) {
    ElMessage.warning('类别编码仅支持字母、数字、下划线、点和中划线（2~64 位）')
    return null
  }
  const name = (form.categoryName || '').trim()
  if (!name) {
    ElMessage.warning('请填写文件类别名称')
    return null
  }
  const points = form.config.checkPoints
    .map((p) => ({ text: (p.text || '').trim(), level: p.level, needPage: Boolean(p.needPage) }))
    .filter((p) => p.text)
  if (!points.length) {
    ElMessage.warning('请至少填写 1 条有效的必核要点')
    return null
  }
  // 仅「有条件放行」需要佐证/放行模板；其余模式不落库，避免残留字段
  const vacant =
    form.config.vacant.mode === 'CONDITIONAL'
      ? { ...form.config.vacant }
      : { mode: form.config.vacant.mode, evidenceHint: '', template: '' }
  return {
    categoryCode: code,
    categoryName: name,
    config: {
      checkPoints: points,
      seal: { ...form.config.seal },
      vacant
    }
  }
}

async function saveDraft() {
  const payload = collectPayload()
  if (!payload) return
  saving.value = true
  try {
    if (editingDetail.value) {
      const detail = await updateReviewRule(editingDetail.value.id, payload)
      ElMessage.success(detail.activeVersion
        ? `草稿已保存！线上仍生效 v${detail.activeVersion}，确认后请点「发布」`
        : '草稿已保存（尚未发布）')
    } else {
      await createReviewRule(payload)
      ElMessage.success(`《${payload.categoryName}》草稿已保存，请点击「发布」使其生效`)
    }
    ruleDrawerVisible.value = false
    await loadRules()
  } catch {
    /* request.js 已统一提示 */
  } finally {
    saving.value = false
  }
}

async function onDiscardDraft() {
  if (!editingDetail.value) return
  try {
    await ElMessageBox.confirm(
      `确定要放弃《${editingDetail.value.categoryName}》当前的未发布草稿修改，并还原为线上正在生效的 v${editingDetail.value.activeVersion} 内容吗？`,
      '放弃未发布草稿',
      { type: 'warning', confirmButtonText: '确认放弃草稿', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    const detail = await discardReviewRuleDraft(editingDetail.value.id)
    editingDetail.value = detail
    applyDetailToForm(detail)
    ElMessage.success(`已放弃草稿，还原为线上 v${detail.activeVersion}`)
    await loadRules()
  } catch {
    /* request.js 已统一提示 */
  }
}

// ── 发布 ──
function openPublishFromDrawer() {
  const payload = collectPayload()
  if (!payload) return
  pendingPayload = payload
  publishDialog.mode = 'form'
  publishDialog.ruleId = editingDetail.value?.id || null
  publishDialog.code = payload.categoryCode
  publishDialog.name = payload.categoryName
  publishDialog.nextVersion = nextVersion.value
  publishDialog.note = ''
  publishDialog.visible = true
}

function openPublishFromList(row) {
  pendingPayload = null
  publishDialog.mode = 'draft'
  publishDialog.ruleId = row.id
  publishDialog.code = row.categoryCode
  publishDialog.name = row.categoryName
  publishDialog.nextVersion = (row.maxVersion || 0) + 1
  publishDialog.note = ''
  publishDialog.visible = true
}

function openPublishFromVersionDrawer() {
  const detail = versionDetail.value
  if (!detail) return
  const maxInList = detail.versions?.length
    ? Math.max(...detail.versions.map((v) => v.version))
    : 0
  const maxVersion = Math.max(maxInList, detail.latestVersion || 0, detail.activeVersion || 0)
  pendingPayload = null
  publishDialog.mode = 'draft'
  publishDialog.ruleId = detail.id
  publishDialog.code = detail.categoryCode
  publishDialog.name = detail.categoryName
  publishDialog.nextVersion = maxVersion + 1
  publishDialog.note = ''
  publishDialog.visible = true
}

async function confirmPublish() {
  if (publishing.value) return
  publishing.value = true
  try {
    let ruleId = publishDialog.ruleId
    if (publishDialog.mode === 'form') {
      if (!pendingPayload) {
        ElMessage.warning('表单内容已失效，请重新提交')
        return
      }
      const saved = editingDetail.value
        ? await updateReviewRule(editingDetail.value.id, pendingPayload)
        : await createReviewRule(pendingPayload)
      ruleId = saved.id
    }
    const detail = await publishReviewRule(ruleId, publishDialog.note)
    ElMessage.success(`《${detail.categoryName}》已正式发布 v${detail.activeVersion} 并生效！`)
    publishDialog.visible = false
    ruleDrawerVisible.value = false
    pendingPayload = null
    if (versionDrawerVisible.value && String(versionDetail.value?.id) === String(ruleId)) {
      versionDetail.value = await getReviewRule(ruleId)
    }
    await loadRules()
  } catch {
    /* request.js 已统一提示 */
  } finally {
    publishing.value = false
  }
}

// ── 启停 / 删除规则 ──
async function onToggleRule(row, enabled) {
  try {
    await toggleReviewRule(row.id, enabled)
    ElMessage.success(enabled
      ? `《${row.categoryName}》规则已启用`
      : `《${row.categoryName}》已停用（将自动降级走通用底线规则）`)
  } catch {
    /* request.js 已统一提示 */
  } finally {
    await loadRules()
  }
}

async function onDeleteRule(row) {
  try {
    await ElMessageBox.confirm(
      `确定要删除《${row.categoryName}》（编码 ${row.categoryCode}）的特殊规则吗？删除后将一并清除其 ${row.versionCount} 个历史版本记录，后续预审该类文件将自动降级走「通用底线规则 + 全局空缺兜底」。`,
      '删除特殊规则',
      { type: 'warning', confirmButtonText: '确认删除规则', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await deleteReviewRule(row.id)
    ElMessage.success(`已删除《${row.categoryName}》规则`)
    if (versionDrawerVisible.value && String(versionDetail.value?.id) === String(row.id)) {
      versionDrawerVisible.value = false
      versionDetail.value = null
    }
    await loadRules()
  } catch {
    /* request.js 已统一提示 */
  }
}

// ── 版本管理 ──
async function openVersionDrawer(row) {
  versionDrawerVisible.value = true
  versionDetail.value = null
  versionDetailLoading.value = true
  Object.keys(expandedSnapshots).forEach((key) => delete expandedSnapshots[key])
  try {
    versionDetail.value = await getReviewRule(row.id)
  } catch {
    versionDrawerVisible.value = false
  } finally {
    versionDetailLoading.value = false
  }
}

function toggleSnapshot(version) {
  expandedSnapshots[version] = !expandedSnapshots[version]
}

async function onRollbackVersion(version) {
  const detail = versionDetail.value
  if (!detail) return
  try {
    await ElMessageBox.confirm(
      `确定将《${detail.categoryName}》的线上生效版本从 v${detail.activeVersion} 回退至 v${version} 吗？${detail.hasDraft ? '（未发布草稿修改将继续保留）' : ''}`,
      '确认回退版本',
      { type: 'warning', confirmButtonText: `确认回退至 v${version}`, cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    versionDetail.value = await rollbackReviewRuleVersion(detail.id, version)
    ElMessage.success(`《${detail.categoryName}》已回退至 v${version} 并生效`)
    await loadRules()
  } catch {
    /* request.js 已统一提示 */
  }
}

async function onDeleteVersion(version) {
  const detail = versionDetail.value
  if (!detail) return
  try {
    await ElMessageBox.confirm(
      `确定删除《${detail.categoryName}》的历史版本 v${version} 吗？删除后将无法再回退到该版本。`,
      '删除历史版本',
      { type: 'warning', confirmButtonText: '确认删除版本', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    versionDetail.value = await deleteReviewRuleVersion(detail.id, version)
    ElMessage.success(`已删除历史版本 v${version}`)
    await loadRules()
  } catch {
    /* request.js 已统一提示 */
  }
}

// ── 通用底线 / 空缺默认策略 ──
async function saveGlobalConfig(successMessage) {
  genericSaving.value = true
  try {
    const cfg = await saveGenericRuleConfig({
      genericRules: genericConfig.value.genericRules,
      defaultVacantMode: genericConfig.value.defaultVacantMode
    })
    genericConfig.value = {
      genericRules: cfg?.genericRules || [],
      defaultVacantMode: cfg?.defaultVacantMode || 'CONDITIONAL',
      updatedBy: cfg?.updatedBy || '',
      updatedAt: cfg?.updatedAt || null
    }
    ElMessage.success(successMessage)
  } catch {
    /* request.js 已统一提示 */
  } finally {
    genericSaving.value = false
  }
}

// ── 规则建议 ──
function openAdoptDialog(suggestion) {
  ensureCategories()
  adoptDialog.suggestion = suggestion
  adoptDialog.form = {
    categoryCode: suggestion.categoryCode || '',
    categoryName: suggestion.categoryName || '',
    text: suggestion.suggestedPoint?.text || '',
    level: suggestion.suggestedPoint?.level || 'RED',
    needPage: suggestion.suggestedPoint?.needPage !== false
  }
  adoptDialog.visible = true
}

function onAdoptCategoryChange(code) {
  const opt = categoryOptions.value.find((o) => o.code === code)
  if (opt) adoptDialog.form.categoryName = opt.name
}

async function confirmAdopt() {
  if (!adoptDialog.suggestion) return
  if (!adoptDialog.form.categoryCode?.trim()) {
    ElMessage.warning('请选择目标文件类别编码')
    return
  }
  if (!adoptDialog.form.text?.trim()) {
    ElMessage.warning('请填写核查要点')
    return
  }
  adopting.value = true
  try {
    const result = await adoptRuleSuggestion(adoptDialog.suggestion.id, {
      categoryCode: adoptDialog.form.categoryCode.trim(),
      categoryName: adoptDialog.form.categoryName.trim(),
      text: adoptDialog.form.text.trim(),
      level: adoptDialog.form.level,
      needPage: adoptDialog.form.needPage
    })
    ElMessage.success(result?.message || '已加入规则草稿，请确认后发布')
    adoptDialog.visible = false
    activeTab.value = 'special'
    await Promise.all([loadSuggestions(), loadRules()])
  } catch {
    /* request.js 已统一提示 */
  } finally {
    adopting.value = false
  }
}

async function onIgnoreSuggestion(row) {
  try {
    await ElMessageBox.confirm(
      `确定忽略「${row.patternSummary}」这条规则建议吗？忽略后不会再出现在待采纳列表中。`,
      '忽略规则建议',
      { type: 'warning', confirmButtonText: '确认忽略', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await ignoreRuleSuggestion(row.id)
    ElMessage.success('已忽略该规则建议')
    await loadSuggestions()
  } catch {
    /* request.js 已统一提示 */
  }
}
</script>

<!-- 类别编码下拉：popper 传送挂 body，需用非 scoped 全局样式；
     限制最大宽度并允许换行，避免长类别名把下拉撑到超过视口右缘时 popper 定位飞出（错位到页面左上角） -->
<style>
.review-cat-popper {
  max-width: min(560px, calc(100vw - 24px));
}

.review-cat-popper .el-select-dropdown__item {
  height: auto;
  min-height: 34px;
  padding-top: 6px;
  padding-bottom: 6px;
  line-height: 1.5;
  white-space: normal;
}
</style>
