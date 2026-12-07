package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 词库版本审计行（表 {@code guard_word_version}）。
 *
 * <p>每次词库改动（增/删/改/停用）都会新增一行：版本号 +1 并记录改动摘要与操作人，
 * 是"误杀回滚"的审计依据——运营可以从版本历史找回改动前的词条状态。
 * {@code uk(version)} 保证版本号全局唯一，也是多实例热更新的失效判断依据。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("guard_word_version")
public class GuardWordVersion {
    /** 主键，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 词库版本号（每次改动 +1，全局唯一）。 */
    private Long version;

    /** 本次改动摘要（审计回滚依据）。 */
    private String changeDesc;

    /** 操作人。 */
    private String createdBy;

    /** 创建时间。 */
    private LocalDateTime createdAt;
}
