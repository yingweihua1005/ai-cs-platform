package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 会话生命周期。注意类名与 JDK HttpSession 无关， import 时不要混淆。
 *
 * <p>字段与数据库表 {@code session} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("session")
public class Session {

    /** 会话状态：活跃（可继续提问，蒸馏前置校验要求此状态）。 */
    public static final String STATUS_ACTIVE = "ACTIVE";

    /** 会话状态：已关闭（蒸馏触发的置位；CLOSED 后不再产生新摘要）。 */
    public static final String STATUS_CLOSED = "CLOSED";
    /** 会话 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 所属用户 ID。 */
    private String userId;

    /** 会话标题。 */
    private String title;

    /** 状态：ACTIVE / CLOSED。 */
    private String status;

    /** 关闭时间。 */
    private LocalDateTime closedAt;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
