package com.ai.service;

import com.ai.common.TenantContext;
import com.ai.dto.MemoryItemView;
import com.ai.entity.LongTermMemory;
import com.ai.entity.Turn;
import com.ai.memory.RecalledIdsCodec;
import com.ai.repository.LongTermMemoryRepository;
import com.ai.repository.TurnRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 长期记忆只读查询（M2-f，查看界面数据源）。
 *
 * <p><b>越权防线</b>：tenant 来自 TenantContext（过滤器注入，不可伪造），user 也只取
 * TenantContext 的当前用户；**不接受请求参数传入 tenant/user**——客户端传了也忽略。
 * 租户条件同时由 MyBatis-Plus 拦截器在 SQL 层再兜一道，双保险。
 *
 * <p><b>命中标注</b>：传 sessionId 时，取该会话最近一轮的 recalled_memory_ids 标出
 * "本轮召回命中"；不传则全部 false（只列记忆）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryQueryService {

    private final LongTermMemoryRepository memoryRepository;
    private final TurnRepository turnRepository;
    private final RecalledIdsCodec codec;

    /** 查询当前用户的长期记忆列表（按创建时间倒序）。 */
    public List<MemoryItemView> listForCurrentUser(Long sessionId) {
        TenantContext.Identity identity = TenantContext.current();
        if (identity == null) {
            // fail-closed：无身份不返回任何记忆（正常请求不会走到这里，过滤器已挡）
            log.warn("记忆查询无身份上下文，返回空列表");
            return List.of();
        }
        List<LongTermMemory> memories = memoryRepository.list(Wrappers.<LongTermMemory>lambdaQuery()
                .eq(LongTermMemory::getUserId, identity.getUserId())
                .orderByDesc(LongTermMemory::getCreatedAt));

        Set<Long> recalled = sessionId == null ? Set.of() : recalledIdsOfLatestTurn(sessionId, identity);
        return memories.stream()
                .map(m -> new MemoryItemView(m.getId(), m.getContent(), m.getSource(), m.getStatus(),
                        m.getExpiresAt(), m.getCreatedAt(), m.getEmbeddingStatus(),
                        m.getEmbeddingModel(), recalled.contains(m.getId())))
                .toList();
    }

    /** 取会话最近一轮的召回命中 id（限定当前用户+租户，防跨会话越权读取）。 */
    private Set<Long> recalledIdsOfLatestTurn(long sessionId, TenantContext.Identity identity) {
        Turn latest = turnRepository.getOne(new LambdaQueryWrapper<Turn>()
                .eq(Turn::getSessionId, sessionId)
                .eq(Turn::getUserId, identity.getUserId())
                .orderByDesc(Turn::getId)
                .last("LIMIT 1"));
        if (latest == null || latest.getRecalledMemoryIds() == null) {
            return Set.of();
        }
        return new HashSet<>(codec.decode(latest.getRecalledMemoryIds()));
    }
}
