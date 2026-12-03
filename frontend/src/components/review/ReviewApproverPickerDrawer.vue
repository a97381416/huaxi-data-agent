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
      <!-- 搜索 -->
      <el-input
        v-model="keyword"
        size="default"
        placeholder="输入姓名搜索（跨部门）"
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
        <span class="ml-auto text-[11px] text-gray-400">已选 {{ draftIds.length }} 人</span>
      </div>

      <!-- 常用推荐 -->
      <div v-if="activeTab === 'recommend' && !keyword.trim()" class="space-y-1.5">
        <div class="text-[11px] text-gray-400">按本项目 / 子阶段历史推荐</div>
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
            <span class="block truncate text-xs font-medium text-gray-800">{{ u.nickname }}</span>
            <span class="block truncate text-[11px] text-gray-400">{{ u.deptName || '—' }}</span>
          </span>
          <span class="flex h-4 w-4 shrink-0 items-center justify-center rounded border" :class="isSelected(u.userId) ? 'border-blue-600 bg-blue-600 text-white' : 'border-gray-300 bg-white'">
            <span v-if="isSelected(u.userId)" class="text-[10px]">✓</span>
          </span>
        </button>
      </div>

      <!-- 按部门 -->
      <template v-if="activeTab === 'dept' || keyword.trim()">
        <div v-if="activeTab === 'dept' && !keyword.trim()" class="flex flex-wrap gap-1.5">
          <button
            v-for="d in depts"
            :key="d.deptId"
            type="button"
            class="rounded-full border px-2 py-0.5 text-[11px]"
            :class="deptId === d.deptId ? 'border-blue-200 bg-blue-50 font-medium text-blue-600' : 'border-gray-200 bg-white text-gray-500'"
            @click="selectDept(d.deptId)"
          >{{ d.name }}</button>
        </div>
        <div class="thin-scroll min-h-0 flex-1 overflow-y-auto">
          <div v-if="loading" class="flex items-center justify-center gap-2 py-8 text-xs text-gray-400">
            <el-icon :size="14" class="is-loading"><Loading /></el-icon>
            正在查询人员…
          </div>
          <div v-else-if="!users.length" class="rounded-lg border border-dashed border-gray-200 px-3 py-6 text-center text-xs text-gray-400">
            未找到匹配人员，请更换关键字或部门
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
                <span class="block truncate text-xs font-medium text-gray-800">{{ u.nickname }}</span>
                <span class="block truncate text-[11px] text-gray-400">{{ u.deptName || '—' }}</span>
              </span>
              <span class="flex h-4 w-4 shrink-0 items-center justify-center rounded border" :class="isSelected(u.userId) ? 'border-blue-600 bg-blue-600 text-white' : 'border-gray-300 bg-white'">
                <span v-if="isSelected(u.userId)" class="text-[10px]">✓</span>
              </span>
            </button>
          </div>
        </div>
      </template>
    </div>

    <template #footer>
      <div class="flex items-center justify-between gap-2">
        <span class="text-[11px] text-gray-400">未确认前不影响工作台已选人员</span>
        <div class="flex items-center gap-2">
          <el-button size="small" @click="cancel">取消</el-button>
          <el-button size="small" type="primary" :disabled="!draftIds.length" @click="confirm">确认选择（{{ draftIds.length }}）</el-button>
        </div>
      </div>
    </template>
  </el-drawer>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { Loading } from '@element-plus/icons-vue'
import { fetchCoauditUsers } from '@/api/review'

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
const users = ref([])
const loading = ref(false)
const draftUsers = ref([])
let searchTimer = null
let requestSeq = 0

const draftIds = computed(() => draftUsers.value.map((u) => u.userId))

watch(visible, (open) => {
  if (!open) return
  keyword.value = ''
  activeTab.value = props.recommended.length ? 'recommend' : 'dept'
  draftUsers.value = (props.selectedIds || [])
    .map((id) => {
      const known = [...props.recommended, ...users.value].find((u) => u.userId === id)
      return known || { userId: id, nickname: id, deptName: '' }
    })
  if (activeTab.value === 'dept' && props.depts.length) {
    selectDept(props.depts[0].deptId)
  }
})

function switchTab(tab) {
  activeTab.value = tab
  keyword.value = ''
  if (tab === 'dept' && !deptId.value && props.depts.length) {
    selectDept(props.depts[0].deptId)
  }
}

function selectDept(id) {
  deptId.value = id
  loadUsers()
}

function scheduleSearch() {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(() => loadUsers(), 300)
}

async function loadUsers() {
  const mySeq = ++requestSeq
  loading.value = true
  try {
    const list = await fetchCoauditUsers({
      deptId: keyword.value.trim() ? '' : deptId.value,
      keyword: keyword.value.trim()
    })
    if (mySeq !== requestSeq) return // 丢弃过期响应
    users.value = Array.isArray(list) ? list : []
  } catch {
    if (mySeq === requestSeq) users.value = []
  } finally {
    if (mySeq === requestSeq) loading.value = false
  }
}

function isSelected(userId) {
  return draftIds.value.includes(userId)
}

function toggle(user) {
  const idx = draftIds.value.indexOf(user.userId)
  if (idx >= 0) draftUsers.value.splice(idx, 1)
  else draftUsers.value.push({ userId: user.userId, nickname: user.nickname, deptName: user.deptName })
}

function confirm() {
  emit('confirm', [...draftUsers.value])
  visible.value = false
}

function cancel() {
  visible.value = false
}
</script>
