package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.dto.VersionView;
import com.ai.service.RuntimeVersionService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 版本详情与双轮对照只接受轮次号和页码。鉴权、禁缓存与诊断后台同源。
 * @author ai-cs-platform
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/diagnostics/turns/{id}")
public class RuntimeVersionController {
    private final RuntimeVersionService service;

    /** @return 当前轮次的获准组件和调用证据，按需翻页 */
    @GetMapping("/versions")
    public ApiResponse<VersionView> versions(@PathVariable long id,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "30") int size) {
        return ApiResponse.success(service.read(id, null, page, size));
    }

    /** @return 可见轮次所引用的组件正文，禁止从请求指定摘要、租户或来源。 */
    @GetMapping("/component-content")
    public ApiResponse<com.ai.dto.ComponentView> content(@PathVariable long id,
            @RequestParam(required = false) Long against, @RequestParam String key) {
        return ApiResponse.success(service.content(id, against, key));
    }

    /** @param against 左侧基准轮次，路径中的 id 为待排查轮次 */
    @GetMapping("/version-diff")
    public ApiResponse<VersionView> compare(@PathVariable long id, @RequestParam long against,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "30") int size) {
        return ApiResponse.success(service.read(id, against, page, size));
    }
}
