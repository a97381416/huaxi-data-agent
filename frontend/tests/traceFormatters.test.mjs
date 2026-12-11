import test from 'node:test'
import assert from 'node:assert/strict'

import {
  SQL_PARSE_STATES,
  parseExecuteSqlTrace,
  parseValidateSqlTrace,
  rowsToTsv
} from '../src/utils/sqlTraceParser.js'
import { formatSql, highlightSqlLines } from '../src/utils/sqlFormatter.js'
import {
  BIGINT_SENTINEL_PREFIX,
  JSON_PAYLOAD_STATES,
  inspectJsonPayload,
  highlightJsonLines
} from '../src/utils/jsonFormat.js'

test('parseExecuteSqlTrace 解包双重编码并提取 SQL 与表格数据', () => {
  const rawArgs = JSON.stringify({
    sql: 'SELECT e.ledger_id, l.doc_number FROM doc_file_entry e JOIN doc_ledger l ON l.id = e.ledger_id ORDER BY e.id DESC LIMIT 40'
  })
  const inner = [
    '✅ 执行成功（耗时 14ms，返回 40 行）',
    '',
    '执行的 SQL：',
    '```sql',
    'SELECT e.ledger_id, l.doc_number FROM doc_file_entry e JOIN doc_ledger l ON l.id = e.ledger_id WHERE (e.deleted = 0) AND e.project_id IN (SELECT id FROM doc_project WHERE dept_id IN (206)) ORDER BY e.id DESC LIMIT 40',
    '```',
    '',
    '结果（40行，预览前 20 行）：',
    '',
    '| ledger_id | doc_number | note |',
    '|---|---|---|',
    '| 2118196198538418178 | DOC-XM_2026 | a\\|b |',
    '| 2115262272971157506 | NULL | ******** |',
    '',
    '⚠ 共 40 行，仅展示前 20 行'
  ].join('\n')
  const encodedResult = JSON.stringify(inner)

  const parsed = parseExecuteSqlTrace(rawArgs, encodedResult)
  assert.equal(parsed.state, SQL_PARSE_STATES.SUCCESS_ROWS)
  assert.equal(parsed.unwrapLayers, 1)
  assert.equal(parsed.totalRows, 40)
  assert.equal(parsed.previewRows, 2)
  assert.equal(parsed.sqlRewritten, true)
  assert.deepEqual(parsed.columns, ['ledger_id', 'doc_number', 'note'])
  assert.equal(parsed.rows[0].ledger_id, '2118196198538418178')
  assert.equal(parsed.rows[0].note, 'a|b')
  assert.equal(parsed.rows[1].doc_number, 'NULL')
  assert.equal(parsed.rows[1].note, '********')
  assert.ok(parsed.warningNote.includes('仅展示前 20 行'))

  const tsv = rowsToTsv(parsed.columns, parsed.rows)
  assert.ok(tsv.includes('ledger_id\tdoc_number\tnote'))
  assert.ok(tsv.includes('2118196198538418178\tDOC-XM_2026\ta|b'))
})

test('parseExecuteSqlTrace 识别空结果集 / 拦截 / 报错状态', () => {
  const emptyRes = JSON.stringify('✅ 执行成功（耗时 5ms，返回 0 行）\n\n执行的 SQL：\n```sql\nSELECT 1\n```\n\n结果：空结果集（0 行）。')
  const emptyParsed = parseExecuteSqlTrace({ sql: 'SELECT 1' }, emptyRes)
  assert.equal(emptyParsed.state, SQL_PARSE_STATES.SUCCESS_EMPTY)
  assert.equal(emptyParsed.sqlRewritten, false)
  assert.equal(emptyParsed.rows.length, 0)

  const blockedRes = JSON.stringify('❌ 已拦截（未执行）。原因：不允许 SELECT *')
  const blockedParsed = parseExecuteSqlTrace({ sql: 'SELECT * FROM t' }, blockedRes)
  assert.equal(blockedParsed.state, SQL_PARSE_STATES.BLOCKED)
  assert.equal(blockedParsed.columns.length, 0)

  const failedRes = JSON.stringify('❌ 执行失败（耗时 9ms）：column bad does not exist\n执行的 SQL：\n```sql\nSELECT bad FROM t\n```')
  const failedParsed = parseExecuteSqlTrace({ sql: 'SELECT bad FROM t' }, failedRes)
  assert.equal(failedParsed.state, SQL_PARSE_STATES.FAILED)
  assert.equal(failedParsed.executedSql, 'SELECT bad FROM t')
  assert.equal(failedParsed.columns.length, 0)
})

test('parseValidateSqlTrace 正确提取安全 SQL', () => {
  const res = JSON.stringify('校验通过。安全 SQL（已注入/截断 LIMIT，可直接交给 executeSql 执行）：\nSELECT id FROM t LIMIT 50')
  const parsed = parseValidateSqlTrace({ sql: 'SELECT id FROM t' }, res)
  assert.equal(parsed.passed, true)
  assert.equal(parsed.safeSql, 'SELECT id FROM t LIMIT 50')
  assert.equal(parsed.sqlRewritten, true)
})

test('formatSql 与 highlightSqlLines 格式化并防 XSS', () => {
  const formatted = formatSql("select id, '<script>alert(1)</script>' as x from doc_ledger where id = 1")
  assert.ok(formatted.includes('\n'))
  assert.ok(formatted.includes('SELECT'))
  const lines = highlightSqlLines(formatted)
  assert.ok(lines.length >= 2)
  assert.ok(lines.join('\n').includes('&lt;script&gt;'))
  assert.ok(!lines.join('\n').includes('<script>'))
})

test('inspectJsonPayload 保护 19 位雪花 ID 精度与处理 64KB 截断', () => {
  const raw = '{"code":0,"data":{"ledgerId":2118196198538418178,"title":"台账<test>"}}'
  const res = inspectJsonPayload(raw, false)
  assert.equal(res.state, JSON_PAYLOAD_STATES.VALID_JSON)
  assert.ok(res.prettyText.includes('2118196198538418178'))
  assert.equal(res.treeData.data.ledgerId, BIGINT_SENTINEL_PREFIX + '2118196198538418178')
  const hl = highlightJsonLines(res.prettyText).join('\n')
  assert.ok(hl.includes('2118196198538418178'))
  assert.ok(!hl.includes('<test>'))

  const truncatedRaw = '{"code":0,"items":[{"id":2118196198538418178,"name":"abc'
  const truncRes = inspectJsonPayload(truncatedRaw, true)
  assert.equal(truncRes.state, JSON_PAYLOAD_STATES.TRUNCATED_JSON)
  assert.ok(truncRes.prettyText.includes('2118196198538418178'))

  const htmlErr = inspectJsonPayload('<html><body>502 Bad Gateway</body></html>', false)
  assert.equal(htmlErr.state, JSON_PAYLOAD_STATES.PLAIN_TEXT)

  const empty = inspectJsonPayload('', false)
  assert.equal(empty.state, JSON_PAYLOAD_STATES.EMPTY)
})
