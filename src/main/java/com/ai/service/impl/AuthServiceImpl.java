package com.ai.service.impl;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.entity.Account;
import com.ai.repository.AccountRepository;
import com.ai.service.AuthService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 认证服务实现：内部账号登录、凭证签发/校验/注销。
 *
 * <p><b>凭证存储为何放 Redis</b>（tasks 1.7 / 1.9）：多实例部署下，用户在 7070 登录、
 * 请求打到 7071 必须同样有效。凭证放 JVM 内存会导致换实例就掉登录态，因此统一放共享 Redis，
 * 带 TTL 自动过期。logout 直接删 key，所有实例立即生效。
 *
 * <p><b>口令安全</b>：只存 BCrypt 哈希（自带随机盐），比对用 {@code matches}，
 * 不存明文、不用可逆加密。口令错误与用户不存在返回同一个错误，不泄露账号存在性（tasks 1.8）。
 *
 * <p><b>凭证格式</b>：随机 32 字节 Base64URL，不含用户信息，避免被反解出身份；
 * Redis value 存 "tenantId|userId" 的紧凑串。
 *
 * <p>关键配置缺失时启动已由 StartupConfigValidator 拦截；本服务不静默降级。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {
    private static final String TOKEN_PREFIX = "eval.";
    private static final String SEPARATOR = ".";


    /** 凭证 Redis key 前缀，与平台其它键统一在 aics: 命名空间下。 */
    private static final String TOKEN_KEY_PREFIX = "aics:auth:token:";

    /** 凭证 TTL：8 小时，够一个工作日；到期需重新登录。 */
    private static final Duration TOKEN_TTL = Duration.ofHours(8);

    /** 安全随机源，用于生成不可预测的凭证。 */
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final AccountRepository accountRepository;

    private final StringRedisTemplate redisTemplate;

    private final AiCsProperties properties;
    private final com.ai.repository.EvalTrialRepository grants;
    /** 专用通道按次登录，缩短闲置令牌保留时间。 */
    private static final Duration EVAL_TOKEN_TTL = Duration.ofMinutes(10);

    /** BCrypt 编码器：只依赖 spring-security-crypto，不引入整套 Spring Security。 */
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    /**
     * 登录：校验账号口令，成功签发凭证。
     *
     * <p>口令错误与用户不存在走同一分支返回 UNAUTHORIZED，避免账号枚举攻击。
     * 租户 + 账号联合定位（uk(tenant_id, username)），跨租户同名账号互不影响。
     */
    @Override
    public String login(Long tenantId, String username, String password) {
        // 登录是公开端点，AuthFilter 不放身份；但租户拦截器会对 account 查询自动加
        // tenant_id 条件。因此这里把请求声明的 tenantId 临时写入上下文，让拦截器注入
        // 正确条件——既不绕过租户隔离，也能查到目标租户的账号。finally 必清理。
        Optional<Account> accountOpt;
        TenantContext.set(tenantId, username);
        try {
            accountOpt = accountRepository.getOneOpt(
                    new LambdaQueryWrapper<Account>()
                            .eq(Account::getTenantId, tenantId)
                            .eq(Account::getUsername, username));
        } finally {
            TenantContext.clear();
        }

        // 登录端点没有协议选择参数，只允许专用租户的授权账号使用评测凭证。
        var evaluation = properties.getEvaluation();
        boolean dedicatedAccount = evaluation.reserved(tenantId);
        if (accountOpt.isEmpty()
                || !passwordEncoder.matches(password, accountOpt.get().getPasswordHash())
                || !(dedicatedAccount ? "EVAL_ONLY" : "ACTIVE").equals(accountOpt.get().getStatus())) {
            log.warn("登录失败：tenantId={}", tenantId);
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }

        if (dedicatedAccount) {
            if (!evaluation.accepts(tenantId, accountOpt.get().getId().toString())) {
                throw new BizException(ErrorCode.FORBIDDEN);
            }
            TenantContext.set(tenantId, Long.toString(evaluation.getAccountId()));
            try {
                if (!grants.active(evaluation)) {
                    throw new BizException(ErrorCode.FORBIDDEN);
                }
            } finally {
                TenantContext.clear();
            }
        }
        String token = (dedicatedAccount ? TOKEN_PREFIX + evaluation.getGrantVersion() + SEPARATOR : "") + generateToken();
        String value = tenantId + "|" + accountOpt.get().getId();
        redisTemplate.opsForValue().set(tokenKey(token), value, dedicatedAccount ? EVAL_TOKEN_TTL : TOKEN_TTL);
        log.info("登录成功：tenantId={} accountId={}", tenantId, accountOpt.get().getId());
        return token;
    }

    /**
     * 校验凭证并解析身份。
     */
    @Override
    public Identity resolve(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        var eval = properties.getEvaluation();
        // 授权切换后旧令牌不可继续使用，关闭评测也不得转为普通登录。
        boolean dedicated = token.startsWith(TOKEN_PREFIX);
        boolean currentGrant = eval.isEnabled() && token.startsWith(TOKEN_PREFIX + eval.getGrantVersion() + SEPARATOR);
        if (dedicated && !currentGrant) {
            return null;
        }
        String value = redisTemplate.opsForValue().get(tokenKey(token));
        if (value == null) {
            return null;
        }
        int sep = value.indexOf('|');
        if (sep <= 0) {
            // 凭证 value 格式异常：fail-closed，视为无效，不猜身份
            log.error("凭证格式异常，拒绝解析");
            return null;
        }
        try {
            Long tenantId = Long.valueOf(value.substring(0, sep));
            String userId = value.substring(sep + 1);
            // 前缀只用于选择 Redis 命名空间，仍以共享存储的身份复核通道。
            if (dedicated ? !eval.accepts(tenantId, userId) : eval.reserved(tenantId)) {
                return null;
            }
            return new Identity(tenantId, userId);
        } catch (NumberFormatException e) {
            log.error("凭证 value 中 tenantId 非法，拒绝解析");
            return null;
        }
    }

    /**
     * 注销：删除 Redis 凭证，所有实例立即失效。
     */
    @Override
    public void logout(String token) {
        if (token != null && !token.isBlank()) {
            redisTemplate.delete(tokenKey(token));
            log.info("凭证已注销");
        }
    }

    /** 生成不可预测的凭证：32 字节安全随机 + Base64URL 编码。 */
    private String generateToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 凭证 Redis key：统一前缀，便于键空间隔离与批量清理。 */
    private String tokenKey(String token) {
        // 原 Redis 中的普通入口即使是旧版本也不能解析评测令牌。
        return (token.startsWith(TOKEN_PREFIX) ? "aics:eval:token:" : TOKEN_KEY_PREFIX) + token;
    }
}
