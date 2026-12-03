/**
 * 长期记忆中心接口封装（/api/memory/**）+ 前端界面 Mock 演示模式支持。
 *
 * - 真实接口：走 request.js（自动带 Authorization Bearer / R<T> 解包 / 401 跳转）
 * - Mock 模式：支持通过 `/memory?mock=1` 或页面右上角「Mock 演示」切换，内置多场景切换（正常丰富 / 空态 / 已关闭）
 */
import request from './request'

function createInitialMockStore(preset = 'rich') {
  const now = '2026-12-01 18:00:00'
  if (preset === 'empty') {
    return {
      globalEnabled: true,
      userEnabled: true,
      persona: null,
      scenes: [],
      atoms: [],
      opLogs: []
    }
  }
  const disabledPreset = preset === 'disabled'
  return {
    globalEnabled: !disabledPreset,
    userEnabled: true,
    persona: {
      id: 'prs_mock_001',
      contentMd:
        '### 身份与关注领域\n' +
        '- 重点关注 **建安二公司** 及 **成都天府国际生物城** 相关房建总包项目。\n\n' +
        '### 表达与数据口径习惯\n' +
        '- 涉及产值、合同额等金额统计时，统一换算为 **万元** 并保留 **2 位小数**。\n' +
        '- 统计分析报告要求 **结论表格置顶**，核心要点控制在 **3 条以内**。\n\n' +
        '### 常用项目简称映射\n' +
        '- 「生物城三期」指代 **成都天府国际生物城三期房建总包项目**。\n',
      atomCountAtGen: 5,
      version: 3,
      updatedAt: now
    },
    scenes: [
      {
        id: 'scn_mock_001',
        agentScope: 'data-analysis',
        sceneName: '问数口径偏好',
        summary: '金额统一按万元保留2位小数，表格置顶、结论≤3条，重点关注建安二公司。',
        contentMd:
          '### 问数口径与展示规范\n\n' +
          '- **金额单位**：默认将元换算为万元展示，保留 2 位小数。\n' +
          '- **排版顺序**：核心汇总表格置顶，文字分析精炼至 3 条以内。\n' +
          '- **重点关注**：优先高亮建安二公司各项目备案率与产值对比。',
        heat: 12,
        version: 2,
        updatedAt: now
      },
      {
        id: 'scn_mock_002',
        agentScope: 'global',
        sceneName: '生物城三期项目',
        summary: '“生物城三期”映射成都天府国际生物城三期房建总包项目，常用主体施工阶段。',
        contentMd:
          '### 项目简称与上下文\n\n' +
          '- **简称映射**：「生物城三期」= 成都天府国际生物城三期房建总包项目。\n' +
          '- **常用阶段**：主体施工阶段隐蔽工程验收。',
        heat: 8,
        version: 1,
        updatedAt: now
      },
      {
        id: 'scn_mock_003',
        agentScope: 'reviewer-workflow',
        sceneName: '安全交底审核规范',
        summary: '安全交底附件支持电子签章单签放行（已替代旧双签要求）。',
        contentMd:
          '### 审核把关规则\n\n' +
          '- **安全交底附件**：当前制度支持电子签章单签放行，不再强制监理与施工方双签。',
        heat: 5,
        version: 2,
        updatedAt: now
      }
    ],
    atoms: [
      {
        id: 'atc_mock_101',
        agentScope: 'data-analysis',
        atomType: 'persona',
        sceneName: '问数口径偏好',
        content: '查询产值与合同额默认使用万元单位并保留2位小数',
        background: '用户多次强调金额需要按万元对齐财务汇报口径',
        priority: 90,
        sourceConvId: 'conv_mock_01',
        sourceSessionId: 'sess_mock_01',
        status: 'active',
        supersededBy: null,
        version: 1,
        createdAt: '2026-11-28 09:30:00',
        updatedAt: now
      },
      {
        id: 'atc_mock_102',
        agentScope: 'data-analysis',
        atomType: 'instruction',
        sceneName: '问数口径偏好',
        content: '输出统计报告时表格置顶，核心结论控制在3条以内',
        background: '领导快速浏览汇报时的固定阅读习惯',
        priority: 85,
        sourceConvId: 'conv_mock_01',
        sourceSessionId: 'sess_mock_02',
        status: 'active',
        supersededBy: null,
        version: 1,
        createdAt: '2026-11-28 09:35:00',
        updatedAt: now
      },
      {
        id: 'atc_mock_103',
        agentScope: 'global',
        atomType: 'episodic',
        sceneName: '生物城三期项目',
        content: '用户简称“生物城三期”指代成都天府国际生物城三期房建总包项目',
        background: '跨会话指代消除别名映射',
        priority: 88,
        sourceConvId: 'conv_mock_02',
        sourceSessionId: 'sess_mock_03',
        status: 'active',
        supersededBy: null,
        version: 1,
        createdAt: '2026-11-29 14:10:00',
        updatedAt: now
      },
      {
        id: 'atc_mock_208',
        agentScope: 'reviewer-workflow',
        atomType: 'instruction',
        sceneName: '安全交底审核规范',
        content: '初审安全交底附件支持电子签章单签放行（替代旧双签要求）',
        background: '2026-12 新制度更新覆盖旧规则 atc_mock_100',
        priority: 95,
        sourceConvId: 'conv_mock_03',
        sourceSessionId: 'sess_mock_04',
        status: 'active',
        supersededBy: null,
        version: 2,
        createdAt: now,
        updatedAt: now
      },
      {
        id: 'atc_mock_100',
        agentScope: 'reviewer-workflow',
        atomType: 'instruction',
        sceneName: '安全交底审核规范',
        content: '初审安全交底附件必须监理和施工方双签才放行',
        background: '旧版双签规定（已被新规替代）',
        priority: 80,
        sourceConvId: 'conv_mock_00',
        sourceSessionId: 'sess_mock_00',
        status: 'superseded',
        supersededBy: 'atc_mock_208',
        version: 1,
        createdAt: '2026-11-10 10:00:00',
        updatedAt: now
      }
    ],
    opLogs: [
      {
        id: 9001,
        tenantId: '0',
        userId: '1',
        layer: 'l1',
        op: 'update',
        targetId: 'atc_mock_208',
        beforeJson: '初审安全交底附件必须监理和施工方双签才放行',
        afterJson: '初审安全交底附件支持电子签章单签放行（替代旧双签要求）',
        reason: '新制度推翻旧双签要求，自动废止旧便签 atc_mock_100 并生成 v2',
        createdAt: now
      },
      {
        id: 9002,
        tenantId: '0',
        userId: '1',
        layer: 'l2',
        op: 'l2_upsert',
        targetId: 'scn_mock_003',
        beforeJson: null,
        afterJson: '安全交底附件支持电子签章单签放行（已替代旧双签要求）。',
        reason: '更新场景档案: 安全交底审核规范',
        createdAt: now
      },
      {
        id: 9003,
        tenantId: '0',
        userId: '1',
        layer: 'l3',
        op: 'l3_rewrite',
        targetId: 'prs_mock_001',
        beforeJson: null,
        afterJson: '版本 v3 增量重写',
        reason: '增量重写L3用户长期画像',
        createdAt: now
      }
    ]
  }
}

let mockState = createInitialMockStore('rich')

export function resetMockMemory(preset = 'rich') {
  mockState = createInitialMockStore(preset)
}

function mockOverview(isAdmin = true) {
  const activeAtoms = mockState.atoms.filter((a) => a.status === 'active').length
  const supersededAtoms = mockState.atoms.filter((a) => a.status === 'superseded').length
  return {
    moduleEnabled: true,
    globalEnabled: mockState.globalEnabled,
    userEnabled: mockState.userEnabled,
    effectiveEnabled: mockState.globalEnabled && mockState.userEnabled,
    distillModelCode: 'glm-5.3-flash',
    activeAtoms,
    supersededAtoms,
    sceneCount: mockState.scenes.length,
    l2MaxScenes: 15,
    persona: mockState.persona,
    adminStats: isAdmin
      ? {
          totalUsers: 3,
          totalActiveAtoms: activeAtoms + 12,
          totalScenes: mockState.scenes.length + 5,
          totalPersonas: 3
        }
      : null
  }
}

export async function fetchMemoryOverview(mock = false, isAdmin = true, silentError = false) {
  if (mock) return mockOverview(isAdmin)
  return request.get('/api/memory/overview', { silentError })
}

export async function toggleUserMemory(enabled, mock = false) {
  if (mock) {
    mockState.userEnabled = !!enabled
    mockState.opLogs.unshift({
      id: Date.now(),
      tenantId: '0',
      userId: 'mock',
      layer: 'setting',
      op: 'toggle',
      targetId: 'user:mock',
      afterJson: JSON.stringify({ enabled: mockState.userEnabled }),
      reason: mockState.userEnabled ? '热开关开启个人记忆' : '热开关关闭个人记忆',
      createdAt: new Date().toISOString().slice(0, 19).replace('T', ' ')
    })
    return {
      userEnabled: mockState.userEnabled,
      effectiveEnabled: mockState.globalEnabled && mockState.userEnabled
    }
  }
  return request.put('/api/memory/toggle/user', null, { params: { enabled } })
}

export async function toggleGlobalMemory(enabled, mock = false) {
  if (mock) {
    mockState.globalEnabled = !!enabled
    mockState.opLogs.unshift({
      id: Date.now(),
      tenantId: '0',
      userId: 'admin',
      layer: 'setting',
      op: 'toggle',
      targetId: 'global',
      afterJson: JSON.stringify({ enabled: mockState.globalEnabled }),
      reason: mockState.globalEnabled ? '热开关开启全局长期记忆' : '热开关关闭全局长期记忆',
      createdAt: new Date().toISOString().slice(0, 19).replace('T', ' ')
    })
    return {
      globalEnabled: mockState.globalEnabled,
      effectiveEnabled: mockState.globalEnabled && mockState.userEnabled
    }
  }
  return request.put('/api/memory/toggle/global', null, { params: { enabled } })
}

export async function saveMemoryPersona(contentMd, mock = false) {
  if (mock) {
    const now = new Date().toISOString().slice(0, 19).replace('T', ' ')
    mockState.persona = {
      id: mockState.persona?.id || 'prs_mock_001',
      contentMd,
      atomCountAtGen: mockState.atoms.filter((a) => a.status === 'active').length,
      version: (mockState.persona?.version || 0) + 1,
      updatedAt: now
    }
    return mockState.persona
  }
  return request.put('/api/memory/persona', { contentMd })
}

export async function listMemoryScenes(params = {}, mock = false) {
  if (mock) {
    const { agentScope } = params
    return mockState.scenes.filter(
      (s) => !agentScope || agentScope === 'all' || s.agentScope === agentScope
    )
  }
  return request.get('/api/memory/scenes', { params })
}

export async function deleteMemoryScene(id, mock = false) {
  if (mock) {
    mockState.scenes = mockState.scenes.filter((s) => s.id !== id)
    return true
  }
  return request.delete(`/api/memory/scenes/${id}`)
}

export async function listMemoryAtoms(params = {}, mock = false) {
  if (mock) {
    const { agentScope, atomType, status, keyword } = params
    return mockState.atoms.filter((a) => {
      if (agentScope && agentScope !== 'all' && a.agentScope !== agentScope) return false
      if (atomType && atomType !== 'all' && a.atomType !== atomType) return false
      if (status && status !== 'all' && a.status !== status) return false
      if (keyword) {
        const kw = keyword.toLowerCase()
        if (
          !a.content.toLowerCase().includes(kw) &&
          !(a.sceneName || '').toLowerCase().includes(kw)
        ) {
          return false
        }
      }
      return true
    })
  }
  return request.get('/api/memory/atoms', { params })
}

export async function createMemoryAtom(payload, mock = false) {
  if (mock) {
    const now = new Date().toISOString().slice(0, 19).replace('T', ' ')
    const atom = {
      id: 'atc_mock_' + Date.now(),
      agentScope: payload.agentScope || 'global',
      atomType: payload.atomType || 'instruction',
      sceneName: payload.sceneName || '通用偏好',
      content: payload.content,
      background: payload.background || '',
      priority: payload.priority ?? 90,
      sourceConvId: null,
      sourceSessionId: null,
      status: 'active',
      supersededBy: null,
      version: 1,
      createdAt: now,
      updatedAt: now
    }
    mockState.atoms.unshift(atom)
    mockState.opLogs.unshift({
      id: Date.now(),
      tenantId: '0',
      userId: 'mock',
      layer: 'l1',
      op: 'store',
      targetId: atom.id,
      beforeJson: null,
      afterJson: atom.content,
      reason: '管理页手动新增便签（manual_ui）',
      createdAt: now
    })
    return { atom, action: 'store', message: `已记住，归类在【${atom.sceneName}】` }
  }
  // 同步落库含冲突仲裁 LLM 调用，单独放宽超时避免 30s 默认超时误报
  return request.post('/api/memory/atoms', payload, { timeout: 120000 })
}

export async function updateMemoryAtom(id, payload, mock = false) {
  if (mock) {
    const target = mockState.atoms.find((a) => a.id === id)
    if (target) {
      target.content = payload.content
      target.background = payload.background
      target.sceneName = payload.sceneName
      target.priority = payload.priority
      target.version = (target.version || 1) + 1
      target.updatedAt = new Date().toISOString().slice(0, 19).replace('T', ' ')
    }
    return target
  }
  return request.put(`/api/memory/atoms/${id}`, payload)
}

export async function deleteMemoryAtom(id, mock = false) {
  if (mock) {
    mockState.atoms = mockState.atoms.filter((a) => a.id !== id)
    return true
  }
  return request.delete(`/api/memory/atoms/${id}`)
}

export async function clearAllMyMemory(mock = false) {
  if (mock) {
    const report = {
      atomsDeleted: mockState.atoms.length,
      scenesDeleted: mockState.scenes.length,
      personaDeleted: mockState.persona ? 1 : 0,
      checkpointsDeleted: 1
    }
    mockState.atoms = []
    mockState.scenes = []
    mockState.persona = null
    return report
  }
  return request.delete('/api/memory/clear')
}

export async function listMemoryOpLogs(params = {}, mock = false) {
  if (mock) {
    return [...mockState.opLogs]
  }
  return request.get('/api/memory/op-logs', { params })
}

export async function clearMemoryOpLogs(params = {}, mock = false) {
  if (mock) {
    const deleted = mockState.opLogs.length
    mockState.opLogs = []
    return deleted
  }
  return request.delete('/api/memory/op-logs', { params })
}
