package com.ai.service.impl;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.PiiPatterns;
import com.ai.common.TenantContext;
import com.ai.dto.SessionHistory;
import com.ai.entity.Session;
import com.ai.repository.SessionRepository;
import com.ai.service.SessionHistoryService;
import java.util.Collections;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 控制台只读查询，实例无状态。认证由入口完成，读取同一 MySQL 快照，
 * 无凭证、无归属或存储异常均拒绝，不回退到本地历史。
 * @author ai-cs-platform
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SessionHistoryServiceImpl implements SessionHistoryService {
    /** 页码上界防止恶意深翻页。 */
    private static final int MAX_PAGE = 10000;
    private static final int TITLE_LENGTH = 48;
    private final SessionRepository sessions;

    /** @return 当前请求主体，缺失时禁止发起任何查询。 */
    private String user() {
        TenantContext.Identity identity = TenantContext.current();
        if (identity == null || identity.getTenantId() == null || identity.getUserId() == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return identity.getUserId();
    }

    /** {@inheritDoc} */
    @Override
    public SessionHistory.Page<SessionHistory.Summary> sessions(int page) {
        if (page < 1 || page > MAX_PAGE) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT);
        }
        var rows = sessions.recent(user(), page);
        for (SessionHistory.Summary row : rows.items()) {
            // 先脱敏再截短，避免截断后漏识别，按码点截取避免切开表情。
            String title = PiiPatterns.mask(row.getTitle()).strip().replaceAll("\\s+", " ");
            if (title.codePointCount(0, title.length()) > TITLE_LENGTH) {
                title = title.substring(0, title.offsetByCodePoints(0, TITLE_LENGTH)) + "…";
            }
            row.setTitle(title);
        }
        return rows;
    }

    /** {@inheritDoc} */
    @Override
    public SessionHistory.History history(long sessionId, Long before) {
        boolean invalidCursor = before != null && before <= 0;
        if (sessionId <= 0 || invalidCursor) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT);
        }
        String owner = user();
        Session session = sessions.getById(sessionId);
        if (session == null || !owner.equals(session.getUserId())) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        var rows = sessions.messages(owner, sessionId, before);
        List<SessionHistory.Message> items = rows.items();
        for (SessionHistory.Message item : items) {
            item.setQuestion(PiiPatterns.mask(item.getQuestion()));
            item.setAnswer(PiiPatterns.mask(item.getAnswer()));
        }
        // 先倒序获取最新一页，再正序展示，翻页不会因本会话新增消息而偏移。
        Collections.reverse(items);
        return new SessionHistory.History(session.getStatus(), items, rows.hasMore());
    }

    /**
     * 按时间读取当前账号的反馈，包含较早会话的延迟反馈。
     * @param since 起始时间，Unix 毫秒
     * @param page 一起始页号
     * @return 本人的反馈页
     */
    @Override
    public SessionHistory.Page<SessionHistory.Feedback> feedback(long since, int page) {
        if (since < 0 || page < 1 || page > MAX_PAGE) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT);
        }
        return sessions.feedback(user(), since, page);
    }

}
