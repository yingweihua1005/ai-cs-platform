package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 渠道反馈。R5 评测真实数据入口；feedback_id 唯一，可按 id 反查轮次。
 *
 * <p>字段与数据库表 {@code channel_feedback} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("channel_feedback")
public class ChannelFeedback {
    /** 反馈 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 关联轮次 ID。 */
    private Long turnId;

    /** 渠道反馈事件 ID。 */
    private String feedbackId;

    /** 评分。 */
    private String rating;

    /** 文字反馈。 */
    private String comment;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
