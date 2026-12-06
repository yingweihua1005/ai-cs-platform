package com.ai.common;

import lombok.Getter;

/**
 * 平台统一错误码。
 *
 * <p>设计约束（tasks 0.10）：对外错误响应必须稳定——同一个错误场景永远返回同一个码，
 * 客户端才能做重试/降级判断；不能把内部异常类名或堆栈暴露给调用方。
 *
 * <p>命名规则：{@code AICS-<四位>}，前两位表示分类，便于监控按前缀聚合。
 *
 * <p>为什么只加 {@code @Getter} 而不是 {@code @Data}：枚举的字段与构造器已经完整，
 * 且枚举常量自带 {@code equals/hashCode/toString} 语义（按名字），不需要也不应该被覆盖；
 * {@code @Data} 在枚举上会额外生成无意义的 setter 尝试与 equals/hashCode，与枚举语义冲突。
 * 只需 {@code @Getter} 消除三个手写访问器。
 *
 * @author ai-cs-platform
 */
@Getter
public enum ErrorCode {

    /** 参数校验失败（400）。 */
    INVALID_ARGUMENT("AICS-1001", 400, "请求参数不合法"),

    /** 未认证（401）：无凭证、凭证过期或伪造。 */
    UNAUTHORIZED("AICS-1002", 401, "未认证或凭证已失效"),

    /** 无权限（403）：典型场景是跨租户访问。 */
    FORBIDDEN("AICS-1003", 403, "无权访问该资源"),

    /** 资源不存在（404）。跨租户访问也返回 404，避免泄漏「资源存在」这一事实。 */
    NOT_FOUND("AICS-1004", 404, "资源不存在"),

    /** 限流（429）：单用户提交频率或租户并发配额超限。 */
    RATE_LIMITED("AICS-2001", 429, "请求过于频繁，请稍后再试"),

    /** 会话忙碌（409）：同会话已有轮次在执行（租约被占用）。 */
    SESSION_BUSY("AICS-2002", 409, "当前会话正在处理中，请稍后再试"),

    /** 容量耗尽（503）：执行池/队列已满，明确拒绝而非堆积。 */
    CAPACITY_EXHAUSTED("AICS-2003", 503, "系统繁忙，请稍后再试"),

    /** 依赖不可用（503）：共享存储故障时 fail-closed 拒绝服务。 */
    DEPENDENCY_UNAVAILABLE("AICS-2004", 503, "服务暂时不可用"),

    /** 模型不可用（503）：全部供应商耗尽，已推兜底话术。 */
    MODEL_UNAVAILABLE("AICS-3001", 503, "智能服务暂时不可用"),

    /** 内部错误（500）：兜底，不暴露内部细节。 */
    INTERNAL_ERROR("AICS-9001", 500, "系统内部错误");

    private final String code;

    private final int httpStatus;

    private final String defaultMessage;

    ErrorCode(String code, int httpStatus, String defaultMessage) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }
}
