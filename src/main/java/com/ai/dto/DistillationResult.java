package com.ai.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import lombok.Data;

/**
 * 会话蒸馏的结构化产出（M3）。
 *
 * <p>小模型被要求严格返回此 JSON 形状：{@code {"summary":"...","memories":[...]}}。
 * 代码侧用 Jackson 强绑定到本 DTO，字段缺失 / 条数超限 / 空 summary 一律判失败，
 * 不允许「模型没按格式返回就塞个占位继续」（与压缩守卫 G1 反模式同理）。
 *
 * @author ai-cs-platform
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class DistillationResult {

    /** 整段会话的结构化摘要（落 session_summary.summary_json）。 */
    private String summary;

    /** 0~3 条值得长期记住的稳定事实（走 M2 写路径入长期记忆）。 */
    private List<Memory> memories;

    /** 单条记忆：内容 + 类别（PREFERENCE / FACT 等，仅做审计分类，不影响写路径）。 */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Memory {
        private String content;
        private String kind;
    }
}
