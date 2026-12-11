package com.llmetor.miniagentx.trace;

/**
 * 工具单步 Span 的线程上下文（链路追踪块 1）：工具执行线程内绑定
 * {@code (conversationId, sessionId, round, toolCallId, agentCode)}，
 * 供内核自身记录工具耗时，也供上层工具实现（如外部 HTTP 客户端）把请求归属到具体 toolCallId。
 *
 * <p>典型用法（在工具执行线程内，close 必须放在 finally）：
 * <pre>{@code
 * try (TraceSpanContext.Scope ignored =
 *          TraceSpanContext.open(convId, sessionId, round, toolCallId, agentCode)) {
 *     return callback.call(args, toolContext);
 * }
 * }</pre>
 *
 * <p>嵌套语义：子智能体在自己的线程上跑主循环，其工具会为自己的 toolCallId 重新 open，
 * close 时恢复外层快照（栈式），不会破坏外层归属。
 * {@link Scope#close()} 幂等且绝不抛异常。
 */
public final class TraceSpanContext {

    /** 当前工具单步上下文快照（不可变） */
    public record Info(String conversationId, String sessionId, int round,
                       String toolCallId, String agentCode) {
    }

    private static final ThreadLocal<Info> HOLDER = new ThreadLocal<>();

    private TraceSpanContext() {
    }

    /**
     * 绑定当前线程的工具单步上下文。
     *
     * @return 作用域对象：close() 时恢复外层快照（无外层则清理 ThreadLocal），绝不抛异常
     */
    public static Scope open(String conversationId, String sessionId, int round,
                             String toolCallId, String agentCode) {
        Info previous = HOLDER.get();
        HOLDER.set(new Info(conversationId, sessionId, round, toolCallId, agentCode));
        return new Scope(previous);
    }

    /** 当前线程正在执行的工具上下文；不在工具执行线程内返回 null */
    public static Info current() {
        return HOLDER.get();
    }

    /** 当前线程正在执行的 toolCallId（无上下文返回 null），供外部 HTTP 拦截归属使用 */
    public static String currentToolCallId() {
        Info info = HOLDER.get();
        return info == null ? null : info.toolCallId();
    }

    /** open 返回的作用域：close 恢复外层快照或清理，幂等且绝不抛异常 */
    public static final class Scope implements AutoCloseable {

        private final Info previous;
        private boolean closed;

        private Scope(Info previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (previous == null) {
                    HOLDER.remove();
                } else {
                    HOLDER.set(previous);
                }
            } catch (Exception ignored) {
                // AutoCloseable 契约要求 close 不抛异常：ThreadLocal 操作理论不会失败，兜底静默
            }
        }
    }
}
