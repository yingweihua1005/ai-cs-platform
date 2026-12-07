package com.ai.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collections;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 本轮召回命中 id 的编解码（M2）：List of Long ↔ JSON 字符串，落 turn.recalled_memory_ids。
 *
 * <p>选 VARCHAR 列存 JSON 而非新建关联表：命中列表是单轮附属信息，
 * 查看界面按 turn 一次性读出，无需按 id 反查；VARCHAR(512) 对 topK=5 绰绰有余。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RecalledIdsCodec {

    private final ObjectMapper objectMapper;

    /** 编码为 JSON 数组字符串；null/空返回 null（DB 存 NULL，不存 "[]" 噪声）。 */
    public String encode(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(ids);
        } catch (JsonProcessingException e) {
            log.warn("召回 id 编码失败（不阻断轮次）：{}", e.getMessage());
            return null;
        }
    }

    /** 解码；null/非法返回空列表（可观测字段，不影响主链）。 */
    public List<Long> decode(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, Long.class));
        } catch (JsonProcessingException e) {
            log.warn("召回 id 解码失败：{}", e.getMessage());
            return Collections.emptyList();
        }
    }
}
