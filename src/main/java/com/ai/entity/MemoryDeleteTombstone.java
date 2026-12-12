package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 长期记忆删除墓碑（2026-12-12 合规删除，V10 迁移）。
 *
 * <p><b>作用</b>：记录用户删过的记忆内容哈希。写入路径（M2 工具 / M3 蒸馏）在落库前
 * 比对哈希，命中即拒写——否则用户删掉的偏好会在下次会话蒸馏时被原样写回，"删除"形同虚设。
 *
 * <p>唯一键 {@code uk_tombstone(tenant_id, user_id, content_hash)} 保证并发删除同一内容幂等；
 * 哈希覆盖租户与用户段，避免跨租户/跨用户误命中。只存哈希不存正文，符合"审计不留原文"的隐私要求。
 *
 * @author ai-cs-platform
 */
@Data
@TableName("memory_delete_tombstone")
public class MemoryDeleteTombstone {

    /** 墓碑 ID。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 租户 ID。 */
    private Long tenantId;

    /** 用户 ID。 */
    private String userId;

    /** 内容哈希：sha256(tenantId:userId:content.trim())，十六进制小写。 */
    private String contentHash;

    /** 删除时间。 */
    private LocalDateTime createdAt;
}
