package com.llmetor.dataagent.common.docinspect.parser;

import com.llmetor.dataagent.common.docinspect.model.PageText;
import com.llmetor.dataagent.common.docinspect.model.TextParseOptions;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 超长文档逐页正文预算裁剪器。
 *
 * <p>核心原则：
 * <ol>
 *     <li>严格保留 {@code [第X页]} 锚点，供下游精确回溯页码；</li>
 *     <li>超预算时优先保留「前 N 页（默认 3 页）+ 关键词命中页 + 末 N 页（默认 3 页）」；</li>
 *     <li>非连续页之间自动插入省略范围提示，避免语义断层。</li>
 * </ol>
 */
public class PageTextBudgetTrimmer {

    private static final String PAGE_TRUNCATE_SUFFIX = "...（本页后续内容省略）";

    /**
     * 裁剪输出结果。
     */
    public record TrimResult(List<PageText> keptPages, String mergedText, boolean trimmed) {
    }

    public TrimResult trim(List<PageText> pages, TextParseOptions options) {
        if (pages == null || pages.isEmpty()) {
            return new TrimResult(List.of(), "", false);
        }
        TextParseOptions opts = options != null ? options : TextParseOptions.defaults();
        int maxTotalChars = Math.max(200, opts.getMaxTotalChars());

        String fullMerged = assemblePages(pages, Integer.MAX_VALUE);
        if (fullMerged.length() <= maxTotalChars) {
            return new TrimResult(List.copyOf(pages), fullMerged, false);
        }

        int total = pages.size();
        int headCount = Math.max(0, opts.getHeadPages());
        int tailCount = Math.max(0, opts.getTailPages());

        // 1. 强制保留前 N 页与末 N 页
        Set<Integer> selectedIndices = new LinkedHashSet<>();
        for (int i = 0; i < Math.min(headCount, total); i++) {
            selectedIndices.add(i);
        }
        for (int i = Math.max(0, total - tailCount); i < total; i++) {
            selectedIndices.add(i);
        }

        // 2. 筛选中间页中的关键词命中页，按命中词种数降序排列
        List<String> keywords = opts.getKeyPageKeywords() != null
                ? opts.getKeyPageKeywords()
                : TextParseOptions.DEFAULT_KEY_PAGE_KEYWORDS;
        List<ScoredIndex> keywordCandidates = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            if (selectedIndices.contains(i)) {
                continue;
            }
            int hits = countKeywordHits(pages.get(i).getText(), keywords);
            if (hits > 0) {
                keywordCandidates.add(new ScoredIndex(i, hits));
            }
        }
        keywordCandidates.sort(Comparator.comparingInt(ScoredIndex::score).reversed()
                .thenComparingInt(ScoredIndex::index));

        // 3. 在保证每页至少能分到合理正文空间的前提下，尽量纳入高分关键页
        int minCharsPerPage = 160;
        int maxSelectablePages = Math.max(selectedIndices.size(), maxTotalChars / minCharsPerPage);
        for (ScoredIndex candidate : keywordCandidates) {
            if (selectedIndices.size() >= maxSelectablePages) {
                break;
            }
            selectedIndices.add(candidate.index());
        }

        List<PageText> keptPages = selectedIndices.stream()
                .sorted()
                .map(pages::get)
                .toList();

        // 4. 按预算拼接；若保留页本身仍超预算，则对单页超长正文按均摊上限做保护性截断
        String merged = assembleWithinBudget(keptPages, maxTotalChars);
        return new TrimResult(keptPages, merged, true);
    }

    private int countKeywordHits(String text, List<String> keywords) {
        if (text == null || text.isBlank() || keywords == null || keywords.isEmpty()) {
            return 0;
        }
        int hits = 0;
        for (String kw : keywords) {
            if (kw != null && !kw.isBlank() && text.contains(kw)) {
                hits++;
            }
        }
        return hits;
    }

    private String assembleWithinBudget(List<PageText> keptPages, int maxTotalChars) {
        String candidate = assemblePages(keptPages, Integer.MAX_VALUE);
        if (candidate.length() <= maxTotalChars) {
            return candidate;
        }

        // 估算页码锚点与省略标记的固定开销
        int overhead = estimateOverhead(keptPages);
        int availableTextChars = Math.max(keptPages.size() * 40, maxTotalChars - overhead);

        // 迭代水填充分配：短页保留全文，仅压缩超过均摊额度的长页
        Map<Integer, Integer> pageCaps = allocateCharCaps(keptPages, availableTextChars);
        StringBuilder sb = new StringBuilder(Math.min(maxTotalChars, candidate.length()));
        int prevPageNo = -1;
        for (int i = 0; i < keptPages.size(); i++) {
            PageText page = keptPages.get(i);
            if (prevPageNo > 0 && page.getPageNo() > prevPageNo + 1) {
                appendGapMarker(sb, prevPageNo + 1, page.getPageNo() - 1);
            } else if (i > 0) {
                sb.append("\n\n");
            }
            sb.append("[第").append(page.getPageNo()).append("页]\n");
            String body = page.getText() == null ? "" : page.getText().trim();
            int cap = pageCaps.getOrDefault(i, body.length());
            if (body.length() > cap) {
                int cut = Math.max(0, cap - PAGE_TRUNCATE_SUFFIX.length());
                sb.append(body, 0, cut).append(PAGE_TRUNCATE_SUFFIX);
            } else {
                sb.append(body);
            }
            prevPageNo = page.getPageNo();
        }
        if (sb.length() > maxTotalChars) {
            return sb.substring(0, maxTotalChars);
        }
        return sb.toString();
    }

    private Map<Integer, Integer> allocateCharCaps(List<PageText> pages, int totalBudget) {
        Map<Integer, Integer> caps = new HashMap<>();
        int remainingBudget = totalBudget;
        List<Integer> unallocated = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            unallocated.add(i);
        }
        while (!unallocated.isEmpty()) {
            int fairShare = Math.max(32, remainingBudget / unallocated.size());
            List<Integer> next = new ArrayList<>();
            boolean shrunk = false;
            for (int idx : unallocated) {
                String text = pages.get(idx).getText();
                int len = text == null ? 0 : text.trim().length();
                if (len <= fairShare) {
                    caps.put(idx, len);
                    remainingBudget = Math.max(0, remainingBudget - len);
                    shrunk = true;
                } else {
                    next.add(idx);
                }
            }
            if (!shrunk) {
                for (int idx : next) {
                    caps.put(idx, fairShare);
                }
                break;
            }
            unallocated = next;
        }
        return caps;
    }

    private int estimateOverhead(List<PageText> pages) {
        int overhead = 0;
        int prevPageNo = -1;
        for (PageText p : pages) {
            overhead += 14; // "[第XXX页]\n" + "\n\n"
            if (prevPageNo > 0 && p.getPageNo() > prevPageNo + 1) {
                overhead += 32; // 省略提示语开销
            }
            prevPageNo = p.getPageNo();
        }
        return overhead;
    }

    private String assemblePages(List<PageText> pages, int perPageMax) {
        StringBuilder sb = new StringBuilder();
        int prevPageNo = -1;
        for (int i = 0; i < pages.size(); i++) {
            PageText page = pages.get(i);
            if (prevPageNo > 0 && page.getPageNo() > prevPageNo + 1) {
                appendGapMarker(sb, prevPageNo + 1, page.getPageNo() - 1);
            } else if (i > 0) {
                sb.append("\n\n");
            }
            sb.append("[第").append(page.getPageNo()).append("页]\n");
            String body = page.getText() == null ? "" : page.getText().trim();
            if (body.length() > perPageMax) {
                int cut = Math.max(0, perPageMax - PAGE_TRUNCATE_SUFFIX.length());
                sb.append(body, 0, cut).append(PAGE_TRUNCATE_SUFFIX);
            } else {
                sb.append(body);
            }
            prevPageNo = page.getPageNo();
        }
        return sb.toString();
    }

    private void appendGapMarker(StringBuilder sb, int fromPage, int toPage) {
        if (fromPage == toPage) {
            sb.append("\n\n...（已省略第 ").append(fromPage).append(" 页非关键正文）...\n\n");
        } else {
            sb.append("\n\n...（已省略第 ").append(fromPage).append("~").append(toPage).append(" 页非关键正文）...\n\n");
        }
    }

    private record ScoredIndex(int index, int score) {
    }
}
