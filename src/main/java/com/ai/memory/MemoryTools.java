package com.ai.memory;

import com.ai.config.AiCsProperties;
import com.ai.entity.LongTermMemory;
import com.ai.memory.EmbeddingClient;
import com.ai.memory.EsLtmStore;
import com.ai.service.LongTermMemoryService;
import com.ai.service.LongTermMemoryService.WriteResult;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 平台自研长期记忆工具（M2，方案 D2=C 替换）：替代 SDK 文件式 memory_save / memory_search。
 *
 * <p><b>越权防线</b>：tenant/user **不接受模型传参**——一律从 {@link RuntimeContext} 取
 * （由 HarnessAgentRuntime 用真实登录身份构造）。模型即使伪造 user_id 参数也无效，
 * 因为工具签名里根本没有这个参数（SDK 自动注入 RuntimeContext）。
 *
 * <p><b>与 SDK 记忆的关系</b>：HarnessAgent 装配时已 {@code disableMemoryTools()+disableMemoryHooks()}，
 * SDK 文件记忆（MEMORY.md）不再注入；本工具是唯一记忆写入口。filesystem 仍保留（workspace 通道）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MemoryTools {

    private final LongTermMemoryService memoryService;
    private final EmbeddingClient embeddingClient;
    private final EsLtmStore esLtmStore;
    private final AiCsProperties properties;

    /**
     * 保存一条长期记忆：从对话中提炼出的、可跨会话复用的稳定偏好、约束或画像事实。
     *
     * <p><b>触发语义</b>：由模型自主判断，<b>无需用户明确说「记住」</b>——真实客服交互中用户
     * 几乎不会下这类指令，稳定事实通常藏在自我介绍、习惯描述、反复出现的规格偏好里。
     * 口径与 M3 会话蒸馏的提炼 prompt 保持一致（见 SessionDistillationService）。
     *
     * <p><b>不写边界</b>：一次性问答、寒暄、带时间限定的临时安排（今天/这周/本次）、
     * 订单号/单笔金额/手机号等临时或敏感信息。其中 PII 由 LongTermMemoryService 正则硬拒写，
     * 其余为提示词软约束（见 SYSTEM_PROMPT）；临时信息目前无代码侧硬防线，属已知边界。
     */
    @Tool(name = "memory_save", description =
            "保存用户的长期记忆（稳定偏好、约束、画像）。从对话中识别出可跨会话复用的稳定信息时主动调用，"
                    + "无需用户明确说「记住」。一次性问答、寒暄、带时间限定的临时任务（今天/这周/本次）、"
                    + "订单号/金额/手机号等临时或敏感信息不要写入（PII 会被代码拒绝）。返回保存结果。")
    public String save(@ToolParam(name = "content", description = "提炼出的稳定事实，一句话，不含 PII 与临时信息")
                       String content,
                       RuntimeContext ctx) {
        // 身份一律取自 RuntimeContext（平台注入）：工具签名不暴露 tenant/user 参数，模型无法伪造
        ToolIdentity identity = ToolIdentity.from(ctx);
        // source=MANUAL 标识「对话中模型实时写入」，与 M3 蒸馏的 DISTILL 共用同一条写路径。
        // V12 修正：MANUAL 只有 sessionId，写 sourceSessionId；不再把 sessionId 误塞进 sourceTurnId。
        WriteResult result = memoryService.save(
                identity.tenantId(), identity.userId(), content, "MANUAL", null,
                identity.sessionIdAsLong(), "MODEL_INFERRED", "GLOBAL", null);
        switch (result) {
            case OK:
                return "已记住：" + content;
            case DEGRADED:
                return "已记录（向量化待完成，稍后生效）：" + content;
            case REJECTED_PII:
                return "无法记住该内容：包含订单号/金额/手机号等敏感或临时信息。";
            case REJECTED_EMPTY:
                return "内容为空，未保存。";
            case REJECTED_DISABLED:
                return "长期记忆功能当前未启用。";
            // 用户曾主动删除过该内容（墓碑）：尊重删除意愿，不提示可重试
            case REJECTED_DELETED:
                return "该内容此前已被用户删除，不再保存。";
            // V12 去重：同内容已存在，不再新增一条（重复蒸馏/重复写入）
            case REJECTED_DUPLICATE:
                return "该内容已记住，无需重复保存。";
            default:
                throw new IllegalStateException("未知的记忆保存状态");
        }
    }

    /**
     * 检索当前用户的长期记忆（语义检索，按相关度排序）。
     *
     * <p>每轮系统已自动注入相关记忆，此工具供模型在需要更多记忆时主动查询。
     */
    @Tool(name = "memory_search", description =
            "语义检索当前用户的长期记忆。当回答需要回忆用户过去说过的稳定偏好、但自动注入的记忆不够时调用。"
                    + "返回按相关度排序的记忆内容列表。", readOnly = true)
    public String search(@ToolParam(name = "query", description = "查询内容，自然语言") String query,
                         RuntimeContext ctx) {
        ToolIdentity identity = ToolIdentity.from(ctx);
        AiCsProperties.Memory cfg = properties.getMemory();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return "长期记忆功能当前未启用。";
        }
        try {
            float[] vector = embeddingClient.embed(query);
            List<Long> ids = esLtmStore.search(identity.tenantId(), identity.userId(),
                    vector, cfg.getTopK());
            List<LongTermMemory> memories = memoryService.getByIds(
                    ids, identity.tenantId(), identity.userId());
            if (memories.isEmpty()) {
                return "没有找到相关记忆。";
            }
            return memories.stream()
                    .map(m -> "- " + m.getContent())
                    .collect(Collectors.joining("\n"));
        } catch (Exception e) {
            log.warn("memory_search 降级：{}", e.getMessage());
            return "记忆检索暂时不可用。";
        }
    }
}
