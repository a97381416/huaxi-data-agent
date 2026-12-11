package com.llmetor.dataagent.common.docinspect.vision;

import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * PDF 指定页渲染与图片压缩器。
 *
 * <p>默认规格：180 DPI RGB + 长边等比缩放 ≤ 1600px + JPEG 0.85 压缩，
 * 严控单张体积在 200~350KB 级别，只渲染选定页码，绝不转全量 PDF。
 */
@Slf4j
public class PdfPageRenderer {

    /**
     * 仅渲染 PDF 指定的 1-based 页码列表。
     */
    public List<RenderedPage> renderPdfPages(byte[] pdfBytes,
                                             List<Integer> pageNumbers,
                                             float dpi,
                                             int maxLongEdgePx,
                                             float jpegQuality) throws IOException {
        if (pdfBytes == null || pdfBytes.length == 0 || pageNumbers == null || pageNumbers.isEmpty()) {
            return List.of();
        }
        float safeDpi = dpi > 0 ? dpi : 180f;
        int safeMaxEdge = maxLongEdgePx > 0 ? maxLongEdgePx : 1600;
        float safeQuality = clampQuality(jpegQuality);

        List<RenderedPage> results = new ArrayList<>(pageNumbers.size());
        try (PDDocument document = PDDocument.load(pdfBytes)) {
            int totalPages = document.getNumberOfPages();
            PDFRenderer renderer = new PDFRenderer(document);

            for (Integer pageNo : pageNumbers) {
                if (pageNo == null || pageNo < 1 || pageNo > totalPages) {
                    continue;
                }
                BufferedImage raw = renderer.renderImageWithDPI(pageNo - 1, safeDpi, ImageType.RGB);
                BufferedImage scaled = scaleToRgb(raw, safeMaxEdge);
                byte[] jpeg = encodeJpeg(scaled, safeQuality);
                results.add(RenderedPage.builder()
                        .pageNo(pageNo)
                        .jpegBytes(jpeg)
                        .rgbImage(scaled)
                        .width(scaled.getWidth())
                        .height(scaled.getHeight())
                        .mimeType("image/jpeg")
                        .build());
            }
        }
        return results;
    }

    /**
     * 将单张上传图片（PNG/JPG/BMP/GIF 等）标准化为 RGB + 缩放 + JPEG 压缩。
     */
    public RenderedPage renderSingleImage(byte[] imageBytes,
                                          int maxLongEdgePx,
                                          float jpegQuality) throws IOException {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IOException("图片字节为空");
        }
        BufferedImage raw = ImageIO.read(new ByteArrayInputStream(imageBytes));
        if (raw == null) {
            throw new IOException("无法解码图片内容");
        }
        int safeMaxEdge = maxLongEdgePx > 0 ? maxLongEdgePx : 1600;
        float safeQuality = clampQuality(jpegQuality);

        BufferedImage scaled = scaleToRgb(raw, safeMaxEdge);
        byte[] jpeg = encodeJpeg(scaled, safeQuality);
        return RenderedPage.builder()
                .pageNo(1)
                .jpegBytes(jpeg)
                .rgbImage(scaled)
                .width(scaled.getWidth())
                .height(scaled.getHeight())
                .mimeType("image/jpeg")
                .build();
    }

    /**
     * 等比缩放长边至不超过 {@code maxLongEdgePx}，并统一转为 {@link BufferedImage#TYPE_INT_RGB}
     * （透明背景铺白，避免 PNG 透明通道转 JPEG 变黑底）。
     */
    BufferedImage scaleToRgb(BufferedImage src, int maxLongEdgePx) {
        int srcW = src.getWidth();
        int srcH = src.getHeight();
        int longEdge = Math.max(srcW, srcH);

        int dstW = srcW;
        int dstH = srcH;
        if (longEdge > maxLongEdgePx) {
            double ratio = (double) maxLongEdgePx / longEdge;
            dstW = Math.max(1, (int) Math.round(srcW * ratio));
            dstH = Math.max(1, (int) Math.round(srcH * ratio));
        } else if (src.getType() == BufferedImage.TYPE_INT_RGB) {
            return src;
        }

        BufferedImage dst = new BufferedImage(dstW, dstH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, dstW, dstH);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, dstW, dstH, null);
        } finally {
            g.dispose();
        }
        return dst;
    }

    /**
     * 将 RGB 位图按指定压缩比编码为 JPEG 字节数组。
     */
    byte[] encodeJpeg(BufferedImage rgbImage, float quality) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024);
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            ImageIO.write(rgbImage, "jpg", baos);
            return baos.toByteArray();
        }
        ImageWriter writer = writers.next();
        try (MemoryCacheImageOutputStream ios = new MemoryCacheImageOutputStream(baos)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
            }
            writer.write(null, new IIOImage(rgbImage, null, null), param);
            ios.flush();
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }

    private float clampQuality(float q) {
        if (q <= 0f || q > 1f) {
            return 0.85f;
        }
        return q;
    }
}
