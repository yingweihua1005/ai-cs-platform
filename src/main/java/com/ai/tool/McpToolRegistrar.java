package com.ai.tool;

import com.ai.config.McpClientRegistry;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 主 Agent 与领域 Agent 的统一装配入口。只在启动期向尚未发布的 Toolkit 写入工具，
 * 冲突检查和身份包装均基于同一份 SDK 注册结果，不额外访问远端。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class McpToolRegistrar {

    private final McpClientRegistry registry;

    /**
     * 主 Agent 使用全部配置端点，保留原有本地记忆工具。
     * @param target 当前 Agent 独占的工具集
     */
    public void registerAll(Toolkit target) {
        register(target, registry.all().keySet());
    }

    /**
     * 先逐个检查来源及重名，再写入目标，避免 SDK 对同名工具的覆盖导致调用目标和签名不一致。
     * @param target 启动中尚未交付的工具集
     * @param clientIds 本次要装入的客户端 ID
     * @throws IllegalStateException 来源不存在或名称冲突，目标保持原样
     */
    public void register(Toolkit target, Collection<String> clientIds) {
        Map<String, McpClientRegistry.Source> owners = new LinkedHashMap<>();
        for (String id : clientIds) {
            McpClientRegistry.Source source = registry.all().get(id);
            if (source == null) {
                throw new IllegalStateException("未配置 MCP 客户端：" + id);
            }
            for (String name : source.toolkit().getToolNames()) {
                McpClientRegistry.Source previous = owners.putIfAbsent(name, source);
                if (previous != null || target.getTool(name) != null) {
                    String existing = previous == null ? "本地已注册工具" : previous.client().getId();
                    throw new IllegalStateException("MCP 工具重名：" + name + "，来源：" + existing + " 和 " + id);
                }
            }
        }

        // 不遍历目标 Toolkit，避免给本地工具注入 MCP 专用的身份或追踪参数。
        int guarded = 0;
        for (Map.Entry<String, McpClientRegistry.Source> entry : owners.entrySet()) {
            McpClientRegistry.Source source = entry.getValue();
            AgentTool tool = source.toolkit().getTool(entry.getKey());
            if (IdentityGuardedTool.needsGuard(tool)) {
                tool = new IdentityGuardedTool(tool, source.client().getCallerSecret());
                guarded++;
            }
            target.registerAgentTool(new TracedTool(tool));
        }
        log.info("MCP 工具装配完成：clients={} tools={} identityGuarded={}", clientIds, owners.size(), guarded);
    }
}
