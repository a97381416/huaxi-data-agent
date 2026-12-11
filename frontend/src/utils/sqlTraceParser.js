/**
 * executeSql / validateSql 链路结果解析器：
 * 1. 解包 Spring AI 双重 JSON 编码；
 * 2. 提取状态、耗时、行数、实际执行 SQL、入参 SQL（含权限/LIMIT 改写对比）；
 * 3. 解析 Markdown 管道表格为结构化 columns / rows（正确处理转义 \|）；
 * 4. 导出单一互斥状态枚举 SQL_PARSE_STATES，杜绝多布尔值拼接串台。
 */
import { normalizeJsonText } from './jsonText.js'

export const SQL_PARSE_STATES = Object.freeze({
  SUCCESS_ROWS: 'SUCCESS_ROWS',
  SUCCESS_EMPTY: 'SUCCESS_EMPTY',
  BLOCKED: 'BLOCKED',
  FAILED: 'FAILED',
  FALLBACK_RAW: 'FALLBACK_RAW'
})

/** 从 rawArgs（JSON 字符串或对象）提取模型传入的原始 SQL */
export function extractInputSql(rawArgs) {
  if (!rawArgs) return ''
  let obj = rawArgs
  if (typeof rawArgs === 'string') {
    const trimmed = rawArgs.trim()
    if (!trimmed) return ''
    try {
      obj = JSON.parse(trimmed)
    } catch {
      return ''
    }
  }
  if (obj && typeof obj === 'object') {
    const sql = obj.sql ?? obj.query ?? ''
    return typeof sql === 'string' ? sql.trim() : ''
  }
  return ''
}

/** 归一化 SQL 文本用于检测权限改写/LIMIT 注入差异 */
export function isSqlRewritten(inputSql, executedSql) {
  if (!inputSql || !executedSql) return false
  const norm = (s) => String(s).replace(/\s+/g, ' ').trim().toLowerCase()
  return norm(inputSql) !== norm(executedSql)
}

/**
 * 按未转义的 `|` 切分 Markdown 表格单行，并把 `\|` 还原为 `|`。
 */
function splitMarkdownRow(line) {
  const trimmed = line.trim()
  if (!trimmed.startsWith('|')) return null
  const cells = []
  let current = ''
  for (let i = 0; i < trimmed.length; i++) {
    const ch = trimmed[i]
    if (ch === '\\' && i + 1 < trimmed.length && trimmed[i + 1] === '|') {
      current += '|'
      i++
      continue
    }
    if (ch === '|') {
      cells.push(current.trim())
      current = ''
      continue
    }
    current += ch
  }
  if (current.trim()) {
    cells.push(current.trim())
  }
  // 去掉行首第一个空槽与行尾最后一个空槽（因行以 | 开头且以 | 结尾）
  if (cells.length && cells[0] === '') cells.shift()
  if (cells.length && cells[cells.length - 1] === '') cells.pop()
  return cells
}

function isSeparatorRow(cells) {
  return Array.isArray(cells) && cells.length > 0 && cells.every((c) => /^:?-{2,}:?$/.test(c))
}

/**
 * 从文本中提取第一张 Markdown 管道表格，返回 { columns, rows } 或 null。
 */
export function extractMarkdownTable(text) {
  if (!text) return null
  const lines = String(text).split(/\r?\n/)
  for (let i = 0; i < lines.length - 1; i++) {
    const headerCells = splitMarkdownRow(lines[i])
    if (!headerCells || !headerCells.length) continue
    const sepCells = splitMarkdownRow(lines[i + 1])
    if (!isSeparatorRow(sepCells) || sepCells.length !== headerCells.length) continue

    const columns = headerCells.map((col, idx) => col || `col_${idx + 1}`)
    const rows = []
    for (let j = i + 2; j < lines.length; j++) {
      const line = lines[j].trim()
      if (!line || !line.startsWith('|')) break
      const rowCells = splitMarkdownRow(line)
      if (!rowCells || !rowCells.length) break
      const rowObj = {}
      columns.forEach((col, idx) => {
        rowObj[col] = idx < rowCells.length ? rowCells[idx] : ''
      })
      rows.push(rowObj)
    }
    return { columns, rows }
  }
  return null
}

/** 提取 ```sql ... ``` 代码块内容 */
function extractSqlFence(text) {
  const m = /```(?:sql)?\s*\r?\n([\s\S]*?)\r?\n```/i.exec(text)
  return m ? m[1].trim() : ''
}

/**
 * 解析 executeSql 节点的入参与返回文本，产出结构化视图模型。
 */
export function parseExecuteSqlTrace(rawArgs, rawResult) {
  const inputSql = extractInputSql(rawArgs)
  const rawOriginal = rawResult == null ? '' : String(rawResult)
  const { text: rawUnwrapped, jsonValue, layers: unwrapLayers } = normalizeJsonText(rawOriginal)
  const text = (rawUnwrapped || '').trim()

  if (!text && !jsonValue) {
    return {
      state: inputSql ? SQL_PARSE_STATES.FALLBACK_RAW : SQL_PARSE_STATES.FALLBACK_RAW,
      statusText: '',
      durationText: '',
      totalRows: null,
      previewRows: null,
      truncatedToMaxRows: false,
      executedSql: '',
      inputSql,
      sqlRewritten: false,
      columns: [],
      rows: [],
      warningNote: '',
      errorDetail: '',
      rawUnwrapped: text,
      rawOriginal,
      unwrapLayers
    }
  }

  // 兼容 JSON 错误对象形式
  if (jsonValue && typeof jsonValue === 'object' && jsonValue.error) {
    return {
      state: SQL_PARSE_STATES.FAILED,
      statusText: '执行失败',
      durationText: '',
      totalRows: null,
      previewRows: null,
      truncatedToMaxRows: false,
      executedSql: '',
      inputSql,
      sqlRewritten: false,
      columns: [],
      rows: [],
      warningNote: '',
      errorDetail: String(jsonValue.error),
      rawUnwrapped: JSON.stringify(jsonValue, null, 2),
      rawOriginal,
      unwrapLayers
    }
  }

  const executedSql = extractSqlFence(text)

  // 1. 已拦截（未执行）或参数错误
  if (text.startsWith('❌ 已拦截') || text.startsWith('❌ 参数错误')) {
    const firstLine = text.split(/\r?\n/)[0].replace(/^❌\s*/, '').trim()
    return {
      state: SQL_PARSE_STATES.BLOCKED,
      statusText: firstLine,
      durationText: '',
      totalRows: null,
      previewRows: null,
      truncatedToMaxRows: false,
      executedSql: '',
      inputSql,
      sqlRewritten: false,
      columns: [],
      rows: [],
      warningNote: '',
      errorDetail: text,
      rawUnwrapped: text,
      rawOriginal,
      unwrapLayers
    }
  }

  // 2. 执行失败
  if (text.startsWith('❌ 执行失败') || text.startsWith('❌')) {
    const firstLine = text.split(/\r?\n/)[0].replace(/^❌\s*/, '').trim()
    const durMatch = /耗时\s*([\d.]+\s*ms)/.exec(firstLine)
    return {
      state: SQL_PARSE_STATES.FAILED,
      statusText: firstLine,
      durationText: durMatch ? durMatch[1] : '',
      totalRows: null,
      previewRows: null,
      truncatedToMaxRows: false,
      executedSql,
      inputSql,
      sqlRewritten: isSqlRewritten(inputSql, executedSql),
      columns: [],
      rows: [],
      warningNote: '',
      errorDetail: firstLine,
      rawUnwrapped: text,
      rawOriginal,
      unwrapLayers
    }
  }

  // 3. 执行成功
  if (text.startsWith('✅')) {
    const firstLine = text.split(/\r?\n/)[0].replace(/^✅\s*/, '').trim()
    const durMatch = /耗时\s*([\d.]+\s*ms)/.exec(firstLine)
    const rowsMatch = /返回\s*(\d+)\s*行/.exec(firstLine)
    const totalRows = rowsMatch ? Number(rowsMatch[1]) : null
    const truncatedToMaxRows = firstLine.includes('max-rows') || firstLine.includes('已截断')

    // 0 行空集
    if (totalRows === 0 || text.includes('空结果集（0 行）')) {
      return {
        state: SQL_PARSE_STATES.SUCCESS_EMPTY,
        statusText: firstLine,
        durationText: durMatch ? durMatch[1] : '',
        totalRows: 0,
        previewRows: 0,
        truncatedToMaxRows,
        executedSql,
        inputSql,
        sqlRewritten: isSqlRewritten(inputSql, executedSql),
        columns: [],
        rows: [],
        warningNote: '',
        errorDetail: '',
        rawUnwrapped: text,
        rawOriginal,
        unwrapLayers
      }
    }

    const table = extractMarkdownTable(text)
    if (table && table.columns.length > 0) {
      const warnIdx = text.indexOf('⚠')
      const warningNote = warnIdx >= 0 ? text.slice(warnIdx).trim() : ''
      return {
        state: SQL_PARSE_STATES.SUCCESS_ROWS,
        statusText: firstLine,
        durationText: durMatch ? durMatch[1] : '',
        totalRows: totalRows ?? table.rows.length,
        previewRows: table.rows.length,
        truncatedToMaxRows,
        executedSql,
        inputSql,
        sqlRewritten: isSqlRewritten(inputSql, executedSql),
        columns: table.columns,
        rows: table.rows,
        warningNote,
        errorDetail: '',
        rawUnwrapped: text,
        rawOriginal,
        unwrapLayers
      }
    }
  }

  // 4. 兜底降级（历史或非标准格式）
  return {
    state: SQL_PARSE_STATES.FALLBACK_RAW,
    statusText: '',
    durationText: '',
    totalRows: null,
    previewRows: null,
    truncatedToMaxRows: false,
    executedSql,
    inputSql,
    sqlRewritten: isSqlRewritten(inputSql, executedSql),
    columns: [],
    rows: [],
    warningNote: '',
    errorDetail: '',
    rawUnwrapped: text,
    rawOriginal,
    unwrapLayers
  }
}

/** 解析 validateSql / verifySql 返回 */
export function parseValidateSqlTrace(rawArgs, rawResult) {
  const inputSql = extractInputSql(rawArgs)
  const rawOriginal = rawResult == null ? '' : String(rawResult)
  const { text: rawUnwrapped, layers: unwrapLayers } = normalizeJsonText(rawOriginal)
  const text = (rawUnwrapped || '').trim()

  const passed = text.startsWith('校验通过')
  const failed = text.startsWith('校验未通过') || text.startsWith('❌')
  let safeSql = ''
  if (passed) {
    const idx = text.indexOf('\n')
    if (idx >= 0) safeSql = text.slice(idx + 1).trim()
  }
  return {
    passed,
    failed,
    inputSql,
    safeSql,
    sqlRewritten: isSqlRewritten(inputSql, safeSql),
    rawUnwrapped: text,
    rawOriginal,
    unwrapLayers
  }
}

/** 将表格数据序列化为 TSV（便于直接粘贴到 Excel / 飞书表格） */
export function rowsToTsv(columns, rows) {
  if (!columns?.length) return ''
  const escapeCell = (val) => {
    if (val == null || val === 'NULL') return ''
    return String(val).replace(/[\t\r\n]+/g, ' ')
  }
  const lines = [columns.join('\t')]
  for (const row of rows || []) {
    lines.push(columns.map((c) => escapeCell(row[c])).join('\t'))
  }
  return lines.join('\n')
}
