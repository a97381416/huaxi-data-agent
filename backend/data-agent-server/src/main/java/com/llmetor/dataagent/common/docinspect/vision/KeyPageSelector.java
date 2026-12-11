package com.llmetor.dataagent.common.docinspect.vision;

import com.llmetor.dataagent.common.docinspect.model.PageText;
import com.llmetor.dataagent.common.docinspect.model.PagesHint;
import com.llmetor.dataagent.common.docinspect.model.SealInspectOptions;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 智能选页器（严控 VLM 视觉转图预算）。
 *
 * <p>选页严格按以下优先级收集并去重，达到上限立即截断（电子纯验章 ≤4 页，扫描二合一 ≤8 页）：
 * <ol>
 *     <li>显式指定必查页（{@code mustCheckPages} + 正则提取提示文本中的“第X页 / PX”）；</li>
 *     <li>策略基准页（{@link PagesHint}：首页 + 末 2 页 / 末 2 页 / 首末页等）；</li>
 *     <li>落款锚点页（电子正文命中“特此批复 / 此复 / 甲方（盖章）/ 乙方（盖章）/ 签章 / 法定代表人”的页码）；</li>
 *     <li>仅扫描二合一模式：补齐第 2、3 页（正文首部关键参数页）与倒数第 3 页，再依次补足至上限。</li>
 * </ol>
 */
public class KeyPageSelector {

    /** 电子件外部提示触发验章关键词 */
    private static final Pattern SEAL_TRIGGER_PATTERN =
            Pattern.compile("章|盖章|签字|签章|落款|红头");

    /** 中文页码提取：如 “第 8 页”、“第12页” */
    private static final Pattern CN_PAGE_PATTERN =
            Pattern.compile("第\\s*(\\d{1,4})\\s*页");

    /** 英文页码提取：如 “P8”、“p 12”，避免误命中 HTTP2 等字母数字串 */
    private static final Pattern EN_PAGE_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9])[Pp]\\s*(\\d{1,4})(?![A-Za-z0-9])");

    /** 电子 PDF 落款签章锚点正则 */
    private static final Pattern SIGNATURE_ANCHOR_PATTERN =
            Pattern.compile("特此批复|此复|甲方[（(]盖章[)）]|乙方[（(]盖章[)）]|签章|法定代表人");

    /**
     * 判断外部提示文本是否命中视觉验章触发关键词。
     */
    public static boolean shouldCheckSealByHintText(String hintText) {
        if (hintText == null || hintText.isBlank()) {
            return false;
        }
        return SEAL_TRIGGER_PATTERN.matcher(hintText).find();
    }

    /**
     * 从自然语言提示中提取合法 1-based 页码列表（按出现顺序去重）。
     */
    public static List<Integer> extractMentionedPages(String text, int totalPages) {
        if (text == null || text.isBlank() || totalPages <= 0) {
            return List.of();
        }
        LinkedHashSet<Integer> pages = new LinkedHashSet<>();
        collectMatches(CN_PAGE_PATTERN, text, totalPages, pages);
        collectMatches(EN_PAGE_PATTERN, text, totalPages, pages);
        return new ArrayList<>(pages);
    }

    /**
     * 按优先级与模式上限选出待渲染送检的 1-based 页码列表。
     *
     * @param totalPages   文档总页数
     * @param parsedPages  V1 解析出的逐页文本（可为空）
     * @param options      验章配置
     * @param comboOcrMode true=扫描件二合一模式（上限默认 8）；false=电子件纯验章模式（上限默认 4）
     */
    public List<Integer> selectPages(int totalPages,
                                     List<PageText> parsedPages,
                                     SealInspectOptions options,
                                     boolean comboOcrMode) {
        if (totalPages <= 0) {
            return List.of();
        }
        SealInspectOptions opts = options != null ? options : SealInspectOptions.defaults();
        int maxPages = comboOcrMode
                ? Math.max(1, opts.getMaxScanOcrSealPages())
                : Math.max(1, opts.getMaxElectronicSealPages());
        int limit = Math.min(maxPages, totalPages);

        LinkedHashSet<Integer> selected = new LinkedHashSet<>();

        // 优先级 1：显式必查页 + 外部提示文本正则提取页
        if (opts.getMustCheckPages() != null) {
            for (Integer p : opts.getMustCheckPages()) {
                addIfValid(selected, p, totalPages, limit);
            }
        }
        for (Integer p : extractMentionedPages(opts.getHintTextForPageExtraction(), totalPages)) {
            addIfValid(selected, p, totalPages, limit);
        }

        // 优先级 2：规则基准页（PagesHint）
        PagesHint hint = opts.getPagesHint() != null ? opts.getPagesHint() : PagesHint.FIRST_AND_LAST_2;
        for (Integer p : resolveHintPages(hint, totalPages)) {
            addIfValid(selected, p, totalPages, limit);
        }

        // 优先级 3：电子正文落款锚点页
        if (selected.size() < limit && parsedPages != null && !parsedPages.isEmpty()) {
            for (PageText page : parsedPages) {
                if (selected.size() >= limit) {
                    break;
                }
                if (page.getText() != null && SIGNATURE_ANCHOR_PATTERN.matcher(page.getText()).find()) {
                    addIfValid(selected, page.getPageNo(), totalPages, limit);
                }
            }
        }

        // 优先级 4：扫描件二合一模式补齐正文首部关键页（第 2、3 页）与倒数第 3 页，再依次补足
        if (comboOcrMode && selected.size() < limit) {
            addIfValid(selected, 2, totalPages, limit);
            addIfValid(selected, 3, totalPages, limit);
            addIfValid(selected, totalPages - 2, totalPages, limit);
            for (int p = 1; p <= totalPages && selected.size() < limit; p++) {
                addIfValid(selected, p, totalPages, limit);
            }
        }

        return new ArrayList<>(selected);
    }

    private List<Integer> resolveHintPages(PagesHint hint, int totalPages) {
        List<Integer> list = new ArrayList<>();
        switch (hint) {
            case FIRST_AND_LAST_2 -> {
                list.add(1);
                if (totalPages >= 2) {
                    list.add(totalPages - 1);
                }
                list.add(totalPages);
            }
            case LAST_2 -> {
                if (totalPages >= 2) {
                    list.add(totalPages - 1);
                }
                list.add(totalPages);
            }
            case FIRST_AND_LAST_1 -> {
                list.add(1);
                list.add(totalPages);
            }
            case FIRST_1 -> list.add(1);
            case ALL_WITHIN_LIMIT -> {
                for (int p = 1; p <= totalPages; p++) {
                    list.add(p);
                }
            }
        }
        return list;
    }

    private static void collectMatches(Pattern pattern, String text, int totalPages, LinkedHashSet<Integer> out) {
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            try {
                int page = Integer.parseInt(m.group(1));
                if (page >= 1 && page <= totalPages) {
                    out.add(page);
                }
            } catch (NumberFormatException ignored) {
                // 忽略异常数字
            }
        }
    }

    private static void addIfValid(LinkedHashSet<Integer> selected, Integer pageNo, int totalPages, int limit) {
        if (pageNo == null || selected.size() >= limit) {
            return;
        }
        if (pageNo >= 1 && pageNo <= totalPages) {
            selected.add(pageNo);
        }
    }
}
