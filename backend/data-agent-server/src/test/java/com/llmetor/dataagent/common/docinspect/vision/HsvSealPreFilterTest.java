package com.llmetor.dataagent.common.docinspect.vision;

import com.llmetor.dataagent.common.docinspect.DocTestFixtures;
import com.llmetor.dataagent.common.docinspect.model.HsvPageMetrics;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TC-3.2：10ms 纯 Java HSV 物理初筛器单元测试（耗时门禁 + 黑白件/红章/纯白页/蓝头无红页区分）。
 */
class HsvSealPreFilterTest {

    private final HsvSealPreFilter filter = new HsvSealPreFilter();

    @Test
    void distinguishesRedSealGrayscaleAndPlainWhiteWithinLatencyBudget() {
        // 模拟真实 180DPI 缩放后 A4 尺寸（1131 × 1600）
        BufferedImage redSealColored = DocTestFixtures.createColoredRedSealImage(1131, 1600);
        BufferedImage grayscaleCopy = DocTestFixtures.toGrayscaleCopy(redSealColored);
        BufferedImage plainWhiteBlackText = DocTestFixtures.createWhiteBlackTextImage(1131, 1600);
        BufferedImage coloredBlueNoRed = DocTestFixtures.createColoredBlueHeaderNoRedImage(1131, 1600);

        // JIT 预热一次，排除类加载冷启动抖动
        filter.analyze(0, redSealColored);

        HsvPageMetrics redMetrics = filter.analyze(1, redSealColored);
        HsvPageMetrics grayMetrics = filter.analyze(2, grayscaleCopy);
        HsvPageMetrics whiteMetrics = filter.analyze(3, plainWhiteBlackText);
        HsvPageMetrics blueMetrics = filter.analyze(4, coloredBlueNoRed);

        // TC-3.2 性能门禁：单页耗时 < 30ms
        assertTrue(redMetrics.getCostMs() < 30, "红章彩页 HSV 耗时应 < 30ms，实际=" + redMetrics.getCostMs() + "ms");
        assertTrue(grayMetrics.getCostMs() < 30, "黑白件 HSV 耗时应 < 30ms，实际=" + grayMetrics.getCostMs() + "ms");
        assertTrue(whiteMetrics.getCostMs() < 30, "纯白黑字页 HSV 耗时应 < 30ms，实际=" + whiteMetrics.getCostMs() + "ms");

        // 红章彩页：非灰度 + 存在明显印章红聚集度
        assertFalse(redMetrics.isGrayscale(), "红章彩页不应判定为黑白件");
        assertTrue(redMetrics.isHasRedSealFeature(), "红章彩页应检出红章像素簇特征");
        assertTrue(redMetrics.getRedClusterScore() > HsvSealPreFilter.RED_CLUSTER_MIN_THRESHOLD * 3,
                "红章彩页局部红聚集度应显著高于阈值，实际=" + redMetrics.getRedClusterScore());

        // 黑白复印红章页：强制判定 grayscale=true，且无红章特征
        assertTrue(grayMetrics.isGrayscale(), "黑白复印件必须判定 grayscale=true");
        assertFalse(grayMetrics.isHasRedSealFeature());
        assertTrue(grayMetrics.getRedClusterScore() < 0.0001);

        // 纯黑字白页：无彩色、无红章特征
        assertTrue(whiteMetrics.isGrayscale());
        assertFalse(whiteMetrics.isHasRedSealFeature());
        assertTrue(whiteMetrics.getRedClusterScore() == 0.0);

        // 彩色蓝头无红页：非灰度（确为彩页），但无红像素特征（供反幻觉测试使用）
        assertFalse(blueMetrics.isGrayscale(), "含蓝色表头的彩页不应判为黑白件");
        assertFalse(blueMetrics.isHasRedSealFeature(), "无红章的蓝色彩页不应命中红章特征");
        assertTrue(blueMetrics.getRedClusterScore() == 0.0);
    }
}
