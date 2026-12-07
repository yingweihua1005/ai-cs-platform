package com.ai.common;

import java.util.Objects;

/**
 * 请求级身份上下文：承载当前请求的 tenantId 与 userId。
 *
 * <p><b>设计定位</b>（CONSTITUTION §4 多实例前提）：这是<b>请求级</b>状态，用 ThreadLocal 实现，
 * 因为它的生命周期就是一个请求——入口设置、业务读取、请求结束清理。它不跨请求、不跨节点，
 * 因此不需要放 Redis；但正因如此，<b>必须在 finally 中清理</b>，否则 Web 容器线程池复用时
 * 下一个请求会读到上一个请求的身份，造成越权。
 *
 * <p><b>跨线程语义</b>：轮次执行是异步的（提交后立即返回 turnId，线程池里跑模型与工具）。
 * ThreadLocal 不会自动传播到执行线程，因此提交轮次时必须在入口处把身份<b>显式快照</b>成
 * 值对象（{@link Identity}）传给执行线程，绝不能让执行线程依赖 ThreadLocal（tasks 1.5）。
 *
 * <p><b>业务约束</b>：业务代码只从本类读身份，不得直接读请求头/请求体里的身份字段——
 * 否则客户端伪造 userId 就能越权（ArchUnit 门禁会校验这一点）。
 *
 * @author ai-cs-platform
 */
public final class TenantContext {

    /** 请求级身份快照：不可变值对象，可安全跨线程传递。 */
    public static final class Identity {

        private final Long tenantId;

        private final String userId;

        /** 由入口身份快照构造，创建后不可变，可安全跨线程传给轮次执行线程。 */
        public Identity(Long tenantId, String userId) {
            this.tenantId = tenantId;
            this.userId = userId;
        }

        /** 租户 ID：业务代码只经此读取身份，不直接读请求头（ArchUnit 门禁约束）。 */
        public Long getTenantId() {
            return tenantId;
        }

        /** 用户 ID；复合键 "tenantId:userId" 中的用户段，拆分逻辑见 ToolIdentity。 */
        public String getUserId() {
            return userId;
        }

        /** 按 tenantId + userId 判等，用于身份快照比较与回归测试断言。 */
        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Identity)) {
                return false;
            }
            Identity other = (Identity) o;
            return Objects.equals(tenantId, other.tenantId) && Objects.equals(userId, other.userId);
        }

        /** 与 equals 使用同一组字段，保证 Identity 可安全放入 HashSet / HashMap。 */
        @Override
        public int hashCode() {
            return Objects.hash(tenantId, userId);
        }
    }

    /**
     * 请求级身份持有者：用 ThreadLocal 而非 InheritableThreadLocal。
     *
     * <p>不用 InheritableThreadLocal 的原因：线程池里的线程是复用的，它的创建时刻与当前请求无关，
     * 继承语义在线程池场景下既不可靠又容易泄漏。跨线程一律显式传 {@link Identity}。
     */
    private static final ThreadLocal<Identity> HOLDER = new ThreadLocal<>();

    private TenantContext() {
        // 工具类，禁止实例化
    }

    /**
     * 设置当前请求身份。入口过滤器在鉴权成功后调用。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     */
    public static void set(Long tenantId, String userId) {
        HOLDER.set(new Identity(tenantId, userId));
    }

    /**
     * 读取当前请求身份快照，供业务代码使用。
     *
     * @return 身份快照；未设置时返回 null（调用方必须判空，不得用默认值兜底）
     */
    public static Identity current() {
        return HOLDER.get();
    }

    /**
     * 读取当前租户 ID（MyBatis-Plus 租户拦截器也走这里）。
     *
     * @return 租户 ID；无身份时返回 null，由拦截器决定是否跳过条件（白名单表）
     */
    public static Long currentTenantId() {
        Identity identity = HOLDER.get();
        return identity == null ? null : identity.getTenantId();
    }

    /**
     * 清理当前请求身份。必须在请求结束的 finally 中调用。
     *
     * <p>线程池场景若不清理，会把身份泄漏给下一个请求（越权）。这条是安全红线。
     */
    public static void clear() {
        HOLDER.remove();
    }
}
