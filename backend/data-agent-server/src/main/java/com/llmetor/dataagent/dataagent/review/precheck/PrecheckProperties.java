package com.llmetor.dataagent.dataagent.review.precheck;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * 异步预审引擎统一配置（绑定 data-agent.review.precheck.*）。
 *
 * <p>已拍板基线见《00-预审引擎总览与公用文档核验包规范.md》：
 * D1 零侵入只读轮询 / D2 VLM OCR+验章二合一 / D3 涉密云端短路 / D4 15秒轮询+水位线 / D5 category_code 精确比对。
 * 阶段 1 仅消费 enabled / poll / worker / lease / retry 相关项，其余为阶段 2/3 预留。</p>
 */
@Slf4j
@Data
@Component
@ConfigurationProperties(prefix = "data-agent.review.precheck")
public class PrecheckProperties {

    /** 异步预审引擎总开关 */
    private boolean enabled = true;

    /** D4：增量轮询间隔（毫秒） */
    private long pollIntervalMs = 15_000;

    /** D4：首次上线水位线（只自动消费该时刻之后的新提交/重提），格式 yyyy-MM-dd HH:mm:ss */
    private String pollStartTime = "2026-01-01 00:00:00";

    /** 后台消费线程池并发数 */
    private int workerThreads = 3;

    /** 单 Job 租约时长（秒），超时自动回收防宕机僵死 */
    private int leaseSeconds = 300;

    /** Worker 每处理完 1 条条目后续租时长（秒） */
    private int leaseRenewSeconds = 120;

    /** 系统级异常最大退避重试次数 */
    private int maxRetries = 3;

    /** 每次重试的退避基数（秒），实际退避 = backoffBaseSeconds * 2^retryCount */
    private long retryBackoffBaseSeconds = 60;

    /** 全局 VLM 并发信号量（与在线对话物理隔离）——阶段 3 使用 */
    private int vlmMaxConcurrency = 3;

    /** 全局 LLM 并发信号量——阶段 2 使用 */
    private int llmMaxConcurrency = 6;

    /** 预审推理专用高速模型（支持关思考参数）——阶段 2 使用 */
    private String judgeModelCode = "glm-5.3-flash";

    /** D3：涉密文件禁止外发云端模型（内网私有化时置 true） */
    private boolean allowConfidentialCloud = false;

    /** 单文件大小硬限（MB） */
    private int maxFileSizeMb = 50;

    /** 单 PDF 页数硬限 */
    private int maxPdfPages = 200;

    /** D2：扫描件二合一 VLM 抽页上限 */
    private int scanMaxVlmPages = 8;

    /** 电子件纯验章 VLM 抽页上限 */
    private int sealMaxVlmPages = 4;

    /** D1：附件双模式拉取（阶段 2 使用，先占位配置） */
    private FileFetch fileFetch = new FileFetch();

    /** 超期判定阈值（天）：台账在 running 状态停留超过该天数即归入 P2_OVERDUE 桶 */
    private int overdueDays = 7;

    /** 附件拉取双模式配置 */
    @Data
    public static class FileFetch {
        /** service-account（专用/管理员账号）| direct-storage（只读对象存储） */
        private String mode = "service-account";
        /** 华西主平台文件服务基地址（相对路径自动拼接；留空表示 file_url 本身即完整可下载地址） */
        private String serviceBaseUrl = "";
        /** 服务账号（专用只读账号；联调可临时配管理员账号） */
        private String serviceUsername = "";
        private String servicePassword = "";
        /** 服务账号签发 Token 有效天数（与 data-agent.auth.token-valid-days 口径一致） */
        private int tokenValidDays = 30;
        /** 单文件下载超时（秒） */
        private int downloadTimeoutSeconds = 20;
        private String storageEndpoint = "";
        private String storageBucket = "";
        private String storageAccessKey = "";
        private String storageSecretKey = "";
    }

    private static final DateTimeFormatter WATERMARK_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 解析水位线；配置非法时回退为当前时刻（等价于“从现在开始消费”，保持 D4 不刷历史存量的意图），
     * 仅告警一次不阻断启动。
     */
    public LocalDateTime resolvePollStartTime() {
        try {
            return LocalDateTime.parse(pollStartTime.trim(), WATERMARK_FORMATTER);
        } catch (DateTimeParseException | NullPointerException e) {
            log.warn("[precheck] poll-start-time 配置非法：{}，回退为当前时刻 {}", pollStartTime, LocalDateTime.now());
            return LocalDateTime.now();
        }
    }
}
