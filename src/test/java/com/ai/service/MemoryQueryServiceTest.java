package com.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ai.common.TenantContext;
import com.ai.dto.MemoryItemView;
import com.ai.entity.LongTermMemory;
import com.ai.entity.Turn;
import com.ai.memory.RecalledIdsCodec;
import com.ai.repository.LongTermMemoryRepository;
import com.ai.repository.TurnRepository;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 记忆查看查询的回归单测。
 *
 * <p>锁定 2026-12-07 的真实缺陷：recalledIdsOfLatestTurn 原用 getOne() + LIMIT 1，
 * TenantLineInnerInterceptor 改写 SQL 后 LIMIT 失效，同一会话多条 turn 触发
 * TooManyResultsException，导致查看面板 500。修复改为 list() + 取第一条后，
 * 多条 turn 场景必须取最新一轮（id 最大）的命中 id 且不抛异常。
 */
class MemoryQueryServiceTest {

    private TurnRepository turnRepository;
    private LongTermMemoryRepository memoryRepository;
    private MemoryQueryService service;

    @BeforeEach
    void setUp() {
        turnRepository = mock(TurnRepository.class);
        memoryRepository = mock(LongTermMemoryRepository.class);
        service = new MemoryQueryService(memoryRepository, turnRepository,
                new RecalledIdsCodec(new ObjectMapper()));
        TenantContext.set(1L, "1");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void multipleTurnsTakeLatestWithoutThrowing() {
        // 模拟 LIMIT 失效、list 返回多条 turn（id 倒序：92 最新，90 更旧）
        Turn latest = turn("92", "[7,6]");
        Turn older = turn("90", "[6]");
        when(turnRepository.list(any(Wrapper.class))).thenReturn(List.of(latest, older));
        when(memoryRepository.list(any(Wrapper.class))).thenReturn(List.of(memory(7L), memory(6L)));

        List<MemoryItemView> views = service.listForCurrentUser(36L);

        assertEquals(2, views.size());
        // 两条都在最新一轮 [7,6] 中命中
        assertTrue(views.stream().allMatch(MemoryItemView::isRecalled));
        assertEquals(List.of(7L, 6L), views.stream().map(MemoryItemView::getId).toList());
    }

    @Test
    void noTurnsOrNullRecalledReturnsNoHits() {
        when(turnRepository.list(any(Wrapper.class))).thenReturn(List.of());
        when(memoryRepository.list(any(Wrapper.class))).thenReturn(List.of(memory(7L)));

        List<MemoryItemView> views = service.listForCurrentUser(999L);

        assertEquals(1, views.size());
        assertTrue(views.stream().noneMatch(MemoryItemView::isRecalled));
    }

    private static Turn turn(String id, String recalledIds) {
        Turn t = new Turn();
        t.setId(Long.valueOf(id));
        t.setRecalledMemoryIds(recalledIds);
        return t;
    }

    private static LongTermMemory memory(long id) {
        LongTermMemory m = new LongTermMemory();
        m.setId(id);
        m.setContent("记忆-" + id);
        return m;
    }
}
