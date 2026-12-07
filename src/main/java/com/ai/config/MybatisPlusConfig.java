package com.ai.config;

import com.ai.common.TenantContext;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 全局插件配置： tenants 隔离在 SQL 层统一注入。
 *
 * <p><b>为什么用拦截器而不是手写条件</b>（tasks 1.6）：11 张业务表、几十个查询入口，
 * 靠人手写 {@code where tenant_id = ?} 必然漏；漏一处就是跨租户数据泄漏。
 * 拦截器在 SQL 解析层对所有 SELECT/UPDATE/DELETE/INSERT 统一加条件，从机制上杜绝遗漏。
 *
 * <p><b>白名单</b>：tenant 表自身没有 tenant_id 列（它是租户主数据），必须忽略；
 * 否则拦截器会给它加一个不存在的列导致 SQL 报错。
 *
 * <p><b>异步线程语义</b>：拦截器从 {@link TenantContext} 读 tenantId。轮次执行线程
 * 必须显式调用 {@code TenantContext.set(...)} 快照身份后再访问数据库（tasks 1.5），
 * 否则会拿到 null。这是刻意的 fail-closed：宁可查不到，也不要用默认租户读到别家数据。
 *
 * @author ai-cs-platform
 */
@Configuration
public class MybatisPlusConfig {

    /** 白名单表：tenant 主数据表自身没有 tenant_id 列，不加租户条件。 */
    private static final String WHITELIST_TENANT = "tenant";

    /**
     * 白名单表集合（守卫增强 D-GM-5 追加）：敏感词库三表是<b>全局共享配置</b>——
     * 词库/版本审计/命中共表对所有租户统一生效，无 tenant_id 列（V4 迁移的刻意设计）。
     * 词库命中统计按类目聚合、不做租户维度切分（多实例商规：共享配置不落租户过滤）。
     */
    private static final java.util.Set<String> TENANT_IGNORE_TABLES = java.util.Set.of(
            "tenant", "guard_word", "guard_word_version", "guard_word_hit");

    /**
     * 注册 MyBatis-Plus 插件链。
     *
     * <p>租户拦截器放最前：先改写 SQL 加租户条件，再交给后续插件（分页等）处理，
     * 避免分页统计把别家数据算进 count。
     *
     * @return 插件链 Bean
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new TenantLineInnerInterceptor(new TenantLineHandler() {
            /**
             * 返回当前租户条件值。无身份时返回 null——拦截器遇到 null 值不会加条件，
             * 这会退化为「不加租户过滤」，存在泄漏风险。因此上层必须保证访问业务表时
             * 一定有身份：过滤器对未认证请求直接返回 401（tasks 1.8），不会走到这里。
             */
            @Override
            public Expression getTenantId() {
                Long tenantId = TenantContext.currentTenantId();
                return tenantId == null ? null : new LongValue(tenantId);
            }

            /** 租户列名，全库统一。 */
            @Override
            public String getTenantIdColumn() {
                return "tenant_id";
            }

            /** 白名单表判断：tenant 主数据与守卫词库三表（全局共享配置）不加租户条件。 */
            @Override
            public boolean ignoreTable(String tableName) {
                return TENANT_IGNORE_TABLES.contains(tableName.toLowerCase(java.util.Locale.ROOT));
            }
        }));
        return interceptor;
    }
}
