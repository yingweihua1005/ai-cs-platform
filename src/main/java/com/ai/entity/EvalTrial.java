package com.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Data;
import lombok.ToString;

/**
 * 单轮试次绑定。轮次引用仅在受理事务占位阶段允许为空。
 * @author ai-cs-platform
 */
@Data
public class EvalTrial {
    /** 自增行号。 */
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 专用租户。 */
    private Long tenantId;
    /** 认证账号。 */
    private String userId;
    /** 评测项目。 */
    private String projectKey;
    /** 目标。 */
    private String targetKey;
    /** 主体别名。 */
    private String principalRef;
    /** 授权代次。 */
    private Long grantVersion;
    /** 运行批次。 */
    private String runId;
    /** 幂等试次。 */
    private String trialId;
    /** 核对一致的冻结摘要。 */
    private String manifestDigest;
    /** 输入摘要。 */
    private String questionDigest;
    /** 轮次。 */
    private Long turnId;
    /** 会话。 */
    private Long sessionId;
    /** 执行编号。 */
    private String executionId;
    /** 取得终态的时间 UTC。 */
    private java.time.LocalDateTime terminalAt;
    /** 实际终态。 */
    private String terminalStatus;
    /** 未封存事实，禁止直接通过接口输出。 */
    @ToString.Exclude
    private byte[] terminalFacts;
    /** 受理时的部署环境。 */
    private String admittedEnvironment;
    /** 受理时的构建摘要。 */
    private String admittedBuild;
    /** 回执原文字节。 */
    @ToString.Exclude
    private byte[] receiptRaw;
    /** 回执认证码。 */
    @ToString.Exclude
    private String proof;
    /** 封存失败次数。 */
    private Integer sealAttempts;
    /** 待签发事实在业务提交后才可见，使用 UTC。 */
    private java.time.LocalDateTime nextSealAt;
    /** 密钥代号。 */
    private String keyId;
    /** 失效时间 UTC。 */
    private java.time.LocalDateTime expiresAt;
}
