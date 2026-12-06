package com.ai.common;

import org.slf4j.MDC;

/**
 * 请求级追踪上下文。
 *
 * <p>只承载「当前请求」的 traceId，属于请求级状态：必须由入口设置、请求结束清理。
 * 这是 CONSTITUTION §4 允许的进程内状态——它不跨请求、不需要全局一致，
 * 线程池复用时若不清理就会串请求，因此 {@link TraceIdFilter} 在 finally 中强制清理。
 *
 * <p>实现上直接复用 SLF4J 的 MDC，避免维护两套上下文；日志框架会把 MDC 里的 traceId
 * 输出到每一行日志（见 logback-spring.xml）。
 *
 * @author ai-cs-platform
 */
public final class TraceContext {

    /** MDC 中的 traceId 键名，日志配置与本常量必须保持一致。 */
    public static final String MDC_TRACE_ID_KEY = "traceId";

    /** 请求头：调用方可以自带 traceId 便于跨系统串联；不传则由本服务生成。 */
    public static final String HEADER_TRACE_ID = "X-Trace-Id";

    private TraceContext() {
        // 工具类，禁止实例化
    }

    /**
     * 写入当前请求的 traceId。
     *
     * @param traceId 追踪号
     */
    public static void setTraceId(String traceId) {
        MDC.put(MDC_TRACE_ID_KEY, traceId);
    }

    /**
     * 读取当前请求的 traceId。
     *
     * @return 追踪号；不在请求上下文中时返回 null（例如后台线程未透传的场景）
     */
    public static String currentTraceId() {
        return MDC.get(MDC_TRACE_ID_KEY);
    }

    /**
     * 清理当前请求的 traceId。
     *
     * <p>必须在请求结束的 finally 中调用：执行线程池与 Web 容器线程都会复用，
     * 不清理会让下一个请求读到上一个请求的 traceId，排障时指向错误的链路。
     */
    public static void clear() {
        MDC.remove(MDC_TRACE_ID_KEY);
    }
}
