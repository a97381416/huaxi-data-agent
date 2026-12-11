package com.llmetor.dataagent.common.docinspect.vision;

import com.llmetor.dataagent.common.docinspect.model.HsvPageMetrics;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;

/**
 * 10ms 纯 Java HSV 物理初筛器（零 OpenCV 依赖，防 VLM 验章幻觉硬底座）。
 *
 * <p>算法口径：
 * <ul>
 *     <li>步长 2 降采样遍历 RGB → HSV，避免逐像素对象分配；</li>
 *     <li>黑白/灰度判定：全图高饱和度像素（{@code S > 0.25 && V > 0.15}）占比 {@code < 0.08%}；</li>
 *     <li>印章红特征：落入 {@code H ∈ [0, 12] ∪ [345, 360], S > 0.35, V > 0.25} 的像素总占比，
 *         并在 {@code 16 × 16} 网格内计算最高局部红密度块（{@code redClusterScore}），区分真实红章与细红线/噪点。</li>
 * </ul>
 */
public class HsvSealPreFilter {

    /** 黑白/灰度件判定阈值：高饱和度像素占比 < 0.08% */
    public static final double GRAYSCALE_HIGH_SAT_THRESHOLD = 0.0008d;

    /** 16×16 网格最高局部印章红密度最低有效阈值（1.2%） */
    public static final double RED_CLUSTER_MIN_THRESHOLD = 0.012d;

    /** 全页印章红像素最低有效占比（0.015%） */
    public static final double RED_GLOBAL_MIN_THRESHOLD = 0.00015d;

    private static final int GRID_DIM = 16;
    private static final int GRID_CELLS = GRID_DIM * GRID_DIM;

    private final double grayscaleHighSatThreshold;
    private final double redClusterMinThreshold;
    private final double redGlobalMinThreshold;

    public HsvSealPreFilter() {
        this(GRAYSCALE_HIGH_SAT_THRESHOLD, RED_CLUSTER_MIN_THRESHOLD, RED_GLOBAL_MIN_THRESHOLD);
    }

    public HsvSealPreFilter(double grayscaleHighSatThreshold,
                            double redClusterMinThreshold,
                            double redGlobalMinThreshold) {
        this.grayscaleHighSatThreshold = grayscaleHighSatThreshold;
        this.redClusterMinThreshold = redClusterMinThreshold;
        this.redGlobalMinThreshold = redGlobalMinThreshold;
    }

    /**
     * 对单页图像执行 HSV 物理特征初筛。
     */
    public HsvPageMetrics analyze(int pageNo, BufferedImage image) {
        long startNs = System.nanoTime();
        if (image == null || image.getWidth() <= 0 || image.getHeight() <= 0) {
            return HsvPageMetrics.builder()
                    .pageNo(pageNo)
                    .grayscale(true)
                    .redClusterScore(0.0d)
                    .redPixelRatio(0.0d)
                    .highSatRatio(0.0d)
                    .hasRedSealFeature(false)
                    .costMs(0L)
                    .build();
        }

        int width = image.getWidth();
        int height = image.getHeight();
        int step = (width >= 64 && height >= 64) ? 2 : 1;

        int[] pixels = extractIntPixels(image, width, height);
        int[] cellTotal = new int[GRID_CELLS];
        int[] cellRed = new int[GRID_CELLS];

        long totalSampled = 0L;
        long highSatCount = 0L;
        long redCount = 0L;

        for (int y = 0; y < height; y += step) {
            int gy = Math.min(GRID_DIM - 1, (y * GRID_DIM) / height);
            int rowOffset = y * width;
            int cellRowOffset = gy * GRID_DIM;

            for (int x = 0; x < width; x += step) {
                int rgb = pixels[rowOffset + x];
                int rInt = (rgb >> 16) & 0xFF;
                int gInt = (rgb >> 8) & 0xFF;
                int bInt = rgb & 0xFF;

                int maxInt = Math.max(rInt, Math.max(gInt, bInt));
                int minInt = Math.min(rInt, Math.min(gInt, bInt));
                int deltaInt = maxInt - minInt;

                totalSampled++;
                int gx = Math.min(GRID_DIM - 1, (x * GRID_DIM) / width);
                int cellIdx = cellRowOffset + gx;
                cellTotal[cellIdx]++;

                // 快速剪枝：亮度 V <= 0.15（maxInt <= 38）或无饱和度（deltaInt == 0）绝不可能是高饱和/红章像素
                if (maxInt <= 38 || deltaInt == 0) {
                    continue;
                }

                float s = (float) deltaInt / (float) maxInt;
                float v = maxInt / 255.0f;

                if (s > 0.25f && v > 0.15f) {
                    highSatCount++;
                }

                if (s > 0.35f && v > 0.25f) {
                    // 只有主通道为红（rInt == maxInt）时，色相 H 才可能落入 [0, 12] ∪ [345, 360]
                    if (rInt == maxInt) {
                        float h = 60.0f * ((float) (gInt - bInt) / (float) deltaInt);
                        if (h < 0.0f) {
                            h += 360.0f;
                        }
                        if (h <= 12.0f || h >= 345.0f) {
                            redCount++;
                            cellRed[cellIdx]++;
                        }
                    }
                }
            }
        }

        double highSatRatio = totalSampled > 0 ? (double) highSatCount / totalSampled : 0.0d;
        double redPixelRatio = totalSampled > 0 ? (double) redCount / totalSampled : 0.0d;
        boolean grayscale = highSatRatio < grayscaleHighSatThreshold;

        double maxClusterDensity = 0.0d;
        for (int i = 0; i < GRID_CELLS; i++) {
            if (cellTotal[i] > 0 && cellRed[i] > 0) {
                double density = (double) cellRed[i] / cellTotal[i];
                if (density > maxClusterDensity) {
                    maxClusterDensity = density;
                }
            }
        }

        boolean hasRedFeature = !grayscale
                && maxClusterDensity >= redClusterMinThreshold
                && redPixelRatio >= redGlobalMinThreshold;

        long costMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);

        return HsvPageMetrics.builder()
                .pageNo(pageNo)
                .grayscale(grayscale)
                .redClusterScore(maxClusterDensity)
                .redPixelRatio(redPixelRatio)
                .highSatRatio(highSatRatio)
                .hasRedSealFeature(hasRedFeature)
                .sampleWidth((width + step - 1) / step)
                .sampleHeight((height + step - 1) / step)
                .costMs(costMs)
                .build();
    }

    private int[] extractIntPixels(BufferedImage image, int width, int height) {
        int type = image.getType();
        if ((type == BufferedImage.TYPE_INT_RGB || type == BufferedImage.TYPE_INT_ARGB)
                && image.getRaster().getDataBuffer() instanceof DataBufferInt dataBuffer
                && dataBuffer.getData().length >= width * height) {
            return dataBuffer.getData();
        }
        int[] rgb = new int[width * height];
        image.getRGB(0, 0, width, height, rgb, 0, width);
        return rgb;
    }
}
