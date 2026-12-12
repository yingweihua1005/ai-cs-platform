package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 长期记忆：稳定偏好，蒸馏时排除订单号/单笔金额/PII。
 *
 * <p>字段与数据库表 {@code long_term_memory} 一一对应（design.md §4.1）。使用 {@code @Data}
 * 消除 getter/setter 样板；主键 {@code IdType.AUTO} 表示由数据库自增生成，
 * 全局唯一，不依赖进程内计数器（多实例前提）。
 *
 * <p>时间字段统一用 {@code LocalDateTime}，与 JDBC 的 DATETIME 对齐，避免时区歧义。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("long_term_memory")
public class LongTermMemory {

    /** 状态：有效（可被召回注入）。 */
    public static final String STATUS_ACTIVE = "ACTIVE";

    /** 状态：停用（保留但不注入）。 */
    public static final String STATUS_INACTIVE = "INACTIVE";

    /**
     * 状态：用户合规删除（2026-12-12）。物理行保留供审计，但永不被召回/补偿，
     * 且内容已进入 tombstone 防复活。删除语义以此状态为准，不做物理删除。
     */
    public static final String STATUS_DELETED = "DELETED";

    /** 记忆 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 用户 ID。 */
    private String userId;

    /** 稳定偏好内容。 */
    private String content;

    /** 来源：DISTILL / MANUAL。 */
    private String source;

    /** 状态：ACTIVE / INACTIVE / DELETED（2026-12-12 合规删除新增 DELETED）。 */
    private String status;

    /** 过期时间。 */
    private LocalDateTime expiresAt;

    /** 软删时间（status=DELETED 时写入，NULL 表示未删除；V10 迁移）。 */
    private LocalDateTime deletedAt;

    /** 向量化状态（M2）：PENDING / DONE / FAILED。 */
    private String embeddingStatus;

    /** 生成向量的模型名（M2）：换模型按版本差重建索引。 */
    private String embeddingModel;

    /**
     * 向量化补偿连续失败次数（缺陷修复）：成功清零、失败 +1、达上限置 FAILED。
     *
     * <p>放在 MySQL 事实源而非进程内存：多实例下任一 Pod 扫描同一行都能读到真实计数，
     * 避免「attempt 恒为 1、FAILED 永不触发」的无限重试。
     */
    private Integer embeddingAttempts;

    /** 产生该记忆的轮次 ID（M2 审计溯源）。 */
    private Long sourceTurnId;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
