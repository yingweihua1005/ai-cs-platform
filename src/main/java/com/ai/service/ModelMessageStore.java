package com.ai.service;

import com.ai.common.RedisKeys;
import com.ai.common.TenantContext;
import com.ai.config.DiagnosticSettings;
import com.ai.diagnostic.TurnTrace;
import com.ai.dto.DiagnosticView;
import com.ai.repository.DiagnosticQueryRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 本机调试的短期密文与常规快照隔离。读写均受账号和授权约束，Redis 键作为附加认证数据。
 * @author ai-cs-platform
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ModelMessageStore {
    private static final Set<String> MODELS = Set.of("MODEL", "SMALL_MODEL");
    private static final Duration TTL = Duration.ofMinutes(30);
    private static final int NONCE_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_BYTES = 1024 * 1024;
    private static final String SEP = ":";
    private final SecureRandom random = new SecureRandom();
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final DiagnosticSettings settings;
    private final DiagnosticQueryRepository repository;

    /** 同一执行代次共享一条带 TTL 的记录，规避并行分支产生多次独立写。 */
    private String key(TenantContext.Identity id, String turn, String execution) {
        return RedisKeys.MODEL_MESSAGES + id.getTenantId() + SEP + id.getUserId() + SEP + turn + SEP + execution;
    }

    private Cipher cipher(int mode, String key, byte[] nonce) throws java.security.GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        var material = new SecretKeySpec(Base64.getDecoder().decode(settings.getModelKey()), "AES");
        cipher.init(mode, material, new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(key.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    /** 原快照已保存。额外写失败不得改变诊断或业务终态。 */
    public void save(long turn, TurnTrace trace) {
        save(Long.toString(turn), trace);
    }

    /** 会话任务使用 session 前缀和独立执行代次，不能与同号轮次混用。 */
    public void save(String turn, TurnTrace trace) {
        if (trace.modelMessages() == null || Thread.currentThread().isInterrupted()) {
            return;
        }
        try {
            var id = TenantContext.current();
            var content = trace.modelMessages().freeze();
            if (content.isEmpty() || !settings.modelAllowed(id.getTenantId(), id.getUserId()) || !repository.debugGranted(id)) {
                return;
            }
            byte[] body = json.writeValueAsBytes(content);
            if (body.length > MAX_BYTES) {
                log.warn("模型报文超出轮次预算 turn={}", turn);
                return;
            }
            String key = key(id, turn, trace.generation());
            byte[] nonce = new byte[NONCE_LENGTH];
            random.nextBytes(nonce);
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, key, nonce).doFinal(body);
            var encoder = Base64.getEncoder();
            redis.opsForValue().set(key, encoder.encodeToString(nonce) + SEP + encoder.encodeToString(encrypted), TTL);
        } catch (Exception failure) {
            log.warn("模型报文暂存失败 turn={} type={}", turn, failure.getClass().getSimpleName());
        }
    }

    /** 仅接受经过诊断授权及归属查询的快照；旧记录、换钥与过期不回填。 */
    public JsonNode load(TenantContext.Identity id, long turn, int seq, DiagnosticView view) {
        return load(id, Long.toString(turn), seq, view.getStored());
    }

    /** 仅允许从服务端刚读取的当前快照中定位模型。 */
    public JsonNode load(TenantContext.Identity id, String turn, int seq, String snapshot) {
        if (!settings.modelAllowed(id.getTenantId(), id.getUserId()) || snapshot == null
                || !repository.debugGranted(id)) {
            return json.createArrayNode();
        }
        try {
            JsonNode detail = json.readTree(snapshot);
            JsonNode nodes = detail.path("nodes");
            for (JsonNode node : nodes) {
                if (node.path("seq").asInt() == seq && MODELS.contains(node.path("type").asText())) {
                    String key = key(id, turn, detail.path("executionId").asText());
                    String stored = redis.opsForValue().get(key);
                    if (stored != null) {
                        String[] parts = stored.split(SEP, 2);
                        var decoder = Base64.getDecoder();
                        Cipher cipher = cipher(Cipher.DECRYPT_MODE, key, decoder.decode(parts[0]));
                        var calls = json.readTree(cipher.doFinal(decoder.decode(parts[1]))).path(Integer.toString(seq));
                        if (calls.isArray()) {
                            return calls;
                        }
                    }
                    break;
                }
            }
        } catch (java.security.GeneralSecurityException | java.io.IOException failure) {
            log.warn("模型报文无法读取 turn={} type={}", turn, failure.getClass().getSimpleName());
        }
        return json.createArrayNode();
    }
}
