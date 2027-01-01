package com.ai.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.util.DigestUtils;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 网页控制台路由配置（tasks 10.1）。
 *
 * <p><b>为什么需要这个类</b>：Spring Boot 静态资源映射按文件名精确匹配，
 * 访问 {@code /login-page.html} 可直接命中静态文件，但判据要求 {@code /login}
 * 也可访问。此处注册一条视图控制器把 {@code /login} 转发到登录页静态资源，
 * 不引入模板引擎，也不新增 Controller 端点——避免多一个需要鉴权/测试的表面。
 *
 * <p><b>与鉴权的关系</b>：{@code /login} 已在 {@code AuthFilter.PUBLIC_PATHS} 白名单，
 * 本配置处理路由转发和静态缓存，不改变任何鉴权语义；对话页 {@code /} 与更新记录页
 * {@code /changelog.html} 同样是公开静态资源，登录态由前端凭证决定。
 *
 * @author ai-cs-platform
 */
@Configuration
public class WebConsoleConfig implements WebMvcConfigurer {
    /** 空路径只接管顶层 HTML，脚本和样式各自限定目录。 */
    private static final java.util.List<String> RESOURCE_DIRS = java.util.List.of("", "js/", "css/");

    /**
     * 对同名发布的静态文件按实际内容重验证。可复现 JAR 中的时间固定，不能用于判断新旧。
     * 只配置控制台资源，避免缓冲 SSE、改变 API 的 no-store 或覆盖 WebJar 版本路径。
     * @param registry Spring MVC 的资源映射
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        for (String dir : RESOURCE_DIRS) {
            // 使用与 URL 对应的资源根，保留原文件名以便旧页面直接刷新。
            String pattern = dir.isEmpty() ? "/*.html" : "/" + dir + "**";
            registry.addResourceHandler(pattern)
                    .addResourceLocations("classpath:/static/" + dir)
                    .setUseLastModified(false)
                    .setCacheControl(CacheControl.noCache().mustRevalidate())
                    .setEtagGenerator(WebConsoleConfig::contentTag);
        }
    }

    /**
     * 与 Spring 浅层 ETag 相同，仅作缓存验证，不参与签名和鉴权。
     * @param resource 当前制品中的静态文件
     * @return 内容对应的 HTTP 标签
     * @throws UncheckedIOException 文件不可读时拒绝返回错误的缓存命中
     */
    private static String contentTag(Resource resource) {
        try (var input = resource.getInputStream()) {
            return DigestUtils.md5DigestAsHex(input);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /**
     * 注册「无业务逻辑的纯转发」视图控制器。
     *
     * <p>{@code setViewName("forward:...")} 用服务器内部转发而非 302 重定向：
     * 地址栏保持 {@code /login}，避免登录页 URL 与判据不一致，也不产生额外往返。
     *
     * @param registry 视图控制器注册表（由 Spring MVC 提供）
     */
    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        // /login 是判据要求的入口；目标必须是 static/ 下真实存在的 login-page.html。
        registry.addViewController("/login").setViewName("forward:/login-page.html");
    }
}
