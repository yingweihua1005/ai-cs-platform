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
 * <p>运行中及旧模式事件用 Redis INCR。新版收口后不再产生中间事件，由进度行锁保护，
 * 正文与终态按已持久化的最后序号递增，在同一事务提交，失败由独立交付进度重试。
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
     * 渠道回传实现列表（可选依赖：无渠道 Bean 时 orderedStream 为空，纯 Web 部署照常启动）。
     *
     * <p>用 ObjectProvider 而非直接注入 List：Spring 对「零实现」的 List 注入在部分版本
     * 会报 NoSuchBeanDefinition，ObjectProvider 天然容忍空实现；多实现时按 @Order 逐个调用。
     */
    private final org.springframework.beans.factory.ObjectProvider<TurnEventRelay> turnEventRelays;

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
            log.warn("事件写入异常 turnId={} seq={} cause={}", turnId, seq, e.getClass().getSimpleName());
        }

        // 3) Redis Pub/Sub 实时推送；序列化失败或发布异常不让主链路挂掉
        try {
            String json = objectMapper.writeValueAsString(event);
            redisTemplate.convertAndSend(RedisKeys.turnEventChannel(turnId), json);
        } catch (Exception e) {
            log.warn("轮次事件发布失败（SSE 可走 DB 续读兜底）：turnId={} seq={} err={}",
                    turnId, seq, e.getClass().getSimpleName());
        }

        // 4) 渠道回传：在事件唯一出口把 delta/terminal 同步给渠道层（企微）。
        //    此处只在执行该 turn 的实例上运行（轮次租约保证单执行实例），渠道层再经 Redis
        //    频道转发给持连接实例；单个渠道实现异常被内部吞掉，不影响轮次主链路。
        relayToChannels(turnId, type, event.getPayload());
        return event;
    }

    /**
     * 仅对已提交事件通知。失败必须交给进度表重试，不能当作正常送达。
     * @param event 已持久化并保留原序号的事件
     */
    public void publishCommitted(TurnEvent event) {
        try {
            redisTemplate.convertAndSend(RedisKeys.turnEventChannel(event.getTurnId()),
                    objectMapper.writeValueAsString(event));
        } catch (Exception failure) {
            throw new IllegalStateException("终态通知未确认", failure);
        }
        relayToChannels(event.getTurnId(), event.getType(), event.getPayload());
    }

    /**
     * 把轮次事件转发给所有已注册的渠道回传实现（当前为企微，未来可加飞书/钉钉）。
     *
     * <p>调用时机与位置：{@link #publish} 的唯一出口，每条 delta/terminal/status 都会经过。
     * 渠道路由由各实现自行判断（如企微实现按 turnId 映射是否存在决定是否回传），core 不做
     * 渠道识别——保持 core 对具体渠道零依赖。
     *
     * <p>降级：无渠道实现时 orderedStream 为空，本方法为空操作；单个实现抛异常只记 warn，
     * 不阻断同批其他渠道，也不影响已完成的 SSE/DB 送达。
     *
     * @param turnId  轮次 ID
     * @param type    事件类型（delta / status / terminal）
     * @param payload 载荷文本（原样透传，渠道层按类型解释）
     */
    private void relayToChannels(long turnId, String type, String payload) {
        turnEventRelays.orderedStream().forEach(relay -> {
            try {
                relay.relay(turnId, type, payload);
            } catch (Exception e) {
                // 渠道回传属于旁路：SSE/DB 已完成送达，渠道失败不让轮次主链路挂掉
                log.warn("轮次事件渠道回传失败（不阻断）：turnId={} type={} relay={} err={}",
                        turnId, type, relay.getClass().getSimpleName(), e.getClass().getSimpleName());
            }
        });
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
