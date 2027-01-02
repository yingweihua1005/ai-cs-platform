package com.ai.dto;

import lombok.Data;

/**
 * 轮次终态只读视图（tasks 0.12 架构门禁配套）：GET /api/turns/{turnId} 的对外契约。
 *
 * <p><b>为什么需要它</b>（CONSTITUTION §7.1「entity 不对外」）：此前该端点直接把
 * {@code Turn} 实体序列化出站，ORM 实体的字段演进会未经评审地泄漏到 HTTP 契约——
 * 例如加一列内部 debug 字段就会被静默带出。DTO 是显式契约：出什么字段、叫什么名字，
 * 由本类声明并接受 code review，实体怎么改都不影响已发布的 API 形态。
 *
 * <p><b>字段取舍</b>：按真实消费方裁剪（前端 index.html 只读 totalTokens/modelCalls
 * 做「N tokens · M 次调用」展示；3.4 判据要求四个汇总列可从 API 读出），只出
 * 终态判定 + token 汇总相关字段；tenantId / idempotencyKey / traceId 等内部字段不出。
 *
 * @author ai-cs-platform
 */
@Data
public class TurnView {
    private static final String INTERRUPTED = "INTERRUPTED";

    /** 仅本人读取的本轮知识正文，缺少已确认材料时为空。 */
    @lombok.ToString.Exclude
    private String qualityEvidence;
    /** 满意度星级，未反馈为空。 */
    private Integer feedbackRating;
    /** 用户是否解决，未反馈为空。 */
    private Boolean feedbackResolved;
    /** 当前反馈版本，初始为零。 */
    private Long feedbackVersion;

    /** 轮次 ID。 */
    private Long id;

    /** 轮次状态（PENDING/RUNNING/SUCCEEDED/FAILED/INTERRUPTED），断线重连的终态判定依据。 */
    private String status;

    /** 本轮完整答复（终态后可从此读回，连接断开时的兜底取回路径）。 */
    @lombok.ToString.Exclude
    private String answer;

    /** 失败原因（终态 FAILED/INTERRUPTED 时有值，前端错误提示用）。 */
    @lombok.ToString.Exclude
    private String errorReason;

    /** 输入 token 汇总（tasks 3.4）。 */
    private Integer inputTokens;

    /** 输出 token 汇总（tasks 3.4）。 */
    private Integer outputTokens;

    /** 总 token 汇总（tasks 3.4，前端展示主字段）。 */
    private Integer totalTokens;

    /** 模型调用次数（tasks 3.4，前端展示「M 次调用」）。 */
    private Integer modelCalls;

    /** 创建时间（ISO 序列化由 Jackson 全局配置决定）。 */
    private java.time.LocalDateTime createdAt;

    /** 终态时间（失败/成功收口时间，诊断辅助）。 */
    private java.time.LocalDateTime finishedAt;

    /**
     * 从 ORM 实体装配只读视图。
     *
     * @param t 已通过归属校验的轮次实体（service 层校验后传入）
     * @return 对外视图；实体为 null 时返回 null（调用方保证不会发生）
     */
    public static TurnView from(com.ai.entity.Turn t) {
        TurnView v = new TurnView();
        v.setId(t.getId());
        v.setQualityEvidence(t.getQualityEvidence());
        v.setFeedbackRating(t.getFeedbackRating());
        v.setFeedbackResolved(t.getFeedbackResolved());
        v.setFeedbackVersion(t.getFeedbackVersion());
        v.setStatus(t.getStatus());
        // 中断时尚未通过输出复检，原始审计片段不可通过轮次查询回传。
        v.setAnswer(INTERRUPTED.equals(t.getStatus()) ? null : t.getAnswer());
        v.setErrorReason(t.getErrorReason());
        v.setInputTokens(t.getInputTokens());
        v.setOutputTokens(t.getOutputTokens());
        v.setTotalTokens(t.getTotalTokens());
        v.setModelCalls(t.getModelCalls());
        v.setCreatedAt(t.getCreatedAt());
        v.setFinishedAt(t.getFinishedAt());
        return v;
    }
}
