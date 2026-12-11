/**
 * SQL 格式化与安全词法高亮器：
 * - 基于 sql-formatter（PostgreSQL 方言）做缩进美化，异常时安全回退原文；
 * - 单遍词法扫描输出转义安全的高亮 HTML（对齐 report-markdown.css 语义色板）。
 */
import { format as sqlFormat } from 'sql-formatter'

const SQL_KEYWORDS = new Set([
  'SELECT', 'FROM', 'WHERE', 'JOIN', 'LEFT', 'RIGHT', 'INNER', 'OUTER', 'FULL', 'CROSS',
  'ON', 'USING', 'GROUP', 'BY', 'ORDER', 'HAVING', 'LIMIT', 'OFFSET', 'AS', 'AND', 'OR',
  'NOT', 'IN', 'IS', 'NULL', 'DISTINCT', 'CASE', 'WHEN', 'THEN', 'ELSE', 'END', 'UNION',
  'ALL', 'WITH', 'RECURSIVE', 'DESC', 'ASC', 'LIKE', 'ILIKE', 'BETWEEN', 'EXISTS', 'TRUE',
  'FALSE', 'CAST', 'OVER', 'PARTITION', 'NULLS', 'FIRST', 'LAST', 'FILTER', 'INTO', 'VALUES',
  'EXPLAIN', 'ANALYZE', 'INTERVAL', 'ANY', 'SOME'
])

const SQL_FUNCTIONS = new Set([
  'COUNT', 'SUM', 'AVG', 'MIN', 'MAX', 'COALESCE', 'NULLIF', 'LOWER', 'UPPER', 'TRIM',
  'SUBSTRING', 'CONCAT', 'DATE_TRUNC', 'EXTRACT', 'TO_CHAR', 'TO_DATE', 'NOW', 'CURRENT_DATE',
  'ROUND', 'FLOOR', 'CEIL', 'ABS', 'ROW_NUMBER', 'RANK', 'DENSE_RANK', 'STRING_AGG', 'ARRAY_AGG',
  'JSON_AGG', 'JSONB_AGG'
])

export function escapeHtml(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

/** 格式化 SQL；compact=true 时压缩为单行 */
export function formatSql(sql, { compact = false } = {}) {
  const raw = String(sql ?? '').trim()
  if (!raw) return ''
  if (compact) {
    return raw.replace(/\s+/g, ' ').trim()
  }
  try {
    return sqlFormat(raw, {
      language: 'postgresql',
      tabWidth: 2,
      keywordCase: 'upper',
      linesBetweenQueries: 1
    }).trim()
  } catch {
    return raw
  }
}

/** 对单行或多行 SQL 进行单遍词法语法高亮，返回可直接 v-html 的安全片段数组（按行） */
export function highlightSqlLines(sql) {
  const text = String(sql ?? '')
  if (!text) return []

  const tokenRe = /(--[^\n]*|\/\*[\s\S]*?\*\/|'(?:''|[^'])*'|"(?:""|[^"])*"|\b\d+(?:\.\d+)?\b|\b[A-Za-z_][A-Za-z0-9_$]*\b)/g
  const lines = ['']
  let lastIdx = 0

  const appendPlain = (chunk) => {
    if (!chunk) return
    const parts = chunk.split(/\r?\n/)
    for (let i = 0; i < parts.length; i++) {
      if (i > 0) lines.push('')
      lines[lines.length - 1] += escapeHtml(parts[i])
    }
  }

  const appendStyled = (cls, chunk) => {
    const parts = chunk.split(/\r?\n/)
    for (let i = 0; i < parts.length; i++) {
      if (i > 0) lines.push('')
      if (parts[i]) {
        lines[lines.length - 1] += `<span class="${cls}">${escapeHtml(parts[i])}</span>`
      }
    }
  }

  let match
  while ((match = tokenRe.exec(text)) !== null) {
    if (match.index > lastIdx) {
      appendPlain(text.slice(lastIdx, match.index))
    }
    const token = match[0]
    lastIdx = tokenRe.lastIndex

    if (token.startsWith('--') || token.startsWith('/*')) {
      appendStyled('hl-comment', token)
    } else if (token.startsWith("'")) {
      appendStyled('hl-string', token)
    } else if (token.startsWith('"')) {
      appendStyled('hl-ident', token)
    } else if (/^\d/.test(token)) {
      appendStyled('hl-number', token)
    } else {
      const upper = token.toUpperCase()
      // 检查后面是否紧跟左括号（函数调用）
      const nextSlice = text.slice(lastIdx)
      const isCall = /^\s*\(/.test(nextSlice)
      if (SQL_FUNCTIONS.has(upper) || (isCall && !SQL_KEYWORDS.has(upper))) {
        appendStyled('hl-fn', token)
      } else if (SQL_KEYWORDS.has(upper)) {
        appendStyled('hl-keyword', token)
      } else {
        appendPlain(token)
      }
    }
  }

  if (lastIdx < text.length) {
    appendPlain(text.slice(lastIdx))
  }
  return lines
}
