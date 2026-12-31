package com.ai.common;

import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局异常处理器：把各类异常统一收敛成 {@link ApiResponse}。
 *
 * <p>设计要点（tasks 0.10）：
 * <ul>
 *   <li>业务异常（{@link BizException}）按错误码返回，<b>记 warn 不记 error</b>——它是预期内的规则拒绝，
 *       大量出现也不代表系统坏了；</li>
 *   <li>未预期异常统一返回 {@link ErrorCode#INTERNAL_ERROR}，<b>记 error 并带完整堆栈</b>，
 *       但响应体只给 traceId，不给堆栈与内部类名——既可排障又不泄漏实现细节；</li>
 *   <li>参数校验类异常返回 400，并把具体字段问题告诉调用方，否则前端无法定位。</li>
 * </ul>
 *
 * <p>日志框架：SLF4J + Logback（Spring Boot 默认，见 CONSTITUTION §7.3），用 {@code @Slf4j} 声明。
 *
 * @author ai-cs-platform
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final int MAX_CAUSE_DEPTH = 16;

    /**
     * 共享存储不可用时明确拒绝，异常可能包含 SQL 参数，日志只记类型。
     * @param failure 连接或事务资源异常
     * @return 可重试的服务不可用响应
     */
    @ExceptionHandler({org.springframework.dao.DataAccessResourceFailureException.class,
            org.springframework.transaction.CannotCreateTransactionException.class,
            org.springframework.dao.QueryTimeoutException.class})
    public ResponseEntity<ApiResponse<Void>> unavailable(Exception failure) {
        log.warn("共享存储暂不可用 type={}", failure.getClass().getSimpleName());
        return ResponseEntity.status(ErrorCode.DEPENDENCY_UNAVAILABLE.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.DEPENDENCY_UNAVAILABLE, null));
    }

    /**
     * 处理业务异常。
     *
     * @param ex 业务异常
     * @return 统一错误响应，HTTP 状态取错误码定义
     */
    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiResponse<Void>> handleBizException(BizException ex) {
        ErrorCode code = ex.getErrorCode();
        // 业务规则拒绝属于预期行为：用 warn 且不打堆栈，避免污染错误日志与告警
        log.warn("业务规则拒绝 code={}", code.getCode());
        return ResponseEntity.status(code.getHttpStatus()).body(ApiResponse.error(code, ex.getMessage()));
    }

    /**
     * 处理请求体校验失败（{@code @Valid} 触发）。
     *
     * @param ex 校验异常
     * @return 400 响应，消息中指明首个出错字段
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(MethodArgumentNotValidException ex) {
        FieldError fieldError = ex.getBindingResult().getFieldError();
        String message = fieldError == null
                ? ErrorCode.INVALID_ARGUMENT.getDefaultMessage()
                : "参数 " + fieldError.getField() + " 不合法：" + fieldError.getDefaultMessage();
        log.warn("请求参数校验失败：{}", message);
        return ResponseEntity.status(ErrorCode.INVALID_ARGUMENT.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INVALID_ARGUMENT, message));
    }

    /**
     * 处理约束校验失败（方法参数上的约束注解）。
     *
     * @param ex 约束异常
     * @return 400 响应
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(ConstraintViolationException ex) {
        log.warn("约束校验失败 count={}", ex.getConstraintViolations().size());
        return ResponseEntity.status(ErrorCode.INVALID_ARGUMENT.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INVALID_ARGUMENT, null));
    }

    /**
     * 处理请求体无法解析（JSON 格式错误、类型不匹配）。
     *
     * @param ex 解析异常
     * @return 400 响应
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotReadable(HttpMessageNotReadableException ex) {
        // 不回传原始异常消息：它可能包含请求体片段（可能有 PII）
        log.warn("请求体解析失败：{}", ex.getMostSpecificCause().getClass().getSimpleName());
        return ResponseEntity.status(ErrorCode.INVALID_ARGUMENT.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INVALID_ARGUMENT, "请求体格式不正确"));
    }

    /** 路径编号或分页参数格式错误不回显转换异常，防止查询文本写入日志或返回体。 */
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> invalidParameter(
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException failure) {
        log.warn("请求参数格式错误 parameter={}", failure.getName());
        return ResponseEntity.status(ErrorCode.INVALID_ARGUMENT.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INVALID_ARGUMENT, null));
    }

    /**
     * 处理缺少必需请求头。
     *
     * @param ex 缺头异常
     * @return 400 响应
     */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingHeader(MissingRequestHeaderException ex) {
        log.warn("缺少必需请求头：{}", ex.getHeaderName());
        return ResponseEntity.status(ErrorCode.INVALID_ARGUMENT.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INVALID_ARGUMENT, "缺少请求头：" + ex.getHeaderName()));
    }

    /**
     * SSE 客户端断开后响应已不可写。交付结果由原连接的发送回调确认，
     * 这里仅记类型，避免二次写出 JSON 以及将正常断连误报成服务内部错误。
     * @param failure Servlet 容器确认的异步响应不可写异常
     */
    @ExceptionHandler(org.springframework.web.context.request.async.AsyncRequestNotUsableException.class)
    public void disconnected(org.springframework.web.context.request.async.AsyncRequestNotUsableException failure) {
        log.warn("异步响应已不可写 type={}", failure.getClass().getSimpleName());
    }

    /**
     * 兜底处理所有未预期异常。
     *
     * <p>这是最后一道防线：必须记完整堆栈（否则线上出问题无从查起），
     * 但响应只给 traceId 与通用文案（不泄漏内部实现）。
     *
     * @param ex 任意异常
     * @return 500 响应
     */
    @ExceptionHandler(Throwable.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Throwable ex) {
        // MyBatis 可能在连接异常外层再包装持久化异常。Spring 会先匹配外层 Throwable，
        // 必须在输出完整堆栈前检查因果链，不能回显 SQL 或将不可用错误误报为内部缺陷。
        Throwable cause = ex;
        for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
            boolean connectionFailure = cause instanceof org.springframework.dao.DataAccessResourceFailureException
                    || cause instanceof java.sql.SQLTransientConnectionException;
            boolean transactionFailure = cause instanceof org.springframework.transaction.CannotCreateTransactionException
                    || cause instanceof org.springframework.dao.QueryTimeoutException;
            if (connectionFailure || transactionFailure) {
                return unavailable((Exception) cause);
            }
            cause = cause.getCause();
        }
        log.error("未预期异常 traceId={}", TraceContext.currentTraceId(), ex);
        return ResponseEntity.status(ErrorCode.INTERNAL_ERROR.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.INTERNAL_ERROR, null));
    }
}
