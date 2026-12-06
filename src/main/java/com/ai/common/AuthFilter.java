package com.ai.common;

import com.ai.service.AuthService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 统一认证过滤器：所有受保护端点在此校验凭证并注入请求级身份上下文。
 *
 * <p><b>身份唯一来源</b>（tasks 1.5）：业务代码只从 {@link TenantContext} 读身份，
 * 请求体/请求头里自带的 userId / tenantId 一律忽略——否则客户端可伪造身份越权。
 * 本过滤器是「凭证 -> 身份」的唯一转换点。
 *
 * <p><b>顺序</b>：排在 traceId 过滤器之后（保证 401 响应也带 traceId），
 * 但在所有业务之前。公开路径（登录、健康检查、静态资源）放行。
 *
 * <p><b>清理</b>：finally 中调用 {@code TenantContext.clear()}，防止线程池复用串身份。
 *
 * @author ai-cs-platform
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class AuthFilter extends OncePerRequestFilter {

    /** 凭证请求头。 */
    public static final String AUTH_HEADER = "Authorization";

    /** Bearer 前缀。 */
    private static final String BEARER_PREFIX = "Bearer ";

    /** 无需认证即可访问的路径：登录、健康检查、控制台页面与静态资源。 */
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/auth/login",
            "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness",
            "/", "/index.html", "/login", "/login-page.html", "/changelog.html",
            "/favicon.ico", "/webjars/**"
    );

    private final AuthService authService;

    private final ObjectMapper objectMapper;

    /**
     * 校验凭证、注入身份、执行后续链，并在结束时清理上下文。
     *
     * @param request     请求
     * @param response    响应
     * @param filterChain 过滤器链
     * @throws ServletException Servlet 异常
     * @throws IOException      IO 异常
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (isPublicPath(request.getRequestURI())) {
            filterChain.doFilter(request, response);
            return;
        }

        String token = extractToken(request);
        AuthService.Identity identity = authService.resolve(token);
        if (identity == null) {
            // 无凭证 / 过期 / 伪造统一返回 401，不区分原因（不泄露信息）
            writeUnauthorized(response);
            return;
        }

        // 注入请求级身份；业务代码从这里读，不读请求头
        TenantContext.set(identity.tenantId(), identity.userId());
        try {
            filterChain.doFilter(request, response);
        } finally {
            // 安全红线：线程池复用必须清理，否则身份泄漏给下一个请求
            TenantContext.clear();
        }
    }

    /** 从 Authorization 头提取 Bearer 凭证；格式不符返回 null。 */
    private String extractToken(HttpServletRequest request) {
        String header = request.getHeader(AUTH_HEADER);
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return null;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }

    /** 判断是否为公开路径。精确匹配 + 静态资源前缀。 */
    private boolean isPublicPath(String uri) {
        if (PUBLIC_PATHS.contains(uri)) {
            return true;
        }
        return uri.startsWith("/css/") || uri.startsWith("/js/") || uri.startsWith("/webjars/");
    }

    /** 写出统一 401 响应（带 traceId，由 TraceIdFilter 已在 MDC 中设置）。 */
    private void writeUnauthorized(HttpServletResponse response) throws IOException {
        ApiResponse<Void> body = ApiResponse.error(ErrorCode.UNAUTHORIZED, null);
        response.setStatus(ErrorCode.UNAUTHORIZED.getHttpStatus());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }
}
