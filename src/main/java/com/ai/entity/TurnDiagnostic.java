package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 轮次诊断。turn_id 唯一；detail_json 为脱敏后的诊断 JSON 树。
 *
 * <p>字段与数据库表 {@code turn_diagnostic} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("turn_diagnostic")
public class TurnDiagnostic {
    /** 诊断 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 轮次 ID（唯一）。 */
    private Long turnId;

    /** 租户 ID。 */
    private Long tenantId;

    /** 会话 ID。 */
    private Long sessionId;

    /** 用户 ID。 */
    private String userId;

    /** 打码后的提问摘要。 */
    @lombok.ToString.Exclude
    private String userMessageMasked;

    /** 轮次终态。 */
    private String status;

    /** 墙钟总耗时（毫秒）。 */
    private Long totalMs;

    /** 诊断详情 JSON。 */
    @lombok.ToString.Exclude
    private String detailJson;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
