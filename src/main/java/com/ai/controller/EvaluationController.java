package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.dto.TurnSubmitRequest;
import com.ai.service.EvaluationService;
import com.ai.service.TurnService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 仅专用部署注册，复用分离式轮次路径。
 * @author ai-cs-platform
 */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "ai.cs.evaluation", name = "enabled", havingValue = "true")
public class EvaluationController {
    private final EvaluationService evaluation;
    private final TurnService turns;

    /** 返回当前授权主体下的真实运行清单。 */
    @GetMapping("/api/evaluation/manifest")
    public ApiResponse<Map<String, String>> manifest() {
        return ApiResponse.success(evaluation.manifest());
    }

    /** 受理状态使用独立响应头，错误信封仍保持 data 为空。 */
    @PostMapping(value = "/api/turns", headers = "X-AQP-Protocol")
    public ApiResponse<Map<String, Object>> submit(@Valid @RequestBody TurnSubmitRequest request,
            @RequestHeader("X-AQP-Run-Id") String run, @RequestHeader("X-AQP-Trial-Id") String trial,
            @RequestHeader("X-AQP-Manifest-Digest") String digest, HttpServletResponse response) {
        response.setHeader("X-AQP-Acceptance", "UNKNOWN");
        return ApiResponse.success(evaluation.submit(request, run, trial, digest,
                state -> response.setHeader("X-AQP-Acceptance", state), turns));
    }

    /** 提交结果不明时只读核对原试次。 */
    @GetMapping("/api/evaluation/trials/{trial}")
    public ApiResponse<Map<String, String>> lookup(@PathVariable String trial) {
        return ApiResponse.success(evaluation.lookup(trial));
    }

    /** 未完成时提供有界退避提示。 */
    @GetMapping("/api/evaluation/turns/{turn}/evidence")
    public ResponseEntity<ApiResponse<Map<String, String>>> evidence(@PathVariable long turn,
            @RequestParam String trialId) {
        var data = evaluation.evidence(trialId, turn);
        return "PENDING".equals(data.get("state"))
                ? ResponseEntity.accepted().header("Retry-After", "1").body(ApiResponse.success(data))
                : ResponseEntity.ok(ApiResponse.success(data));
    }
}
