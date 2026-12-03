<template>
  <div class="flex h-full flex-col gap-3 overflow-hidden bg-gray-50 p-4">
    <!-- 顶部状态与热开关控制栏 -->
    <div class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-gray-100 bg-white px-4 py-3 shadow-sm">
      <div class="flex min-w-0 flex-wrap items-center gap-3">
        <div class="flex items-center gap-2">
          <span class="text-[17px] font-semibold text-gray-900">长期记忆中心</span>
          <span
            class="inline-flex items-center gap-1.5 rounded-full px-2.5 py-0.5 text-xs font-medium"
            :class="overview.effectiveEnabled ? 'bg-green-50 text-green-600' : 'bg-gray-100 text-gray-500'"
          >
            <span
              class="h-1.5 w-1.5 rounded-full"
              :class="overview.effectiveEnabled ? 'bg-green-600' : 'bg-gray-400'"
            ></span>
            {{ statusLabel }}
          </span>
        </div>

        <span class="rounded-md bg-gray-100 px-2 py-0.5 font-mono text-xs text-gray-600">
          蒸馏模型: {{ overview.distillModelCode || 'glm-5.3-flash' }}
        </span>

        <div class="flex items-center gap-3 text-xs text-gray-500">
          <span>L1 活跃便签 <strong class="text-gray-900">{{ overview.activeAtoms }}</strong></span>
          <span>L2 场景档案 <strong :class="sceneCountClass">{{ overview.sceneCount }}/{{ overview.l2MaxScenes }}</strong></span>
          <span>L3 画像 <strong class="text-gray-900">{{ overview.persona ? `v${overview.persona.version}` : '未生成' }}</strong></span>
        </div>
      </div>

      <div class="flex flex-wrap items-center gap-3">
        <!-- Mock 演示控制（仅管理员或显式 ?mock=1 可见） -->
        <div
          v-if="userStore.isAdmin || route.query.mock === '1'"
          class="flex items-center gap-2 rounded-lg border border-gray-200 bg-gray-50 px-2.5 py-1"
        >
          <span class="shrink-0 whitespace-nowrap text-xs font-medium text-gray-600">Mock 演示</span>
          <el-switch v-model="mockMode" size="small" @change="onMockModeChange" />
          <el-select
            v-if="mockMode"
            v-model="mockPreset"
            size="small"
            class="!w-[120px]"
            @change="onMockPresetChange"
          >
            <el-option label="正常丰富态" value="rich" />
            <el-option label="空状态" value="empty" />
            <el-option label="全局已关闭" value="disabled" />
          </el-select>
        </div>

        <!-- 用户个人热开关 -->
        <label class="flex items-center gap-1.5 whitespace-nowrap text-xs text-gray-600">
          <span>个人记忆</span>
          <el-switch
            :model-value="overview.userEnabled"
            :loading="toggleLoading"
            :disabled="!overview.moduleEnabled"
            inline-prompt
            active-text="开"
            inactive-text="关"
            @change="onToggleUser"
          />
        </label>

        <!-- 管理员全局热开关 -->
        <label v-if="userStore.isAdmin" class="flex items-center gap-1.5 whitespace-nowrap text-xs text-gray-600">
          <span>全局热开关</span>
          <el-switch
            :model-value="overview.globalEnabled"
            :loading="toggleLoading"
            :disabled="!overview.moduleEnabled"
            inline-prompt
            active-text="开"
            inactive-text="关"
            @change="onToggleGlobal"
          />
        </label>

        <el-button size="small" :loading="loading" @click="loadAll">
          <el-icon class="mr-1"><Refresh /></el-icon>刷新
        </el-button>
        <el-button type="danger" plain size="small" @click="onClearAll">
          <el-icon class="mr-1"><Delete /></el-icon>清空我的记忆
        </el-button>
      </div>
    </div>

    <!-- 管理员全局概览条 -->
    <div v-if="userStore.isAdmin && overview.adminStats" class="grid grid-cols-2 gap-3 sm:grid-cols-4">
      <div class="rounded-xl border border-gray-100 bg-white px-4 py-2.5 shadow-sm">
        <div class="text-xs text-gray-500">已沉淀用户数</div>
        <div class="mt-0.5 text-xl font-semibold text-gray-900">{{ overview.adminStats.totalUsers }}</div>
      </div>
      <div class="rounded-xl border border-gray-100 bg-white px-4 py-2.5 shadow-sm">
        <div class="text-xs text-gray-500">全库 L1 活跃便签</div>
        <div class="mt-0.5 text-xl font-semibold text-gray-900">{{ overview.adminStats.totalActiveAtoms }}</div>
      </div>
      <div class="rounded-xl border border-gray-100 bg-white px-4 py-2.5 shadow-sm">
        <div class="text-xs text-gray-500">全库 L2 场景档案</div>
        <div class="mt-0.5 text-xl font-semibold text-gray-900">{{ overview.adminStats.totalScenes }}</div>
      </div>
      <div class="rounded-xl border border-gray-100 bg-white px-4 py-2.5 shadow-sm">
        <div class="text-xs text-gray-500">全库 L3 用户画像</div>
        <div class="mt-0.5 text-xl font-semibold text-gray-900">{{ overview.adminStats.totalPersonas }}</div>
      </div>
    </div>

    <!-- 主内容区卡片 -->
    <div class="flex min-h-0 flex-1 flex-col overflow-hidden rounded-xl border border-gray-100 bg-white shadow-sm">
      <div class="flex items-center justify-between border-b border-gray-100 px-4 pt-2">
        <el-tabs v-model="activeTab" class="memory-tabs flex-1" @tab-change="onTabChange">
          <el-tab-pane label="L3 长期画像" name="persona" />
          <el-tab-pane :label="`L2 场景档案 (${scenes.length})`" name="scenes" />
          <el-tab-pane :label="`L1 原子便签 (${atoms.length})`" name="atoms" />
          <el-tab-pane label="变更审计日志" name="logs" />
        </el-tabs>
      </div>

      <div v-loading="loading" class="thin-scroll min-h-0 flex-1 overflow-auto p-4">
        <!-- Tab 1: L3 长期画像 -->
        <div v-if="activeTab === 'persona'" class="flex flex-col gap-3">
          <div class="flex items-center justify-between">
            <div class="text-xs text-gray-500">
              新会话开启时自动注入系统提示词（整会话缓存不刷新以保护 Prompt Cache）；仅记录偏好与习惯，不包含业务明细数值。
            </div>
            <div class="flex items-center gap-2">
              <template v-if="!editingPersona">
                <el-button type="primary" size="small" @click="startEditPersona">
                  {{ overview.persona ? '编辑画像' : '手动创建画像' }}
                </el-button>
              </template>
              <template v-else>
                <el-button size="small" @click="editingPersona = false">取消</el-button>
                <el-button type="primary" size="small" :loading="savingPersona" @click="onSavePersona">
                  保存画像
                </el-button>
              </template>
            </div>
          </div>

          <div v-if="editingPersona" class="flex flex-col gap-2">
            <el-input
              v-model="personaDraft"
              type="textarea"
              :rows="14"
              maxlength="2000"
              show-word-limit
              placeholder="输入用户长期画像（Markdown 格式，建议 ≤1500 字）"
            />
          </div>
          <div
            v-else-if="overview.persona?.contentMd"
            class="rounded-xl border border-gray-100 bg-gray-50/60 p-4"
          >
            <div class="mb-3 flex items-center gap-3 border-b border-gray-100 pb-2 text-xs text-gray-400">
              <span>版本 v{{ overview.persona.version }}</span>
              <span>生成时 L1 基数 {{ overview.persona.atomCountAtGen }}</span>
              <span>更新时间 {{ formatTime(overview.persona.updatedAt) }}</span>
            </div>
            <div class="report-markdown text-sm text-gray-800" v-html="renderedPersona" />
          </div>
          <el-empty v-else description="暂未生成 L3 长期画像（对话沉淀 3 条以上便签后自动生成，也可手动创建）" :image-size="70" />
        </div>

        <!-- Tab 2: L2 场景档案 -->
        <div v-else-if="activeTab === 'scenes'" class="flex flex-col gap-3">
          <div class="flex flex-wrap items-center justify-between gap-3">
            <label class="flex items-center gap-1.5 whitespace-nowrap text-xs text-gray-500">
              <span class="shrink-0">所属领域</span>
              <el-select v-model="sceneFilterScope" size="small" class="!w-[140px]" @change="loadScenes">
                <el-option v-for="opt in scopeOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
              </el-select>
            </label>
            <span class="text-xs text-gray-400">
              红橙黄容量防线：12 黄线 / 14 橙线自动合并低热场景 / 15 硬上限
            </span>
          </div>

          <div v-if="scenes.length" class="grid grid-cols-1 gap-3 md:grid-cols-2 xl:grid-cols-3">
            <div
              v-for="sc in scenes"
              :key="sc.id"
              class="flex flex-col justify-between rounded-xl border border-gray-100 bg-white p-3.5 shadow-sm transition-colors hover:border-blue-100"
            >
              <div>
                <div class="flex items-start justify-between gap-2">
                  <div class="min-w-0">
                    <div class="truncate text-sm font-semibold text-gray-900">{{ sc.sceneName }}</div>
                    <div class="mt-1 flex items-center gap-2">
                      <el-tag size="small" effect="plain">{{ scopeLabel(sc.agentScope) }}</el-tag>
                      <span class="text-[11px] text-gray-400">热度 {{ sc.heat }} · v{{ sc.version }}</span>
                    </div>
                  </div>
                </div>
                <p class="mt-2.5 line-clamp-3 text-xs leading-5 text-gray-600">{{ sc.summary }}</p>
              </div>
              <div class="mt-3 flex items-center justify-between border-t border-gray-50 pt-2">
                <span class="text-[11px] text-gray-400">{{ formatTime(sc.updatedAt) }}</span>
                <div class="flex items-center gap-3">
                  <el-button link type="primary" size="small" @click="openSceneDrawer(sc)">查看正文</el-button>
                  <el-button link type="danger" size="small" @click="onDeleteScene(sc)">删除</el-button>
                </div>
              </div>
            </div>
          </div>
          <el-empty v-else description="暂无 L2 场景档案" :image-size="70" />
        </div>

        <!-- Tab 3: L1 原子便签 -->
        <div v-else-if="activeTab === 'atoms'" class="flex flex-col gap-3">
          <div class="flex flex-wrap items-center gap-x-4 gap-y-2.5">
            <label class="flex items-center gap-1.5 whitespace-nowrap text-xs text-gray-500">
              <span class="shrink-0">领域</span>
              <el-select v-model="atomFilters.agentScope" size="small" class="!w-[136px]" @change="loadAtoms">
                <el-option v-for="opt in scopeOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
              </el-select>
            </label>
            <label class="flex items-center gap-1.5 whitespace-nowrap text-xs text-gray-500">
              <span class="shrink-0">类型</span>
              <el-select v-model="atomFilters.atomType" size="small" class="!w-[128px]" @change="loadAtoms">
                <el-option label="全部类型" value="all" />
                <el-option label="画像偏好" value="persona" />
                <el-option label="事实别名" value="episodic" />
                <el-option label="行为指令" value="instruction" />
              </el-select>
            </label>
            <label class="flex items-center gap-1.5 whitespace-nowrap text-xs text-gray-500">
              <span class="shrink-0">状态</span>
              <el-select v-model="atomFilters.status" size="small" class="!w-[160px]" @change="loadAtoms">
                <el-option label="活跃 + 已替代" value="all" />
                <el-option label="仅活跃 active" value="active" />
                <el-option label="已替代 superseded" value="superseded" />
              </el-select>
            </label>
            <label class="flex items-center gap-1.5 whitespace-nowrap text-xs text-gray-500">
              <span class="shrink-0">关键词</span>
              <el-input
                v-model="atomFilters.keyword"
                size="small"
                clearable
                placeholder="搜便签内容或场景"
                class="!w-[200px]"
                @keyup.enter="loadAtoms"
                @clear="loadAtoms"
              />
            </label>
            <el-button size="small" type="primary" plain @click="loadAtoms">查询</el-button>
            <el-button size="small" type="primary" class="ml-auto" @click="openCreateAtom">
              <el-icon class="mr-1"><Plus /></el-icon>新增记忆
            </el-button>
          </div>

          <el-table v-if="atoms.length" :data="atoms" size="small" stripe class="w-full">
            <el-table-column label="领域 / 类型" width="170">
              <template #default="{ row }">
                <div class="flex flex-wrap items-center gap-1">
                  <el-tag size="small" effect="plain">{{ scopeLabel(row.agentScope) }}</el-tag>
                  <el-tag size="small" :type="atomTypeTag(row.atomType)" effect="light">{{ row.atomType }}</el-tag>
                </div>
              </template>
            </el-table-column>
            <el-table-column prop="sceneName" label="归属场景" width="140" show-overflow-tooltip />
            <el-table-column label="记忆正文" min-width="280">
              <template #default="{ row }">
                <div class="text-xs font-medium text-gray-800">{{ row.content }}</div>
                <div v-if="row.background" class="mt-0.5 text-[11px] text-gray-400">背景：{{ row.background }}</div>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="120">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  :type="row.status === 'active' ? 'success' : row.status === 'deleted' ? 'danger' : 'warning'"
                  effect="plain"
                >
                  {{ row.status || 'superseded' }}
                </el-tag>
                <div v-if="row.supersededBy" class="mt-0.5 font-mono text-[10px] text-gray-400">
                  → {{ row.supersededBy }}
                </div>
              </template>
            </el-table-column>
            <el-table-column label="版本 / 权重" width="95">
              <template #default="{ row }">
                <span class="text-xs text-gray-600">v{{ row.version }} · {{ row.priority }}</span>
              </template>
            </el-table-column>
            <el-table-column label="更新时间" width="150">
              <template #default="{ row }">
                <span class="text-xs text-gray-400">{{ formatTime(row.updatedAt) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="110" fixed="right">
              <template #default="{ row }">
                <div class="flex items-center gap-3">
                  <el-button link type="primary" size="small" @click="openEditAtom(row)">编辑</el-button>
                  <el-button link type="danger" size="small" @click="onDeleteAtom(row)">删除</el-button>
                </div>
              </template>
            </el-table-column>
          </el-table>
          <el-empty v-else description="暂无符合条件的 L1 原子便签" :image-size="70" />
        </div>

        <!-- Tab 4: 变更审计日志 -->
        <div v-else-if="activeTab === 'logs'" class="flex flex-col gap-3">
          <div class="flex items-center justify-between">
            <span class="text-xs text-gray-500">展示 L1 冲突决策（store/update/merge/skip）、L2 合并与 L3 画像重写记录。</span>
            <div class="flex items-center gap-3">
              <label v-if="userStore.isAdmin" class="flex items-center gap-1.5 text-xs text-gray-600">
                <span>查看全员日志</span>
                <el-switch v-model="logsAllUsers" size="small" @change="loadOpLogs" />
              </label>
              <el-button
                type="danger"
                plain
                size="small"
                :disabled="!opLogs.length"
                :loading="clearingLogs"
                @click="onClearLogs"
              >
                <el-icon class="mr-1"><Delete /></el-icon>清空日志
              </el-button>
            </div>
          </div>
          <el-table v-if="opLogs.length" :data="opLogs" size="small" stripe class="w-full">
            <el-table-column prop="layer" label="层级" width="80">
              <template #default="{ row }">
                <el-tag size="small" effect="plain">{{ row.layer }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="op" label="操作" width="110">
              <template #default="{ row }">
                <span class="font-mono text-xs text-gray-700">{{ row.op }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="targetId" label="目标 ID" width="170" show-overflow-tooltip>
              <template #default="{ row }">
                <span class="font-mono text-xs text-gray-500">{{ row.targetId || '—' }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="afterJson" label="变更后摘要" min-width="240" show-overflow-tooltip />
            <el-table-column prop="reason" label="理由" min-width="200" show-overflow-tooltip />
            <el-table-column label="时间" width="150">
              <template #default="{ row }">
                <span class="text-xs text-gray-400">{{ formatTime(row.createdAt) }}</span>
              </template>
            </el-table-column>
          </el-table>
          <el-empty v-else description="暂无记忆变更审计日志" :image-size="70" />
        </div>
      </div>
    </div>

    <!-- L2 场景详情抽屉 -->
    <el-drawer
      v-model="sceneDrawerVisible"
      :title="activeScene ? `${activeScene.sceneName} · 场景档案` : '场景档案'"
      direction="rtl"
      size="520px"
      append-to-body
    >
      <div v-if="activeScene" class="flex h-full flex-col gap-3">
        <div class="flex items-center gap-2 text-xs text-gray-500">
          <el-tag size="small" effect="plain">{{ scopeLabel(activeScene.agentScope) }}</el-tag>
          <span>热度 {{ activeScene.heat }}</span>
          <span>版本 v{{ activeScene.version }}</span>
        </div>
        <div class="min-h-0 flex-1 overflow-auto rounded-lg border border-gray-100 bg-gray-50/50 p-4">
          <div class="report-markdown text-sm text-gray-800" v-html="renderedSceneMd" />
        </div>
      </div>
    </el-drawer>

    <!-- L1 便签新增 / 编辑弹窗 -->
    <el-dialog
      v-model="atomDialogVisible"
      :title="atomDialogMode === 'create' ? '新增记忆便签' : '编辑记忆便签'"
      width="640px"
      destroy-on-close
    >
      <el-form :model="atomForm" label-width="92px">
        <el-form-item v-if="atomDialogMode === 'create'" label="所属领域">
          <el-select v-model="atomForm.agentScope" class="!w-full">
            <el-option
              v-for="opt in scopeOptions.filter((o) => o.value !== 'all')"
              :key="opt.value"
              :label="opt.label"
              :value="opt.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item v-if="atomDialogMode === 'create'" label="记忆类型">
          <el-select v-model="atomForm.atomType" class="!w-full">
            <el-option label="画像偏好 (persona)" value="persona" />
            <el-option label="事实别名 (episodic)" value="episodic" />
            <el-option label="行为指令 (instruction)" value="instruction" />
          </el-select>
        </el-form-item>
        <el-form-item label="归属场景">
          <el-input v-model="atomForm.sceneName" placeholder="例如：问数口径偏好（留空默认「通用偏好」）" />
        </el-form-item>
        <el-form-item label="便签正文">
          <el-input v-model="atomForm.content" type="textarea" :rows="3" maxlength="500" show-word-limit />
        </el-form-item>
        <el-form-item label="背景说明">
          <el-input v-model="atomForm.background" type="textarea" :rows="2" maxlength="300" show-word-limit />
        </el-form-item>
        <el-form-item label="优先级">
          <el-input-number v-model="atomForm.priority" :min="1" :max="100" />
        </el-form-item>
      </el-form>
      <template #footer>
        <div class="flex justify-end gap-2">
          <el-button @click="atomDialogVisible = false">取消</el-button>
          <el-button type="primary" :loading="savingAtom" @click="onSaveAtom">保存</el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Delete, Plus, Refresh } from '@element-plus/icons-vue'
import MarkdownIt from 'markdown-it'
import { useUserStore } from '@/stores/user'
import {
  clearAllMyMemory,
  clearMemoryOpLogs,
  createMemoryAtom,
  deleteMemoryAtom,
  deleteMemoryScene,
  fetchMemoryOverview,
  listMemoryAtoms,
  listMemoryOpLogs,
  listMemoryScenes,
  resetMockMemory,
  saveMemoryPersona,
  toggleGlobalMemory,
  toggleUserMemory,
  updateMemoryAtom
} from '@/api/memory'

const md = new MarkdownIt({ html: false, linkify: true, breaks: true })
const route = useRoute()
const userStore = useUserStore()

const mockMode = ref(route.query.mock === '1')
const mockPreset = ref('rich')

const loading = ref(false)
const toggleLoading = ref(false)
const activeTab = ref('persona')

const overview = ref({
  moduleEnabled: true,
  globalEnabled: true,
  userEnabled: true,
  effectiveEnabled: true,
  distillModelCode: 'glm-5.3-flash',
  activeAtoms: 0,
  supersededAtoms: 0,
  sceneCount: 0,
  l2MaxScenes: 15,
  persona: null,
  adminStats: null
})

const scenes = ref([])
const sceneFilterScope = ref('all')
const sceneDrawerVisible = ref(false)
const activeScene = ref(null)

const atoms = ref([])
const atomFilters = reactive({
  agentScope: 'all',
  atomType: 'all',
  status: 'all',
  keyword: ''
})

const editingPersona = ref(false)
const personaDraft = ref('')
const savingPersona = ref(false)

const atomDialogVisible = ref(false)
const atomDialogMode = ref('create') // 'create' | 'edit'
const savingAtom = ref(false)
const editingAtomId = ref('')
const atomForm = reactive({
  agentScope: 'global',
  atomType: 'instruction',
  sceneName: '',
  content: '',
  background: '',
  priority: 90
})

const opLogs = ref([])
const logsAllUsers = ref(false)
const clearingLogs = ref(false)

const scopeOptions = [
  { label: '全部领域', value: 'all' },
  { label: '全局通用', value: 'global' },
  { label: '数据分析', value: 'data-analysis' },
  { label: '首次填报', value: 'declarant-fill' },
  { label: '审核审批', value: 'reviewer-workflow' },
  { label: '驳回重提', value: 'declarant-workflow' }
]

const statusLabel = computed(() => {
  if (!overview.value.moduleEnabled) return '模块未启用'
  if (!overview.value.globalEnabled) return '全局已关闭'
  if (!overview.value.userEnabled) return '个人已关闭'
  return '记忆生效中'
})

const sceneCountClass = computed(() => {
  const c = overview.value.sceneCount || 0
  const max = overview.value.l2MaxScenes || 15
  if (c >= max) return 'text-red-500'
  if (c >= max - 1) return 'text-orange-500'
  if (c >= max - 3) return 'text-amber-600'
  return 'text-gray-900'
})

const renderedPersona = computed(() => md.render(overview.value.persona?.contentMd || ''))
const renderedSceneMd = computed(() => md.render(activeScene.value?.contentMd || ''))

function scopeLabel(scope) {
  const found = scopeOptions.find((o) => o.value === scope)
  return found ? found.label : scope || '全局通用'
}

function atomTypeTag(t) {
  if (t === 'persona') return 'primary'
  if (t === 'instruction') return 'warning'
  return 'info'
}

function formatTime(val) {
  if (!val) return '—'
  return String(val).replace('T', ' ').slice(0, 19)
}

async function loadOverview() {
  overview.value = await fetchMemoryOverview(mockMode.value, userStore.isAdmin)
}

async function loadScenes() {
  scenes.value = await listMemoryScenes({ agentScope: sceneFilterScope.value }, mockMode.value)
}

async function loadAtoms() {
  atoms.value = await listMemoryAtoms({ ...atomFilters }, mockMode.value)
}

async function loadOpLogs() {
  opLogs.value = await listMemoryOpLogs({ allUsers: logsAllUsers.value, limit: 50 }, mockMode.value)
}

async function onClearLogs() {
  const scopeText = logsAllUsers.value ? '全员' : '我的'
  await ElMessageBox.confirm(
    `此操作将清空${scopeText}记忆变更审计日志，且不可恢复，是否继续？`,
    `清空${scopeText}审计日志`,
    { type: 'warning', confirmButtonText: '确认清空', cancelButtonText: '取消' }
  )
  clearingLogs.value = true
  try {
    await clearMemoryOpLogs({ allUsers: logsAllUsers.value }, mockMode.value)
    ElMessage.success(`已清空${scopeText}记忆变更审计日志`)
    await loadOpLogs()
  } catch {
    /* request.js 已统一弹错 */
  } finally {
    clearingLogs.value = false
  }
}

async function loadAll() {
  loading.value = true
  try {
    await Promise.all([loadOverview(), loadScenes(), loadAtoms(), loadOpLogs()])
  } catch {
    /* request.js 已统一弹错 */
  } finally {
    loading.value = false
  }
}

function onMockModeChange() {
  if (mockMode.value) {
    resetMockMemory(mockPreset.value)
  }
  loadAll()
}

function onMockPresetChange(preset) {
  resetMockMemory(preset)
  loadAll()
}

async function onToggleUser(val) {
  toggleLoading.value = true
  try {
    await toggleUserMemory(val, mockMode.value)
    ElMessage.success(val ? '个人长期记忆已开启' : '个人长期记忆已关闭')
    await loadAll()
  } catch {
    /* request.js 已统一弹错 */
  } finally {
    toggleLoading.value = false
  }
}

async function onToggleGlobal(val) {
  toggleLoading.value = true
  try {
    await toggleGlobalMemory(val, mockMode.value)
    ElMessage.success(val ? '全局长期记忆热开关已开启' : '全局长期记忆热开关已关闭')
    await loadAll()
  } catch {
    /* request.js 已统一弹错 */
  } finally {
    toggleLoading.value = false
  }
}

function startEditPersona() {
  personaDraft.value = overview.value.persona?.contentMd || ''
  editingPersona.value = true
}

async function onSavePersona() {
  savingPersona.value = true
  try {
    await saveMemoryPersona(personaDraft.value, mockMode.value)
    ElMessage.success('长期画像已保存')
    editingPersona.value = false
    await loadOverview()
  } catch {
    /* request.js 已统一弹错 */
  } finally {
    savingPersona.value = false
  }
}

function openSceneDrawer(sc) {
  activeScene.value = sc
  sceneDrawerVisible.value = true
}

async function onDeleteScene(sc) {
  await ElMessageBox.confirm(`确认删除场景档案「${sc.sceneName}」？`, '删除确认', { type: 'warning' })
  await deleteMemoryScene(sc.id, mockMode.value)
  ElMessage.success('场景档案已删除')
  await loadAll()
}

function openCreateAtom() {
  atomDialogMode.value = 'create'
  editingAtomId.value = ''
  atomForm.agentScope = 'global'
  atomForm.atomType = 'instruction'
  atomForm.sceneName = ''
  atomForm.content = ''
  atomForm.background = ''
  atomForm.priority = 90
  atomDialogVisible.value = true
}

function openEditAtom(row) {
  atomDialogMode.value = 'edit'
  editingAtomId.value = row.id
  atomForm.sceneName = row.sceneName || ''
  atomForm.content = row.content || ''
  atomForm.background = row.background || ''
  atomForm.priority = row.priority ?? 70
  atomDialogVisible.value = true
}

async function onSaveAtom() {
  savingAtom.value = true
  try {
    if (atomDialogMode.value === 'create') {
      const res = await createMemoryAtom({ ...atomForm }, mockMode.value)
      const actionTextMap = {
        store: '已新增记忆',
        update: '已更新相似旧记忆',
        merge: '已与旧记忆合并保存',
        skip: '已存在相同记忆，未重复写入'
      }
      ElMessage.success(res?.message || actionTextMap[res?.action] || '记忆已保存')
    } else {
      await updateMemoryAtom(
        editingAtomId.value,
        {
          sceneName: atomForm.sceneName,
          content: atomForm.content,
          background: atomForm.background,
          priority: atomForm.priority
        },
        mockMode.value
      )
      ElMessage.success('便签已更新')
    }
    atomDialogVisible.value = false
    await loadAll()
  } catch {
    /* request.js 已统一弹错 */
  } finally {
    savingAtom.value = false
  }
}

async function onDeleteAtom(row) {
  await ElMessageBox.confirm('确认删除这条记忆便签？', '删除确认', { type: 'warning' })
  await deleteMemoryAtom(row.id, mockMode.value)
  ElMessage.success('便签已删除')
  await loadAll()
}

async function onClearAll() {
  await ElMessageBox.confirm(
    '此操作将清空你的 L3 长期画像、全部 L2 场景档案与 L1 原子便签，且不可恢复，是否继续？',
    '一键清空记忆',
    { type: 'warning', confirmButtonText: '确认清空', cancelButtonText: '取消' }
  )
  await clearAllMyMemory(mockMode.value)
  ElMessage.success('已清空全部个人长期记忆')
  await loadAll()
}

function onTabChange(tab) {
  if (tab === 'logs') {
    loadOpLogs()
  }
}

onMounted(() => {
  if (mockMode.value) {
    resetMockMemory(mockPreset.value)
  }
  loadAll()
})
</script>

<style scoped>
/* 去除 el-tabs 默认底边距与重复底线，使激活下划线贴合卡片头部分割线 */
.memory-tabs :deep(.el-tabs__header) {
  margin-bottom: 0;
}

.memory-tabs :deep(.el-tabs__nav-wrap::after) {
  display: none;
}
</style>
