import { createRouter, createWebHistory } from 'vue-router'
import { useUserStore } from '@/stores/user'
import { milestones } from '@/testhub/scenarios'

/** 测试功能区：/test/m0 ~ /test/m8，同一页面组件按里程碑渲染 */
function testMenuRoutes() {
  return milestones.map((x) => ({
    path: `test/m${x.m}`,
    name: `test-m${x.m}`,
    component: () => import('@/views/TestHubView.vue'),
    props: { m: x.m },
    meta: { title: `测试 M${x.m} · ${x.short}` }
  }))
}

const routes = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/LoginView.vue'),
    meta: { public: true }
  },
  {
    path: '/',
    component: () => import('@/layouts/MainLayout.vue'),
    children: [
      {
        // 首页/内核演示不再进菜单：默认落地智能对话工作台（页面组件保留，URL 可直达）
        path: '',
        redirect: '/chat'
      },
      {
        path: 'kernel',
        name: 'kernel-demo',
        component: () => import('@/views/KernelDemoView.vue'),
        meta: { title: '内核演示' }
      },
      {
        path: 'chat',
        name: 'chat',
        component: () => import('@/views/ChatView.vue'),
        meta: { title: '智能对话' }
      },
      {
        path: 'memory',
        name: 'memory-manage',
        component: () => import('@/views/MemoryManageView.vue'),
        meta: { title: '我的记忆' }
      },
      {
        path: 'users',
        name: 'user-manage',
        component: () => import('@/views/UserManageView.vue'),
        meta: { title: '用户管理', adminOnly: true }
      },
      {
        path: 'skills',
        name: 'skill-manage',
        component: () => import('@/views/SkillManageView.vue'),
        meta: { title: '技能管理', adminOnly: true }
      },
      {
        path: 'mcp',
        name: 'mcp-manage',
        component: () => import('@/views/McpManageView.vue'),
        meta: { title: 'MCP 服务', adminOnly: true }
      },
      {
        path: 'models',
        name: 'model-manage',
        component: () => import('@/views/ModelManageView.vue'),
        meta: { title: '模型管理', adminOnly: true }
      },
      {
        // AI 预审规则管理（《规则管理》拆分方案：特殊规则库/通用底线/空缺策略/规则建议）
        path: 'review-rules',
        name: 'review-rule-manage',
        component: () => import('@/views/ReviewRuleManageView.vue'),
        meta: { title: '预审规则', adminOnly: true }
      },
      {
        path: 'eval',
        name: 'eval-report',
        component: () => import('@/views/EvalReportView.vue'),
        meta: { title: '评测报告', adminOnly: true }
      },
      {
        // 独立「链路追踪」模块（与 /monitor 解耦）：列表页一行 = 一个会话，详情页 = 单问完整执行链路
        // 普通用户可用（后端强制本人数据隔离），不设 adminOnly
        path: 'traces',
        name: 'trace-list',
        component: () => import('@/views/trace/AgentTraceListView.vue'),
        meta: { title: '链路追踪' }
      },
      {
        path: 'traces/:conversationId',
        name: 'trace-detail',
        component: () => import('@/views/trace/AgentTraceDetailView.vue'),
        props: true,
        meta: { title: '执行链路详情' }
      },
      {
        // 监控中心（融入主框架的普通菜单页：仅页内二级页签 + Ctrl+K 搜索，无独立顶栏/侧栏）
        path: 'monitor',
        component: () => import('@/views/monitor/MonitorShell.vue'),
        children: [
          {
            path: '',
            name: 'monitor-overview',
            component: () => import('@/views/monitor/MonitorOverview.vue'),
            meta: { title: '监控总览', adminOnly: true }
          },
          {
            path: 'traces',
            name: 'monitor-traces',
            component: () => import('@/views/monitor/TraceListView.vue'),
            meta: { title: '会话跟踪', adminOnly: true }
          },
          {
            path: 'traces/:conversationId',
            name: 'monitor-trace-detail',
            component: () => import('@/views/monitor/TraceDetailView.vue'),
            meta: { title: '会话详情', adminOnly: true }
          },
          {
            path: 'reports',
            name: 'monitor-reports',
            component: () => import('@/views/monitor/ReportCenterView.vue'),
            meta: { title: '报告中心', adminOnly: true }
          },
          {
            path: 'rules',
            name: 'monitor-rules',
            component: () => import('@/views/monitor/RuleManageView.vue'),
            meta: { title: '规则管理', adminOnly: true }
          }
        ]
      },
      ...testMenuRoutes(),
      {
        path: 'test/multi-agent-ui',
        name: 'test-multi-agent-ui',
        component: () => import('@/views/MultiAgentUiDemoView.vue'),
        meta: { title: '多Agent UI 10场景验收台' }
      },
      {
        path: 'test',
        redirect: '/test/m0'
      }
    ]
  },
  { path: '/:pathMatch(.*)*', redirect: '/' }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

// 登录守卫：非公开页面无 token 一律跳登录页；adminOnly 页面非 admin 重定向首页
router.beforeEach((to) => {
  const userStore = useUserStore()
  if (!to.meta.public && !userStore.token) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  if (to.path === '/login' && userStore.token) {
    return { path: '/' }
  }
  if (to.meta.adminOnly && !userStore.isAdmin) {
    return { path: '/' }
  }
})

export default router
