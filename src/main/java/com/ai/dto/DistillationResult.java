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

    /**
     * 单条记忆：内容 + 类别（PREFERENCE / FACT 等，仅做审计分类，不影响写路径）
     * + 可选的更正引用（V12：模型识别本条覆盖了某条已有记忆时给出其 id）。
     */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Memory {
        private String content;
        private String kind;

        /**
         * 被本条覆盖的旧记忆 ID（V12 更正语义）。
         *
         * <p>由蒸馏 prompt 在同义覆盖时给出。模型可能幻觉出不存在的 id，代码侧会做归属校验
         * （见 LongTermMemoryService#supersede），无效引用被忽略，绝不影响新条写入。
         */
        private Long supersedesId;
    }
}
