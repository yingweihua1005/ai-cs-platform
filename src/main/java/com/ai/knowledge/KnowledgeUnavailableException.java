package com.ai.knowledge;

/**
 * 知识检索不可用异常（R2）：8083 调用失败时抛出，由 AgentScope SDK 转为
 * {@code ToolResultState.ERROR}。
 *
 * <p><b>为什么必须抛异常而不是返回「没找到」</b>（spec Req 4）：检索失败与检索无命中是
 * 两件语义完全不同的事——无命中意味着「知识库里确实没有」，模型应当据此拒答或转人工；
 * 不可用意味着「本轮压根没拿到判定」，模型如果被喂一个空结果，会把它当成「知识库里没有」
 * 从而编造政策或错误拒答。因此不可用必须走 SDK 的错误语义（{@code ToolResultBlock.error}），
 * 让模型明确知道「检索挂了」而不是「没有知识」。
 *
 * <p><b>SDK 契约依据</b>：反编译 {@code agentscope-core-2.0.4.jar} 核实——工具方法抛出的异常
 * 由 {@code ToolMethodInvoker.handleInvocationError} 捕获并转成
 * {@code ToolResultBlock.error(String)}，最终工具结果状态为 {@code ToolResultState.ERROR}
 * （{@code ToolSuspendException} 除外）。因此本异常不需要自己构造 ToolResultBlock。
 *
 * <p><b>脱敏约束</b>：异常消息只含 {@link Reason} 枚举名与 HTTP 状态码，**不含** 8083 响应体
 * 原文、**不含** query 原文、**不含** 凭证——这些可能含业务敏感内容或密钥，而异常消息会进
 * SDK 日志与工具结果文本。
 *
 * @author ai-cs-platform
 */
public class KnowledgeUnavailableException extends RuntimeException {

    /** 机器可读的失败原因分类（诊断与指标标签用，全部为有界枚举）。 */
    private final Reason reason;

    /**
     * 构造不可用异常。
     *
     * @param reason 失败原因分类，调用方必须给出（不做默认兜底，避免归因丢失）
     * @param detail 补充说明，只允许含状态码/枚举名等非敏感信息
     */
    public KnowledgeUnavailableException(Reason reason, String detail) {
        super("knowledge_unavailable:" + reason.name() + (detail == null ? "" : ":" + detail));
        this.reason = reason;
    }

    /**
     * 构造不可用异常（携带 cause）。
     *
     * @param reason 失败原因分类
     * @param detail 补充说明，只允许含状态码/枚举名等非敏感信息
     * @param cause  原始异常，保留堆栈便于排障；其 message 不进本异常 message
     */
    public KnowledgeUnavailableException(Reason reason, String detail, Throwable cause) {
        super("knowledge_unavailable:" + reason.name() + (detail == null ? "" : ":" + detail), cause);
        this.reason = reason;
    }

    /**
     * 取失败原因分类。
     *
     * @return 原因枚举，永不为 null
     */
    public Reason getReason() {
        return reason;
    }

    /**
     * 知识检索失败原因分类。
     *
     * <p>分类原则：每一类对应 design §4 失败降级矩阵里一行，判定依据必须是**可机械识别**的
     * （HTTP 状态码、业务码、异常类型），不允许靠猜。
     */
    public enum Reason {

        /** 连接失败：8083 未启动 / 端口不通 / DNS 解析失败。 */
        CONNECT,

        /** 单次请求超时：超过 {@code ai.cs.knowledge.timeout-ms}。 */
        TIMEOUT,

        /** 8083 返回 5xx（服务端故障）。 */
        HTTP_5XX,

        /** 8083 返回 429（其侧限流或配额耗尽）；平台不重试。 */
        RATE_LIMITED,

        /** 8083 返回 401（凭证错误或失效）；平台不重试，必须告警。 */
        AUTH,

        /** 8083 返回其他 4xx（请求形态问题，如参数非法）；平台不重试。 */
        HTTP_4XX,

        /** HTTP 200 但业务码非 0（8083 业务错误也返回 200，见 design §7 事实 11）。 */
        BIZ_ERROR,

        /** 响应体无法解析为 JSON，或缺 {@code decision} 等契约必需字段（契约漂移）。 */
        MALFORMED_RESPONSE,

        /** 熔断器打开：8083 近期失败率过高，快速失败不再请求。 */
        CIRCUIT_OPEN,

        /** 平台侧本地配额超限（每租户频率或并发上限，Redis 共享计数）。 */
        LOCAL_QUOTA,

        /** 平台侧 Redis 不可用导致配额无法判定；按 fail-closed 拒绝检索。 */
        QUOTA_UNAVAILABLE,

        /** 线程被中断（轮次取消等）；调用方需恢复中断标志。 */
        INTERRUPTED
    }
}
