package com.llmetor.dataagent.memory.service;

import com.huaban.analysis.jieba.JiebaSegmenter;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中英文混合轻分词器：复用内核已引入的 Jieba，解决 PostgreSQL 默认 simple 分词对中文无效的问题。
 */
public final class ChineseTokenizer {

    private static final JiebaSegmenter SEGMENTER = new JiebaSegmenter();
    private static final Pattern TOKEN_KEEP = Pattern.compile("[\\p{IsHan}a-zA-Z0-9._+-]+");

    private ChineseTokenizer() {
    }

    /** 生成存入 agentx_mem_atom.content_tokens 的空格分隔分词串 */
    public static String tokenizeToString(String text) {
        List<String> tokens = tokenize(text);
        return String.join(" ", tokens);
    }

    /** 提取去重后的检索词条（保留数字、代码、项目简称等关键实体） */
    public static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String seg : SEGMENTER.sentenceProcess(text)) {
            String trimmed = seg == null ? "" : seg.trim().toLowerCase(Locale.ROOT);
            if (trimmed.isEmpty()) {
                continue;
            }
            Matcher m = TOKEN_KEEP.matcher(trimmed);
            while (m.find()) {
                String tok = m.group();
                if (tok.length() >= 2 || Character.isLetterOrDigit(tok.codePointAt(0))) {
                    result.add(tok);
                }
            }
        }
        return List.copyOf(result);
    }
}
