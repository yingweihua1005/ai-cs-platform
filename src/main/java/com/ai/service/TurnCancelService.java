package com.ai.service;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.RedisKeys;
import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.dto.TurnCancelResponse;
import com.ai.entity.Turn;
import com.ai.repository.TurnRepository;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 轮次取消服务（tasks 2.10，用户 2026-12-09 拍板的 6 项决策）。
 *
 * <p><b>职责边界</b>：本服务只做「取消意图的受理与广播」——归属校验、状态判定、写 Redis 标志、
 * Pub/Sub 广播。<b>不直接调 SDK 中断</b>：SDK 的 {@code InterruptControl} 是进程内对象
 * （源码注释 "runtime-only, owned by one execution"），取消请求可能落在与执行不同的 Pod，
 * 由执行方 Pod 订阅广播后在自己进程内调 SDK API（见 {@code HarnessAgentRuntime}）。
 *
 * <p><b>跨实例信号</b>：① Redis 标志 {@code aics:turn:cancel:{turnId}}（SET NX EX，持久可读，
 * 执行方事件循环轮询兜底，防 Pub/Sub 丢消息）；② 固定频道 {@code aics:turn:cancel:channel}
 * 广播（即时唤醒执行方）。两者都不是"清零/删除"语义——取消是一次性事件，标志 TTL 到期自清。
 *
 * <p><b>幂等</b>：turnId 即幂等键。SET NX 保证重复取消只广播一次；已终态轮次幂等返回当前状态
 * 而非报错（用户拍板）。
 *
 * <p><b>多实例</b>：归属校验读 MySQL（事实源），标志与广播在 Redis，全链路无进程内状态。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TurnCancelService {

    private final TurnRepository turnRepository;
    private final StringRedisTemplate redisTemplate;
    private final AiCsProperties properties;

    /** 合法终态集合：这些状态的轮次不可再取消，幂等返回。 */
    private static final java.util.Set<String> TERMINAL = java.util.Set.of(
            "SUCCEEDED", "FAILED", "INTERRUPTED");

    /**
     * 受理取消请求：校验归属 → 判定状态 → 写标志 + 广播 → 返回 202。
     *
     * <p>链路：{@code TurnController.cancel()} → 本方法。身份取 {@link TenantContext}
     * （认证过滤器注入），不信任请求体，跨租户/跨用户一律 404（不泄漏资源存在性）。
     *
     * <p>状态判定：终态轮次幂等返回（accepted=true，不重复广播）；非终态写标志 + 广播。
     * SET NX 的返回值不影响幂等语义——标志已存在说明之前已受理，仍然 accepted=true。
     *
     * <p>降级：写标志或广播失败（Redis 不可达）抛 {@link ErrorCode#DEPENDENCY_UNAVAILABLE}
     * fail-closed——不返回假成功，让调用方明确知道"取消未生效，请重试"。
     *
     * @param turnId 待取消轮次 ID
     * @return 取消响应（turnId + 当前状态 + accepted）
     * @throws BizException 未认证 / 跨租户 404 / Redis 故障 503
     */
    public TurnCancelResponse requestCancel(long turnId) {
        TenantContext.Identity identity = TenantContext.current();
        if (identity == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }

        // 1) 归属校验：按主键查（MyBatis-Plus 租户拦截器自动加 tenant_id），
        //    再显式比对 userId——防止同租户内 A 用户取消 B 用户的轮次。
        Turn turn = turnRepository.getById(turnId);
        if (turn == null || !identity.getUserId().equals(turn.getUserId())) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        String status = turn.getStatus();

        // 2) 终态幂等：已结束的轮次无法取消，直接返回当前状态，不写标志、不广播。
        if (TERMINAL.contains(status)) {
            log.info("取消请求命中已终态轮次，幂等返回：turnId={} status={}", turnId, status);
            return new TurnCancelResponse(turnId, status, true);
        }

        // 3) 写取消标志 + 广播：两个动作合并，任一失败都 fail-closed。
        //    标志 SET NX EX 而非 DEL——取消是一次性事件，无需删除；TTL 到期自清。
        try {
            String key = RedisKeys.turnCancel(turnId);
            Boolean written = redisTemplate.opsForValue().setIfAbsent(
                    key, String.valueOf(System.currentTimeMillis()),
                    Duration.ofSeconds(properties.getTurn().getCancelFlagTtlSeconds()));
            // payload 带 turnId/tenantId/userId/sessionKey，执行方据此定位本进程内的 SDK 执行句柄。
            // 只广播一次：标志首次写入成功（written=TRUE）才发，重复取消不重复唤醒。
            if (Boolean.TRUE.equals(written)) {
                String payload = String.format(
                        "{\"turnId\":%d,\"tenantId\":%d,\"userId\":\"%s\",\"sessionId\":%d}",
                        turnId, turn.getTenantId(), turn.getUserId(), turn.getSessionId());
                redisTemplate.convertAndSend(RedisKeys.TURN_CANCEL_CHANNEL, payload);
            }
            log.info("取消信号已受理：turnId={} status={} firstWrite={}", turnId, status, written);
            return new TurnCancelResponse(turnId, status, true);
        } catch (Exception e) {
            // 共享存储故障 fail-closed：不返回假成功，避免用户以为取消了实际没取消
            log.error("取消信号写入失败，fail-closed：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    /**
     * 查询轮次是否已被标记取消（执行方事件循环轮询兜底用）。
     *
     * <p>只读 Redis 标志存在性，不查库——这是热路径（每个事件可能调用），
     * 必须轻量。标志由 {@link #requestCancel(long)} 写入，TTL 到期自动消失。
     *
     * @param turnId 轮次 ID
     * @return true=已标记取消
     */
    public boolean isCancelled(long turnId) {
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(RedisKeys.turnCancel(turnId)));
        } catch (Exception e) {
            // 读标志失败不能误判为"未取消"而继续跑——但也不能打断在途轮次。
            // 这里返回 false（继续），Pub/Sub 即时通道仍可能送达；真正的终态以广播为准。
            // fail-closed 只用于准入，不用于中途读观测标志（避免误中断正常轮次）。
            log.warn("取消标志读取失败（按未取消继续）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 清理取消标志（轮次收口时调用，避免标志残留到下一轮误读）。
     *
     * <p>虽然标志有 TTL，但收口时主动删除能避免同 turnId 被误用（幂等键层面 turnId 不会复用，
     * 但清理是防御性编程）。删除失败只记 WARN——TTL 是二次兜底。
     *
     * @param turnId 轮次 ID
     */
    public void clearCancel(long turnId) {
        try {
            redisTemplate.delete(RedisKeys.turnCancel(turnId));
        } catch (Exception e) {
            log.warn("取消标志清理失败（TTL 会兜底）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
        }
    }
}
