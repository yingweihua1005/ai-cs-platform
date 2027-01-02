package com.ai.service.impl;

import com.ai.agent.RuntimeManifest;
import com.ai.agent.VersionRecorder;
import com.ai.agent.intent.v2.RouteMiddleware;
import com.ai.config.AiCsProperties;
import com.ai.diagnostic.TurnTrace;
import com.ai.dto.StoredVersion;
import com.ai.dto.VersionCatalog;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 只验证真实编码、轮内记录器和投影算法。多实例与外部依赖另行实测。 */
class RuntimeVersionTest {
    private RuntimeManifest manifest(String template, boolean evaluation, boolean reverse) {
        var builder = new RuntimeManifest.Builder();
        if (reverse) {
            builder.put("prompt.summary", "JAVA", template);
        }
        builder.put("prompt.instructions", "JAVA", RouteMiddleware.PROMPT);
        if (!reverse) {
            builder.put("prompt.summary", "JAVA", template);
        }
        return builder.build(new AiCsProperties(), evaluation, null, null);
    }

    @Test
    void canonicalOrderPreservesPromptWhitespaceAndChannel() {
        var m = manifest(RouteMiddleware.SUMMARY, false, false);
        assertEquals(m, manifest(RouteMiddleware.SUMMARY, false, true));
        assertNotEquals(m.id(), manifest(RouteMiddleware.SUMMARY + " ", false, false).id());
        assertNotEquals(m.id(), manifest(RouteMiddleware.SUMMARY, true, false).id());
        assertNotEquals(RuntimeManifest.encode(List.of(1, 2)), RuntimeManifest.encode(List.of(2, 1)));
        assertFalse(m.json().contains(RouteMiddleware.SUMMARY.strip().lines().findFirst().orElseThrow()));
        var builder = new RuntimeManifest.Builder();
        builder.put("prompt.summary", "JAVA", RouteMiddleware.SUMMARY);
        assertThrows(IllegalArgumentException.class,
                () -> builder.put("prompt.summary", "JAVA", RouteMiddleware.SUMMARY));
    }

    @Test
    void independentOfTraceBudgetAndLateCallbacks() {
        var recorder = new VersionRecorder(manifest(RouteMiddleware.SUMMARY, false, false));
        var original = TurnTrace.current();
        VersionRecorder.Attempt late;
        try (var ignored = original.withVersions(recorder)) {
            var span = TurnTrace.current().child("MODEL", "汇总");
            var call = span.versionCall("SUMMARY", "prompt.summary", "model.primary");
            for (int i = 0; i < 400; i++) {
                call.start().close();
            }
            late = call.start();
        }
        assertSame(original, TurnTrace.current());
        var rows = recorder.seal();
        assertEquals(401, rows.size());
        assertTrue(RuntimeManifest.encode(rows).length() > 48 * 1024);
        assertEquals(401, rows.getLast().attempt());
        assertEquals(rows.getFirst().callSeq(), rows.getLast().callSeq());
        assertEquals("FAILED", rows.getFirst().outcome());
        assertEquals("UNKNOWN", rows.getLast().outcome());
        assertEquals("UNPINNED", VersionProjection.call(rows.getFirst()).evidence().get("model.provider"));
        late.finish("RETURNED");
        assertEquals(rows, recorder.seal());
    }

    @Test
    void reportsDriftAndKeepsMissingEvidenceUnknown() {
        var m = manifest(RouteMiddleware.SUMMARY, false, false);
        var recorder = new VersionRecorder(m);
        recorder.call("main", 0, "INPUT_WORDS").start().finish("LOADED", Map.of("guard.words", "1"));
        recorder.call("main", 0, "OUTPUT_WORDS").start().finish("LOADED", Map.of("guard.words", "2"));
        recorder.call("main", 0, "RAG", "rag.strategy").start().finish("RETURNED",
                Map.of("knowledge.index", "UNPINNED"));
        var usage = VersionProjection.summarize(recorder.seal());
        var current = new VersionProjection(new StoredVersion(1, 1L, null, "COMPLETE", m.id(),
                RuntimeManifest.FORMAT, m.json(), usage));
        var legacy = new VersionProjection(new StoredVersion(2, null, null, null, null, null, null, null));
        var partial = new VersionProjection(new StoredVersion(3, 3L, null, "PARTIAL", m.id(),
                RuntimeManifest.FORMAT, m.json(), null));
        var incompatible = new VersionProjection(new StoredVersion(4, 4L, null, "COMPLETE", m.id(),
                "unsupported", m.json(), usage));
        assertEquals(0, incompatible.callCount());
        assertTrue(incompatible.keys().isEmpty());
        assertEquals("UNKNOWN", current.diff("rag.strategy", incompatible).configuration());
        assertEquals("DRIFT", current.diff("guard.words", null).execution());
        assertEquals("UNKNOWN", current.diff("knowledge.index", current).execution());
        assertEquals("UNKNOWN", current.diff("build.jar", current).configuration());
        assertEquals("UNKNOWN", current.diff("rag.strategy", legacy).configuration());
        assertEquals("UNKNOWN", legacy.diff("rag.strategy", current).configuration());
        assertEquals("UNKNOWN", current.diff("rag.strategy", partial).execution());
        assertEquals("NOT_USED", current.diff("prompt.summary", null).execution());
    }

    /** AT-RV-19 直接比较真实决策与汇总模板的历史装配，不需要轮次或观察列表。 */
    @Test
    void atRv19SnapshotComparisonHasNoExecutionEvidence() {
        var a = manifest(RouteMiddleware.SUMMARY, false, false);
        var b = manifest(RouteMiddleware.SUMMARY + "\n", false, false);
        var before = new VersionProjection(new VersionCatalog.Definition(a.id(), RuntimeManifest.FORMAT, a.json()));
        var after = new VersionProjection(new VersionCatalog.Definition(b.id(), RuntimeManifest.FORMAT, b.json()));
        assertNull(before.header().turnId());
        assertEquals("SAME", after.diff("prompt.instructions", before).configuration());
        assertEquals("CHANGED", after.diff("prompt.summary", before).configuration());
        assertEquals("UNKNOWN", after.diff("prompt.summary", before).execution());
        var legacy = new VersionProjection(new VersionCatalog.Definition(a.id(), RuntimeManifest.LEGACY, a.json()));
        assertEquals("UNKNOWN", after.diff("prompt.summary", legacy).configuration());
    }
}
