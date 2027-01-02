package com.ai.dto;

/**
 * 仅读取数据库投影，必须按白名单重新构造界面 DTO，禁止直接响应。
 * @author ai-cs-platform
 */
public record StoredVersion(long turnId, Long bindingId, String execution, String coverage,
                            String manifest, String format, String components, String usage) { }
