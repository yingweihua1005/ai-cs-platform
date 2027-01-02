package com.ai.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 每个租户每轮只有一份执行绑定，数据库生成主键，禁止向接口直接返回。
 * @author ai-cs-platform
 */
@Data
@TableName("turn_version_binding")
public class VersionBinding {
    private Long id;
    private Long tenantId;
    private Long turnId;
    private Long snapshotId;
    private String executionId;
    private String coverage;
    /** 仅评测轮次记录执行当时普通装配的摘要，禁止按读取时的实例回填。 */
    private String pairedManifestId;
}
