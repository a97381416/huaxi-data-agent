package com.llmetor.dataagent.dataagent.review.precheck.file;

import com.llmetor.dataagent.common.docinspect.model.DocSource;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 华西附件双模式拉取服务（阶段 2 D1 主入口）。
 *
 * <p>对齐《02-阶段2》场景 2.1：</p>
 * <ul>
 *   <li><b>逗号多文件拆分</b>：{@code file_url} / {@code attachment_url} 均为逗号分隔多值且与文件名
 *       下标对齐；尾部空项自动忽略，文件名缺失时从 URL 末段兜底（TC-306）；</li>
 *   <li><b>双模式</b>：{@code service-account}（专用账号 Token 换链下载，401 单飞重登 1 次重试）与
 *       {@code direct-storage}（只读对象存储直连）；</li>
 *   <li><b>硬限</b>：单文件 ≤ 50MB、下载超时 20s（均由底层下载器执行），超限/失效<b>单条隔离</b>
 *       ——已成功的文件保留，失败原因随 {@link EntryFiles#failureReason} 返回（GAP-09：任一文件损坏
 *       则条目降级 🟡 但保留其余文件摘要）；</li>
 *   <li><b>合并 MD5</b>：按固定顺序拼接各文件 MD5 十六进制串后再整体 MD5（任一字节变化必然漂移，
 *       供四元组增量缓存复用）。</li>
 * </ul>
 */
@Slf4j
@Component
public class HuaxiFileFetchService {

    /**
     * service-account 模式单文件下载 SPI（测试打桩缝；生产实现 {@link RestServiceAccountFileDownloader}）。
     */
    @FunctionalInterface
    public interface ServiceFileDownloader {
        byte[] download(String fileUrl, String accessToken) throws HuaxiFileFetchException;
    }

    /** 单条目拉取结果：files 恒非 null（含成功拉到的文件）；failureReason 非空表示部分文件失败 */
    public record EntryFiles(List<DocSource> files, String mergedContentMd5, String failureReason) {

        public boolean isSuccess() {
            return failureReason == null;
        }

        public static EntryFiles failure(String reason) {
            return new EntryFiles(List.of(), "", reason);
        }
    }

    private final PrecheckProperties properties;
    private final ServiceAccountTokenManager tokenManager;
    private final ServiceFileDownloader serviceDownloader;
    private final DirectStorageFileFetcher directFetcher;

    public HuaxiFileFetchService(PrecheckProperties properties,
                                 ServiceAccountTokenManager tokenManager,
                                 ServiceFileDownloader serviceDownloader,
                                 DirectStorageFileFetcher directFetcher) {
        this.properties = properties;
        this.tokenManager = tokenManager;
        this.serviceDownloader = serviceDownloader;
        this.directFetcher = directFetcher;
    }

    /**
     * 拉取单条目全部附件（主件或空缺佐证，由调用方决定传哪组 CSV）。
     */
    public EntryFiles fetchEntryFiles(String fileUrlCsv, String fileNameCsv) {
        List<String> urls = splitCsv(fileUrlCsv);
        List<String> names = splitCsv(fileNameCsv);
        if (urls.isEmpty()) {
            return new EntryFiles(List.of(), "", null);
        }
        List<DocSource> files = new ArrayList<>(urls.size());
        List<String> perFileMd5 = new ArrayList<>(urls.size());
        for (int i = 0; i < urls.size(); i++) {
            String url = urls.get(i);
            String name = i < names.size() ? names.get(i) : fallbackFileName(url);
            try {
                byte[] bytes = downloadOne(url);
                long maxBytes = properties.getMaxFileSizeMb() * 1024L * 1024L;
                if (bytes.length > maxBytes) {
                    throw new HuaxiFileFetchException(HuaxiFileFetchException.TOO_LARGE,
                            "文件 " + name + " 实际 " + bytes.length + "B 超过硬限 " + maxBytes + "B");
                }
                files.add(DocSource.of(name, bytes));
                perFileMd5.add(md5Hex(bytes));
            } catch (HuaxiFileFetchException e) {
                // 单文件故障隔离：保留已成功文件，记录失败原因交由流水线单条降级 🟡（绝不拖垮整单）
                log.warn("[precheck-fetch] 单文件拉取失败（条目隔离降级） name={} code={} err={}",
                        name, e.getReasonCode(), e.getMessage());
                return new EntryFiles(List.copyOf(files), mergeMd5(perFileMd5), e.getReasonCode());
            }
        }
        String merged = mergeMd5(perFileMd5);
        log.info("[precheck-fetch] 条目附件拉取完成 fileCount={} mergedMd5={}", files.size(), merged);
        return new EntryFiles(List.copyOf(files), merged, null);
    }

    private byte[] downloadOne(String url) {
        if ("direct-storage".equalsIgnoreCase(properties.getFileFetch().getMode())
                && directFetcher != null && directFetcher.isConfigured()) {
            return directFetcher.downloadObject(url);
        }
        // service-account 模式：401 单飞加锁重登后重试 1 次（绝不 401 → 重登 → 401 无限递归）
        String token = tokenManager.getValidToken();
        try {
            return serviceDownloader.download(url, token);
        } catch (HuaxiFileFetchException e) {
            if (!HuaxiFileFetchException.UNAUTHORIZED.equals(e.getReasonCode())) {
                throw e;
            }
            log.info("[precheck-fetch] 下载遇 401，单飞加锁重登后重试 1 次: {}", safeUrl(url));
            String fresh = tokenManager.refreshWithSingleFlightLock();
            return serviceDownloader.download(url, fresh);
        }
    }

    /** 逗号拆分：忽略空白段（尾随逗号安全） */
    static List<String> splitCsv(String csv) {
        List<String> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) {
            return out;
        }
        for (String part : csv.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    /** 文件名缺失时从 URL 末段兜底 */
    static String fallbackFileName(String url) {
        String trimmed = url == null ? "" : url.trim();
        int slash = trimmed.lastIndexOf('/');
        String tail = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        return tail.isEmpty() ? "unnamed-file" : tail;
    }

    /** 合并 MD5：按固定顺序拼接各文件 MD5 十六进制串后再整体 MD5 */
    static String mergeMd5(List<String> perFileMd5) {
        if (perFileMd5.isEmpty()) {
            return "";
        }
        return md5Hex(String.join("\n", perFileMd5).getBytes(StandardCharsets.UTF_8));
    }

    private static String md5Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 算法不可用", e);
        }
    }

    /** 日志脱敏：不带签名参数输出 URL */
    private static String safeUrl(String url) {
        return url == null ? "" : url.replaceAll("([?&](?:token|signature|sign)=)[^&]+", "$1***");
    }
}
