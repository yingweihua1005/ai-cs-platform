package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * ES 删除重试队列（V12，codex P0-1）：MySQL 软删事务内落队，job 异步删派生索引。
 *
 * <p><b>为什么必须队列化</b>：V10 删除链路里 ES 删除失败只记 counter，没有重试，
 * 派生索引里残留 DELETED 文档；虽然 getByIds 回表复核能挡住注入，但索引长期脏。
 * 本表把「删 ES」变成可重试、可观测、多实例一致的持久任务。
 *
 * <p>唯一键 (tenant_id, user_id, memory_id) 保证同一记忆只有一条待删任务；
 * job 多 Pod 竞争由 Redis 分布式锁收口，DB 唯一键再兜一层。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("memory_es_delete_outbox")
public class MemoryEsDeleteOutbox {

    /** 状态：待删除。 */
    public static final String STATUS_PENDING = "PENDING";

    /** 状态：已删除（终态，保留供审计）。 */
    public static final String STATUS_DONE = "DONE";

    /** 队列 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 用户 ID。 */
    private String userId;

    /** 待删 ES 文档对应的记忆 ID。 */
    private Long memoryId;

    /** 队列状态：PENDING / DONE。 */
    private String status;

    /** 已尝试次数。 */
    private Integer attempts;

    /** 下次重试时间；NULL=立即可试。 */
    private LocalDateTime nextRetryAt;

    /** 最近失败原因（脱敏截断，不含正文）。 */
    private String lastError;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
