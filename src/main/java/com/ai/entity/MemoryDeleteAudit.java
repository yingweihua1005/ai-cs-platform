package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 长期记忆删除审计（2026-12-12 合规删除，V10 迁移）。
 *
 * <p><b>append-only</b>：一次删除操作写一条，只记「谁 / 何时 / 范围 / 条数 / 目标 id」，
 * 绝不存记忆正文——审计的目的是证明"这次删除发生了、删了多少"，不是留一份内容副本。
 *
 * <p>范围 SINGLE=单条（memory_id 有值）；ALL=全清（memory_id 为 null，deleted_count 记录条数）。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("memory_delete_audit")
public class MemoryDeleteAudit {

    /** 审计 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 被删记忆所属用户 ID。 */
    private String userId;

    /** 操作人 ID（当前登录用户；本阶段与 userId 相同）。 */
    private String operatorId;

    /** 删除范围：SINGLE / ALL。 */
    private String scope;

    /** 单条删除的目标 id；全清为 null。 */
    private Long memoryId;

    /** 本次实际置 DELETED 的条数。 */
    private Integer deletedCount;

    /** 删除时间。 */
    private LocalDateTime createdAt;
}
