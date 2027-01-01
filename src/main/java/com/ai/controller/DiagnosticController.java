package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.dto.DiagnosticView;
import com.ai.service.DiagnosticQueryService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 现有控制台的只读诊断路由。身份由 AuthFilter 注入，不能从请求参数指定。
 * @author ai-cs-platform
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/diagnostics")
public class DiagnosticController {
    private final DiagnosticQueryService service;

    /** 只返回当前登录主体的入口能力。 */
    @GetMapping("/available")
    public ApiResponse<Boolean> available() {
        return ApiResponse.success(service.available());
    }

    /** 按租户内全部普通会话聚合，关键词命中历史轮时返回该轮编号。 */
    @GetMapping("/sessions")
    public ApiResponse<List<DiagnosticView>> sessions(@RequestParam(required = false) Long sessionId,
            @RequestParam(required = false) Long turnId, @RequestParam(required = false) String status,
            @RequestParam(required = false) String q, @RequestParam(defaultValue = "7") int days,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(service.sessions(sessionId, turnId, status, q, days, page, size));
    }

    /** 单会话内按时间倒序分页。 */
    @GetMapping("/sessions/{id}/turns")
    public ApiResponse<List<DiagnosticView>> turns(@PathVariable long id,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(service.turns(id, page, size));
    }

    /** 按需读取本人模型节点，不把原文并入普通详情。 */
    @GetMapping("/turns/{id}/models/{seq}")
    public ApiResponse<com.fasterxml.jackson.databind.JsonNode> messages(@PathVariable long id, @PathVariable int seq) {
        return ApiResponse.success(service.messages(id, seq));
    }

    /** 先校验本人轮次，再定位会话任务。 */
    @GetMapping("/turns/{id}/distillation/models/{seq}")
    public ApiResponse<com.fasterxml.jackson.databind.JsonNode> distillationMessages(
            @PathVariable long id, @PathVariable int seq) {
        return ApiResponse.success(service.distillationMessages(id, seq));
    }

    /** 单轮诊断只读，不触发模型、检索或补写。 */
    @GetMapping("/turns/{id}")
    public ApiResponse<DiagnosticView> detail(@PathVariable long id) {
        return ApiResponse.success(service.detail(id));
    }
}
