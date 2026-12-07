package com.ai.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 模型对话消息（OpenAI 兼容协议的最小单元）。
 *
 * <p>仅承载 role + content 两个字段：本项目 R1 阶段模型输入输出都是纯文本，
 * 不需要多模态 part。工具调用（Function Calling）的 tool_calls / tool 消息在
 * tasks 第 6 组接入，届时在本类扩展可选字段，不影响现有调用方。
 *
 * <p>role 取值遵循 OpenAI 约定：system / user / assistant / tool。
 *
 * @author ai-cs-platform
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ModelMessage {

    /** 角色：system / user / assistant。 */
    private String role;

    /** 文本内容。user 消息承载用户原文；&lt;user_input&gt; 结构隔离由 HarnessAgentRuntime.streamPrimary 统一包裹（见 UserInputTag），本类不重复包裹。 */
    private String content;

    /** 便捷构造：一条 user 消息。 */
    public static ModelMessage user(String content) {
        return new ModelMessage("user", content);
    }

    /** 便捷构造：一条 system 消息。 */
    public static ModelMessage system(String content) {
        return new ModelMessage("system", content);
    }
}
