package com.ai.repository;

import com.ai.entity.ChannelUserBinding;
import com.ai.mapper.ChannelUserBindingMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.LocalDateTime;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 渠道凭证 → 平台主账号绑定 repository（V7）。
 *
 * <p><b>职责</b>：把「凭证」稳定地映射到一个数字主账号。同凭证首次接入时
 * 从 {@link PlatformUserRepository} 分配主账号并插入绑定行；uk 冲突时回查
 * 胜者行，并回收本事务刚分配的孤儿主账号——保证多实例并发也只裂出一个号。
 *
 * <p><b>租户隔离</b>：tenant_id 由 MyBatis-Plus 拦截器从 TenantContext 注入，
 * 本类只写业务条件，不手拼租户列。调用方必须在渠道消费链路里（TenantContext 已设置）。
 *
 * @author ai-cs-platform
 */
@Repository
public class ChannelUserBindingRepository extends BaseRepository<ChannelUserBinding> {

    /** 竞态窗口读取重试次数：对方事务毫秒级提交，5 次 × 20ms = 100ms 足够覆盖真实场景。 */
    private static final int RACED_ROW_MAX_ATTEMPTS = 5;

    /** 主账号号源：绑定行创建时从这里分配全局唯一 id。 */
    private final PlatformUserRepository platformUserRepository;

    /** 自身代理：uk 冲突后的回查必须走代理，才能让 REQUIRES_NEW 生效（this 直调绕过代理）。 */
    private final ObjectProvider<ChannelUserBindingRepository> selfProvider;

    /**
     * 构造器：注入绑定表 mapper。
     *
     * @param mapper 绑定表对应的 MyBatis-Plus mapper
     */
    public ChannelUserBindingRepository(ChannelUserBindingMapper mapper,
                                        PlatformUserRepository platformUserRepository,
                                        ObjectProvider<ChannelUserBindingRepository> selfProvider) {
        super(mapper);
        this.platformUserRepository = platformUserRepository;
        this.selfProvider = selfProvider;
    }

    /**
     * 按渠道凭证查绑定行（租户条件由拦截器注入）。
     *
     * @param channel         渠道标识（wecom / app / web）
     * @param externalUserId  渠道凭证
     * @return 绑定行；未绑定返回 null
     */
    public ChannelUserBinding find(String channel, String externalUserId) {
        return getOne(new LambdaQueryWrapper<ChannelUserBinding>()
                .eq(ChannelUserBinding::getChannel, channel)
                .eq(ChannelUserBinding::getExternalUserId, externalUserId));
    }

    /**
     * 解析（必要时创建）凭证对应的平台主账号。
     *
     * <p>快路径：绑定行已存在 → 直接返回 user_id（同一凭证跨会话/跨端恒定）。
     * 慢路径：事务内分配主账号 + 插入绑定行；uk(tenant, channel, external_user_id)
     * 冲突说明另一实例正在创建同一绑定，回查胜者行并回收本事务分配的孤儿主账号。
     *
     * @param channel         渠道标识
     * @param externalUserId  渠道凭证
     * @return 平台主账号 ID（纯数字）
     */
    @Transactional(rollbackFor = Exception.class)
    public Long resolveOrCreate(String channel, String externalUserId) {
        // 1) 绝大多数消息命中已有绑定：一次 SELECT 返回，不碰号源
        ChannelUserBinding existing = find(channel, externalUserId);
        if (existing != null) {
            return existing.getUserId();
        }

        // 2) 首次接入：先占一个平台主账号号（DB 自增，多实例唯一），再插绑定行
        Long allocated = platformUserRepository.allocate();
        ChannelUserBinding binding = new ChannelUserBinding();
        binding.setChannel(channel);
        binding.setExternalUserId(externalUserId);
        binding.setUserId(allocated);
        binding.setCreatedAt(LocalDateTime.now());
        binding.setUpdatedAt(LocalDateTime.now());
        try {
            save(binding);
        } catch (DataIntegrityViolationException e) {
            // 并发首次接入：uk 冲突，胜者的绑定行可能在另一事务里尚未提交。
            // 本事务的 REPEATABLE-READ 快照看不到对方提交，必须用新事务回查。
            ChannelUserBinding raced = waitForRacedRow(channel, externalUserId);
            if (raced == null) {
                // 窗口内仍不可见：不吞异常，让上层如实失败（不做假成功）
                throw e;
            }
            // 回收本事务刚分配的主账号：号源是资产，并发败者不能泄漏一个号
            platformUserRepository.removeById(allocated);
            return raced.getUserId();
        }
        return allocated;
    }

    /**
     * 新事务回查胜者的绑定行（REQUIRES_NEW 才能看到对方刚提交的记录）。
     *
     * @param channel         渠道标识
     * @param externalUserId  渠道凭证
     * @return 胜者绑定行；重试窗口内不可见返回 null
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public ChannelUserBinding readRacedRow(String channel, String externalUserId) {
        return find(channel, externalUserId);
    }

    /**
     * 带短退避的回查编排：非事务方法，确保经 Spring 代理调用 readRacedRow。
     *
     * @param channel         渠道标识
     * @param externalUserId  渠道凭证
     * @return 胜者绑定行；窗口内不可见返回 null
     */
    private ChannelUserBinding waitForRacedRow(String channel, String externalUserId) {
        // 5 次 × 20ms：对方是毫秒级短事务，100ms 窗口足够覆盖真实提交延迟
        for (int attempt = 0; attempt < RACED_ROW_MAX_ATTEMPTS; attempt++) {
            ChannelUserBinding row = selfProvider.getObject().readRacedRow(channel, externalUserId);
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
}
