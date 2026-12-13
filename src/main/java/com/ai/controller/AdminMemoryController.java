package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.service.MemoryReindexService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 长期记忆运维端点（V12，codex P1-6）：ES 派生索引全量重建。
 *
 * <p>鉴权：非公开路径，走统一 AuthFilter 凭证校验（与 /api/admin/** 同款）。
 *
 * <p>多实例：重建任务内部加 Redis 分布式锁，多 Pod 同时触发只有一个执行，其余返回 -1。
 *
 * @author ai-cs-platform
 */
@RestController
@RequestMapping("/api/admin/memory")
@RequiredArgsConstructor
public class AdminMemoryController {

    /** ES 全量重建服务。 */
    private final MemoryReindexService reindexService;

    /**
     * 触发 ES 全量重建：从 MySQL 事实源重推 embed + upsert 到当前索引。
     *
     * <p>同步执行，返回成功重建条数；-1 表示已有实例在跑。重建不改 MySQL 状态，
     * 幂等可重放。失败条数通过 aics.memory.reindex.failed 指标暴露。
     *
     * @return data.reindexed = 成功条数（-1 表示被锁跳过）
     */
    @PostMapping("/reindex")
    public ResponseEntity<ApiResponse<Map<String, Integer>>> reindex() {
        int count = reindexService.reindexAll();
        return ResponseEntity.ok(ApiResponse.success(Map.of("reindexed", count)));
    }
}
