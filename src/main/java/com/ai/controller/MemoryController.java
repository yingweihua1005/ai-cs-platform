package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.TenantContext;
import com.ai.dto.MemoryItemView;
import com.ai.service.LongTermMemoryService;
import com.ai.service.MemoryDeleteService;
import com.ai.service.MemoryQueryService;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 长期记忆只读查询入口（M2-f，查看界面的数据源）。
 *
 * <p><b>身份隔离</b>：tenant/user 一律从登录态 TenantContext 取，请求参数里的身份字段
 * 根本不存在——客户端无法越权查看或删除他人记忆。查询 GET + 合规删除 DELETE（2026-12-12）。
 *
 * @author ai-cs-platform
 */
@RestController
@RequestMapping("/api/memory")
@RequiredArgsConstructor
public class MemoryController {

    private final MemoryQueryService queryService;
    private final MemoryDeleteService deleteService;
    private final LongTermMemoryService memoryService;

    /**
     * 列出当前用户的长期记忆。
     *
     * @param sessionId 可选：传则标注该会话最近一轮的召回命中
     */
    @GetMapping
    public ResponseEntity<ApiResponse<List<MemoryItemView>>> list(
            @RequestParam(required = false) Long sessionId) {
        return ResponseEntity.ok(ApiResponse.success(queryService.listForCurrentUser(sessionId)));
    }

    /**
     * 删除单条长期记忆（合规删除，2026-12-12）。身份从 TenantContext 取，跨租户 id 返回 404。
     *
     * @param id 目标记忆 id
     * @return 本次实际删除条数（0=已删或幂等，1=本次删除）
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<Map<String, Integer>>> deleteOne(@PathVariable long id) {
        return ResponseEntity.ok(ApiResponse.success(Map.of("deleted", deleteService.deleteOne(id))));
    }

    /**
     * 全量清空当前用户长期记忆（合规删除，2026-12-12）。
     *
     * <p>范围只含长期记忆条目，不动 session_summary（会话存档）。
     *
     * @return 本次实际删除条数
     */
    @DeleteMapping
    public ResponseEntity<ApiResponse<Map<String, Integer>>> deleteAll() {
        return ResponseEntity.ok(ApiResponse.success(Map.of("deleted", deleteService.deleteAll())));
    }

    /**
     * 人工重放当前用户的 FAILED 记忆（V12 codex P1-6）：清退避、置 PENDING 供补偿任务下一轮捞起。
     *
     * <p>身份从 TenantContext 取（过滤器注入），不接受请求参数传 tenant/user。
     *
     * @return 本次重置条数
     */
    @PostMapping("/replay-failed")
    public ResponseEntity<ApiResponse<Map<String, Integer>>> replayFailed() {
        TenantContext.Identity identity = TenantContext.current();
        if (identity == null || identity.getTenantId() == null
                || identity.getUserId() == null || identity.getUserId().isBlank()) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        int reset = memoryService.replayFailed(identity.getTenantId(), identity.getUserId());
        return ResponseEntity.ok(ApiResponse.success(Map.of("reset", reset)));
    }
}
