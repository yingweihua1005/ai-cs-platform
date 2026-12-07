package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 内容安全敏感词库词条（守卫增强 D-GM-5，表 {@code guard_word}）。
 *
 * <p>词条是运营资产：分类目管理、支持 EXACT/FUZZY 双匹配模式、处置动作可调
 * （BLOCK 硬红线 / SUSPICIOUS 进复核）、停用不删行（留审计）。每次改动都会把
 * {@code version} 推到词库新版本号，各实例据版本号做热更新失效判断。
 *
 * <p>字段与数据库表一一对应；{@code @Data} 消除 getter/setter 样板（与既有实体同款）。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("guard_word")
public class GuardWord {
    /** 主键，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 机审标签：content-political / content-porn / content-violence / content-abuse。 */
    private String category;

    /** 词条文本；模糊模式按小写/简体/去符号形态入库。 */
    private String word;

    /** 匹配模式：EXACT 精确 / FUZZY 模糊（对抗变体）。 */
    private String matchMode;

    /** 处置动作：BLOCK（命中即拦） / SUSPICIOUS（进复核）。 */
    private String action;

    /** 启用状态：1 启用 / 0 停用（停用即热更新摘除）。 */
    private Integer enabled;

    /** 所属词库版本号（热更新失效依据）。 */
    private Long version;

    /** 加词理由（审计）。 */
    private String remark;

    /** 操作人。 */
    private String createdBy;

    /** 创建时间。 */
    private LocalDateTime createdAt;

    /** 更新时间。 */
    private LocalDateTime updatedAt;
}
