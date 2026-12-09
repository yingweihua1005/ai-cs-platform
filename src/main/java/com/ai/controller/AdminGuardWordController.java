package com.ai.controller;

import com.ai.common.ApiResponse;
import com.ai.dto.GuardWordView;
import com.ai.service.GuardWordAdminService;
import com.ai.service.GuardWordLibraryService;
import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 敏感词库管理 API（守卫增强 D-GM-5，运营闭环的入口）。
 *
 * <p>能力对齐商用形态（design §6.2 运营闭环表）：词条 CRUD / 批量导入（每次改动版本 +1
 * 并写审计）/ 停用（误杀止血）/ 动作调整（误杀缓释）/ 版本历史 / 命中分布聚合查询。
 * 管理 UI 留 §10 前端组，本 API 是其唯一后端契约；热更新随每次改动自动发生（无需重启）。
 *
 * <p>对外契约（tasks 0.12 架构门禁）：词条列表/版本历史返回 {@link GuardWordView}
 * 只读视图，批量导入收 {@link GuardWordView.WordItem}——ORM 实体不出 service 层。
 *
 * <p>鉴权：非公开路径，走统一 AuthFilter 凭证校验（与其它 /api 端点同款）。
 * 多实例语义：改动落 MySQL 事实源 + Redis 广播，任意实例改词全部实例生效（轮询兜底）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/guard/words")
@RequiredArgsConstructor
public class AdminGuardWordController {

    /** 词库管理服务（写路径 + 审计 + 广播）。 */
    private final GuardWordAdminService adminService;

    /** 词库缓存服务（命中分布聚合，读路径）。 */
    private final GuardWordLibraryService libraryService;

    /**
     * 全量词条列表（含停用行，运营要看全貌）。
     *
     * @return 统一响应体，data 为词条视图数组（entity 不对外）
     */
    @GetMapping
    public ApiResponse<List<GuardWordView.Word>> listWords() {
        return ApiResponse.success(adminService.listWords());
    }

    /**
     * 新增词条：合法集校验 → 版本 +1 + 审计 → 落库 → 热更新广播。
     *
     * @param request 词条定义（category/word/matchMode/action/remark）
     * @return 统一响应体，data 为新词库版本号
     */
    @PostMapping("/add")
    public ApiResponse<Long> add(@RequestBody WordRequest request) {
        long version = adminService.addWord(request.getCategory(), request.getWord(),
                request.getMatchMode(), request.getAction(), request.getRemark(),
                request.getOperator());
        return ApiResponse.success(version);
    }

    /**
     * 批量导入词条：全量预校验（任何一条越集整体拒绝）→ 单版本落库 → 广播。
     * 已有同键词条幂等跳过，导入操作可安全重放。
     *
     * @param request 批量请求（words 数组 + changeDesc）
     * @return 统一响应体，data 为新词库版本号
     */
    @PostMapping("/batch")
    public ApiResponse<Long> batchImport(@RequestBody BatchRequest request) {
        long version = adminService.batchImport(request.getWords(), request.getChangeDesc(),
                request.getOperator());
        return ApiResponse.success(version);
    }

    /**
     * 停用词条（enabled=0，不删行留审计）：误杀止血路径。
     *
     * @param id 词条主键
     * @param operator 操作人（查询参数）
     * @return 统一响应体，data 为新词库版本号
     */
    @PostMapping("/{id}/disable")
    public ApiResponse<Long> disable(@PathVariable long id,
                                     @RequestParam(required = false) String operator) {
        return ApiResponse.success(adminService.disableWord(id, operator));
    }

    /**
     * 调整词条处置动作（BLOCK ↔ SUSPICIOUS）：误杀缓释路径。
     *
     * @param id 词条主键
     * @param request 动作调整请求（action + operator）
     * @return 统一响应体，data 为新词库版本号
     */
    @PostMapping("/{id}/action")
    public ApiResponse<Long> updateAction(@PathVariable long id, @RequestBody WordRequest request) {
        return ApiResponse.success(adminService.updateAction(id, request.getAction(),
                request.getOperator()));
    }

    /**
     * 版本审计历史（倒序，回滚排查用）。
     *
     * @param limit 条数上限（默认 20，硬顶 200）
     * @return 统一响应体，data 为版本审计视图数组（entity 不对外）
     */
    @GetMapping("/versions")
    public ApiResponse<List<GuardWordView.Version>> versions(
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.success(adminService.listVersions(limit));
    }

    /**
     * 命中分布聚合查询（运营「哪些词是真闸门 / 误杀率」视图的数据出口）。
     *
     * <p>按 (word, category, action) 维度组合聚合命中次数，支持时间范围与命中侧过滤
     * （design §6.2：每周命中分布查询 API）。
     *
     * @param since   起始时间（ISO 格式，如 2026-12-01T00:00:00）
     * @param until   结束时间（缺省 = 当前时间）
     * @param hitSide 命中侧过滤 INPUT/OUTPUT（缺省 = 全部）
     * @return 统一响应体，data 为聚合行数组（word/category/action/count）
     */
    @GetMapping("/hits")
    public ApiResponse<List<GuardWordLibraryService.WordHitAgg>> hits(
            @RequestParam String since,
            @RequestParam(required = false) String until,
            @RequestParam(required = false) String hitSide) {
        try {
            // 时间参数解析：坏格式映射为 400 语义（IllegalArgumentException 由全局异常处理兜底）
            LocalDateTime start = LocalDateTime.parse(since);
            LocalDateTime end = until == null || until.isBlank()
                    ? LocalDateTime.now() : LocalDateTime.parse(until);
            return ApiResponse.success(libraryService.aggregateHits(start, end, hitSide));
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("时间参数格式非法（需 ISO 格式，如 2026-12-01T00:00:00）");
        }
    }

    /** 单条新增/动作调整的请求体。 */
    @Data
    public static class WordRequest {
        /** 机审标签（content-political/porn/violence/abuse）。 */
        private String category;
        /** 词条文本。 */
        private String word;
        /** 匹配模式 EXACT/FUZZY。 */
        private String matchMode;
        /** 处置动作 BLOCK/SUSPICIOUS。 */
        private String action;
        /** 加词理由（审计）。 */
        private String remark;
        /** 操作人。 */
        private String operator;
    }

    /** 批量导入请求体（words 为词条业务字段项，ORM 实体不作请求体——tasks 0.12）。 */
    @Data
    public static class BatchRequest {
        /** 词条数组（WordItem：category/word/matchMode/action/remark）。 */
        private List<GuardWordView.WordItem> words;
        /** 批量改动摘要（审计）。 */
        private String changeDesc;
        /** 操作人。 */
        private String operator;
    }
}
