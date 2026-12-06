package com.ai.common;

/**
 * 统一响应体。
 *
 * <p>所有 HTTP 接口（含错误）都返回这个结构，客户端只需处理一种形状：
 * {@code code} 为 {@code AICS-0000} 表示成功，否则按 {@code code} 分支处理。
 *
 * <p>带上 {@code traceId} 的原因：用户报障时只要提供 traceId，就能在日志与诊断里定位整条链路，
 * 不需要用户描述「大概什么时候、点了什么」。
 *
 * @param <T> 业务数据类型
 * @author ai-cs-platform
 */
public class ApiResponse<T> {

    /** 成功码。 */
    public static final String SUCCESS_CODE = "AICS-0000";

    private final String code;

    private final String message;

    private final String traceId;

    private final T data;

    private ApiResponse(String code, String message, String traceId, T data) {
        this.code = code;
        this.message = message;
        this.traceId = traceId;
        this.data = data;
    }

    /**
     * 构造成功响应。
     *
     * @param data 业务数据，可为 null
     * @param <T>  数据类型
     * @return 统一响应体
     */
    public static <T> ApiResponse<T> success(T data) {
        return new ApiResponse<>(SUCCESS_CODE, "OK", TraceContext.currentTraceId(), data);
    }

    /**
     * 构造无数据的成功响应。
     *
     * @return 统一响应体
     */
    public static ApiResponse<Void> success() {
        return new ApiResponse<>(SUCCESS_CODE, "OK", TraceContext.currentTraceId(), null);
    }

    /**
     * 构造错误响应。
     *
     * @param errorCode 错误码
     * @param message   面向用户的说明；为空时用错误码默认消息
     * @param <T>       数据类型（错误响应恒为 null）
     * @return 统一响应体
     */
    public static <T> ApiResponse<T> error(ErrorCode errorCode, String message) {
        String finalMessage = (message == null || message.trim().isEmpty())
                ? errorCode.getDefaultMessage() : message;
        return new ApiResponse<>(errorCode.getCode(), finalMessage, TraceContext.currentTraceId(), null);
    }

    public String getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    public String getTraceId() {
        return traceId;
    }

    public T getData() {
        return data;
    }
}
