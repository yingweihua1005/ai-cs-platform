package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 对话轮次。幂等硬约束 uk(tenant_id, user_id, idempotency_key)，重复提交返回同一轮次。
 *
 * <p>字段与数据库表 {@code turn} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("turn")
public class Turn {
    /** 轮次 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 会话 ID。 */
    private Long sessionId;

    /** 提问用户 ID。 */
    private String userId;

    /** 幂等键。 */
    private String idempotencyKey;

    /** 用户原始提问。 */
    private String userMessage;

    /** 状态：PENDING/RUNNING/SUCCEEDED/FAILED/INTERRUPTED。 */
    private String status;

    /** 最终答复。 */
    private String answer;

    /** 失败原因（脱敏）。 */
    private String errorReason;

    /** 本轮召回命中的长期记忆 ID 列表（JSON 数组，M2 可观测）。 */
    private String recalledMemoryIds;

    /** 链路追踪号。 */
    private String traceId;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 终态时间。 */
    private LocalDateTime finishedAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
