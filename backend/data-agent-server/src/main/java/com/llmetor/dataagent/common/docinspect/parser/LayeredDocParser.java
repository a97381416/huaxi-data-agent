package com.llmetor.dataagent.common.docinspect.parser;

import com.llmetor.dataagent.common.docinspect.model.DocMode;
import com.llmetor.dataagent.common.docinspect.model.DocSource;
import com.llmetor.dataagent.common.docinspect.model.DocTextResult;
import com.llmetor.dataagent.common.docinspect.model.PageText;
import com.llmetor.dataagent.common.docinspect.model.TextParseOptions;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.tika.Tika;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * V1 分层文档文本解析器（零业务耦合）。
 *
 * <p>分流策略：
 * <ul>
 *     <li>图片（jpg/png/bmp/webp/gif/tiff）→ 标记 {@link DocMode#IMAGE}，交由 V2 视觉层处理；</li>
 *     <li>PDF → PDFBox 逐页抽文并保留 {@code [第X页]} 锚点 + {@link ScanPageDetector} 扫描页判定；</li>
 *     <li>Office / 文本等 → Apache Tika 统一抽取正文；</li>
 *     <li>加密、损坏、超大小/超页数硬限 → 优雅捕获并返回 {@code degraded=true}，绝不抛未捕获异常拖垮调用方。</li>
 * </ul>
 */
@Slf4j
public class LayeredDocParser {

    private static final int MAX_TIKA_EXTRACT_CHARS = 2_000_000;

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "bmp", "webp", "gif", "tif", "tiff"
    );

    /** 明确不支持的二进制格式（压缩包/OFD/CAD/可执行等，统一 UNSUPPORTED_FORMAT 安全降级） */
    private static final Set<String> UNSUPPORTED_EXTENSIONS = Set.of(
            "zip", "rar", "7z", "tar", "gz", "bz2", "ofd", "dwg", "dxf", "dwf", "exe", "dll", "bin"
    );

    private final ScanPageDetector scanPageDetector;
    private final PageTextBudgetTrimmer trimmer;
    private final Tika tika;

    public LayeredDocParser() {
        this(new ScanPageDetector(), new PageTextBudgetTrimmer(), new Tika());
    }

    public LayeredDocParser(ScanPageDetector scanPageDetector, PageTextBudgetTrimmer trimmer, Tika tika) {
        this.scanPageDetector = scanPageDetector;
        this.trimmer = trimmer;
        this.tika = tika;
    }

    /**
     * 解析文档正文与物理形态。
     */
    public DocTextResult parse(DocSource source, TextParseOptions options) {
        long startMs = System.currentTimeMillis();
        TextParseOptions opts = options != null ? options : TextParseOptions.defaults();

        if (source == null || source.getBytes() == null || source.getBytes().length == 0) {
            return degradedResult("EMPTY_FILE", 0, startMs);
        }
        if (source.sizeBytes() > opts.getMaxFileSizeBytes()) {
            log.warn("[docinspect] 文件超出大小硬限: file={}, size={} bytes, limit={} bytes",
                    source.getFileName(), source.sizeBytes(), opts.getMaxFileSizeBytes());
            return degradedResult("FILE_SIZE_EXCEEDED", 0, startMs);
        }

        String ext = source.extension();
        byte[] bytes = source.getBytes();

        if (isImage(ext, source.getMimeType())) {
            PageText imagePage = PageText.builder()
                    .pageNo(1)
                    .text("")
                    .scanPage(true)
                    .charCount(0)
                    .fromVisionOcr(false)
                    .build();
            return DocTextResult.builder()
                    .docMode(DocMode.IMAGE)
                    .totalPages(1)
                    .scanPageCount(1)
                    .scanRatio(1.0d)
                    .pages(List.of(imagePage))
                    .trimmedPages(List.of(imagePage))
                    .mergedTextWithPageAnchors("[第1页]\n")
                    .trimmed(false)
                    .degraded(false)
                    .costMs(elapsed(startMs))
                    .build();
        }

        if (isPdf(ext, source.getMimeType(), bytes)) {
            return parsePdf(source, opts, startMs);
        }

        // 明确不支持的二进制格式（压缩包/OFD/CAD 等）：单条安全降级，不送 Tika 抽垃圾文本（TC-504 样本 D）
        if (UNSUPPORTED_EXTENSIONS.contains(ext)) {
            log.warn("[docinspect] 不支持的文件格式: file={}, ext={}", source.getFileName(), ext);
            return degradedResult("UNSUPPORTED_FORMAT", 0, startMs);
        }

        return parseOfficeOrText(source, opts, startMs);
    }

    private DocTextResult parsePdf(DocSource source, TextParseOptions opts, long startMs) {
        try (PDDocument document = PDDocument.load(source.getBytes())) {
            int totalPages = document.getNumberOfPages();
            if (totalPages <= 0) {
                return degradedResult("EMPTY_PDF", 0, startMs);
            }
            if (totalPages > opts.getMaxPdfPages()) {
                log.warn("[docinspect] PDF 页数超出硬限: file={}, pages={}, limit={}",
                        source.getFileName(), totalPages, opts.getMaxPdfPages());
                return degradedResult("PDF_EXCEEDS_MAX_PAGES", totalPages, startMs);
            }

            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);

            List<PageText> pages = new ArrayList<>(totalPages);
            int scanPageCount = 0;

            for (int pageNo = 1; pageNo <= totalPages; pageNo++) {
                stripper.setStartPage(pageNo);
                stripper.setEndPage(pageNo);
                String rawText = stripper.getText(document);
                String cleanText = normalizePageText(rawText);

                PDPage pdPage = document.getPage(pageNo - 1);
                int effectiveChars = scanPageDetector.countEffectiveChars(cleanText);
                boolean scanPage = scanPageDetector.isScanPage(pdPage, cleanText, opts.getScanPageCharThreshold());
                if (scanPage) {
                    scanPageCount++;
                }

                pages.add(PageText.builder()
                        .pageNo(pageNo)
                        .text(cleanText)
                        .scanPage(scanPage)
                        .charCount(effectiveChars)
                        .fromVisionOcr(false)
                        .build());
            }

            double scanRatio = (double) scanPageCount / totalPages;
            boolean isScanDoc = scanPageDetector.isScanDocument(
                    scanPageCount, totalPages, opts.getScanDocRatioThreshold());
            DocMode mode = isScanDoc ? DocMode.SCAN : DocMode.ELECTRONIC;

            PageTextBudgetTrimmer.TrimResult trimResult = trimmer.trim(pages, opts);
            return DocTextResult.builder()
                    .docMode(mode)
                    .totalPages(totalPages)
                    .scanPageCount(scanPageCount)
                    .scanRatio(scanRatio)
                    .pages(pages)
                    .trimmedPages(trimResult.keptPages())
                    .mergedTextWithPageAnchors(trimResult.mergedText())
                    .trimmed(trimResult.trimmed())
                    .degraded(false)
                    .costMs(elapsed(startMs))
                    .build();
        } catch (InvalidPasswordException e) {
            log.warn("[docinspect] PDF 已加密无法解析: file={}", source.getFileName());
            return degradedResult("PDF_ENCRYPTED", 0, startMs);
        } catch (Exception e) {
            log.warn("[docinspect] PDF 损坏或解析异常: file={}, err={}", source.getFileName(), e.getMessage());
            return degradedResult("FILE_CORRUPTED", 0, startMs);
        }
    }

    private DocTextResult parseOfficeOrText(DocSource source, TextParseOptions opts, long startMs) {
        try (ByteArrayInputStream bais = new ByteArrayInputStream(source.getBytes())) {
            Metadata metadata = new Metadata();
            if (source.getFileName() != null && !source.getFileName().isBlank()) {
                metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, source.getFileName());
            }
            if (source.getMimeType() != null && !source.getMimeType().isBlank()) {
                metadata.set(Metadata.CONTENT_TYPE, source.getMimeType());
            }
            String extracted = tika.parseToString(bais, metadata, MAX_TIKA_EXTRACT_CHARS);
            String cleanText = normalizePageText(extracted);
            int effectiveChars = scanPageDetector.countEffectiveChars(cleanText);

            PageText page = PageText.builder()
                    .pageNo(1)
                    .text(cleanText)
                    .scanPage(false)
                    .charCount(effectiveChars)
                    .fromVisionOcr(false)
                    .build();

            List<PageText> pages = List.of(page);
            PageTextBudgetTrimmer.TrimResult trimResult = trimmer.trim(pages, opts);

            return DocTextResult.builder()
                    .docMode(DocMode.OFFICE)
                    .totalPages(1)
                    .scanPageCount(0)
                    .scanRatio(0.0d)
                    .pages(pages)
                    .trimmedPages(trimResult.keptPages())
                    .mergedTextWithPageAnchors(trimResult.mergedText())
                    .trimmed(trimResult.trimmed())
                    .degraded(false)
                    .costMs(elapsed(startMs))
                    .build();
        } catch (Exception e) {
            log.warn("[docinspect] Office/文本解析异常: file={}, err={}", source.getFileName(), e.getMessage());
            return degradedResult("OFFICE_PARSE_ERROR: " + safeMessage(e), 0, startMs);
        }
    }

    private boolean isImage(String ext, String mimeType) {
        if (IMAGE_EXTENSIONS.contains(ext)) {
            return true;
        }
        return mimeType != null && mimeType.toLowerCase().startsWith("image/");
    }

    private boolean isPdf(String ext, String mimeType, byte[] bytes) {
        if ("pdf".equals(ext)) {
            return true;
        }
        if (mimeType != null && mimeType.toLowerCase().contains("pdf")) {
            return true;
        }
        // 通过文件头魔数 %PDF- 兜底识别无后缀 PDF
        if (bytes != null && bytes.length >= 5) {
            String header = new String(bytes, 0, Math.min(bytes.length, 16), StandardCharsets.US_ASCII);
            return header.contains("%PDF-");
        }
        return false;
    }

    private String normalizePageText(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replaceAll("\n{3,}", "\n\n")
                .trim();
    }

    private DocTextResult degradedResult(String reason, int totalPages, long startMs) {
        return DocTextResult.builder()
                .docMode(DocMode.CORRUPTED)
                .totalPages(totalPages)
                .scanPageCount(0)
                .scanRatio(0.0d)
                .pages(List.of())
                .trimmedPages(List.of())
                .mergedTextWithPageAnchors("")
                .trimmed(false)
                .degraded(true)
                .degradedReason(reason)
                .costMs(elapsed(startMs))
                .build();
    }

    private String safeMessage(Throwable e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private long elapsed(long startMs) {
        return Math.max(0L, System.currentTimeMillis() - startMs);
    }
}
