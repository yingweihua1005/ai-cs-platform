package com.ai.diagnostic;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.Set;

/**
 * 按实际发生的调用边界解释失败。只接受已脱敏的诊断节点，不解析异常原文或当前部署配置。
 * @author ai-cs-platform
 */
final class DiagnosticFailure {
    private static final String HTTP = "HTTP";
    private static final String RAG = "RAG";
    private static final String MODEL = "MODEL";
    private static final String SMALL_MODEL = "SMALL_MODEL";
    private static final String MCP = "MCP";
    private static final String MODEL_AUTH = "模型鉴权失败 (401)";
    private static final String SIDE_AUTH = "旁路模型 HTTP 401";
    private static final String SIDE_LIMIT = "旁路模型 HTTP 429";
    private static final String SIDE_HTTP = "旁路模型 HTTP [45][0-9]{2}";
    private static final String PLATFORM = "ai-cs-platform";
    private static final Set<String> STATE_STEPS = Set.of("STATE_LOAD", "STATE_SAVE", "HISTORY", "COMPACT", "COMMIT");
    private static final Set<String> LOCAL = Set.of("LOCAL_QUOTA", "QUOTA_UNAVAILABLE", "CIRCUIT_OPEN");
    private static final Map<String, String> ROUTING = Map.ofEntries(
            Map.entry("MISSING_INTENT", "模型提议的工具调用缺少必填的意图声明 _intent"),
            Map.entry("INTENT_TYPE", "意图声明 _intent 不是对象"),
            Map.entry("INTENT_FIELDS", "意图声明缺少必填字段或包含额外字段"),
            Map.entry("INTENT_FORMAT", "意图声明的字段类型或枚举值不符合协议"),
            Map.entry("INVALID_CLAUSE", "意图没有引用有效的提问分句"),
            Map.entry("INVALID_BINDING", "查询对象的绑定格式不合法"),
            Map.entry("INVALID_EXCLUSION", "排除项引用无效"),
            Map.entry("INVALID_FOCUS", "追问对象与当前有效焦点不一致"),
            Map.entry("INVALID_KNOWLEDGE_ACTION", "知识动作类型、对象绑定或检索参数不合法"),
            Map.entry("UNBOUND_KNOWLEDGE", "检索词未通过原文片段和业务编号校验"),
            Map.entry("NEGATION_CONFLICT", "查询包含已排除的对象或领域"),
            Map.entry("DUPLICATE_ACTION", "同一对象被重复请求"),
            Map.entry("CONFLICT", "工具调用标识或本轮证据引用冲突"),
            Map.entry("ARGUMENT_FORMAT", "工具参数无法解析"),
            Map.entry("ARGUMENT_CONFLICT", "工具原始参数与结构化参数不一致"),
            Map.entry("INVALID_ARGUMENTS", "工具参数缺失或超出允许范围"),
            Map.entry("OBJECT_EVIDENCE", "查询对象没有匹配的本轮证据"),
            Map.entry("CAPABILITY_MISMATCH", "请求的动作与当前获准的能力不匹配"),
            Map.entry("UNKNOWN_DOMAIN", "意图指定了未注册的领域"),
            Map.entry("BATCH_LIMIT", "当前推理阶段不允许执行这批动作或动作数量超限"),
            Map.entry("DELEGATION_LIMIT", "委派数量超出本轮上限"),
            Map.entry("BRANCH_BUDGET", "领域任务调用超出预算"),
            Map.entry("UNVERIFIED_RESULT", "没有取得可核验的工具回执"),
            Map.entry("OUTPUT_LIMIT", "生成的答复超出长度上限"),
            Map.entry("CONTROL_CONFLICT", "控制动作与同批查询不兼容"),
            Map.entry("ASK_ACTION", "追问缺少有效的对象类型或追问内容"),
            Map.entry("INVALID_CONTROL", "对话控制参数不合法"),
            Map.entry("INVALID_STOP", "结束任务的动作声明不合法"),
            Map.entry("SLOT_REFERENCE", "补充编号与待补项引用不匹配"),
            Map.entry("UNBOUND_SLOT", "未找到可用的待补项"),
            Map.entry("MISSING_CONTEXT", "缺少当前轮次的执行上下文"),
            Map.entry("BRANCH_CLOSED", "领域任务已结束"),
            Map.entry("BRANCH_BATCH", "领域任务的工具批次不符合执行约束"),
            Map.entry("REMOTE_NOT_APPROVED", "远程调用与已批准的工具或对象不一致"));
    private static final Map<String, String> KNOWLEDGE = Map.ofEntries(
            Map.entry("CONNECT", "无法连接知识服务，未取得响应"),
            Map.entry("TIMEOUT", "等待知识服务响应超时"),
            Map.entry("HTTP_5XX", "知识服务返回 HTTP 5xx"),
            Map.entry("HTTP_4XX", "知识服务返回了不符合预期的 HTTP 状态"),
            Map.entry("RATE_LIMITED", "知识服务限流或配额耗尽（HTTP 429）"),
            Map.entry("AUTH", "知识服务拒绝了身份验证或访问权限"),
            Map.entry("BIZ_ERROR", "知识服务返回业务错误"),
            Map.entry("MALFORMED_RESPONSE", "知识服务响应无法解析或缺少必需字段"),
            Map.entry("CIRCUIT_OPEN", "平台检索熔断器已打开，暂停请求知识服务"),
            Map.entry("LOCAL_QUOTA", "平台检索频率或并发数达到租户上限"),
            Map.entry("QUOTA_UNAVAILABLE", "平台无法从 Redis 核验检索配额"),
            Map.entry("INTERRUPTED", "知识检索被中断"));

    private DiagnosticFailure() {
    }

    /** @return 发生操作的服务边界。请求超时只标明调用目标，不断言远端宕机。 */
    static String service(String type, String note, String model, String name) {
        switch (type) {
            case MODEL:
            case SMALL_MODEL:
                return model.isBlank() ? "模型服务" : "模型服务 · " + model;
            case MCP:
                return "MCP 服务 · " + name.split("__", 2)[0];
            case HTTP:
                return "RAG 知识服务";
            case RAG:
                return LOCAL.contains(note) ? PLATFORM + " · 检索准入" : PLATFORM + " · 知识检索";
            case "EMBED":
                return "向量模型服务 · " + model;
            case "MEMORY_INDEX", "MEMORY_KNN":
                return "Elasticsearch · 长期记忆";
            case "MEMORY_DB", "MEMORY_CONFIRM", "MEMORY_VERIFY", "MEMORY_REPLACE", "SUMMARY_SAVE", "DISTILL_READ":
            case "COMMIT", "HISTORY":
                return PLATFORM + " · MySQL";
            case "SHORT_TERM", "COMPACT":
                return PLATFORM + " · AgentScope";
            case "STATE_LOAD":
            case "STATE_SAVE":
            case "LEASE":
                return PLATFORM + " · Redis";
            default:
                return PLATFORM;
        }
    }

    /** @return 受控原因文案。无法区分网络、服务端和客户端时不推测。 */
    static String cause(String type, String note) {
        switch (type) {
            case "DISTILL":
                return "会话蒸馏未完成，请检查下方失败步骤";
            case "MEMORY_CHECK":
                return "小模型输出未通过结构或隐私校验";
            case "SUMMARY_SAVE":
                return "会话摘要未能提交";
            case "DISTILL_READ":
                return "无法装载会话、摘要状态或纠错候选";
            case "MEMORY_DB":
                return "长期记忆未能写入数据库";
            case "MEMORY_WRITE":
                return "记忆持久化未完成";
            case "MEMORY_INDEX", "MEMORY_CONFIRM", "MEMORY_REPLACE", "MEMORY_VERIFY", "EMBED", "MEMORY_KNN":
                return note;
            default:
                break;
        }
        if (STATE_STEPS.contains(type) && !note.isBlank()) {
            return note;
        }
        if (HTTP.equals(type) || RAG.equals(type)) {
            return KNOWLEDGE.getOrDefault(note, "知识检索失败，未记录具体错误");
        }
        if (MODEL.equals(type) || SMALL_MODEL.equals(type)) {
            return modelFailure(note);
        }
        if (ROUTING.containsKey(note)) {
            return ROUTING.get(note);
        }
        if (MCP.equals(type)) {
            switch (note) {
                case "RECEIPT_NO_ID":
                    return "MCP 回执缺少对象标识，无法核验归属";
                case "RECEIPT_MISMATCH":
                    return "MCP 回执对象与本次获准的查询对象不一致";
                case "RECEIPT_NO_STATUS":
                    return "MCP 回执没有提供有效的业务状态";
                case "RECEIPT_UNBOUND":
                    return "MCP 回执与已发出的工具请求无法配对";
                case "RECEIPT_FORMAT":
                    return "MCP 回执无法解析为约定的 JSON";
                case "RECEIPT_SHAPE":
                    return "MCP 回执未完成或返回内容不符合单个文本块约定";
                case "REMOTE_ERROR":
                    return "MCP 工具未返回成功状态";
                case "未取得可核验的工具结果":
                    return "工具返回错误、空结果或回执未通过校验";
                case "工具请求失败":
                    return "MCP 请求执行异常，未取得有效回执";
                default:
                    return "MCP 调用未完成，未记录具体原因";
            }
        }
        switch (note) {
            case "召回降级":
            case "身份不可用":
            case "本轮未注入":
            case "超过输入上限":
            case "查询超时，请稍后重试。":
                return note;
            default:
                return "该步骤未完成，现有记录不足以确定具体原因";
        }
    }

    /** @return 根据平台记录的状态码解释，禁止返回上游错误正文。 */
    private static String modelFailure(String note) {
        if (MODEL_AUTH.equals(note) || SIDE_AUTH.equals(note)) {
            return "模型服务拒绝了调用凭证（HTTP 401），请核对模型和网关的鉴权配置";
        }
        if (SIDE_LIMIT.equals(note)) {
            return "模型服务限流（HTTP 429）";
        }
        if (note.matches(SIDE_HTTP)) {
            return note + "，未取得有效答复";
        }
        return "模型请求失败，未记录更具体的上游原因";
    }

    /** @return 本次失败直接造成的影响，不对独立分支或后续重试作结论。 */
    static String impact(String type, String note, JsonNode input) {
        switch (type) {
            case "VALIDATE":
                return "search_knowledge".equals(input.path("提议工具").asText())
                    ? "本批次未执行知识检索，未向 RAG 服务发出请求" : "校验未通过，本批次未执行工具";
            case HTTP:
                return "本次请求未取得可用的检索结果";
            case RAG:
                return LOCAL.contains(note) ? "平台拦截了本次请求" : "本次检索没有取得可用依据";
            case MODEL:
            case SMALL_MODEL:
                return "本次推理没有返回可用结果";
            case MCP:
            case "TOOL":
                return "此工具结果不能作为已核实的业务依据";
            case "MEMORY":
            case "SUMMARY":
                return "本次上下文未注入该项内容";
            default:
                return "该步骤未正常完成";
        }
    }
}
