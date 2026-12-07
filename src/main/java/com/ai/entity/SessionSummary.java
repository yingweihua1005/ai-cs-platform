package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 会话摘要。uk(session_id) 保证重复关闭会话幂等。
 *
 * <p>字段与数据库表 {@code session_summary} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("session_summary")
public class SessionSummary {
    /** 摘要 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 会话 ID（唯一）。 */
    private Long sessionId;

    /** 租户 ID。 */
    private Long tenantId;

    /** 摘要归属用户 ID（M3 补齐，与 session 一致，便于按租户+用户隔离查询）。 */
    private String userId;

    /** 摘要 JSON（蒸馏完成后写入）。 */
    private String summaryJson;

    /** 蒸馏状态：DISTILL_PENDING / DISTILL_DONE / DISTILL_FAILED（M3）。 */
    private String status;

    /** 蒸馏重试次数（M3）。 */
    private Integer retryCount;

    /** 最近一次失败原因（M3，已脱敏，不存原始 PII）。 */
    private String lastError;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
