package com.ai.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 请求级 traceId 过滤器：入口生成/透传 traceId，请求结束清理。
 *
 * <p>为什么放在最外层（{@link Ordered#HIGHEST_PRECEDENCE}）：traceId 要覆盖鉴权、限流、
 * 业务、异常处理全部环节的日志，所以必须比任何业务过滤器更早执行。
 *
 * <p>多实例语义：traceId 是请求级的，不要求全局唯一（用 UUID 足够），因此可以放进程内 MDC；
 * 但它**必须清理**——线程复用会让下一个请求继承上一个请求的 traceId，排障直接指错链路。
 *
 * @author ai-cs-platform
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    /** 外部传入 trace-id 的最大可信长度：超长视为异常值丢弃（防日志注入与爆行）。 */
    private static final int MAX_TRACE_ID_LEN = 64;

    /**
     * 为当前请求绑定 traceId，并在请求结束后清理。
     *
     * @param request     当前请求
     * @param response    当前响应
     * @param filterChain 过滤器链
     * @throws ServletException Servlet 处理异常
     * @throws IOException      IO 异常
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // 调用方自带 traceId 时优先透传，便于跨系统串联；为空则生成新的。
        // 只接受「看起来像追踪号」的值，避免把任意超长字符串写进日志。
        String incoming = request.getHeader(TraceContext.HEADER_TRACE_ID);
        String traceId = isAcceptable(incoming) ? incoming : UUID.randomUUID().toString().replace("-", "");

        TraceContext.setTraceId(traceId);
        // 回写响应头：调用方无需解析日志即可拿到 traceId，报障时直接提供
        response.setHeader(TraceContext.HEADER_TRACE_ID, traceId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            // 关键：无论正常结束还是抛异常都要清理，防止线程复用串 traceId
            TraceContext.clear();
        }
    }

    /**
     * 判断外部传入的 traceId 是否可用。
     *
     * <p>限制长度与字符集的原因：traceId 会进每一行日志，放任外部输入等于给了日志注入面，
     * 也可能把超长字符串写爆日志。
     *
     * @param value 外部传入值
     * @return true 表示可安全使用
     */
    private boolean isAcceptable(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_TRACE_ID_LEN) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
