package com.ai.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 一次模型调用的汇总结果（流式收敛后的终态）。
 *
 * <p>网关把流式增量逐片推给调用方后，最终返回本对象作为该次调用的完整结果：
 * 完整文本用于落库与答复，usage 用于计量，finishReason 用于诊断。
 *
 * @author ai-cs-platform
 */
@Data
@AllArgsConstructor
public class ModelCallResult {

    /** 拼接后的完整答复文本。 */
    private String text;

    /** token 计量；供应商未返回时为 null。 */
    private ModelUsage usage;

    /** 结束原因：stop / length / content_filter 等。 */
    private String finishReason;
}
