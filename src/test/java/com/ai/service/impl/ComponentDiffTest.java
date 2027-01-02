package com.ai.service.impl;

import com.ai.agent.RuntimeManifest;
import com.ai.agent.intent.v2.RouteMiddleware;
import com.ai.config.AiCsProperties;
import com.ai.dto.ComponentView;
import com.ai.dto.ComponentView.Delta;
import com.ai.dto.ComponentView.Part;
import com.ai.dto.StoredVersion;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 内容登记、敏感字段排除与差异纯函数测试。真实存储和权限走双实例验收。 */
class ComponentDiffTest {
    private static final String KEY = "prompt.summary";

    private RuntimeManifest build(String template) {
        var builder = new RuntimeManifest.Builder();
        if (template != null) {
            builder.put(KEY, "JAVA", template);
        }
        return builder.build(new AiCsProperties(), false, null, null);
    }

    private VersionProjection view(RuntimeManifest manifest, String format) {
        return new VersionProjection(new StoredVersion(1, 1L, null, "COMPLETE", manifest.id(),
                format, manifest.json(), VersionProjection.summarize(List.of())));
    }

    private Part part(String text) {
        var c = RuntimeManifest.component(KEY, "JAVA", text, null);
        return new Part(c.digest(), c.format(), c.content());
    }

    @Test
    void largeTextKeptOnlyInIndividualComponent() {
        String original = RouteMiddleware.SUMMARY.repeat(512) + "\r\n \n";
        assertTrue(original.length() > 48 * 1024);
        var m = build(original);
        var c = m.components().get(KEY);
        assertEquals(original, c.content());
        assertFalse(m.json().contains("\"content\":"));
        assertFalse(m.toString().contains(RouteMiddleware.SUMMARY.strip()));
        assertEquals(c.digest(), RuntimeManifest.fingerprint(KEY, c.source(), c.format(), c.content()));
    }

    @Test
    void preservesRepeatedLinesSpacesAndLineEndings() {
        var a = part("一\n二\n二\n尾行\r\n");
        var b = part("一\n二\n变更 \n二\n尾行\n");
        var diff = new ArrayList<Delta>();
        assertEquals("CHANGED", ComponentDiff.compareParts(a, b, diff));
        assertTrue(diff.contains(new Delta(null, null, 3, null, "变更 \n")));
        assertTrue(diff.contains(new Delta(null, 4, null, "尾行\r\n", null)));
        assertTrue(diff.contains(new Delta(null, null, 5, null, "尾行\n")));
        assertEquals(3, diff.size());
        var reverse = new ArrayList<Delta>();
        ComponentDiff.compareParts(b, a, reverse);
        assertTrue(reverse.contains(new Delta(null, 3, null, "变更 \n", null)));
        assertEquals("SAME", ComponentDiff.compareParts(a, a, new ArrayList<>()));
    }

    @Test
    void jsonPointerDistinguishesMissingNullAndTypedValues() {
        var a = new Part(null, "JSON", "{\"a~/\":[null,1],\"b\":null}");
        var b = new Part(null, "JSON", "{\"a~/\":[null,\"1\",false]}");
        var changes = new ArrayList<Delta>();
        assertEquals("CHANGED", ComponentDiff.compareParts(a, b, changes));
        assertEquals(List.of(new Delta("/a~0~1/1", null, null, "1", "\"1\""),
                new Delta("/a~0~1/2", null, null, null, "false"),
                new Delta("/b", null, null, "null", null)), changes);
    }

    @Test
    void historicalGapsAreNotDeletesAndCorruptionIsRejected() {
        var m = build(RouteMiddleware.SUMMARY);
        var full = view(m, RuntimeManifest.FORMAT);
        var legacy = view(m, RuntimeManifest.LEGACY);
        var missing = view(build(null), RuntimeManifest.FORMAT);
        var c = m.components().get(KEY);
        var diff = new ComponentDiff(KEY, digest -> c);
        assertEquals("ADDED", diff.compare(missing, full).result());
        assertEquals("REMOVED", diff.compare(full, missing).result());
        ComponentView comparison = diff.compare(legacy, full);
        assertTrue(comparison.left().isEmpty());
        assertEquals("UNKNOWN", comparison.result());
        assertEquals("UNKNOWN", diff.compare(null, legacy).result());
        assertEquals("UNKNOWN", legacy.diff(KEY, full).configuration());
        var broken = new ComponentDiff(KEY, digest -> new RuntimeManifest.Component(KEY, c.digest(),
                c.source(), null, c.type(), c.format(), c.content() + " "));
        assertThrows(IllegalStateException.class, () -> broken.compare(null, full));
    }

    @Test
    void credentialsAndNestedSensitiveContentCannotEnterStorage() {
        var cfg = new AiCsProperties();
        var model = cfg.getModel().getPrimary();
        var value = java.util.UUID.randomUUID().toString();
        model.setApiKey(value);
        model.setBaseUrl("https://user:" + value + "@example.org/v1?key=" + value);
        var first = new RuntimeManifest.Builder().build(cfg, false, null, null);
        model.setApiKey(null);
        model.setBaseUrl("https://example.org/v1");
        var second = new RuntimeManifest.Builder().build(cfg, false, null, null);
        assertEquals(first, second);
        assertFalse(first.components().get("model.primary").content().contains(value));
        var c = RuntimeManifest.component("tool.contract", "MCP", Map.of("nested", List.of(
                Map.of("clientSecret", value, "description", "Authorization: Bearer " + value))), null);
        assertFalse(c.content().contains(value));
        assertFalse(c.content().contains("clientSecret"));
    }
}
