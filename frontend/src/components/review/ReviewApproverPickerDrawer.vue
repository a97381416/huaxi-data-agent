<template>
  <el-drawer
    v-model="visible"
    direction="rtl"
    size="480px"
    append-to-body
    class="review-approver-drawer"
  >
    <template #header>
      <div class="flex min-w-0 items-center gap-2">
        <span class="shrink-0 text-[15px]">👥</span>
        <div class="min-w-0">
          <div class="truncate text-[15px] font-semibold text-gray-900">选择下级审批人</div>
          <div class="truncate text-[11px] font-normal text-gray-400">特殊流程 · 部门会签（所选人员全部通过后流程继续）</div>
        </div>
      </div>
    </template>

    <div class="flex h-full flex-col gap-3">
      <!-- 已选预览条：未点确认前仅改本地草稿，可在此直接摘除 -->
      <div class="rounded-lg border border-gray-100 bg-gray-50 px-3 py-2">
        <div class="flex flex-wrap items-center gap-1.5">
          <span class="shrink-0 text-[11px] font-medium text-gray-500">已选（{{ draftIds.length }}）：</span>
          <template v-if="draftUsers.length">
            <span
              v-for="u in draftUsers"
              :key="u.userId"
              class="inline-flex items-center gap-1 rounded-full border border-blue-200 bg-blue-50 px-2 py-0.5 text-[11px] text-blue-700"
            >
              {{ u.nickname }}<span v-if="u.deptName" class="text-blue-400">·{{ u.deptName }}</span>
              <button type="button" class="text-blue-400 hover:text-red-500" @click="toggle(draftUserOf(u.userId))">✕</button>
            </span>
          </template>
          <span v-else class="text-[11px] text-gray-400">尚未勾选审批人，请在下方点选</span>
        </div>
      </div>

      <!-- 搜索（固定不随列表重绘，连续输入不失焦） -->
      <el-input
        v-model="keyword"
        size="default"
        placeholder="输入姓名、部门或职务搜索（支持跨部门检索）…"
        clearable
        @input="scheduleSearch"
      />

      <!-- 页签 -->
      <div class="flex items-center gap-2 border-b border-gray-100 pb-2">
        <button
          v-for="tab in tabs"
          :key="tab.value"
          type="button"
          class="rounded-lg px-2.5 py-1 text-xs"
          :class="activeTab === tab.value ? 'bg-blue-50 font-semibold text-blue-600' : 'text-gray-500 hover:bg-gray-50'"
          @click="switchTab(tab.value)"
        >{{ tab.label }}</button>
        <span class="ml-auto text-[11px] text-gray-400">{{ activeTab === 'recommend' ? '按本项目历史会签记录推荐' : '按组织架构部门筛选' }}</span>
      </div>

      <!-- 常用推荐 -->
      <div v-if="activeTab === 'recommend' && !keyword.trim()" class="thin-scroll min-h-0 flex-1 space-y-1.5 overflow-y-auto pr-1">
        <div v-if="!recommended.length" class="rounded-lg border border-dashed border-gray-200 px-3 py-4 text-center text-xs text-gray-400">
          暂无历史推荐，请切换到「按部门选择」
        </div>
        <button
          v-for="u in recommended"
          :key="u.userId"
          type="button"
          class="flex w-full items-center gap-2 rounded-lg border px-2.5 py-2 text-left transition-colors"
          :class="isSelected(u.userId) ? 'border-blue-200 bg-blue-50/60' : 'border-gray-200 bg-white hover:bg-gray-50'"
          @click="toggle(u)"
        >
          <span class="flex h-7 w-7 shrink-0 items-center justify-center rounded-full bg-blue-100 text-xs font-semibold text-blue-600">
            {{ (u.nickname || '?').slice(0, 1) }}
          </span>
          <span class="min-w-0 flex-1">
            <span class="flex items-center gap-1.5">
              <span class="truncate text-xs font-medium text-gray-800">{{ u.nickname }}</span>
              <span v-if="postNameOf(u)" class="shrink-0 rounded border border-gray-200 bg-gray-50 px-1.5 py-0.5 text-[10px] text-gray-500">{{ postNameOf(u) }}</span>
            </span>
            <span class="block truncate text-[11px] text-gray-400">{{ u.deptName || '—' }}</span>
          </span>
          <span class="flex h-4 w-4 shrink-0 items-center justify-center rounded border" :class="isSelected(u.userId) ? 'border-blue-600 bg-blue-600 text-white' : 'border-gray-300 bg-white'">
            <span v-if="isSelected(u.userId)" class="text-[10px]">✓</span>
          </span>
        </button>
      </div>

      <!-- 按部门 / 跨部门搜索 -->
      <template v-if="activeTab === 'dept' || keyword.trim()">
        <div v-if="activeTab === 'dept' && !keyword.trim()" class="flex flex-wrap gap-1.5">
          <button
            v-for="d in deptList"
            :key="d.deptId"
            type="button"
            class="rounded-full border px-2 py-0.5 text-[11px]"
            :class="deptId === d.deptId ? 'border-blue-200 bg-blue-50 font-medium text-blue-600' : 'border-gray-200 bg-white text-gray-500'"
            @click="selectDept(d.deptId)"
          >{{ d.name }}</button>
        </div>
        <div class="thin-scroll min-h-0 flex-1 overflow-y-auto pr-1">
          <div v-if="loading" class="flex items-center justify-center gap-2 py-8 text-xs text-gray-400">
            <el-icon :size="14" class="is-loading"><Loading /></el-icon>
            正在查询人员…
          </div>
          <div v-else-if="!users.length" class="rounded-lg border border-dashed border-gray-200 px-3 py-6 text-center text-xs text-gray-400">
            未找到匹配人员，请更换关键词或切换部门
          </div>
          <div v-else class="space-y-1">
            <button
              v-for="u in users"
              :key="u.userId"
              type="button"
              class="flex w-full items-center gap-2 rounded-lg border px-2.5 py-2 text-left transition-colors"
              :class="isSelected(u.userId) ? 'border-blue-200 bg-blue-50/60' : 'border-gray-200 bg-white hover:bg-gray-50'"
              @click="toggle(u)"
            >
              <span class="flex h-7 w-7 shrink-0 items-center justify-center rounded-full bg-gray-100 text-xs font-semibold text-gray-600">
                {{ (u.nickname || '?').slice(0, 1) }}
              </span>
              <span class="min-w-0 flex-1">
                <span class="flex items-center gap-1.5">
                  <span class="truncate text-xs font-medium text-gray-800">{{ u.nickname }}</span>
                  <span v-if="postNameOf(u)" class="shrink-0 rounded border border-gray-200 bg-gray-50 px-1.5 py-0.5 text-[10px] text-gray-500">{{ postNameOf(u) }}</span>
                </span>
                <span class="block truncate text-[11px] text-gray-400">{{ u.deptName || '—' }}</span>
              </span>
              <span class="flex h-4 w-4 shrink-0 items-center justify-center rounded border" :class="isSelected(u.userId) ? 'border-blue-600 bg-blue-600 text-white' : 'border-gray-300 bg-white'">
                <span v-if="isSelected(u.userId)" class="text-[10px]">✓</span>
              </span>
            </button>
            <div v-if="hasMoreUsers" class="pt-1 text-center">
              <button
                type="button"
                class="rounded-lg border border-gray-200 bg-gray-50 px-3 py-1 text-xs text-gray-600 transition-colors hover:border-blue-300 hover:text-blue-600 disabled:opacity-50"
                :disabled="loadingMore"
                @click="loadMoreUsers"
              >
                <el-icon v-if="loadingMore" :size="12" class="is-loading mr-1"><Loading /></el-icon>
                {{ loadingMore ? '正在加载更多…' : '加载更多人员' }}
              </button>
            </div>
          </div>
        </div>
      </template>
    </div>

    <template #footer>
      <div class="flex items-center justify-between gap-2">
        <span class="text-[11px] text-gray-400">未点确认前不影响工作台已选人员</span>
        <div class="flex items-center gap-2">
          <el-button size="small" @click="cancel">取消</el-button>
          <el-button size="small" type="primary" :disabled="!draftIds.length" @click="confirm">确认选择（{{ draftIds.length }} 人）</el-button>
        </div>
      </div>
    </template>
  </el-drawer>
</template>

<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Loading } from '@element-plus/icons-vue'
import { fetchCoauditDepts, fetchCoauditUsers } from '@/api/review'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  recommended: { type: Array, default: () => [] },
  depts: { type: Array, default: () => [] },
  selectedIds: { type: Array, default: () => [] }
})
const emit = defineEmits(['update:modelValue', 'confirm'])

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v)
})

const tabs = [
  { value: 'recommend', label: '常用推荐' },
  { value: 'dept', label: '按部门选择' }
]
const activeTab = ref('recommend')
const keyword = ref('')
const deptId = ref('')
const USER_PAGE_SIZE = 20
const users = ref([])
const userPageNo = ref(1)
const hasMoreUsers = ref(false)
const loadingMore = ref(false)
const fetchedDepts = ref([])
const loading = ref(false)
const draftUsers = ref([])
let searchTimer = null
let requestSeq = 0

const deptList = computed(() => (props.depts?.length ? props.depts : fetchedDepts.value))
const draftIds = computed(() => draftUsers.value.map((u) => u.userId))

watch(visible, async (open) => {
  if (!open) return
  keyword.value = ''
  activeTab.value = props.recommended.length ? 'recommend' : 'dept'
  draftUsers.value = (props.selectedIds || [])
    .map((id) => {
      const known = [...props.recommended, ...users.value].find((u) => u.userId === id)
      return known || { userId: id, nickname: id, deptName: '', postName: '' }
    })
  if (!props.depts?.length && !fetchedDepts.value.length) {
    try {
      const list = await fetchCoauditDepts()
      fetchedDepts.value = Array.isArray(list) ? list : []
    } catch {
      /* 拦截器已提示 */
    }
  }
  if (activeTab.value === 'dept' && deptList.value.length) {
    selectDept(deptList.value[0].deptId)
  }
})

/** 职务标签：主平台 postName / postNames 兼容提取 */
function postNameOf(u) {
  const p = u?.postName
  if (Array.isArray(p)) return p.filter(Boolean).join(' / ')
  return String(p || '').trim()
}

function draftUserOf(userId) {
  return draftUsers.value.find((u) => u.userId === userId) || { userId }
}

function switchTab(tab) {
  activeTab.value = tab
  keyword.value = ''
  if (tab === 'dept' && !deptId.value && deptList.value.length) {
    selectDept(deptList.value[0].deptId)
  }
}

function selectDept(id) {
  deptId.value = id
  loadUsers(1, false)
}

function scheduleSearch() {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(() => loadUsers(1, false), 300)
}

onBeforeUnmount(() => clearTimeout(searchTimer))

async function loadUsers(page = 1, append = false) {
  const mySeq = ++requestSeq
  if (append) loadingMore.value = true
  else loading.value = true
  try {
    const list = await fetchCoauditUsers({
      deptId: keyword.value.trim() ? '' : deptId.value,
      keyword: keyword.value.trim(),
      pageNo: page,
      pageSize: USER_PAGE_SIZE
    })
    if (mySeq !== requestSeq) return // 丢弃过期响应
    const rows = Array.isArray(list) ? list : []
    userPageNo.value = page
    hasMoreUsers.value = rows.length >= USER_PAGE_SIZE
    if (append) {
      const seen = new Set(users.value.map((u) => u.userId))
      users.value = [...users.value, ...rows.filter((u) => !seen.has(u.userId))]
    } else {
      users.value = rows
    }
  } catch {
    if (mySeq === requestSeq && !append) {
      users.value = []
      hasMoreUsers.value = false
    }
  } finally {
    if (mySeq === requestSeq) {
      loading.value = false
      loadingMore.value = false
    }
  }
}

function loadMoreUsers() {
  if (loadingMore.value || !hasMoreUsers.value) return
  loadUsers(userPageNo.value + 1, true)
}

function isSelected(userId) {
  return draftIds.value.includes(userId)
}

function toggle(user) {
  if (!user?.userId) return
  const idx = draftIds.value.indexOf(user.userId)
  if (idx >= 0) draftUsers.value.splice(idx, 1)
  else draftUsers.value.push({
    userId: user.userId,
    nickname: user.nickname,
    deptName: user.deptName || '',
    postName: postNameOf(user)
  })
}

function confirm() {
  emit('confirm', [...draftUsers.value])
  visible.value = false
}

function cancel() {
  visible.value = false
}
</script>
