package com.ai.dto;

import lombok.Data;

/**
 * 单次模型调用的 token 计量（tasks 3.4）。
 *
 * <p>对应 OpenAI 响应的 {@code usage} 对象。网关在流式结束时从最后一个
 * SSE 分片解析，非流式从响应体解析；计量进入轮次诊断，用于预算控制与成本核算。
 * 供应商可能不返回 usage（如部分流式实现），此时三个字段为 null，调用方需容忍。
 *
 * @author ai-cs-platform
 */
@Data
public class ModelUsage {

    /** 输入 token 数。 */
    private Long promptTokens;

    /** 输出 token 数。 */
    private Long completionTokens;

    /** 合计 token 数。 */
    private Long totalTokens;

    /*
     * ── 扩展字段（tasks 3.4）────────────────────────────────────────────
     * 前三个字段兼容旧 ModelGateway 的 OpenAI usage 解析口径（prompt_tokens 等）；
     * 下面四个对应 AgentScope SDK ChatUsage 的细分 token，进诊断明细供对账排障。
     * 全部可空：供应商不返回细分项时留 null，不伪造数字。
     */
    /** 命中缓存的输入 token（cached_tokens）。 */
    private Long cachedTokens;

    /** 推理过程消耗的 token（reasoning_tokens）。 */
    private Long reasoningTokens;

    /** 工具定义Prompt token（tool_use_prompt_tokens）。 */
    private Long toolUsePromptTokens;

    /** 缓存创建 token（cache_creation_tokens）。 */
    private Long cacheCreationTokens;
}
