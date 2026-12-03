/**
 * 资料填报表单本地草稿缓存 Hook（localStorage 24 小时有效期，500ms 防抖写入）。
 * 键名规范：fill_draft:{userId}:{nodeId}
 */
const DRAFT_PREFIX = 'fill_draft:'
const DRAFT_TTL_MS = 24 * 60 * 60 * 1000

export function useFormDraftCache() {
  let debounceTimer = null

  function buildKey(userId, nodeId) {
    if (!nodeId) return ''
    return `${DRAFT_PREFIX}${userId || 'anon'}:${nodeId}`
  }

  /** 清理超过 24 小时的过期草稿 */
  function pruneExpired() {
    try {
      const now = Date.now()
      const keysToRemove = []
      for (let i = 0; i < localStorage.length; i++) {
        const k = localStorage.key(i)
        if (!k || !k.startsWith(DRAFT_PREFIX)) continue
        try {
          const parsed = JSON.parse(localStorage.getItem(k) || '{}')
          if (!parsed.savedAt || now - Number(parsed.savedAt) > DRAFT_TTL_MS) {
            keysToRemove.push(k)
          }
        } catch {
          keysToRemove.push(k)
        }
      }
      keysToRemove.forEach((k) => localStorage.removeItem(k))
    } catch {
      /* 忽略隐私模式下 localStorage 异常 */
    }
  }

  function loadDraft(userId, nodeId) {
    pruneExpired()
    const key = buildKey(userId, nodeId)
    if (!key) return null
    try {
      const raw = localStorage.getItem(key)
      if (!raw) return null
      const parsed = JSON.parse(raw)
      if (!parsed || !parsed.savedAt || Date.now() - Number(parsed.savedAt) > DRAFT_TTL_MS) {
        localStorage.removeItem(key)
        return null
      }
      return parsed
    } catch {
      return null
    }
  }

  function saveDraftDebounced(userId, nodeId, entries) {
    const key = buildKey(userId, nodeId)
    if (!key) return
    if (debounceTimer) clearTimeout(debounceTimer)
    debounceTimer = setTimeout(() => {
      try {
        localStorage.setItem(
          key,
          JSON.stringify({
            savedAt: Date.now(),
            nodeId,
            entries
          })
        )
      } catch {
        /* 忽略存储空间不足异常 */
      }
    }, 500)
  }

  function clearDraft(userId, nodeId) {
    if (debounceTimer) {
      clearTimeout(debounceTimer)
      debounceTimer = null
    }
    const key = buildKey(userId, nodeId)
    if (!key) return
    try {
      localStorage.removeItem(key)
    } catch {
      /* 忽略 */
    }
  }

  function cancelPendingSave() {
    if (debounceTimer) {
      clearTimeout(debounceTimer)
      debounceTimer = null
    }
  }

  return {
    loadDraft,
    saveDraftDebounced,
    clearDraft,
    cancelPendingSave
  }
}
