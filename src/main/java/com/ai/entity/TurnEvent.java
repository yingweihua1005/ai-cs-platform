package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 轮次事件。seq 由 Redis INCR 生成，uk(turn_id, seq)；SSE 续读与渠道补偿的事实源。
 *
 * <p>字段与数据库表 {@code turn_event} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("turn_event")
public class TurnEvent {
    /** 事件 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 轮次 ID。 */
    private Long turnId;

    /** 轮内事件序号。 */
    private Long seq;

    /** 事件类型。 */
    private String type;

    /** 事件载荷 JSON。 */
    @lombok.ToString.Exclude
    private String payload;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
