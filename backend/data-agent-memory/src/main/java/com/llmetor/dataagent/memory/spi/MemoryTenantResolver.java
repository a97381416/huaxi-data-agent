package com.llmetor.dataagent.memory.spi;

/**
 * 租户 ID 解析端口（TraceCollector 等异步/子线程挂点可能未携带 tenantId，交由业务端兜底解析）。
 */
@FunctionalInterface
public interface MemoryTenantResolver {

    String resolveTenantId(String userId);
}
