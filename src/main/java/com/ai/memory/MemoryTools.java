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
     * 保存一条长期记忆：用户的稳定偏好、约束、画像事实。
     *
     * <p>不要保存订单号、单笔金额、手机号等临时或敏感信息——系统会自动拒绝这类内容。
     * 只在用户明确表达"记住/以后都这样"等稳定意图时调用。
     */
    @Tool(name = "memory_save", description =
            "保存用户的长期记忆（稳定偏好、约束、画像）。当用户明确表示希望以后都记住某件事时调用。"
                    + "禁止保存订单号、金额、手机号等临时或敏感信息（会被拒绝）。返回保存结果。")
    public String save(@ToolParam(name = "content", description = "要记住的稳定事实，一句话，不含 PII")
                       String content,
                       RuntimeContext ctx) {
        ToolIdentity identity = ToolIdentity.from(ctx);
        WriteResult result = memoryService.save(
                identity.tenantId(), identity.userId(), content, "MANUAL", identity.sessionIdAsLong());
        return switch (result) {
            case OK -> "已记住：" + content;
            case DEGRADED -> "已记录（向量化待完成，稍后生效）：" + content;
            case REJECTED_PII -> "无法记住该内容：包含订单号/金额/手机号等敏感或临时信息。";
            case REJECTED_EMPTY -> "内容为空，未保存。";
            case REJECTED_DISABLED -> "长期记忆功能当前未启用。";
        };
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
