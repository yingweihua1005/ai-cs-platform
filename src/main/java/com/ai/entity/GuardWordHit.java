package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 词库命中共表行（表 {@code guard_word_hit}）。
 *
 * <p>为什么需要这张表：Micrometer 指标是实例级的，多 Pod 部署下跨实例聚合必须落共享存储
 * （多实例商规）。运营的「每周命中分布」（哪些词是真闸门、误杀率如何）以本表为数据源，
 * 聚合查询 API 按类目/词条/时间分组统计。
 *
 * <p>词条文本冗余存储：词条可能随后被删除或修改，命中记录仍需可读可审计。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("guard_word_hit")
public class GuardWordHit {
    /** 主键，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 命中的词条文本（冗余，词条删除后命中记录仍可读）。 */
    private String word;

    /** 机审标签。 */
    private String category;

    /** 命中时的处置动作快照。 */
    private String action;

    /** 命中时的匹配模式快照。 */
    private String matchMode;

    /** 命中轮次（输入侧与输出复检侧都有值）。 */
    private Long turnId;

    /** 命中侧：INPUT 输入侧 / OUTPUT 输出复检侧。 */
    private String hitSide;

    /** 命中时间（每周分布聚合的分组依据）。 */
    private LocalDateTime createdAt;
}
