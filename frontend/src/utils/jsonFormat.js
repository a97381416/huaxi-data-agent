/**
 * JSON 载荷状态分析、大整数零损美化与安全高亮工具：
 * 1. 保护 ≥16 位大整数（如 19 位雪花 ID `2118196198538418178`）不经过 JS Number 丢精度；
 * 2. 单一互斥状态枚举 JSON_PAYLOAD_STATES；
 * 3. 支持 64KB 截断残缺 JSON 的尽力缩进与语法高亮，绝不崩溃。
 */
import { normalizeJsonText } from './jsonText.js'
import { escapeHtml } from './sqlFormatter.js'

export const JSON_PAYLOAD_STATES = Object.freeze({
  EMPTY: 'EMPTY',
  VALID_JSON: 'VALID_JSON',
  TRUNCATED_JSON: 'TRUNCATED_JSON',
  PLAIN_TEXT: 'PLAIN_TEXT'
})

/** 大整数哨兵前缀：用于 JsonTree 在不丢失精度的前提下渲染超过 MAX_SAFE_INTEGER 的数字 */
export const BIGINT_SENTINEL_PREFIX = '__HUAXI_BIGINT__:'

/**
 * 词法级 JSON Token 流，跳过字符串内部，仅识别外部结构符号、键/值字符串、数字、布尔/null。
 * 可在 JSON 不完整（截断）时安全产出已扫描到的 Token。
 */
function tokenizeJson(src) {
  const tokens = []
  let i = 0
  const len = src.length
  while (i < len) {
    const ch = src[i]
    if (ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r') {
      i++
      continue
    }
    if (ch === '{' || ch === '}' || ch === '[' || ch === ']' || ch === ':' || ch === ',') {
      tokens.push({ type: ch, value: ch })
      i++
      continue
    }
    if (ch === '"') {
      let j = i + 1
      let closed = false
      while (j < len) {
        const c = src[j]
        if (c === '\\') {
          j += 2
          continue
        }
        if (c === '"') {
          closed = true
          j++
          break
        }
        j++
      }
      const rawStr = src.slice(i, closed ? j : len)
      // 向后看是否紧跟冒号（决定是 key 还是 string value）
      let k = j
      while (k < len && (src[k] === ' ' || src[k] === '\t' || src[k] === '\n' || src[k] === '\r')) k++
      const isKey = closed && src[k] === ':'
      tokens.push({ type: isKey ? 'key' : 'string', value: rawStr, closed })
      i = j
      continue
    }
    // 数字（含负号/小数/科学计数法）
    const numMatch = /^-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/.exec(src.slice(i))
    if (numMatch) {
      tokens.push({ type: 'number', value: numMatch[0] })
      i += numMatch[0].length
      continue
    }
    // true / false / null
    const kwMatch = /^(?:true|false|null)\b/.exec(src.slice(i))
    if (kwMatch) {
      tokens.push({ type: 'keyword', value: kwMatch[0] })
      i += kwMatch[0].length
      continue
    }
    // 截断末尾残留字符（如残缺 true/数字或非 JSON 片段）
    tokens.push({ type: 'raw', value: src.slice(i) })
    break
  }
  return tokens
}

/**
 * 基于 Token 流生成 2 空格缩进的 Pretty 字符串（保留大整数原始字面量，支持截断残缺 JSON）。
 */
export function prettyFormatJsonTokens(src) {
  const tokens = tokenizeJson(src)
  if (!tokens.length) return String(src ?? '')
  const lines = ['']
  let indent = 0
  const pushIndent = (lvl) => '  '.repeat(Math.max(0, lvl))

  for (let i = 0; i < tokens.length; i++) {
    const t = tokens[i]
    const next = tokens[i + 1]
    if (t.type === '{' || t.type === '[') {
      lines[lines.length - 1] += t.value
      const emptyPair = (t.type === '{' && next?.type === '}') || (t.type === '[' && next?.type === ']')
      if (!emptyPair) {
        indent++
        lines.push(pushIndent(indent))
      }
    } else if (t.type === '}' || t.type === ']') {
      const prev = tokens[i - 1]
      const emptyPair = (prev?.type === '{' && t.type === '}') || (prev?.type === '[' && t.type === ']')
      if (!emptyPair) {
        indent = Math.max(0, indent - 1)
        lines.push(pushIndent(indent) + t.value)
      } else {
        lines[lines.length - 1] += t.value
      }
    } else if (t.type === ':') {
      lines[lines.length - 1] += ': '
    } else if (t.type === ',') {
      lines[lines.length - 1] += ','
      lines.push(pushIndent(indent))
    } else {
      lines[lines.length - 1] += t.value
    }
  }
  return lines.join('\n')
}

/** 将已格式化的 JSON 文本（或原始 JSON）按词法高亮为每行 HTML 数组 */
export function highlightJsonLines(formattedJson) {
  const text = String(formattedJson ?? '')
  if (!text) return []
  const tokens = tokenizeJson(text)
  const lines = ['']
  let indent = 0
  const pushIndent = (lvl) => '  '.repeat(Math.max(0, lvl))

  for (let i = 0; i < tokens.length; i++) {
    const t = tokens[i]
    const next = tokens[i + 1]
    if (t.type === '{' || t.type === '[') {
      lines[lines.length - 1] += `<span class="hl-punct">${t.value}</span>`
      const emptyPair = (t.type === '{' && next?.type === '}') || (t.type === '[' && next?.type === ']')
      if (!emptyPair) {
        indent++
        lines.push(pushIndent(indent))
      }
    } else if (t.type === '}' || t.type === ']') {
      const prev = tokens[i - 1]
      const emptyPair = (prev?.type === '{' && t.type === '}') || (prev?.type === '[' && t.type === ']')
      if (!emptyPair) {
        indent = Math.max(0, indent - 1)
        lines.push(pushIndent(indent) + `<span class="hl-punct">${t.value}</span>`)
      } else {
        lines[lines.length - 1] += `<span class="hl-punct">${t.value}</span>`
      }
    } else if (t.type === ':') {
      lines[lines.length - 1] += '<span class="hl-punct">: </span>'
    } else if (t.type === ',') {
      lines[lines.length - 1] += '<span class="hl-punct">,</span>'
      lines.push(pushIndent(indent))
    } else if (t.type === 'key') {
      lines[lines.length - 1] += `<span class="hl-key">${escapeHtml(t.value)}</span>`
    } else if (t.type === 'string') {
      lines[lines.length - 1] += `<span class="hl-string">${escapeHtml(t.value)}</span>`
    } else if (t.type === 'number') {
      lines[lines.length - 1] += `<span class="hl-number">${escapeHtml(t.value)}</span>`
    } else if (t.type === 'keyword') {
      lines[lines.length - 1] += `<span class="hl-keyword">${escapeHtml(t.value)}</span>`
    } else {
      lines[lines.length - 1] += `<span class="hl-comment">${escapeHtml(t.value)}</span>`
    }
  }
  return lines
}

/**
 * 保护 ≥16 位整数后执行 JSON.parse，供 JsonTree 精确渲染雪花 ID。
 */
export function safeParseJsonForTree(jsonStr) {
  const tokens = tokenizeJson(jsonStr)
  const rebuilt = tokens
    .map((t) => {
      if (t.type === 'number' && /^-?\d{16,}$/.test(t.value)) {
        return JSON.stringify(BIGINT_SENTINEL_PREFIX + t.value)
      }
      return t.value
    })
    .join('')
  return JSON.parse(rebuilt)
}

/**
 * 统一分析任意字符串/对象载荷，输出互斥状态与格式化产物。
 */
export function inspectJsonPayload(raw, truncated = false) {
  if (raw == null || raw === '') {
    return {
      state: JSON_PAYLOAD_STATES.EMPTY,
      prettyText: '',
      rawText: '',
      treeData: undefined,
      unwrapLayers: 0,
      charCount: 0
    }
  }

  // 若直接传入已解析对象
  if (typeof raw === 'object') {
    const prettyText = JSON.stringify(raw, null, 2)
    return {
      state: JSON_PAYLOAD_STATES.VALID_JSON,
      prettyText,
      rawText: prettyText,
      treeData: raw,
      unwrapLayers: 0,
      charCount: prettyText.length
    }
  }

  const rawText = String(raw)
  const { text: unwrapped, layers } = normalizeJsonText(rawText)
  const candidate = (unwrapped || '').trim()

  if (!candidate) {
    return {
      state: JSON_PAYLOAD_STATES.EMPTY,
      prettyText: '',
      rawText,
      treeData: undefined,
      unwrapLayers: layers,
      charCount: 0
    }
  }

  const startsLikeJson = candidate.startsWith('{') || candidate.startsWith('[')
  if (startsLikeJson) {
    try {
      // 校验 JSON 合法性并保留大整数精度给 Tree
      const treeData = safeParseJsonForTree(candidate)
      // 用词法级 Pretty Printer 产出文本，100% 保留原始数字字面量
      const prettyText = prettyFormatJsonTokens(candidate)
      return {
        state: JSON_PAYLOAD_STATES.VALID_JSON,
        prettyText,
        rawText,
        treeData,
        unwrapLayers: layers,
        charCount: rawText.length
      }
    } catch {
      if (truncated) {
        return {
          state: JSON_PAYLOAD_STATES.TRUNCATED_JSON,
          prettyText: prettyFormatJsonTokens(candidate),
          rawText,
          treeData: undefined,
          unwrapLayers: layers,
          charCount: rawText.length
        }
      }
    }
  }

  return {
    state: JSON_PAYLOAD_STATES.PLAIN_TEXT,
    prettyText: unwrapped,
    rawText,
    treeData: undefined,
    unwrapLayers: layers,
    charCount: rawText.length
  }
}

export function formatBytesSize(chars) {
  if (!chars || chars <= 0) return '0 B'
  if (chars >= 1024 * 1024) return (chars / 1024 / 1024).toFixed(1) + ' MB'
  if (chars >= 1024) return (chars / 1024).toFixed(1) + ' KB'
  return chars + ' B'
}
