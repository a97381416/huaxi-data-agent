package com.llmetor.dataagent.dataagent.trace;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * StepSummaryExtractor 单测：验证 Spring AI 双重 JSON 编码解包与 SQL/通用工具摘要提取。
 */
class StepSummaryExtractorTest {

    @Test
    void describeTablesUnwrapsJsonStringAndRemovesLiteralNewlines() {
        String encoded = "\"【DB_ID】 public\\n【Schema】 \\n\\n* doc_file_entry（台账文件基础信息表）\"";
        String summary = StepSummaryExtractor.toolSummary("describeTables", "{\"tableNames\":[\"doc_file_entry\"]}", encoded);
        assertThat(summary).isEqualTo("【DB_ID】 public");
        assertThat(summary).doesNotContain("\\n");
        assertThat(summary).doesNotStartWith("\"");
    }

    @Test
    void executeSqlEncodedFailureIsRecognizedAsSqlFailure() {
        String args = "{\"sql\":\"SELECT id FROM doc_ledger\"}";
        String encodedErr = "\"❌ 执行失败（耗时 12ms）：column bad_col does not exist\\n执行的 SQL：\\n```sql\\nSELECT id FROM doc_ledger\\n```\"";
        String summary = StepSummaryExtractor.toolSummary("executeSql", args, encodedErr);
        assertThat(summary).startsWith("SQL 失败：执行失败");
        assertThat(summary).contains("doc_ledger");
    }

    @Test
    void executeSqlEncodedSuccessExtractsTablesAndRows() {
        String args = "{\"sql\":\"SELECT e.id FROM doc_file_entry e JOIN doc_ledger l ON l.id = e.ledger_id\"}";
        String encodedOk = "\"✅ 执行成功（耗时 14ms，返回 40 行）\\n\\n执行的 SQL：\\n```sql\\nSELECT 1\\n```\"";
        String summary = StepSummaryExtractor.toolSummary("executeSql", args, encodedOk);
        assertThat(summary).isEqualTo("查询表 doc_file_entry、doc_ledger，返回 40 行");
    }
}
