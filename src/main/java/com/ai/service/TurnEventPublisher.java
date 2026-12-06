package com.ai.service;

import com.ai.common.RedisKeys;
import com.ai.dto.TurnEvent;
import com.ai.repository.TurnEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 轮次事件发布器：统一负责序号生成、DB 兜底落库、Redis Pub/Sub 实时推送（tasks 2.4/2.7/2.8）。
 *
 * <p><b>双通道设计</b>（design.md §4.4）：
 * <ol>
 *   <li>实时通道：事件发布到 Redis Pub/Sub，任意实例的 SSE 端点订阅后即时推给前端；
 *       执行实例与 SSE 实例可以不是同一个（多实例 HA 硬要求）。</li>
 *   <li>兜底通道：事件同时落 turn_event 表，索引 uk(turn_id, seq)；前端断线重连时
 *       用 after=seq 从表里续读补漏，Pub/Sub 丢消息也不会丢答案。</li>
 * </ol>
 *
 * <p><b>seq 全局单调</b>：用 Redis INCR（跨实例原子），不用进程内 AtomicLong——
 * 多 Pod 下进程内计数会重复，导致 uk(turn_id,seq) 冲突与前端乱序（CONSTITUTION §5）。
 *
 * <p><b>落库失败不阻断主链路</b>：诊断/事件属于旁路，落库异常只记日志，
 * 不影响模型答复推送（observability-baseline spec）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TurnEventPublisher {

    private final StringRedisTemplate redisTemplate;
    private final TurnEventRepository turnEventRepository;
    private final ObjectMapper objectMapper;

    /**
     * 发布一个事件：生成 seq → 落库兜底 → Pub/Sub 实时推送。
     *
     * <p>注意落库用的是 turnId 对应的身份快照（调用方传 tenantId），
     * 因为执行线程没有请求级 ThreadLocal——异步执行时 TenantContext 为空，
     * 租户条件必须显式注入（从提交时快照的 Identity 取）。
     *
     * @param turnId   轮次 ID
     * @param tenantId 租户 ID（来自提交时身份快照）
     * @param type     事件类型：delta / status / terminal
     * @param payload  载荷文本（delta 为原文片段，其余为 JSON）
     * @return 带 seq 的完整事件（供续读游标使用）
     */
    public TurnEvent publish(long turnId, Long tenantId, String type, String payload) {
        // 1) Redis INCR 生成全局单调递增序号（多实例原子）
        Long seq = redisTemplate.opsForValue().increment(RedisKeys.turnEventSeq(turnId));
        if (seq == null) {
            // Redis 不可用属于共享存储故障：fail-closed，让上层落失败终态
            throw new IllegalStateException("事件序号生成失败：Redis 不可用");
        }
        // seq 键必须带 TTL 兜底（防止轮次异常中断后永久残留）
        redisTemplate.expire(RedisKeys.turnEventSeq(turnId), java.time.Duration.ofHours(25));

        TurnEvent event = new TurnEvent(turnId, seq, type, payload);

        // 2) DB 兜底落库（断线续读的事实源）；失败只记日志，不阻断推送
        try {
            com.ai.entity.TurnEvent entity = new com.ai.entity.TurnEvent();
            entity.setTurnId(turnId);
            entity.setTenantId(tenantId);
            entity.setSeq(seq);
            entity.setType(type);
            entity.setPayload(truncate(payload));
            entity.setCreatedAt(LocalDateTime.now());
            entity.setUpdatedAt(LocalDateTime.now());
            turnEventRepository.save(entity);
        } catch (Exception e) {
            log.warn("轮次事件落库失败（不阻断推送）：turnId={} seq={} err={}", turnId, seq, e.getClass().getSimpleName());
        }

        // 3) Redis Pub/Sub 实时推送；序列化失败或发布异常不让主链路挂掉
        try {
            String json = objectMapper.writeValueAsString(event);
            redisTemplate.convertAndSend(RedisKeys.turnEventChannel(turnId), json);
        } catch (Exception e) {
            log.warn("轮次事件发布失败（SSE 可走 DB 续读兜底）：turnId={} seq={} err={}",
                    turnId, seq, e.getClass().getSimpleName());
        }
        return event;
    }

    /**
     * 事件载荷截断：数据库字段是 TEXT，但异常堆栈/超长工具结果可能很大，
     * 截断防止单条事件撑爆存储与续读响应。SSE 实时通道不受此限制。
     */
    private String truncate(String payload) {
        if (payload == null) {
            return null;
        }
        return payload.length() > 16384 ? payload.substring(0, 16384) : payload;
    }
}
