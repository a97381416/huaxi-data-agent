package com.llmetor.dataagent.common.docinspect.vision;

import com.llmetor.dataagent.common.docinspect.model.PageText;
import com.llmetor.dataagent.common.docinspect.model.PagesHint;
import com.llmetor.dataagent.common.docinspect.model.SealInspectOptions;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TC-3.1：智能选页优先级与预算上限单元测试。
 */
class KeyPageSelectorTest {

    private final KeyPageSelector selector = new KeyPageSelector();

    @Test
    void pureSealAndComboModeRespectPriorityAndPageLimits() {
        SealInspectOptions options = SealInspectOptions.builder()
                .pagesHint(PagesHint.FIRST_AND_LAST_2)
                .hintTextForPageExtraction("上次退回：第 8 页缺乙方章，请补盖后重新提交")
                .build();

        // TC-3.1 纯验章模式：30 页 PDF，指定第 8 页 + FIRST_AND_LAST_2 -> 精确返回 [8, 1, 29, 30]（严格 ≤ 4 页）
        List<Integer> electronicSelected = selector.selectPages(30, List.of(), options, false);
        assertEquals(List.of(8, 1, 29, 30), electronicSelected);
        assertTrue(electronicSelected.size() <= 4);

        // TC-3.1 扫描件二合一模式：严格 ≤ 8 页且第 8 页必在列，并补齐第 2、3 页与倒数第 3 页（28）
        List<Integer> scanSelected = selector.selectPages(30, List.of(), options, true);
        assertTrue(scanSelected.size() <= 8);
        assertEquals(8, scanSelected.get(0));
        assertTrue(scanSelected.containsAll(List.of(8, 1, 29, 30, 2, 3, 28)));
    }

    @Test
    void extractsChineseAndEnglishPageMentionsSafely() {
        List<Integer> pages = KeyPageSelector.extractMentionedPages(
                "请核对第 3 页、第15页以及 P20 和 p 25；忽略 HTTP2 与第 99 页", 30);
        assertEquals(List.of(3, 15, 20, 25), pages);
    }

    @Test
    void signatureAnchorPagesAreSelectedWhenBudgetRemains() {
        List<PageText> parsedPages = List.of(
                PageText.builder().pageNo(1).text("红头标题").build(),
                PageText.builder().pageNo(5).text("正文普通段落").build(),
                PageText.builder().pageNo(7).text("甲方（盖章）：某某公司  法定代表人签章").build(),
                PageText.builder().pageNo(10).text("附件目录").build()
        );
        SealInspectOptions options = SealInspectOptions.builder()
                .pagesHint(PagesHint.FIRST_AND_LAST_1)
                .maxElectronicSealPages(4)
                .build();

        List<Integer> selected = selector.selectPages(10, parsedPages, options, false);
        assertEquals(List.of(1, 10, 7), selected);
    }

    @Test
    void sealTriggerKeywordsMatchExpectedTermsOnly() {
        assertTrue(KeyPageSelector.shouldCheckSealByHintText("第8页缺乙方章"));
        assertTrue(KeyPageSelector.shouldCheckSealByHintText("落款签字不清晰"));
        assertTrue(KeyPageSelector.shouldCheckSealByHintText("红头文件未盖章"));
        assertFalse(KeyPageSelector.shouldCheckSealByHintText("总投资金额与概算表不一致"));
        assertFalse(KeyPageSelector.shouldCheckSealByHintText(null));
    }
}
