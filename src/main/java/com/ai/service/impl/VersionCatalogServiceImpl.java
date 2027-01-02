package com.ai.service.impl;

import com.ai.agent.RuntimeManifest;
import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.config.RuntimeVersionSettings;
import com.ai.dto.ComponentView;
import com.ai.dto.VersionCatalog;
import com.ai.dto.VersionCatalog.Page;
import com.ai.dto.VersionCatalog.Reference;
import com.ai.repository.RuntimeVersionRepository;
import com.ai.service.DiagnosticQueryService;
import com.ai.service.VersionCatalogService;
import java.util.TreeSet;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 直接按授权快照查询装配，运行记录另按绑定读取。所有列表从共享库读取，不保留上次选择。
 * @author ai-cs-platform
 */
@Service
@RequiredArgsConstructor
public class VersionCatalogServiceImpl implements VersionCatalogService {
    /** 与诊断版本接口使用同一单页上限，不限制记录总量。 */
    private static final int MAX_PAGE_SIZE = 100;
    private static final String DIGEST = "[a-f0-9]{64}";
    private final RuntimeVersionRepository repository;
    private final DiagnosticQueryService access;
    private final RuntimeVersionSettings settings;
    private final com.ai.config.AiCsProperties properties;

    /** 拒绝页码溢出和未通过标识白名单的组件键，避免任意 JSON 路径。 */
    private static void validate(int page, int size, String key) {
        boolean invalidSize = size < 1 || size > MAX_PAGE_SIZE;
        boolean invalidKey = key != null && !VersionProjection.validKey(key);
        if (page < 1 || invalidSize || (long) page * size > Integer.MAX_VALUE || invalidKey) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT);
        }
    }

    /** @return 仅本租户的普通快照，不存在和越权统一拒绝。 */
    private VersionProjection visible(long tenant, long id) {
        var row = repository.definition(tenant, id);
        if (row == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        return new VersionProjection(row);
    }

    /** 反查必须指定完整键和摘要，不能仅用短码定位。 */
    @Override
    public Page<VersionCatalog.Snapshot> snapshots(String key, String digest, int page, int size) {
        return access.catalogRead(0, null, false, caller -> {
            validate(page, size, key);
            boolean incomplete = (key == null) != (digest == null);
            boolean invalidDigest = digest != null && !digest.matches(DIGEST);
            if (incomplete || invalidDigest) {
                throw new BizException(ErrorCode.INVALID_ARGUMENT);
            }
            return repository.snapshots(caller.getTenantId(), key, digest, page, size);
        });
    }

    /** 静态历史按精确键过滤，不从全局组件表暴露其他通道。 */
    @Override
    public Page<VersionCatalog.Revision> revisions(String key, int page, int size) {
        return access.catalogRead(0, null, false, caller -> {
            validate(page, size, key);
            var rows = repository.revisions(caller.getTenantId(), key, page, size);
            for (var item : rows.items()) {
                if (!VersionProjection.validKey(item.key()) || !item.digest().matches(DIGEST)) {
                    throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE);
                }
            }
            return rows;
        });
    }

    /** 用两侧清单键的并集分页，保留只有一侧具备的配置。 */
    @Override
    public VersionCatalog.Detail detail(long id, Long against, String focus, int page, int size) {
        return access.catalogRead(id, against, false, caller -> {
            validate(page, size, focus);
            long tenant = caller.getTenantId();
            var current = visible(tenant, id);
            var baseline = against == null ? null : visible(tenant, against);
            var keys = new TreeSet<>(current.keys());
            if (baseline != null) {
                keys.addAll(baseline.keys());
            }
            // 精确读取历史修订，组件数量超过一页时也能定位。
            if (focus != null) {
                if (!keys.contains(focus)) {
                    throw new BizException(ErrorCode.NOT_FOUND);
                }
                keys.retainAll(java.util.Set.of(focus));
            }
            var items = repository.keys(RuntimeManifest.encode(keys), page, size).stream()
                    .map(key -> current.diff(key, baseline))
                    .map(d -> new VersionCatalog.Entry(d.key(), Reference.from(d.left()),
                            Reference.from(d.right()), d.configuration())).toList();
            return new VersionCatalog.Detail(Long.toString(id), current.header().manifestId(),
                    current.header().format(), against == null ? null : against.toString(),
                    baseline == null ? null : baseline.header().manifestId(),
                    new Page<>(items, keys.size(), page, size), settings.authorized(caller),
                    properties.getEvaluation().isEnabled() && settings.evaluationsAllowed(caller));
        });
    }

    /** 只用清单给出的指纹取内容，客户端没有按摘要直接取正文的权限。 */
    @Override
    public ComponentView content(long id, Long against, String key) {
        return access.catalogRead(id, against, true, caller -> {
            if (!settings.authorized(caller)) {
                throw new BizException(ErrorCode.FORBIDDEN);
            }
            long tenant = caller.getTenantId();
            var right = visible(tenant, id);
            var left = against == null ? null : visible(tenant, against);
            boolean onLeft = left != null && left.keys().contains(key);
            if (!onLeft && !right.keys().contains(key)) {
                throw new BizException(ErrorCode.NOT_FOUND);
            }
            return new ComponentDiff(key, digest -> repository.content(tenant, key, digest)).compare(left, right);
        });
    }

    /** 仅清单中存在的组件可用于轮次筛选。 */
    @Override
    public Page<VersionCatalog.Run> runs(long id, String key, boolean used, int page, int size) {
        return access.catalogRead(id, null, false, caller -> {
            validate(page, size, key);
            long tenant = caller.getTenantId();
            var projection = visible(tenant, id);
            if (key == null ? used : !projection.keys().contains(key)) {
                throw new BizException(ErrorCode.INVALID_ARGUMENT);
            }
            return repository.runs(tenant, id, key, used, page, size);
        });
    }
}
