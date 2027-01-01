package com.ai.repository;

import com.ai.common.TenantContext.Identity;
import com.ai.dto.DiagnosticView;
import com.ai.mapper.DiagnosticQueryMapper;
import com.github.pagehelper.PageHelper;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.stereotype.Repository;

/**
 * 对外只接收认证身份和过滤条件，隔离分页线程变量。
 * @author ai-cs-platform
 */
@Repository
public class DiagnosticQueryRepository extends BaseRepository<com.ai.entity.TurnDiagnostic> {
    private final DiagnosticQueryMapper mapper;

    /** 构造器注入，基础 CRUD 与定制查询均在仓储中封装。 */
    public DiagnosticQueryRepository(DiagnosticQueryMapper mapper, com.ai.mapper.TurnDiagnosticMapper base) {
        super(base);
        this.mapper = mapper;
    }

    /** 模型原文涉及未脱敏数据，独立验证临时调试凭证。 */
    public boolean debugGranted(Identity caller) {
        return mapper.debugGranted(caller.getTenantId(), caller.getUserId());
    }

    /** 关闭自动 count，界面以本页返回数量决定是否尝试下一页。 */
    private List<DiagnosticView> page(int page, int size, Supplier<List<DiagnosticView>> select) {
        try {
            PageHelper.startPage(page, size, false);
            return select.get();
        } finally {
            PageHelper.clearPage();
        }
    }

    public List<DiagnosticView> sessions(Identity caller, Long session, Long turn, String status,
                                         String keyword, int days, int page, int size) {
        return page(page, size, () -> mapper.sessions(caller.getTenantId(),
                session, turn, status, keyword, days));
    }

    public List<DiagnosticView> turns(Identity caller, long session, int page, int size) {
        return page(page, size, () -> mapper.turns(caller.getTenantId(), session));
    }

    public DiagnosticView detail(Identity caller, long id) {
        return mapper.detail(caller.getTenantId(), id);
    }
}
