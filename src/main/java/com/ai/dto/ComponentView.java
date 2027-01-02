package com.ai.dto;

import java.util.List;

/**
 * 仅用于按需读取的组件正文接口。JSON 变化值采用 JSON 字面量，Java null 表示字段不存在。
 * @author ai-cs-platform
 */
public record ComponentView(String key, String result, List<Part> left, List<Part> right, List<Delta> changes) {
    /** 正文单独返回，词库多版本时不强行配对。 */
    public record Part(String digest, String format, String content) {
        @Override
        public String toString() {
            return digest;
        }
    }

    /** JSON 用转义指针定位，模板用各侧从 1 起的实际行号定位。 */
    public record Delta(String path, Integer oldLine, Integer newLine, String before, String after) {
        @Override
        public String toString() {
            return "Delta";
        }
    }
}
