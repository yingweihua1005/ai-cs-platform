package com.ai.service;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.RedisKeys;
import com.ai.utils.ClockHolder;
import com.ai.config.AiCsProperties;
import com.ai.entity.Tenant;
import com.ai.metrics.TokenMetrics;
import com.ai.repository.TenantRepository;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * token 三层账本服务（tasks 3.4，用户 2026-12-09 拍板的 6 项决策）。
 *
 * <p><b>三层职责不混</b>：
 * <ol>
 *   <li>轮级账本（Redis HASH，key={@code aics:token:turn:{turnId}}，TTL 2h）：记本轮各次模型
 *       调用用量，供前端展示与收口写 turn 四列；按 turnId 分片，天然跨线程/跨 Pod。</li>
 *   <li>用户日账本（Redis STRING，key={@code aics:token:user:{tenant}:{user}:{yyyyMMdd}}，
 *       TTL 次日+2h）：准入层防滥用，已用 ≥ 日限额则整轮拒绝；跨 Pod 共享同一计数。</li>
 *   <li>平台级：不建 Redis 全局 key——直接对 turn 表四列做 SQL SUM 对账，无热点写、无 TTL 丢失。</li>
 * </ol>
 *
 * <p><b>原子性</b>：{@link #record} 把「replyId 幂等 SET NX + 两本账 INCRBY + 明细 RPUSH +
 * 首次设 TTL」合成一个 Lua 脚本，避免并发下计数已增但幂等键/TTL 没设导致重复计数或永久残留。
 *
 * <p><b>多实例</b>：所有跨请求状态在 Redis（CONSTITUTION §5）；进程内不持有任何计数。
 * 混合轮 2~N 个分支在不同线程各自 streamAgent，按 turnId 累加到同一本账，无丢失更新。
 *
 * <p><b>降级</b>：在途轮次的账本写入失败只记 WARN、不抛异常——绝不因计量故障打断用户回答
 * （用户拍板：在途轮次必须答完）。准入读账本失败则由调用方 fail-closed 拒绝新轮次。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TokenUsageService {

    private final StringRedisTemplate redisTemplate;
    private final AiCsProperties properties;
    private final TenantRepository tenantRepository;
    private final TokenMetrics tokenMetrics;

    /**
     * 北京时间日期桶：跨天额度重置以此为准（yyyyMMdd），时区口径统一走
     * {@link ClockHolder#BUSINESS_ZONE}（与 application.yml 的 serverTimezone=Asia/Shanghai
     * 对齐，避免不同 Pod 处于不同时区导致额度错乱）。
     */
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** HASH 字段名：轮级账本的四个累加维度。 */
    private static final String F_INPUT = "input";
    private static final String F_OUTPUT = "output";
    private static final String F_TOTAL = "total";
    private static final String F_CALLS = "calls";

    /**
     * 一次模型调用的原子累加脚本。
     *
     * <p>入参顺序：KEYS=[replyId幂等键, 轮账本HASH, 用户日账本STRING, 轮明细LIST]；
     * ARGV=[幂等TTL秒, 轮账本TTL秒, 用户账本TTL秒, input, output, total, 明细JSON]。
     *
     * <p>幂等：SET NX 成功才累加（返回 1），replyId 已存在直接返回 0——SDK 重试/重放
     * 同一模型调用不二次计数。TTL 只在首次设置（HASH/LIST 无原生"首次"，用 EXISTS 判断），
     * 保证键不会因反复调用而永不过期。
     */
    private static final DefaultRedisScript<Long> RECORD_LUA = new DefaultRedisScript<>(
            "if redis.call('set', KEYS[1], '1', 'nx', 'ex', ARGV[1]) then "
            + "  local turnNew = redis.call('exists', KEYS[2]) == 0 "
            + "  local userNew = redis.call('exists', KEYS[3]) == 0 "
            + "  local callsNew = redis.call('exists', KEYS[4]) == 0 "
            + "  redis.call('hincrby', KEYS[2], '" + F_INPUT + "', ARGV[4]) "
            + "  redis.call('hincrby', KEYS[2], '" + F_OUTPUT + "', ARGV[5]) "
            + "  redis.call('hincrby', KEYS[2], '" + F_TOTAL + "', ARGV[6]) "
            + "  redis.call('hincrby', KEYS[2], '" + F_CALLS + "', 1) "
            + "  if turnNew then redis.call('expire', KEYS[2], ARGV[2]) end "
            + "  redis.call('incrby', KEYS[3], ARGV[6]) "
            + "  if userNew then redis.call('expire', KEYS[3], ARGV[3]) end "
            + "  redis.call('rpush', KEYS[4], ARGV[7]) "
            + "  if callsNew then redis.call('expire', KEYS[4], ARGV[2]) end "
            + "  return 1 "
            + "end "
            + "return 0",
            Long.class);

    /**
     * 记录一次模型调用的 token 用量（在 SDK 的 MODEL_CALL_END 事件回调中调用）。
     *
     * <p>链路：HarnessAgentRuntime 事件循环 → 本方法 → Redis 双账本原子累加。
     * <b>只累加不打断</b>：无论累计是否超过用户日额度，本轮回答都完整跑完——
     * 超额只在下一轮 submit 的准入检查里生效（用户拍板：不截半截回复）。
     *
     * <p>降级：Redis 故障只记 WARN 并返回 false，不抛异常打断在途轮次；供应商未返回
     * usage 时调用方不调本方法（不伪造数字）。
     *
     * @param turnId    轮次 ID（轮账本分片键）
     * @param tenantId  租户 ID
     * @param userId    用户 ID
     * @param replyId   SDK 每次模型调用的唯一 id（幂等键）
     * @param input     输入 token（≥0）
     * @param output    输出 token（≥0）
     * @param total     合计 token（≥0）
     * @param detailJson 单次调用明细 JSON（进 usage.calls[]）
     * @return true=已计数；false=重复事件或 Redis 故障（两种都表示本方法未累加）
     */
    public boolean record(long turnId, Long tenantId, String userId, String replyId,
                          int input, int output, int total, String detailJson) {
        if (replyId == null || replyId.isBlank()) {
            log.warn("token 计量跳过：replyId 为空 turnId={}", turnId);
            return false;
        }
        AiCsProperties.Token cfg = properties.getToken();
        long replyTtl = cfg.getReplyIdTtlSeconds();
        long turnTtl = cfg.getTurnLedgerTtlSeconds();
        long userTtl = cfg.getUserLedgerTtlSeconds();
        String day = LocalDate.now(ClockHolder.BUSINESS_ZONE).format(DAY_FMT);
        try {
            Long counted = redisTemplate.execute(RECORD_LUA,
                    List.of(
                            RedisKeys.tokenReplySeen(replyId),
                            RedisKeys.turnToken(turnId),
                            RedisKeys.userTokenDay(tenantId, userId, day),
                            RedisKeys.turnTokenCalls(turnId)),
                    String.valueOf(replyTtl), String.valueOf(turnTtl), String.valueOf(userTtl),
                    String.valueOf(input), String.valueOf(output), String.valueOf(total),
                    detailJson == null ? "{}" : detailJson);
            return counted != null && counted == 1L;
        } catch (Exception e) {
            // 在途计量故障降级：只记日志，绝不打断用户回答（用户拍板：在途轮次必须答完）
            log.warn("token 账本写入失败（不影响本轮回答）：turnId={} replyId={} err={}",
                    turnId, replyId, e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 轮次收口：读轮级账本汇总，供写 turn 四列与诊断 usage 节点。
     *
     * <p>在途轮次被 kill 时账本仍在（TTL 2h），收口可从任意实例读；读失败返回全 0 而非抛异常
     * ——计量是观测数据，不能因为读账本失败就让终态落库失败。
     *
     * @param turnId 轮次 ID
     * @return 汇总快照（永不 null；读失败时各字段为 0、明细为空）
     */
    public UsageSnapshot snapshot(long turnId) {
        try {
            String key = RedisKeys.turnToken(turnId);
            Object input = redisTemplate.opsForHash().get(key, F_INPUT);
            Object output = redisTemplate.opsForHash().get(key, F_OUTPUT);
            Object total = redisTemplate.opsForHash().get(key, F_TOTAL);
            Object calls = redisTemplate.opsForHash().get(key, F_CALLS);
            List<String> details = redisTemplate.opsForList().range(RedisKeys.turnTokenCalls(turnId), 0, -1);
            return new UsageSnapshot(
                    toInt(input), toInt(output), toInt(total), toInt(calls),
                    details == null ? List.of() : details);
        } catch (Exception e) {
            log.warn("token 轮账本读取失败（按 0 收口）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            return UsageSnapshot.EMPTY;
        }
    }

    /**
     * 用户日额度判定（准入层调用）。
     *
     * <p>口径："已用值判定"而非预扣——读当天已用，{@code 已用 >= 额度} 则拒绝整轮。
     * 明确不做预扣/结算：在途轮次允许略微超额但必须答完，超额只影响下一轮准入
     * （用户拍板）。并发提交可能出现两个请求同时通过检查的短暂穿透（TOCTOU），接受。
     *
     * <p>阈值来源：租户表 {@code daily_token_quota} 非空优先，否则用
     * {@code ai.cs.model.token.daily-user-quota} 全局默认。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @return 判定结果（允许 / 拒绝 + 已用 + 额度）
     * @throws RuntimeException Redis 不可达时抛出——调用方 fail-closed 拒绝新轮次
     */
    public QuotaDecision checkUserQuota(Long tenantId, String userId) {
        int quota = resolveQuota(tenantId);
        String day = LocalDate.now(ClockHolder.BUSINESS_ZONE).format(DAY_FMT);
        String usedRaw = redisTemplate.opsForValue().get(RedisKeys.userTokenDay(tenantId, userId, day));
        long used = parseLong(usedRaw);
        boolean allowed = used < quota;
        if (!allowed) {
            log.warn("用户日 token 额度耗尽：tenantId={} userId={} used={} quota={}",
                    tenantId, userId, used, quota);
        }
        return new QuotaDecision(allowed, used, quota);
    }

    /**
     * 轮次准入：校验用户日额度，超额或 Redis 故障时抛业务异常整轮拒绝（tasks 3.4）。
     *
     * <p><b>两种拒绝，话术不同</b>（用户拍板）：
     * <ul>
     *   <li>额度确实耗尽 → {@link ErrorCode#QUOTA_EXCEEDED}，话术"你今日的 token 额度已经用完"；</li>
     *   <li>Redis 不可达 → {@link ErrorCode#DEPENDENCY_UNAVAILABLE}，话术"服务暂时不可用"
     *       （不能用额度话术误报，那是系统故障不是用户额度问题）；fail-closed 拒绝新轮次。</li>
     * </ul>
     *
     * <p>调用位置：分离式 {@code TurnServiceImpl.submit()} 与合并式
     * {@code TurnChatServiceImpl.chat()} 的频率限流之后——两条入口共享同一检查，防绕过。
     * 本方法<b>不拦截在途轮次</b>：一旦放行，本轮即使超额也完整答完。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID
     * @throws BizException 额度耗尽或 Redis 故障时抛出，调用方无需处理直接向上冒泡
     */
    public void enforceQuota(Long tenantId, String userId) {
        QuotaDecision decision;
        try {
            // 读账本本身可能抛 Redis 连接异常——必须在 try 内，才能区分"额度耗尽"与"存储故障"
            decision = checkUserQuota(tenantId, userId);
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            // Redis 不可达：fail-closed + 独立指标 + "服务暂时不可用"话术（不误报额度）
            tokenMetrics.recordRedisFailure();
            log.error("用户额度校验时 Redis 不可达，fail-closed 拒绝：tenantId={} userId={} err={}",
                    tenantId, userId, e.getClass().getSimpleName());
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (!decision.allowed()) {
            // 额度确实耗尽：明确话术 + 独立指标
            tokenMetrics.recordQuotaRejected();
            throw new BizException(ErrorCode.QUOTA_EXCEEDED);
        }
    }

    /**
     * 解析用户日额度：租户列优先，NULL 用配置默认。
     *
     * <p>租户是白名单表（无 tenant_id 列），getById 不会加租户条件，可直接按主键查。
     * 查不到或列为空时用全局默认；不因额度配置缺失阻断用户（额度是运营参数，非安全红线）。
     *
     * @param tenantId 租户 ID
     * @return 生效的日额度（>0）
     */
    private int resolveQuota(Long tenantId) {
        int fallback = properties.getToken().getDailyUserQuota();
        try {
            Tenant tenant = tenantRepository.getById(tenantId);
            if (tenant != null && tenant.getDailyTokenQuota() != null && tenant.getDailyTokenQuota() > 0) {
                return tenant.getDailyTokenQuota();
            }
        } catch (Exception e) {
            log.warn("租户额度读取失败，用全局默认：tenantId={} err={}",
                    tenantId, e.getClass().getSimpleName());
        }
        return fallback;
    }

    /** HASH 字段读取转 int：null/坏数据按 0。 */
    private int toInt(Object value) {
        if (value == null) {
            return 0;
        }
        try {
            return Math.toIntExact(Long.parseLong(value.toString()));
        } catch (Exception e) {
            return 0;
        }
    }

    /** 用户日账本 STRING 转 long：null/坏数据按 0。 */
    private long parseLong(String value) {
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 轮级用量快照（不可变载体）：汇总四列 + 每次调用明细 JSON 列表。 */
    public record UsageSnapshot(int inputTokens, int outputTokens, int totalTokens,
                                int modelCalls, List<String> callDetails) {
        /** 全零空快照：账本读失败时的降级返回。 */
        public static final UsageSnapshot EMPTY = new UsageSnapshot(0, 0, 0, 0, List.of());
    }

    /** 用户日额度判定结果。 */
    public record QuotaDecision(boolean allowed, long usedToday, int quota) {
    }
}
