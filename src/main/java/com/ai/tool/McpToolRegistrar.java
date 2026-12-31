package com.ai.tool;

import com.ai.config.McpClientRegistry;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * MCP 客户端工具的统一装配入口。只在启动期向尚未发布的 Toolkit 写入工具，
 * 冲突检查和身份包装均基于同一份 SDK 注册结果，不额外访问远端。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class McpToolRegistrar {

    private final McpClientRegistry registry;
    private final boolean evaluation;

    /** 独立工具装配不启用评测协议。 */
    public McpToolRegistrar(McpClientRegistry registry) {
        this.registry = registry;
        this.evaluation = false;
    }

    /** 受管部署始终使用全局评测开关，包括无需身份参数的 MCP 工具。 */
    @org.springframework.beans.factory.annotation.Autowired
    public McpToolRegistrar(McpClientRegistry registry, com.ai.config.AiCsProperties properties) {
        this.registry = registry;
        this.evaluation = properties.getEvaluation().isEnabled();
    }

    /** @return V2 按来源核对的只读能力，不重新请求发现端点。 */
    public com.ai.agent.intent.v2.RouteTools routeTools(com.ai.agent.intent.v2.DomainCatalog catalog, boolean knowledge) {
        return new com.ai.agent.intent.v2.RouteTools(registry.all(), catalog, knowledge);
    }

    /**
     * 主 Agent 使用全部配置端点，保留原有本地记忆工具。
     * @param target 当前 Agent 独占的工具集
     */
    public void registerAll(Toolkit target) {
        register(target, registry.all().keySet());
    }

    /** 按来源注册工具并应用排除清单，原名匹配所选来源，带前缀的名称仅匹配单个来源。 */
    public Set<String> registerFiltered(Toolkit target, List<String> clients, List<String> rules) {
        register(target, clients);
        Set<String> excluded = new LinkedHashSet<>();
        if (rules == null || rules.isEmpty()) {
            return excluded;
        }
        for (String rule : rules) {
            boolean matched = target.getTool(rule) != null;
            if (matched) {
                excluded.add(rule);
            }
            for (String id : clients) {
                String name = registry.all().get(id).client().toolPrefix() + rule;
                if (target.getTool(name) != null) {
                    matched = true;
                    excluded.add(name);
                }
            }
            if (!matched) {
                log.warn("exclude-tools 引用不存在的工具 {}", rule);
            }
        }
        excluded.forEach(target::removeTool);
        return excluded;
    }

    /**
     * 只按已带客户端前缀的最终名称检查冲突。先校验全部来源，再写入目标，防止部分注册。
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
            target.registerAgentTool(new TracedTool(tool, evaluation));
        }
        log.info("MCP 工具装配完成：clients={} tools={} identityGuarded={}", clientIds, owners.size(), guarded);
    }
}
