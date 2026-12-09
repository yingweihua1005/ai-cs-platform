package com.ai.channel.wecom;

import com.ai.entity.ChannelIdentity;
import com.ai.entity.Session;
import com.ai.repository.ChannelIdentityRepository;
import com.ai.repository.ChannelUserBindingRepository;
import com.ai.repository.SessionRepository;
import java.time.LocalDateTime;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 企微渠道身份映射服务（tasks 7.4，wecom-channel spec「渠道身份与租户映射」）。
 *
 * <p><b>身份模型</b>（design.md §3）：「租户 + 渠道 + 外部用户（+群 chatid）→ 内部
 * user_id + session_id」。同一外部用户在群聊与单聊、在不同群都是不同的映射行
 * （uk(tenant_id, channel, external_user_id, external_chat_id)），因此会话天然隔离：
 * 单聊 external_chat_id=''，群聊 A 是 chatidA，群聊 B 是 chatidB——三行三个 session。
 *
 * <p><b>租户来源</b>：R1 单 Bot 单租户，租户 ID 由配置 {@code ai.cs.wecom.tenant-id}
 * 显式声明（StartupConfigValidator 启用时 fail-fast 校验非空且租户存在）。不做「默认租户」
 * 隐式回落：填错租户是配置事故，宁可启动失败也不静默写错租户的数据。
 *
 * <p><b>身份模型（V6 + V7 统一账号体系）</b>：{@code user_id} 是平台主账号 id（纯数字，
 * 由 {@code platform_user} 表自增分配，与订单库 customer_user_id 同一数字空间），
 * 不是渠道凭证的拼接。外部 userid 只作凭证留在 {@code external_user_id}，永不作业务主键。
 * 主账号由 {@code channel_user_binding} 按「租户 + 渠道 + 凭证」唯一绑定：
 * 同一企微人的单聊、群 A、群 B（乃至未来 App / Web）共用同一个数字主账号，
 * 只有 session 按会话上下文隔离——与京东 unionId / 微信 unionid 同构。
 * 这样换端、查订单/物流、MCP HMAC 验签全部用同一个数字主账号。
 *
 * <p><b>首次接入自动建号</b>（spec Scenario）：映射行不存在时先经绑定表解析/创建
 * 主账号（uk 冲突由绑定 repository 回查胜者并回收孤儿号），再新建会话，
 * 映射行携带 user_id + session_id 落库。映射行自身的 uk 冲突同样回查已有行
 * （与 TurnServiceImpl.submit 幂等键冲突回查同一模式）。
 *
 * <p><b>会话续接</b>（spec Scenario「跨实例身份一致」）：映射状态全在 MySQL，
 * 任意实例处理同一条外部身份都查到同一行、同一 session——无 JVM 内存状态，
 * 多实例天然一致。
 *
 * <p><b>为什么映射行直接携带 session_id 而不每次新建会话</b>：spec 要求「后续消息
 * 续接同一会话」——会话是外部身份的稳定属性，不是每条消息的属性。会话关闭后
 * 的重开策略 R1 不做（会话只建不关），留给 R2 转人工一起设计。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WecomIdentityService {

    /** 竞态窗口读取重试次数：对方事务毫秒级提交，5 次 × 20ms = 100ms 足够覆盖真实场景。 */
    private static final int RACED_ROW_MAX_ATTEMPTS = 5;

    /** 渠道标识：channel_identity.channel 与 channel_msg_dedup.channel 共用。 */
    public static final String CHANNEL_WECOM = "wecom";

    private final ChannelIdentityRepository identityRepository;
    private final SessionRepository sessionRepository;
    /** 渠道凭证 → 平台主账号的唯一绑定（一人一号，跨会话稳定）。 */
    private final ChannelUserBindingRepository bindingRepository;
    private final WecomPropertiesSupplier propertiesSupplier;

    /**
     * 自身代理（@Lazy 防循环依赖）：uk 冲突回查必须经代理调用才能让
     * {@code readRacedRow} 的 REQUIRES_NEW 生效（this 直调绕过事务代理）。
     */
    private final org.springframework.beans.factory.ObjectProvider<WecomIdentityService> selfProvider;

    /** 经代理调用自身方法（每次取最新代理，防代理替换后的陈旧引用）。 */
    private WecomIdentityService selfProxy() {
        return selfProvider.getObject();
    }

    /**
     * 解析（必要时创建）外部身份对应的内部用户与会话。
     *
     * <p><b>调用前置条件</b>：TenantContext 必须已由渠道消费路径设置为本 Bot 的租户
     * （MyBatis-Plus 租户拦截器从 TenantContext 读 tenantId 注入 SQL 条件；
     * 未设置时查询退化为无租户过滤——fail-closed 语义下这是上游 bug，本方法不兜底）。
     *
     * <p>流程：查映射 → 命中返回 → 未命中则事务内建号+建会话+建映射，uk 冲突回查。
     *
     * @param externalUserId 发送者企微 userid
     * @param chatId         群聊 chatid；单聊传空串
     * @param chatType       会话类型（single / group）
     * @return 内部用户 ID 与会话 ID
     */
    @Transactional(rollbackFor = Exception.class)
    public ResolvedIdentity resolveOrCreate(String externalUserId, String chatId, String chatType) {
        // 1) 先查既有映射：绝大多数消息走这条快路径，一次 SELECT 即返回
        Optional<ChannelIdentity> existing =
                identityRepository.getOneOpt(new ChannelIdentityQuery(externalUserId, chatId).toWrapper());
        if (existing.isPresent()) {
            ChannelIdentity row = existing.get();
            log.debug("渠道身份映射命中：external={} chat={} -> userId={} sessionId={}",
                    externalUserId, chatId, row.getUserId(), row.getSessionId());
            return new ResolvedIdentity(row.getUserId(), row.getSessionId());
        }

        // 2) 本会话首次接入：先经绑定表拿到「这个人」的数字主账号，再建新会话。
        //    关键：绑定按 (channel, external_user_id) 唯一，不含 chat——单聊/群 A/群 B
        //    会复用同一个主账号，只有 session 按 chat 隔离。绝不再用 external_user_id
        //    拼字符串，否则查订单/MCP HMAC 验签全部失效。
        Long mainUserId = bindingRepository.resolveOrCreate(CHANNEL_WECOM, externalUserId);
        String internalUserId = String.valueOf(mainUserId);
        Session session = new Session();
        // session.user_id 记内部用户 ID：turn/记忆等按该 ID 关联（租户拦截器自动注入 tenant_id）
        session.setUserId(internalUserId);
        // 标题首轮后可由上层更新；R1 渠道会话统一占位，避免依赖模型产出标题阻塞建号
        session.setTitle("企微会话");
        session.setStatus("ACTIVE");
        session.setCreatedAt(LocalDateTime.now());
        session.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(session);

        ChannelIdentity identity = new ChannelIdentity();
        identity.setChannel(CHANNEL_WECOM);
        identity.setExternalUserId(externalUserId);
        identity.setExternalChatId(chatId);
        identity.setChatType(chatType);
        identity.setUserId(internalUserId);
        identity.setSessionId(session.getId());
        identity.setCreatedAt(LocalDateTime.now());
        identity.setUpdatedAt(LocalDateTime.now());
        try {
            identityRepository.save(identity);
        } catch (DataIntegrityViolationException e) {
            // 并发首次接入：另一实例正在插入同一映射行（uk 冲突）。
            // 注意此时对方事务可能尚未提交，本事务（REPEATABLE-READ 快照读）回查
            // 大概率仍看不到对方的行——重试读必须在「新快照」下进行。
            // REQUIRES_NEW 开新事务读到最新已提交数据；若对方仍未提交则重试几次
            // （对方事务毫秒级提交，短退避足够）。本事务里建的 session 成为孤儿
            // （无映射指向，无害，靠后续清理任务回收）。
            ChannelIdentity row = waitForRacedRow(externalUserId, chatId);
            if (row != null) {
                // 并发败者：本事务建的 session 成了孤儿（uk 冲突行属于胜者，无映射指向，
                // 无害）。主账号不在这里回收——它由绑定表统一持有，胜者行指向的正是
                // 同一个绑定主账号（uk 保证），本事务没有额外分配号源。
                log.info("渠道身份映射并发建号，回查命中胜者行：external={} chat={} -> userId={} sessionId={}",
                        externalUserId, chatId, row.getUserId(), row.getSessionId());
                return new ResolvedIdentity(row.getUserId(), row.getSessionId());
            }
            // 重试窗口内仍查不到：极端异常（约束名不符/触发器/长事务），如实抛出让上层感知
            throw e;
        }
        log.info("渠道身份首次接入建号：external={} chat={} chatType={} -> userId={} sessionId={}",
                externalUserId, chatId, chatType, internalUserId, session.getId());
        return new ResolvedIdentity(internalUserId, session.getId());
    }

    /**
     * uk 冲突后的回查：用 REQUIRES_NEW 新事务读对方已提交的映射行，带短退避重试。
     *
     * <p><b>为什么必须 REQUIRES_NEW</b>：uk 冲突时对方事务往往尚未提交，而本方法
     * 处在 @Transactional 事务里，REPEATABLE-READ 快照在事务第一条查询时建立——
     * 同一事务里重试 SELECT 永远读同一快照，对方的提交对本事务不可见。
     * REQUIRES_NEW 挂起当前事务开新连接，新事务的快照在首查时建立，能读到
     * 「重试期间」提交的行。TenantContext 是 ThreadLocal，挂起/恢复同一线程
     * 不影响租户条件注入。
     *
     * <p><b>为什么带退避重试</b>：极端情况下对方事务提交慢于本实例的重试间隔，
     * 单次新事务读也可能扑空。对方事务是毫秒级短事务，最多 5 次 × 20ms 的
     * 短退避覆盖真实窗口，不会把故障拖成超时。
     *
     * @param externalUserId 企微 userid
     * @param chatId         群 chatid（单聊空串）
     * @return 对方已提交的映射行；重试窗口内仍不可见返回 null
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public ChannelIdentity readRacedRow(String externalUserId, String chatId) {
        return identityRepository.getOneOpt(new ChannelIdentityQuery(externalUserId, chatId).toWrapper())
                .orElse(null);
    }

    /**
     * 回查编排（非事务方法）：带短退避调用 {@link #readRacedRow}。
     *
     * <p><b>为什么用 self 注入而非 this 直调</b>：REQUIRES_NEW 的挂起/新开事务
     * 由 Spring 事务代理实现，this.readRacedRow() 直调会绕过代理、注解失效
     * （表现：回查仍在本事务快照下执行，永远读不到对方的提交）。构造器注入
     * 自身代理（@Lazy 防循环依赖），经代理调用注解才生效。
     *
     * @param externalUserId 企微 userid
     * @param chatId         群 chatid
     * @return 对方的映射行；窗口内不可见返回 null
     */
    private ChannelIdentity waitForRacedRow(String externalUserId, String chatId) {
        // 最多 5 次 × 20ms：对方事务毫秒级提交，100ms 窗口足够覆盖真实场景
        for (int attempt = 0; attempt < RACED_ROW_MAX_ATTEMPTS; attempt++) {
            ChannelIdentity row = selfProxy().readRacedRow(externalUserId, chatId);
            if (row != null) {
                return row;
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /**
     * 本 Bot 绑定的租户 ID（配置显式声明，见类注释「租户来源」）。
     *
     * @return 租户 ID
     */
    public Long tenantId() {
        return propertiesSupplier.tenantId();
    }

    /**
     * 渠道身份查询条件封装（tenant_id 由拦截器注入，这里只表达业务键）。
     */
    private record ChannelIdentityQuery(String externalUserId, String chatId) {
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ChannelIdentity> toWrapper() {
            return new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ChannelIdentity>()
                    .eq(ChannelIdentity::getChannel, CHANNEL_WECOM)
                    .eq(ChannelIdentity::getExternalUserId, externalUserId)
                    .eq(ChannelIdentity::getExternalChatId, chatId);
        }
    }

    /**
     * 解析结果：内部用户 ID + 绑定会话 ID（值对象，不可变）。
     *
     * @param userId    平台数字主账号 ID（platform_user.id，字符串形式，纯数字）
     * @param sessionId 绑定会话 ID（同一外部身份恒定）
     */
    public record ResolvedIdentity(String userId, Long sessionId) {
    }
}
