package com.llmetor.dataagent.dataagent.review.precheck.file;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * service-account 模式单文件下载器（真实 HTTP 实现）。
 *
 * <p>生产级防护（对齐 TC-304 / TC-305 / GAP-13）：</p>
 * <ul>
 *   <li>沿用 {@link SimpleClientHttpRequestFactory}（JDK HttpURLConnection，规避 Netty 传输大
 *       Base64 图像/附件卡死问题），连接与读超时均 20s；</li>
 *   <li>响应头 Content-Length 超过 50MB 硬限 → <b>0 字节读取</b>快速拒绝；</li>
 *   <li>chunked 无长度声明时流式计数，读到 50MB+1 字节立即中断连接抛 {@code TOO_LARGE}；</li>
 *   <li>404 → NOT_FOUND；401 → UNAUTHORIZED（交由上层单飞重登后重试 1 次）；超时 → TIMEOUT。</li>
 * </ul>
 *
 * <p>相对路径（如 {@code /files/2026/a.pdf}）自动拼接 {@code service-base-url}；
 * 路径中的中文/空格按 RFC 3986 逐段编码（TC-306）。</p>
 */
@Slf4j
public class RestServiceAccountFileDownloader implements HuaxiFileFetchService.ServiceFileDownloader {

    private final String serviceBaseUrl;
    private final int timeoutSeconds;
    private final long maxFileBytes;
    private final RestTemplate restTemplate;

    public RestServiceAccountFileDownloader(String serviceBaseUrl, int timeoutSeconds, long maxFileBytes) {
        this.serviceBaseUrl = serviceBaseUrl == null ? "" : serviceBaseUrl.trim();
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.maxFileBytes = maxFileBytes;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(this.timeoutSeconds * 1000);
        factory.setReadTimeout(this.timeoutSeconds * 1000);
        this.restTemplate = new RestTemplate(factory);
    }

    @Override
    public byte[] download(String fileUrl, String accessToken) {
        URI uri = buildUri(fileUrl);
        try {
            return restTemplate.execute(uri, HttpMethod.GET, request -> {
                request.getHeaders().setBearerAuth(accessToken);
                request.getHeaders().set("Accept", "*/*");
            }, this::extractWithLimits);
        } catch (HttpStatusCodeException e) {
            int code = e.getStatusCode().value();
            if (code == 401) {
                throw new HuaxiFileFetchException(HuaxiFileFetchException.UNAUTHORIZED, "下载返回 401（Token 失效）", e);
            }
            if (code == 404 || code == 410) {
                throw new HuaxiFileFetchException(HuaxiFileFetchException.NOT_FOUND, "下载返回 " + code + "（链接失效）", e);
            }
            throw new HuaxiFileFetchException(HuaxiFileFetchException.IO_ERROR, "下载返回 HTTP " + code, e);
        } catch (ResourceAccessException e) {
            Throwable root = rootCause(e);
            if (root instanceof java.net.SocketTimeoutException || root instanceof java.net.ConnectException) {
                throw new HuaxiFileFetchException(HuaxiFileFetchException.TIMEOUT,
                        "下载超时（超过 " + timeoutSeconds + "s）", e);
            }
            throw new HuaxiFileFetchException(HuaxiFileFetchException.IO_ERROR, "下载网络异常: " + e.getMessage(), e);
        }
    }

    /** 响应提取：先看 Content-Length 快速拒绝，再流式计数读取，绝不整包读进内存后才发现超限 */
    private byte[] extractWithLimits(org.springframework.http.client.ClientHttpResponse response) throws IOException {
        long declared = response.getHeaders().getContentLength();
        if (declared > maxFileBytes) {
            throw new HuaxiFileFetchException(HuaxiFileFetchException.TOO_LARGE,
                    "Content-Length " + declared + "B 超过单文件硬限 " + maxFileBytes + "B（0 字节读取快速拒绝）");
        }
        try (InputStream in = response.getBody()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxFileBytes) {
                    throw new HuaxiFileFetchException(HuaxiFileFetchException.TOO_LARGE,
                            "流式读取 " + total + "B 超过单文件硬限 " + maxFileBytes + "B，立即中断");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static final Pattern PERCENT_ENCODED = Pattern.compile("%[0-9A-Fa-f]{2}");

    /** 相对路径拼接 base-url；仅编码路径中未编码的中文/空格，完整保留预签名 query 参数与已有 %XX 编码 */
    URI buildUri(String fileUrl) {
        String raw = fileUrl == null ? "" : fileUrl.trim();
        String combined;
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            combined = raw;
        } else {
            String base = serviceBaseUrl.endsWith("/")
                    ? serviceBaseUrl.substring(0, serviceBaseUrl.length() - 1)
                    : serviceBaseUrl;
            combined = base + (raw.startsWith("/") ? raw : "/" + raw);
        }

        // 拆出 #fragment 与 ?query，绝不把 ?/&/= 当成路径段编码
        String fragment = "";
        int hashIdx = combined.indexOf('#');
        String withoutFrag = hashIdx >= 0 ? combined.substring(0, hashIdx) : combined;
        if (hashIdx >= 0) {
            fragment = combined.substring(hashIdx + 1);
        }

        String query = "";
        int queryIdx = withoutFrag.indexOf('?');
        String basePart = queryIdx >= 0 ? withoutFrag.substring(0, queryIdx) : withoutFrag;
        if (queryIdx >= 0) {
            query = withoutFrag.substring(queryIdx + 1);
        }

        String encodedBase = encodeBasePreservingAuthority(basePart);
        StringBuilder uriBuilder = new StringBuilder(encodedBase);
        if (queryIdx >= 0) {
            uriBuilder.append('?').append(encodeQueryPreservingReserved(query));
        }
        if (hashIdx >= 0) {
            uriBuilder.append('#').append(encodeQueryPreservingReserved(fragment));
        }
        String encoded = uriBuilder.toString();
        log.debug("[precheck-fetch] 下载请求 URL={}",
                encoded.replaceAll("([?&](?:token|signature|sign|X-Amz-Signature)=)[^&]+", "$1***"));
        return URI.create(encoded);
    }

    private String encodeBasePreservingAuthority(String basePart) {
        int schemeEnd = basePart.indexOf("://");
        if (schemeEnd >= 0) {
            int pathStart = basePart.indexOf('/', schemeEnd + 3);
            if (pathStart < 0) {
                return basePart;
            }
            String origin = basePart.substring(0, pathStart);
            String path = basePart.substring(pathStart);
            return origin + encodePathSegments(path);
        }
        return encodePathSegments(basePart);
    }

    private String encodePathSegments(String path) {
        String[] parts = path.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(encodeSegmentPreservingPercent(parts[i]));
        }
        return sb.toString();
    }

    /** 仅对尚未百分号编码的片段做 RFC 3986 路径段编码，避免把 %E4%B8%AD 二次编码为 %25E4%25B8%25AD */
    private static String encodeSegmentPreservingPercent(String segment) {
        if (segment.isEmpty()) {
            return segment;
        }
        Matcher m = PERCENT_ENCODED.matcher(segment);
        StringBuilder sb = new StringBuilder();
        int lastEnd = 0;
        while (m.find()) {
            if (m.start() > lastEnd) {
                sb.append(org.springframework.web.util.UriUtils.encodePathSegment(
                        segment.substring(lastEnd, m.start()), StandardCharsets.UTF_8));
            }
            sb.append(m.group());
            lastEnd = m.end();
        }
        if (lastEnd < segment.length()) {
            sb.append(org.springframework.web.util.UriUtils.encodePathSegment(
                    segment.substring(lastEnd), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    /** 仅转义 query 中的空白及非 ASCII/非法字符，完整保留预签名参数与已有 %XX */
    private static String encodeQueryPreservingReserved(String rawQuery) {
        if (rawQuery.isEmpty()) {
            return rawQuery;
        }
        Matcher m = PERCENT_ENCODED.matcher(rawQuery);
        StringBuilder sb = new StringBuilder(rawQuery.length());
        int lastEnd = 0;
        while (m.find()) {
            appendEncodedQueryChunk(sb, rawQuery.substring(lastEnd, m.start()));
            sb.append(m.group());
            lastEnd = m.end();
        }
        if (lastEnd < rawQuery.length()) {
            appendEncodedQueryChunk(sb, rawQuery.substring(lastEnd));
        }
        return sb.toString();
    }

    private static void appendEncodedQueryChunk(StringBuilder sb, String chunk) {
        for (int i = 0; i < chunk.length(); ) {
            int cp = chunk.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (isAllowedQueryCodePoint(cp)) {
                sb.appendCodePoint(cp);
            } else {
                byte[] utf8 = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
                for (byte b : utf8) {
                    sb.append('%').append(HexFormat.of().withUpperCase().toHexDigits(b));
                }
            }
            i += charCount;
        }
    }

    private static boolean isAllowedQueryCodePoint(int cp) {
        if ((cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z') || (cp >= '0' && cp <= '9')) {
            return true;
        }
        return switch (cp) {
            case '-', '.', '_', '~', '!', '$', '&', '\'', '(', ')', '*', '+', ',', ';', '=', ':', '@', '/', '?' -> true;
            default -> false;
        };
    }

    private static Throwable rootCause(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur;
    }
}
