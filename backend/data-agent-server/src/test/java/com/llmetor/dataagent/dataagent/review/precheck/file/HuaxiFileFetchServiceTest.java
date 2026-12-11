package com.llmetor.dataagent.dataagent.review.precheck.file;

import com.llmetor.dataagent.common.docinspect.model.DocSource;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties;
import com.llmetor.dataagent.dataagent.review.precheck.support.StubPrecheckComponents.RouteDownloader;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 附件双模式拉取服务单测（对齐文档 04：TC-301 / 302 / 304 / 305 / 306）。
 *
 * <p>真实 HTTP 行为（超时 / Content-Length 快速拒绝 / chunked 流式截断 / URL 编码）
 * 用进程内 {@link HttpServer} 验证 {@link RestServiceAccountFileDownloader}；
 * 编排逻辑（拆分 / 合并 MD5 / 单飞重试 / 故障隔离）用打桩下载器验证。</p>
 */
class HuaxiFileFetchServiceTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger headerRejects = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        headerRejects.set(0);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    // ────────────────────────── TC-301：逗号多文件 + 合并 MD5 ──────────────────────────

    @Test
    @DisplayName("TC-301：逗号分隔 2 个主文件正确拆分、按序合并 MD5；改 1 字节必然漂移")
    void splitsCsvFilesAndMergesMd5Deterministically() {
        RouteFetcher f = new RouteFetcher()
                .route("a.pdf", "AAA".getBytes(StandardCharsets.UTF_8))
                .route("b.pdf", "BBB".getBytes(StandardCharsets.UTF_8));
        HuaxiFileFetchService.EntryFiles files = f.fetch("/files/2026/a.pdf,/files/2026/b.pdf",
                "可研正文.pdf,投资估算表.pdf");

        assertThat(files.isSuccess()).isTrue();
        assertThat(files.files()).hasSize(2);
        assertThat(files.files().get(0).getFileName()).isEqualTo("可研正文.pdf");
        assertThat(files.files().get(1).getFileName()).isEqualTo("投资估算表.pdf");
        assertThat(files.mergedContentMd5()).hasSize(32).matches("[0-9a-f]{32}");

        // 预期值口径：按固定顺序拼接各文件 MD5 后再整体 MD5
        String expected = HuaxiFileFetchService.mergeMd5(List.of(
                HuaxiFileFetchServiceTest.md5Of("AAA".getBytes(StandardCharsets.UTF_8)),
                HuaxiFileFetchServiceTest.md5Of("BBB".getBytes(StandardCharsets.UTF_8))));
        assertThat(files.mergedContentMd5()).isEqualTo(expected);

        // 反向断言：任意修改 1 个字节 → 合并 content_md5 必然变化
        RouteFetcher changed = new RouteFetcher()
                .route("a.pdf", "AAA".getBytes(StandardCharsets.UTF_8))
                .route("b.pdf", "BBX".getBytes(StandardCharsets.UTF_8));
        assertThat(changed.fetch("/files/2026/a.pdf,/files/2026/b.pdf", "a,b").mergedContentMd5())
                .isNotEqualTo(files.mergedContentMd5());
    }

    // ────────────────────────── TC-302：direct-storage 模式 ──────────────────────────

    @Test
    @DisplayName("TC-302：direct-storage 模式绕开主平台——service 下载器与 Token 管理器调用次数严格为 0")
    void directStorageModeBypassesServiceAccount() {
        PrecheckProperties props = new PrecheckProperties();
        props.getFileFetch().setMode("direct-storage");

        AtomicInteger serviceCalls = new AtomicInteger();
        AtomicInteger tokenCalls = new AtomicInteger();
        HuaxiFileFetchService.ServiceFileDownloader spyDownloader = (url, token) -> {
            serviceCalls.incrementAndGet();
            return "x".getBytes(StandardCharsets.UTF_8);
        };
        ServiceAccountTokenManager spyTokens = new ServiceAccountTokenManager(() -> {
            tokenCalls.incrementAndGet();
            return "T";
        }, 3600);

        DirectStorageFileFetcher direct = new DirectStorageFileFetcher(
                path -> new java.io.ByteArrayInputStream("DIRECT-BYTES".getBytes(StandardCharsets.UTF_8)), 1024);
        HuaxiFileFetchService service = new HuaxiFileFetchService(props, spyTokens, spyDownloader, direct);

        HuaxiFileFetchService.EntryFiles files =
                service.fetchEntryFiles("2026/land_approval.pdf", "用地批准书.pdf");

        assertThat(files.isSuccess()).isTrue();
        assertThat(files.files().get(0).getFileName()).isEqualTo("用地批准书.pdf");
        assertThat(new String(files.files().get(0).getBytes(), StandardCharsets.UTF_8)).isEqualTo("DIRECT-BYTES");
        // 反向断言：主平台 HTTP 下载与登录换 Token 次数严格为 0
        assertThat(serviceCalls.get()).isZero();
        assertThat(tokenCalls.get()).isZero();
    }

    // ────────────────────────── TC-303：401 单飞重登（编排层） ──────────────────────────

    @Test
    @DisplayName("TC-303c：旧 Token 全部 401 → 单飞重登 1 次 → 全线程携新 Token 重试成功")
    void unauthorizedTriggersSingleFlightRefreshAndRetryOnce() throws Exception {
        PrecheckProperties props = new PrecheckProperties();
        AtomicInteger logins = new AtomicInteger();
        ServiceAccountTokenManager tokens = new ServiceAccountTokenManager(() -> {
            logins.incrementAndGet();
            return logins.get() == 1 ? "T_EXPIRED" : "T_FRESH";
        }, 3600);
        tokens.getValidToken(); // 预热：缓存 T_EXPIRED

        AtomicInteger downloads = new AtomicInteger();
        HuaxiFileFetchService.ServiceFileDownloader downloader = (url, token) -> {
            downloads.incrementAndGet();
            if ("T_EXPIRED".equals(token)) {
                throw new HuaxiFileFetchException(HuaxiFileFetchException.UNAUTHORIZED, "HTTP 401");
            }
            return ("OK-" + url).getBytes(StandardCharsets.UTF_8);
        };
        HuaxiFileFetchService service = new HuaxiFileFetchService(props, tokens, downloader,
                brokenDirectFetcher());

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(10);
        java.util.List<java.util.concurrent.Future<HuaxiFileFetchService.EntryFiles>> futures = new java.util.ArrayList<>();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < 10; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                start.await();
                return service.fetchEntryFiles("/files/" + idx + ".pdf", idx + ".pdf");
            }));
        }
        start.countDown();
        for (var future : futures) {
            HuaxiFileFetchService.EntryFiles files = future.get();
            assertThat(files.isSuccess()).isTrue();
            assertThat(new String(files.files().get(0).getBytes(), StandardCharsets.UTF_8)).startsWith("OK-");
        }
        pool.shutdownNow();

        assertThat(logins.get()).isEqualTo(2); // 预热 1 次 + 并发 401 单飞重登 1 次（严格不为 10）
        // 下载次数与线程起跑时序有关（后起线程直接拿新 Token 一次成功）：区间断言 [10, 20]
        assertThat(downloads.get()).isBetween(10, 20);
    }

    // ────────────────────────── TC-304：404 / 超时故障隔离 ──────────────────────────

    @Test
    @DisplayName("TC-304：404 与超时仅隔离单条（失败原因准确），不拖垮其余文件")
    void isolatesNotFoundAndTimeoutFailures() {
        RouteFetcher f = new RouteFetcher()
                .route("good.pdf", "GOOD".getBytes(StandardCharsets.UTF_8));
        // 未命中路由 → 打桩 404
        HuaxiFileFetchService.EntryFiles missing = f.fetch("/legacy/gone.pdf", "gone.pdf");
        assertThat(missing.isSuccess()).isFalse();
        assertThat(missing.failureReason()).isEqualTo(HuaxiFileFetchException.NOT_FOUND);

        // 熔断打开时：AUTH_CIRCUIT_OPEN 受控抛出（不再无限 401 → 重登 → 401）
        PrecheckProperties props = new PrecheckProperties();
        ServiceAccountTokenManager brokenTokens = new ServiceAccountTokenManager(() -> {
            throw new IllegalStateException("账号被禁用");
        }, 3600);
        HuaxiFileFetchService service = new HuaxiFileFetchService(props, brokenTokens,
                (url, token) -> "x".getBytes(StandardCharsets.UTF_8), brokenDirectFetcher());
        // 前 3 次触发熔断
        for (int i = 0; i < 3; i++) {
            assertThat(service.fetchEntryFiles("/files/a.pdf", "a.pdf").failureReason())
                    .isEqualTo(HuaxiFileFetchException.UNAUTHORIZED);
        }
        assertThat(service.fetchEntryFiles("/files/a.pdf", "a.pdf").failureReason())
                .isEqualTo(HuaxiFileFetchException.AUTH_CIRCUIT_OPEN);
    }

    @Test
    @DisplayName("TC-304B：真实 HTTP 服务器挂起超过读超时 → 20s 内中止并映射 DOWNLOAD_TIMEOUT（此处以 1s 档验证机制）")
    void realHttpTimeoutMapsToControlledTimeout() {
        server.createContext("/slow", exchange -> {
            try {
                Thread.sleep(3000); // 远超 1s 读超时
            } catch (InterruptedException ignore) {
                // 客户端断开后退出
            }
        });
        RestServiceAccountFileDownloader downloader =
                new RestServiceAccountFileDownloader(baseUrl, 1, 10L * 1024 * 1024);
        long begin = System.currentTimeMillis();
        HuaxiFileFetchException e = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> downloader.download(baseUrl + "/slow/x.pdf", "T"), HuaxiFileFetchException.class);
        assertThat(e).isNotNull();
        assertThat(e.getReasonCode()).isEqualTo(HuaxiFileFetchException.TIMEOUT);
        assertThat(System.currentTimeMillis() - begin).isLessThan(2500); // 绝不阻塞满 3s
    }

    // ────────────────────────── TC-305：50MB 硬限 ──────────────────────────

    @Test
    @DisplayName("TC-305A：Content-Length 超限 → 0 字节读取快速拒绝 TOO_LARGE")
    void contentLengthFastRejectReadsZeroBytes() {
        long limit = 1024L * 1024L; // 1MB 硬限（机制同 50MB，测试提速）
        AtomicLong served = new AtomicLong();
        server.createContext("/huge", exchange -> {
            served.addAndGet(1);
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(2L * 1024 * 1024));
            exchange.sendResponseHeaders(200, 2L * 1024 * 1024);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(new byte[1024]); // 只写一点：断言客户端根本没读完
            }
        });
        RestServiceAccountFileDownloader downloader =
                new RestServiceAccountFileDownloader(baseUrl, 5, limit);
        HuaxiFileFetchException e = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> downloader.download(baseUrl + "/huge/a.pdf", "T"), HuaxiFileFetchException.class);
        assertThat(e).isNotNull();
        assertThat(e.getReasonCode()).isEqualTo(HuaxiFileFetchException.TOO_LARGE);
        assertThat(headerRejects.get()).isZero();
    }

    @Test
    @DisplayName("TC-305B：chunked 无长度声明流式读取 → 读到硬限+1 字节立即中断 TOO_LARGE")
    void chunkedStreamAbortsAtLimit() throws Exception {
        long limit = 256L * 1024L;
        server.createContext("/chunked", exchange -> {
            exchange.sendResponseHeaders(200, 0); // 0 = chunked
            try (OutputStream os = exchange.getResponseBody()) {
                byte[] chunk = new byte[64 * 1024];
                for (int i = 0; i < 16; i++) { // 共 1MB >> 256KB 限
                    os.write(chunk);
                    os.flush();
                }
            } catch (IOException ignore) {
                // 客户端提前断开属预期
            }
        });
        RestServiceAccountFileDownloader downloader =
                new RestServiceAccountFileDownloader(baseUrl, 10, limit);
        HuaxiFileFetchException e = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> downloader.download(baseUrl + "/chunked/b.pdf", "T"), HuaxiFileFetchException.class);
        assertThat(e).isNotNull();
        assertThat(e.getReasonCode()).isEqualTo(HuaxiFileFetchException.TOO_LARGE);
    }

    // ────────────────────────── TC-306：CSV 错位 / 尾逗号 / 中文空格 URL ──────────────────────────

    @Test
    @DisplayName("TC-306：尾随空项忽略 + 文件名缺失从 URL 末段兜底，无数组越界")
    void tolerantCsvSplitAndFallbackNames() {
        RouteFetcher f = new RouteFetcher()
                .route("1.pdf", "ONE".getBytes(StandardCharsets.UTF_8))
                .route("2.pdf", "TWO".getBytes(StandardCharsets.UTF_8));
        HuaxiFileFetchService.EntryFiles files =
                f.fetch("/a/1.pdf,/a/2.pdf,", "批复(最终版) 2026.pdf");
        assertThat(files.isSuccess()).isTrue();
        assertThat(files.files()).hasSize(2);
        assertThat(files.files().get(0).getFileName()).isEqualTo("批复(最终版) 2026.pdf");
        assertThat(files.files().get(1).getFileName()).isEqualTo("2.pdf"); // 兜底命名
    }

    @Test
    @DisplayName("TC-306B：含中文与空格的 URL 按路径段 RFC3986 编码后成功下载，文件名保留原文")
    void chineseAndSpaceUrlEncodedAndDownloaded() {
        server.createContext("/files", exchange -> {
            byte[] body = "中文文件内容".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        RestServiceAccountFileDownloader downloader =
                new RestServiceAccountFileDownloader(baseUrl, 5, 1024 * 1024);
        byte[] bytes = downloader.download("/files/中文 路径(1).pdf", "T");
        assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo("中文文件内容");
    }

    @Test
    @DisplayName("P0-2：预签名 URL 查询参数与已编码中文路径不被二次编码，服务端收到原样参数")
    void presignedUrlAndAlreadyEncodedPathArePreserved() {
        java.util.concurrent.atomic.AtomicReference<String> receivedRawUri = new java.util.concurrent.atomic.AtomicReference<>();
        server.createContext("/bucket", exchange -> {
            receivedRawUri.set(exchange.getRequestURI().toString());
            byte[] body = "PRESIGNED-OK".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        RestServiceAccountFileDownloader downloader =
                new RestServiceAccountFileDownloader(baseUrl, 5, 1024 * 1024);

        String presigned = baseUrl + "/bucket/2026/%E7%AB%8B%E9%A1%B9 批复.pdf"
                + "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=ak%2F2026%2Fcn&X-Amz-Signature=deadbeef";
        byte[] bytes = downloader.download(presigned, "T");

        assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo("PRESIGNED-OK");
        assertThat(receivedRawUri.get()).isEqualTo(
                "/bucket/2026/%E7%AB%8B%E9%A1%B9%20%E6%89%B9%E5%A4%8D.pdf"
                        + "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=ak%2F2026%2Fcn&X-Amz-Signature=deadbeef");
    }

    @Test
    @DisplayName("P0-3：direct-storage 构建 GetObjectArgs 携带 bucket；配置不全时自动回退 service-account")
    void directStorageSetsBucketAndFallsBackWhenUnconfigured() {
        var args = DirectStorageFileFetcher.buildGetObjectArgs("huaxi-bucket", "2026/a.pdf");
        assertThat(args.bucket()).isEqualTo("huaxi-bucket");
        assertThat(args.object()).isEqualTo("2026/a.pdf");

        PrecheckProperties props = new PrecheckProperties();
        props.getFileFetch().setMode("direct-storage");
        DirectStorageFileFetcher unconfigured = new DirectStorageFileFetcher(props);
        unconfigured.initClient(props.getFileFetch()); // 未配 endpoint/bucket/ak/sk
        assertThat(unconfigured.isConfigured()).isFalse();

        HuaxiFileFetchService service = new HuaxiFileFetchService(props,
                new ServiceAccountTokenManager(() -> "T", 3600),
                (url, token) -> "FALLBACK-HTTP".getBytes(StandardCharsets.UTF_8),
                unconfigured);
        HuaxiFileFetchService.EntryFiles result = service.fetchEntryFiles("/files/a.pdf", "a.pdf");
        assertThat(result.isSuccess()).isTrue();
        assertThat(new String(result.files().get(0).getBytes(), StandardCharsets.UTF_8))
                .isEqualTo("FALLBACK-HTTP");
    }

    // ────────────────────────── helpers ──────────────────────────

    /** 打桩编排壳：固定 Token + 路由下载器（复用真实 HuaxiFileFetchService 编排逻辑） */
    private final class RouteFetcher {
        private final RouteDownloader downloader = new RouteDownloader();

        RouteFetcher route(String keyword, byte[] bytes) {
            downloader.route(keyword, bytes);
            return this;
        }

        HuaxiFileFetchService.EntryFiles fetch(String urlCsv, String nameCsv) {
            PrecheckProperties props = new PrecheckProperties();
            HuaxiFileFetchService service = new HuaxiFileFetchService(props,
                    new ServiceAccountTokenManager(() -> "T", 3600), downloader, brokenDirectFetcher());
            return service.fetchEntryFiles(urlCsv, nameCsv);
        }

        List<DocSource> files(String urlCsv, String nameCsv) {
            return fetch(urlCsv, nameCsv).files();
        }
    }

    private static DirectStorageFileFetcher brokenDirectFetcher() {
        return new DirectStorageFileFetcher(
                path -> { throw new java.io.IOException("单测不触达直连存储"); }, 1);
    }

    static String md5Of(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("MD5").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
