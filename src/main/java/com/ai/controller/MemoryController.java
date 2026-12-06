package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.dto.MemoryItemView;
import com.ai.service.MemoryQueryService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 长期记忆只读查询入口（M2-f，查看界面的数据源）。
 *
 * <p><b>只读 + 身份隔离</b>：只有 GET；tenant/user 一律从登录态 TenantContext 取，
 * 请求参数里的身份字段根本不存在——客户端无法越权查看他人记忆。
 *
 * @author ai-cs-platform
 */
@RestController
@RequestMapping("/api/memory")
@RequiredArgsConstructor
public class MemoryController {

    private final MemoryQueryService queryService;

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
}
