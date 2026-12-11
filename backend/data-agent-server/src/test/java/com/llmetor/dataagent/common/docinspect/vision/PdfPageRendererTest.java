package com.llmetor.dataagent.common.docinspect.vision;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PDF 页面渲染压缩器单测（对齐文档 04 TC-602 / GAP-04 / GAP-13）。
 */
class PdfPageRendererTest {

    private final PdfPageRenderer renderer = new PdfPageRenderer();

    /** 构造指定页面物理尺寸（pt）的 PDF，页面铺彩色矩形模拟扫描件 */
    private static byte[] createPdfWithPageSize(float widthPt, float heightPt, Color fillColor) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(new PDRectangle(widthPt, heightPt));
            doc.addPage(page);
            int imgW = 400;
            int imgH = 566;
            BufferedImage img = new BufferedImage(imgW, imgH, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setColor(fillColor);
            g.fillRect(0, 0, imgW, imgH);
            g.setColor(Color.RED);
            g.fillOval(imgW / 2 - 60, imgH / 2 - 60, 120, 120); // 模拟红章区域
            g.dispose();
            PDImageXObject ximage = PDImageXObject.createFromByteArray(
                    doc, toJpegBytes(img), "scan");
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(ximage, 0, 0, widthPt, heightPt);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static byte[] toJpegBytes(BufferedImage img) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", bos);
        return bos.toByteArray();
    }

    @Test
    @DisplayName("TC-602A：A4 彩色扫描页 180DPI 渲染 → 长边 ≤1600px、体积 <500KB、ImageIO 可解码 RGB")
    void a4PageRenderedWithinLimitsAndDecodable() throws Exception {
        byte[] pdf = createPdfWithPageSize(PDRectangle.A4.getWidth(), PDRectangle.A4.getHeight(), Color.WHITE);

        List<RenderedPage> pages = renderer.renderPdfPages(pdf, List.of(1), 180f, 1600, 0.85f);

        assertThat(pages).hasSize(1);
        RenderedPage page = pages.get(0);
        int longEdge = Math.max(page.getWidth(), page.getHeight());
        assertThat(longEdge).isLessThanOrEqualTo(1600);
        assertThat(page.getJpegBytes().length).isLessThan(500 * 1024); // GAP-04 硬门禁上限
        BufferedImage decoded = ImageIO.read(new java.io.ByteArrayInputStream(page.getJpegBytes()));
        assertThat(decoded).isNotNull(); // 可正常解码
        assertThat(decoded.getWidth()).isEqualTo(page.getWidth());
    }

    @Test
    @DisplayName("TC-602B：A0 超大图纸 PDF（2384×3370pt）→ 动态安全渲染 ≤1600px、<500KB，无 OOM")
    void a0HugePageDoesNotBlowMemoryAndStaysWithinLimits() throws Exception {
        // 2384pt × 3370pt ≈ A0：若按 180DPI 直渲将得 5960×8425px 大图，必须被安全 DPI/缩放兜住
        byte[] pdf = createPdfWithPageSize(2384f, 3370f, new Color(240, 244, 248));

        List<RenderedPage> pages = renderer.renderPdfPages(pdf, List.of(1), 180f, 1600, 0.85f);

        assertThat(pages).hasSize(1);
        RenderedPage page = pages.get(0);
        int longEdge = Math.max(page.getWidth(), page.getHeight());
        assertThat(longEdge).isLessThanOrEqualTo(1600); // GAP-13：从源头杜绝大内存分配
        assertThat(page.getJpegBytes().length).isLessThan(500 * 1024);
        assertThat(ImageIO.read(new java.io.ByteArrayInputStream(page.getJpegBytes()))).isNotNull();
    }

    @Test
    @DisplayName("渲染器只出选定页：3 页 PDF 选第 2 页 → 严格返回 1 张且页码=2")
    void rendersOnlySelectedPages() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < 3; i++) {
                doc.addPage(new PDPage(PDRectangle.A4));
            }
            doc.save(out);
        }
        List<RenderedPage> pages = renderer.renderPdfPages(out.toByteArray(), List.of(2), 180f, 1600, 0.85f);
        assertThat(pages).hasSize(1);
        assertThat(pages.get(0).getPageNo()).isEqualTo(2);
    }
}
