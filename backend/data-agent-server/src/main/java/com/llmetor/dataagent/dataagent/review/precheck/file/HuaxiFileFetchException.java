package com.llmetor.dataagent.dataagent.review.precheck.file;

/**
 * 附件拉取受控异常（单条隔离降级依据，绝不向上抛未捕获异常拖垮 Worker）。
 *
 * <p>reasonCode 口径与 {@code agentx_review_precheck_entry.evidence_summary} 中文话术一一映射：</p>
 * <ul>
 *   <li>{@link #UNAUTHORIZED}：服务账号 Token 失效（单飞重登 1 次后仍 401 才抛出）；</li>
 *   <li>{@link #AUTH_CIRCUIT_OPEN}：连续重登失败触发熔断（GAP-14，暂停拉取并告警）；</li>
 *   <li>{@link #NOT_FOUND}：附件链接失效（404）；</li>
 *   <li>{@link #TIMEOUT}：单文件下载超时（默认 20s）；</li>
 *   <li>{@link #TOO_LARGE}：超过单文件大小硬限（默认 50MB，Content-Length 快速拒绝或流式计数截断）；</li>
 *   <li>{@link #IO_ERROR}：其余网络/存储 IO 异常。</li>
 * </ul>
 */
public class HuaxiFileFetchException extends RuntimeException {

    public static final String UNAUTHORIZED = "UNAUTHORIZED";
    public static final String AUTH_CIRCUIT_OPEN = "AUTH_CIRCUIT_OPEN";
    public static final String NOT_FOUND = "FILE_NOT_FOUND";
    public static final String TIMEOUT = "DOWNLOAD_TIMEOUT";
    public static final String TOO_LARGE = "FILE_SIZE_EXCEEDED";
    public static final String IO_ERROR = "IO_ERROR";

    private final String reasonCode;

    public HuaxiFileFetchException(String reasonCode, String message) {
        super(message);
        this.reasonCode = reasonCode;
    }

    public HuaxiFileFetchException(String reasonCode, String message, Throwable cause) {
        super(message, cause);
        this.reasonCode = reasonCode;
    }

    public String getReasonCode() {
        return reasonCode;
    }

    /** 面向审核员/申报人的中文降级说明（落 evidence_summary） */
    public String humanMessage() {
        return switch (reasonCode) {
            case UNAUTHORIZED, AUTH_CIRCUIT_OPEN -> "文件服务鉴权异常，暂时无法自动拉取附件，请稍后重跑或人工查阅原件";
            case NOT_FOUND -> "附件下载链接不存在或已失效（404），请人工核对原件";
            case TIMEOUT -> "附件下载超时（超过 20 秒），请人工核对原件";
            case TOO_LARGE -> "文件体积超过单文件 50MB 自动预审上限，请人工查阅原件";
            default -> "附件拉取失败，请人工查阅原件";
        };
    }
}
