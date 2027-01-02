package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.dto.ComponentView;
import com.ai.dto.VersionCatalog;
import com.ai.dto.VersionCatalog.Page;
import com.ai.service.VersionCatalogService;
import com.ai.service.VersionEvaluationService;
import com.ai.dto.VersionEvaluation;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 静态装配浏览与运行追溯共用现有诊断认证通道。无会话状态，未授权不返回清单。
 * @author ai-cs-platform
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/diagnostics/versions")
public class VersionCatalogController {
    private final VersionCatalogService service;
    private final VersionEvaluationService evaluations;

    /** @return 本租户已观察到的版本，可按指定组件修订反查。 */
    @GetMapping
    public ApiResponse<Page<VersionCatalog.Snapshot>> snapshots(@RequestParam(required = false) String key,
            @RequestParam(required = false) String digest, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "15") int size) {
        return ApiResponse.success(service.snapshots(key, digest, page, size));
    }

    /** @return 组件历史，默认按组件键分组排序。 */
    @GetMapping("/components")
    public ApiResponse<Page<VersionCatalog.Revision>> components(@RequestParam(required = false) String key,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(service.revisions(key, page, size));
    }

    /** @return 版本详情或双侧配置差异。 */
    @GetMapping("/{id}")
    public ApiResponse<VersionCatalog.Detail> detail(@PathVariable long id,
            @RequestParam(required = false) Long against, @RequestParam(required = false) String key,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int size) {
        return ApiResponse.success(service.detail(id, against, key, page, size));
    }

    /** @return 逐项复核正文访问权限后的受控内容。 */
    @GetMapping("/{id}/content")
    public ApiResponse<ComponentView> content(@PathVariable long id, @RequestParam String key,
            @RequestParam(required = false) Long against) {
        return ApiResponse.success(service.content(id, against, key));
    }

    /** @return 运行记录，可筛选实际使用该组件的轮次。 */
    @GetMapping("/{id}/runs")
    public ApiResponse<Page<VersionCatalog.Run>> runs(@PathVariable long id,
            @RequestParam(required = false) String key, @RequestParam(defaultValue = "false") boolean used,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(service.runs(id, key, used, page, size));
    }

    /** @return 普通版本对应的配套评测，只投影当前授权范围内的批次。 */
    @GetMapping("/{id}/evaluations")
    public ApiResponse<VersionEvaluation.History> evaluations(@PathVariable long id,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "15") int size) {
        return ApiResponse.success(evaluations.history(id, page, size));
    }

    /** @return 与实际执行一一核对后的工作台首判，可同时比较两个批次。 */
    @GetMapping("/{id}/evaluations/{run}")
    public ApiResponse<VersionEvaluation.Report> report(@PathVariable long id, @PathVariable UUID run,
            @RequestParam(required = false) Long against, @RequestParam(required = false) UUID baseline) {
        return ApiResponse.success(evaluations.report(id, run, against, baseline));
    }
}
