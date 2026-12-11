package com.llmetor.dataagent.dataagent.review.precheck.file;

import com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * direct-storage 模式：只读直连对象存储（MinIO/OSS S3 协议）拉取附件（阶段 2 D1）。
 *
 * <p>生产环境拿到只读 AccessKey 后改一行配置 {@code file-fetch.mode = direct-storage} 即可绕开
 * 主平台 HTTP 接口内网直拉（对华西主平台零请求压力）；AccessKey 必须最小权限仅 {@code s3:GetObject}。</p>
 *
 * <p>超限防护与 HTTP 模式一致：流式计数读到 50MB+1 字节立即中断；对象不存在映射 NOT_FOUND。</p>
 */
@Slf4j
public class DirectStorageFileFetcher {

    /**
     * 对象读取 SPI（测试打桩缝：真实实现走 MinIO SDK）。
     */
    @FunctionalInterface
    public interface StorageObjectReader {
        InputStream read(String objectPath) throws IOException;
    }

    private final StorageObjectReader reader;
    private final long maxFileBytes;
    private final boolean customReader;
    private volatile MinioClient minioClient;
    private volatile String bucket;

    /** 生产构造：按全局硬限配置惰性构建只读 MinioClient */
    public DirectStorageFileFetcher(PrecheckProperties properties) {
        this.maxFileBytes = properties.getMaxFileSizeMb() > 0
                ? properties.getMaxFileSizeMb() * 1024L * 1024L : 50L * 1024 * 1024;
        this.customReader = false;
        this.reader = path -> openMinioObject(path);
    }

    /** 测试缝构造：直接注入对象读取器 */
    public DirectStorageFileFetcher(StorageObjectReader reader, long maxFileBytes) {
        this.reader = reader;
        this.maxFileBytes = maxFileBytes;
        this.customReader = true;
    }

    public boolean isConfigured() {
        return customReader || (minioClient != null && !isBlank(bucket));
    }

    /** 惰性构建只读客户端（配置齐全才会成功；未配置时直连不可用，上层降级 service-account） */
    public synchronized void initClient(PrecheckProperties.FileFetch cfg) {
        if (cfg == null) {
            return;
        }
        if (isBlank(cfg.getStorageEndpoint()) || isBlank(cfg.getStorageBucket())
                || isBlank(cfg.getStorageAccessKey()) || isBlank(cfg.getStorageSecretKey())) {
            log.warn("[precheck-fetch] direct-storage 配置不完整，直连模式不可用（将降级 service-account）");
            return;
        }
        this.bucket = cfg.getStorageBucket().trim();
        this.minioClient = MinioClient.builder()
                .endpoint(cfg.getStorageEndpoint())
                .credentials(cfg.getStorageAccessKey(), cfg.getStorageSecretKey())
                .build();
        log.info("[precheck-fetch] direct-storage 只读客户端已就绪 bucket={}", this.bucket);
    }

    /**
     * 华西平台文件路由归一化：/admin-api/infra/file/{configId}/get/{真实对象key} → {真实对象key}。
     * 平台 file_url 存的是业务下载路由（configId 经 infra_file_config 做存储解析），
     * direct-storage 直连时取 get/ 之后的对象 key 即可（与 infra_file.path 一致，已实测验证）。
     */
    static String normalizeObjectPath(String objectPath) {
        String path = objectPath == null ? "" : objectPath.trim();
        int route = path.indexOf("/admin-api/infra/file/");
        if (route >= 0) {
            int get = path.indexOf("/get/", route);
            if (get >= 0) {
                return path.substring(get + "/get/".length());
            }
        }
        return path;
    }

    public byte[] downloadObject(String objectPath) {
        String path = normalizeObjectPath(objectPath);
        if (path.startsWith("/")) {
            path = path.substring(1);
        }
        try (InputStream in = reader.read(path)) {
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
        } catch (HuaxiFileFetchException e) {
            throw e;
        } catch (IOException e) {
            // MinIO SDK 的对象不存在/权限错误包装在 ErrorResponseException（可能被 openMinioObject 再包一层 IOException）
            io.minio.errors.ErrorResponseException er = findInCauseChain(e, io.minio.errors.ErrorResponseException.class);
            if (er != null) {
                String code = er.errorResponse() != null ? er.errorResponse().code() : "";
                if ("NoSuchKey".equalsIgnoreCase(code) || "NoSuchBucket".equalsIgnoreCase(code)) {
                    throw new HuaxiFileFetchException(HuaxiFileFetchException.NOT_FOUND, "对象不存在: " + path, e);
                }
                throw new HuaxiFileFetchException(HuaxiFileFetchException.IO_ERROR,
                        "对象存储读取失败: " + path + " - " + code, e);
            }
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            if (msg.contains("timeout") || msg.contains("timed out")) {
                throw new HuaxiFileFetchException(HuaxiFileFetchException.TIMEOUT, "对象存储读取超时: " + path, e);
            }
            throw new HuaxiFileFetchException(HuaxiFileFetchException.IO_ERROR,
                    "对象存储读取失败: " + path + " - " + e.getMessage(), e);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            if (msg.contains("timeout") || msg.contains("timed out")) {
                throw new HuaxiFileFetchException(HuaxiFileFetchException.TIMEOUT,
                        "对象存储读取超时: " + path, e);
            }
            throw new HuaxiFileFetchException(HuaxiFileFetchException.IO_ERROR,
                    "对象存储读取失败: " + path + " - " + e.getMessage(), e);
        }
    }

    /** 在异常因果链中查找指定类型的根因 */
    private static <T extends Throwable> T findInCauseChain(Throwable root, Class<T> type) {
        Throwable cur = root;
        while (cur != null) {
            if (type.isInstance(cur)) {
                return type.cast(cur);
            }
            cur = cur.getCause() == cur ? null : cur.getCause();
        }
        return null;
    }

    private InputStream openMinioObject(String path) throws IOException {
        MinioClient client = this.minioClient;
        String targetBucket = this.bucket;
        if (client == null || isBlank(targetBucket)) {
            throw new IOException("direct-storage 客户端未初始化（配置不完整）");
        }
        try {
            return client.getObject(buildGetObjectArgs(targetBucket, path));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("MinIO getObject 失败: " + e.getMessage(), e);
        }
    }

    static GetObjectArgs buildGetObjectArgs(String targetBucket, String objectPath) {
        return GetObjectArgs.builder().bucket(targetBucket).object(objectPath).build();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
