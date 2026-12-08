package com.ai.dto;

import java.time.LocalDateTime;
import java.util.List;
import lombok.Data;

/**
 * 敏感词库管理端只读视图（tasks 0.12 架构门禁配套）：
 * /api/admin/guard/words 全量列表与版本审计历史的对外契约。
 *
 * <p><b>为什么需要它</b>（CONSTITUTION §7.1「entity 不对外」）：此前管理端点直接把
 * {@code GuardWord}/{@code GuardWordVersion} 实体序列化出站。管理端 CRUD 场景合理需要
 * 全字段（运营要看全貌、审计要查 createdBy），故字段与实体 1:1——但契约由本类显式声明，
 * 实体后续加内部字段（如运营扩展列）不经评审不会自动泄漏到 HTTP。
 *
 * <p><b>入站同步收口</b>：批量导入请求体原为 {@code List<GuardWord>}（把 ORM 实体
 * 当请求 DTO 用，反序列化攻击面大——任何实体字段都能被请求赋值），同批改为
 * {@code GuardWordItem}，service 层转换后落库。
 *
 * @author ai-cs-platform
 */
@Data
public class GuardWordView {

    // ==================== 词条全量列表（含停用行） ====================

    /** 词条列表行：与 GuardWord 实体字段 1:1（管理端需要全貌与审计信息）。 */
    @Data
    public static class Word {
        /** 词条主键。 */
        private Long id;
        /** 机审标签。 */
        private String category;
        /** 词条文本。 */
        private String word;
        /** 匹配模式 EXACT/FUZZY。 */
        private String matchMode;
        /** 处置动作 BLOCK/SUSPICIOUS。 */
        private String action;
        /** 启用状态（1 启用 / 0 停用）。 */
        private Integer enabled;
        /** 词库版本号（最后修改所在版本）。 */
        private Long version;
        /** 加词理由（审计）。 */
        private String remark;
        /** 创建人。 */
        private String createdBy;
        /** 创建时间。 */
        private LocalDateTime createdAt;
        /** 更新时间。 */
        private LocalDateTime updatedAt;
    }

    /** 版本审计行：与 GuardWordVersion 实体字段 1:1。 */
    @Data
    public static class Version {
        /** 审计行主键。 */
        private Long id;
        /** 词库版本号。 */
        private Long version;
        /** 改动摘要。 */
        private String changeDesc;
        /** 操作人。 */
        private String createdBy;
        /** 时间。 */
        private LocalDateTime createdAt;
    }

    /** 批量导入/单条操作的词条载荷：只收业务字段，id/version/createdBy 等由服务端定。 */
    @Data
    public static class WordItem {
        /** 机审标签（合法集外拒绝）。 */
        private String category;
        /** 词条文本。 */
        private String word;
        /** 匹配模式 EXACT/FUZZY。 */
        private String matchMode;
        /** 处置动作 BLOCK/SUSPICIOUS。 */
        private String action;
        /** 加词理由（审计，可为空）。 */
        private String remark;
    }

    /**
     * 实体 → 视图装配（词条）。
     *
     * @param g ORM 实体
     * @return 视图；null 安全（返回 null 交由列表过滤）
     */
    public static Word from(com.ai.entity.GuardWord g) {
        if (g == null) {
            return null;
        }
        Word w = new Word();
        w.setId(g.getId());
        w.setCategory(g.getCategory());
        w.setWord(g.getWord());
        w.setMatchMode(g.getMatchMode());
        w.setAction(g.getAction());
        w.setEnabled(g.getEnabled());
        w.setVersion(g.getVersion());
        w.setRemark(g.getRemark());
        w.setCreatedBy(g.getCreatedBy());
        w.setCreatedAt(g.getCreatedAt());
        w.setUpdatedAt(g.getUpdatedAt());
        return w;
    }

    /**
     * 实体 → 视图装配（版本审计行）。
     *
     * @param v ORM 实体
     * @return 视图；null 安全
     */
    public static Version from(com.ai.entity.GuardWordVersion v) {
        if (v == null) {
            return null;
        }
        Version r = new Version();
        r.setId(v.getId());
        r.setVersion(v.getVersion());
        r.setChangeDesc(v.getChangeDesc());
        r.setCreatedBy(v.getCreatedBy());
        r.setCreatedAt(v.getCreatedAt());
        return r;
    }

    /** 实体列表 → 视图列表。 */
    public static List<Word> fromWords(List<com.ai.entity.GuardWord> list) {
        return list.stream().map(GuardWordView::from).toList();
    }

    /** 版本实体列表 → 视图列表。 */
    public static List<Version> fromVersions(List<com.ai.entity.GuardWordVersion> list) {
        return list.stream().map(GuardWordView::from).toList();
    }
}
