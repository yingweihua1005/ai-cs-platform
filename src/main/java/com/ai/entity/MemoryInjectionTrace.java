package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 长期记忆注入诊断轨迹（V12，codex P1-5）：按轮记录「候选 → 淘汰 → 真正注入」。
 *
 * <p><b>为什么需要</b>：V10 只把 ES 候选 ID 写进 turn.recalledMemoryIds，回表后被淘汰的行
 * 也会被标成"命中"，无法解释一次错误回答究竟注入了什么。本表把每一轮的候选、淘汰原因、
 * 实际注入 ID、摘要份数、耗时、降级原因分开记录，是排障与后续评测闭环的唯一可信证据。
 *
 * <p>与 turn 表的关系：turn.recalledMemoryIds 保留"真正注入"的语义（本表 injected_ids 同源），
 * 面板沿用；本表提供更细的候选/淘汰明细，不替代 turn 列。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("memory_injection_trace")
public class MemoryInjectionTrace {

    /** trace ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 用户 ID。 */
    private String userId;

    /** 会话 ID（中间件 RuntimeContext 提供，可能为空）。 */
    private String sessionId;

    /** ES 原始候选 ID 编码（JSON 数组，保留相似度排名）。 */
    private String candidateIds;

    /** 淘汰明细 JSON（数组，元素含 id 与 reason）。 */
    private String rejectedJson;

    /** 真正拼进模型输入的记忆 ID 编码（JSON 数组）。 */
    private String injectedIds;

    /** 摘要注入的 session_summary ID 编码（JSON 数组）。 */
    private String summaryIds;

    /** 注入摘要份数。 */
    private Integer summaryCount;

    /** 召回耗时毫秒。 */
    private Integer latencyMs;

    /** 降级原因（embed/ES/Redis/DB 故障），成功为 null。 */
    private String degradeReason;

    /** 创建时间。 */
    private LocalDateTime createdAt;
}
