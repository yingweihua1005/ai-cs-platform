package com.ai.common;

import lombok.Getter;

/**
 * 业务异常：携带稳定错误码，由 {@link GlobalExceptionHandler} 统一转换为响应。
 *
 * <p>约定：业务代码只抛本异常表达「预期内的失败」（限流、跨租户、资源不存在等）；
 * 非预期异常（NullPointer、SQL 异常等）不包装成业务异常，直接交给全局处理器记日志并返回
 * {@link ErrorCode#INTERNAL_ERROR}——这样能区分「业务规则拒绝」和「系统出问题了」。
 *
 * <p>不要在异常消息里放密钥或未脱敏 PII：异常消息会进日志。
 *
 * <p>为什么只加 {@code @Getter}：异常类继承自 {@link RuntimeException}，字段为 final，
 * 不需要 setter；{@code @Data} 会生成 {@code equals/hashCode}，对异常对象做值比较没有意义，
 * 还可能与异常语义冲突。
 *
 * @author ai-cs-platform
 */
@Getter
public class BizException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorCode errorCode;

    /**
     * 使用错误码的默认消息。
     *
     * @param errorCode 错误码
     */
    public BizException(ErrorCode errorCode) {
        super(errorCode.getDefaultMessage());
        this.errorCode = errorCode;
    }

    /**
     * 使用自定义消息（消息仍需对用户可读，且不得包含敏感信息）。
     *
     * @param errorCode 错误码
     * @param message   面向用户的错误说明
     */
    public BizException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    /**
     * 保留原始异常栈，便于排障；原始异常只记日志，不返回给调用方。
     *
     * @param errorCode 错误码
     * @param message   面向用户的错误说明
     * @param cause     原始异常
     */
    public BizException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }
}
