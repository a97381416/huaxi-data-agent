package com.llmetor.dataagent.common.docinspect;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * 公用文档核验包测试夹具：纯内存合成电子 PDF、扫描件 PDF、加密 PDF 及各类合成印章位图（零外部文件依赖）。
 */
public final class DocTestFixtures {

    private DocTestFixtures() {
    }

    /**
     * 合成多页电子 PDF（自动优先尝试加载系统中文 TTF 字体；无中文字体时安全回退内置 ASCII 字体）。
     */
    public static byte[] createElectronicPdf(List<String> pageLines) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDFont font = loadPreferredFont(doc);
            boolean supportsUnicode = !(font instanceof PDType1Font);

            for (String line : pageLines) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(font, 12);
                    cs.newLineAtOffset(50, 760);
                    String safe = supportsUnicode ? line : stripNonAscii(line);
                    for (String row : safe.split("\n")) {
                        cs.showText(row);
                        cs.newLineAtOffset(0, -18);
                    }
                    cs.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    /**
     * 合成口令加密 PDF（用于验证 InvalidPasswordException 降级不崩溃）。
     */
    public static byte[] createEncryptedPdf(String userPassword) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(PDType1Font.HELVETICA, 12);
                cs.newLineAtOffset(50, 750);
                cs.showText("Confidential encrypted content");
                cs.endText();
            }
            AccessPermission ap = new AccessPermission();
            StandardProtectionPolicy spp = new StandardProtectionPolicy("owner-secret", userPassword, ap);
            spp.setEncryptionKeyLength(128);
            doc.protect(spp);
            doc.save(out);
            return out.toByteArray();
        }
    }

    /**
     * 合成多页纯扫描件 PDF（每页嵌入位图、无电子文本层）。
     *
     * @param pageCount     总页数
     * @param redSealPageNo 1-based 盖有红章的页码（≤0 表示全黑白无红章）
     */
    public static byte[] createScannedPdf(int pageCount, int redSealPageNo) throws IOException {
        BufferedImage plainGrayImg = createWhiteBlackTextImage(600, 840);
        BufferedImage redSealImg = createColoredRedSealImage(600, 840);

        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDImageXObject plainXObj = JPEGFactory.createFromImage(doc, plainGrayImg, 0.8f);
            PDImageXObject redXObj = JPEGFactory.createFromImage(doc, redSealImg, 0.85f);

            for (int p = 1; p <= pageCount; p++) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    PDImageXObject img = (p == redSealPageNo) ? redXObj : plainXObj;
                    cs.drawImage(img, 0, 0, PDRectangle.A4.getWidth(), PDRectangle.A4.getHeight());
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    /**
     * 构造带清晰红色圆形公章的彩色页面图像（模拟 A4 扫描件）。
     */
    public static BufferedImage createColoredRedSealImage(int width, int height) {
        BufferedImage img = createWhiteBlackTextImage(width, height);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int radius = Math.max(24, Math.min(width, height) / 11);
            int cx = (int) (width * 0.72);
            int cy = (int) (height * 0.78);

            // 印章红（典型公章朱红色 RGB 215, 28, 28）
            g.setColor(new Color(215, 28, 28));
            g.setStroke(new BasicStroke(Math.max(4f, radius * 0.10f)));
            g.drawOval(cx - radius, cy - radius, radius * 2, radius * 2);

            // 内圈与中心实心五角星
            int innerR = (int) (radius * 0.78);
            g.setStroke(new BasicStroke(Math.max(2f, radius * 0.04f)));
            g.drawOval(cx - innerR, cy - innerR, innerR * 2, innerR * 2);
            g.fillPolygon(buildStarPolygon(cx, cy, (int) (radius * 0.36), (int) (radius * 0.15)));

            // 模拟环绕印章文字弧块
            g.setStroke(new BasicStroke(Math.max(3f, radius * 0.08f)));
            for (int deg = -160; deg <= -20; deg += 18) {
                double rad = Math.toRadians(deg);
                int x1 = cx + (int) (Math.cos(rad) * radius * 0.58);
                int y1 = cy + (int) (Math.sin(rad) * radius * 0.58);
                int x2 = cx + (int) (Math.cos(rad) * radius * 0.72);
                int y2 = cy + (int) (Math.sin(rad) * radius * 0.72);
                g.drawLine(x1, y1, x2, y2);
            }
        } finally {
            g.dispose();
        }
        return img;
    }

    /**
     * 将任意彩色图转为黑白/灰度复印件 RGB 图像（保持 TYPE_INT_RGB 以模拟真实灰度扫描件）。
     */
    public static BufferedImage toGrayscaleCopy(BufferedImage src) {
        int w = src.getWidth();
        int h = src.getHeight();
        BufferedImage gray = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = src.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int luma = Math.min(255, (int) Math.round(0.299 * r + 0.587 * g + 0.114 * b));
                int grayRgb = (luma << 16) | (luma << 8) | luma;
                gray.setRGB(x, y, grayRgb);
            }
        }
        return gray;
    }

    /**
     * 构造纯白底黑字页面（无任何彩色像素）。
     */
    public static BufferedImage createWhiteBlackTextImage(int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, width, height);
            g.setColor(new Color(30, 30, 30));
            int marginX = width / 10;
            int lineWidth = width - marginX * 2;
            for (int i = 0; i < 18; i++) {
                int y = height / 8 + i * (height / 28);
                g.fillRect(marginX, y, lineWidth - (i % 3) * (width / 10), Math.max(2, height / 260));
            }
        } finally {
            g.dispose();
        }
        return img;
    }

    /**
     * 构造彩色但完全无红章的页面（含大面积蓝色表头，用于反幻觉物理否决测试：grayscale=false 但无红像素）。
     */
    public static BufferedImage createColoredBlueHeaderNoRedImage(int width, int height) {
        BufferedImage img = createWhiteBlackTextImage(width, height);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(22, 102, 210));
            g.fillRect(width / 12, height / 16, width * 10 / 12, height / 14);
        } finally {
            g.dispose();
        }
        return img;
    }

    private static Polygon buildStarPolygon(int cx, int cy, int outerR, int innerR) {
        int[] xs = new int[10];
        int[] ys = new int[10];
        for (int i = 0; i < 10; i++) {
            double angle = Math.toRadians(-90 + i * 36);
            int r = (i % 2 == 0) ? outerR : innerR;
            xs[i] = cx + (int) Math.round(Math.cos(angle) * r);
            ys[i] = cy + (int) Math.round(Math.sin(angle) * r);
        }
        return new Polygon(xs, ys, 10);
    }

    private static PDFont loadPreferredFont(PDDocument doc) {
        String[] candidates = {
                "C:/Windows/Fonts/simhei.ttf",
                "C:/Windows/Fonts/simkai.ttf",
                "C:/Windows/Fonts/simfang.ttf",
                "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc"
        };
        for (String path : candidates) {
            File f = new File(path);
            if (f.exists() && f.isFile() && path.endsWith(".ttf")) {
                try {
                    return PDType0Font.load(doc, f);
                } catch (Exception ignored) {
                    // 回退下一个字体
                }
            }
        }
        return PDType1Font.HELVETICA;
    }

    private static String stripNonAscii(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || (c >= 32 && c <= 126)) {
                sb.append(c);
            } else {
                sb.append(' ');
            }
        }
        return sb.toString();
    }
}
