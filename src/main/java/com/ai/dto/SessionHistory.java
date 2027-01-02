package com.ai.dto;

import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;
import lombok.ToString;

/**
 * 控制台按页读取的本人会话。查询结果仅在本次请求中使用，编号以字符串传输，
 * 避免浏览器丢失 BIGINT 精度。消息、标题不参与日志字符串化。
 *
 * @author ai-cs-platform
 */
public final class SessionHistory {
    private SessionHistory() {
    }

    /** 侧栏的一条会话，时间取最近轮次，关闭或蒸馏不改变顺序。 */
    @Data
    public static class Summary {
        private String sessionId;
        private String status;
        @ToString.Exclude
        private String title;
        private LocalDateTime lastActive;
    }

    /** 历史投影不包含内部路由、凭证、诊断及中断时未经复检的片段。 */
    @Data
    public static class Message {
        private String turnId;
        private String status;
        @ToString.Exclude
        private String question;
        @ToString.Exclude
        private String answer;
        private Integer totalTokens;
        private Integer modelCalls;
        /** 用户满意度和解决情况，未反馈时为空。 */
        private Integer feedbackRating;
        /** 用户主动选择的解决状态。 */
        private Boolean feedbackResolved;
        /** 修改时提交的原始版本，防止旧页面覆盖。 */
        private Long feedbackVersion;
    }

    /** 侧栏和历史共用的分页结果，仅传本页与是否可继续。 */
    public record Page<T>(List<T> items, boolean hasMore) {
    }

    /** 会话状态来自同一次事务快照，问答按轮次正序。 */
    public record History(String status, List<Message> items, boolean hasMore) {
    }

    /** 本人反馈的增量记录，不包含问答正文。 */
    @Data
    public static class Feedback {
        /** 轮次编号。 */
        private String turnId;
        /** 会话编号。 */
        private String sessionId;
        /** 最新评分，范围一至五。 */
        private Integer rating;
        /** 最新解决状态。 */
        private Boolean resolved;
        /** 首次反馈时间，Unix 毫秒。 */
        private Long firstMs;
        /** 最新变更时间，Unix 毫秒。 */
        private Long changedMs;
        /** 轮内修订号。 */
        private Long revision;
    }

}
