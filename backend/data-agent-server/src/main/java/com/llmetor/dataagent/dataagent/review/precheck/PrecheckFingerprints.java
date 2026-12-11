package com.llmetor.dataagent.dataagent.review.precheck;

import com.llmetor.dataagent.dataagent.review.precheck.poll.LedgerEntryRow;
import com.llmetor.dataagent.dataagent.review.rule.RuleCodeMatcher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.List;

/**
 * 预审指纹与哈希工具（防重复入队 / 规则发版自动重审）。
 */
public final class PrecheckFingerprints {

    private PrecheckFingerprints() {
    }

    /**
     * 台账内容指纹：聚合全部条目的 id + file_url + attachment_url + not_applicable + summary + update_time，
     * SHA-256 十六进制（64 位）。任意条目内容变化 → 指纹变化 → 取消旧单插新单（RESUBMIT）。
     */
    public static String ledgerFingerprint(List<LedgerEntryRow> entries) {
        List<LedgerEntryRow> sorted = entries.stream()
                .sorted(Comparator.comparingLong(LedgerEntryRow::id))
                .toList();
        StringBuilder sb = new StringBuilder();
        for (LedgerEntryRow e : sorted) {
            sb.append(e.id()).append('|')
                    .append(nvl(e.fileUrl())).append('|')
                    .append(nvl(e.attachmentUrl())).append('|')
                    .append(e.notApplicable() == null ? "" : e.notApplicable()).append('|')
                    .append(nvl(e.summary())).append('|')
                    .append(e.updateTime() == null ? "" : e.updateTime().toString())
                    .append('\n');
        }
        return sha256Hex(sb.toString());
    }

    /**
     * 规则版本组合哈希：entries 逐一解析生效规则版本后按 (匹配键:版本号) 排序聚合，SHA-256 十六进制。
     * 管理员发布新规则 → hash 变化 → 自动重新入队（RULE_UPDATE），无需人工重提。
     */
    public static String ruleBundleHash(List<String> keyVersionPairs) {
        List<String> sorted = keyVersionPairs.stream().sorted().toList();
        return sha256Hex(String.join("\n", sorted));
    }

    /** 组装单条目的 (匹配键:规则版本) 对，供 {@link #ruleBundleHash} 使用 */
    public static String keyVersion(String categoryCode, String categoryName, int ruleVersion) {
        return RuleCodeMatcher.matchKey(categoryCode, categoryName) + ":" + ruleVersion;
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }

    static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                String h = Integer.toHexString(0xff & b);
                if (h.length() == 1) {
                    hex.append('0');
                }
                hex.append(h);
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
