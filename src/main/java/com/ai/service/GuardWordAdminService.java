package com.ai.service;

import com.ai.dto.GuardWordView;
import com.ai.entity.GuardWord;
import com.ai.entity.GuardWordVersion;
import com.ai.repository.GuardWordRepository;
import com.ai.repository.GuardWordVersionRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 敏感词库管理服务：词条 CRUD / 批量导入 / 停用 + 版本递增 + 审计 + 热更新广播
 * （守卫增强 D-GM-5，design-guard-enhancement.md §6.2 运营闭环表）。
 *
 * <p><b>版本语义</b>：每次改动（单条或批量）= 词库一个新版本。写库顺序刻意为
 * 「版本审计行先行 → 词条行后写」：版本行是热更新失效依据，先写保证任何词条变更
 * 都会被版本比对捕捉到；词条写失败时版本已推进但内容未变，属无害中间态（下次改动收敛）。
 *
 * <p><b>热更新广播</b>：改动完成后本机 refresh + Redis PUBLISH——各实例（含本机）
 * 重建 AC 自动机并原子换引用；广播丢失由 60s 版本轮询兜底（双保险，design §8）。
 *
 * <p><b>停用不删行</b>：enabled=0 即热更新摘除，历史行保留——误杀回滚要能查到
 * 「谁在什么时候加了什么词、为什么」，删除行做不到（审计要求）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GuardWordAdminService {

    /** 词条文本长度上限。 */
    private static final int MAX_WORD_LEN = 128;

    /** 机审标签合法集：与内容复核类目、语料 category 命名严格对齐（越集启动/API 均拒绝）。 */
    private static final Set<String> CATEGORIES = Set.of(
            "content-political", "content-porn", "content-violence", "content-abuse");

    /** 处置动作合法集：BLOCK 硬红线 / SUSPICIOUS 进复核（D-GM-1 分级）。 */
    private static final Set<String> ACTIONS = Set.of("BLOCK", "SUSPICIOUS");

    /** 匹配模式合法集：EXACT 精确 / FUZZY 模糊。 */
    private static final Set<String> MATCH_MODES = Set.of("EXACT", "FUZZY");

    /** 词库 repository。 */
    private final GuardWordRepository wordRepository;

    /** 版本审计 repository。 */
    private final GuardWordVersionRepository versionRepository;

    /** 词库缓存服务（刷新本地快照）。 */
    private final GuardWordLibraryService libraryService;

    /** Redis 客户端（PUBLISH 热更新广播）。 */
    private final StringRedisTemplate redisTemplate;

    /**
     * 新增词条（单条）：校验合法集 → 版本 +1 → 插入 → 刷新 + 广播。
     *
     * @param category 机审标签（合法集外拒绝）
     * @param word     词条文本（去空白后必须非空）
     * @param matchMode 匹配模式 EXACT/FUZZY
     * @param action   处置动作 BLOCK/SUSPICIOUS
     * @param remark   加词理由（审计，可为空）
     * @param operator 操作人
     * @return 新词库版本号
     * @throws IllegalArgumentException 参数越集（管理 API 映射为 400）
     * @throws IllegalStateException   词条已存在（唯一键冲突，映射为 409 语义）
     */
    public long addWord(String category, String word, String matchMode, String action,
                        String remark, String operator) {
        String trimmedWord = requireValid(category, word, matchMode, action);
        // 唯一键预检：uk(category, word, match_mode)。预检 + 插入之间理论上有并发窗口，
        // 但词库管理是低频运营操作，且 DB 唯一键兜底（冲突插入会抛异常），预检只为友好报错
        Long existing = wordRepository.getBaseMapper().selectCount(
                new LambdaQueryWrapper<GuardWord>()
                        .eq(GuardWord::getCategory, category)
                        .eq(GuardWord::getWord, trimmedWord)
                        .eq(GuardWord::getMatchMode, matchMode.toUpperCase(Locale.ROOT)));
        if (existing != null && existing > 0) {
            throw new IllegalStateException("词条已存在：" + category + "/" + trimmedWord);
        }
        // 版本审计行先行（见类注释的顺序取舍），拿到本次改动的版本号
        long version = bumpVersion("新增词条 " + trimmedWord + "（" + category + "/" + action
                + (remark == null || remark.isBlank() ? "" : "：" + remark) + "）", operator);
        GuardWord row = new GuardWord();
        row.setCategory(category);
        row.setWord(trimmedWord);
        row.setMatchMode(matchMode.toUpperCase(Locale.ROOT));
        row.setAction(action.toUpperCase(Locale.ROOT));
        row.setEnabled(1);
        row.setVersion(version);
        row.setRemark(remark);
        row.setCreatedBy(operator == null || operator.isBlank() ? "admin" : operator);
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        wordRepository.save(row);
        return refreshAndBroadcast(version, "add-word");
    }

    /**
     * 批量导入词条：一次改动一个版本，全量校验通过才落库（部分失败全回退语义由前置校验保证）。
     *
     * <p>已有同键词条跳过（幂等导入），其余插入；change_desc 记录批量摘要。
     *
     * <p>入参为 {@link com.ai.dto.GuardWordView.WordItem}（tasks 0.12：不用 ORM 实体
     * 做请求体，反序列化只收业务字段，id/version/createdBy 由服务端定）。
     *
     * @param words    词条定义列表
     * @param changeDesc 批量改动摘要（审计）
     * @param operator 操作人
     * @return 新词库版本号
     */
    public long batchImport(List<GuardWordView.WordItem> words, String changeDesc, String operator) {
        // 全量预校验：任何一条越集就整体拒绝（避免半批入库）
        for (GuardWordView.WordItem w : words) {
            requireValid(w.getCategory(), w.getWord(), w.getMatchMode(), w.getAction());
        }
        long version = bumpVersion(changeDesc, operator);
        int inserted = 0;
        int skipped = 0;
        for (GuardWordView.WordItem w : words) {
            // 幂等导入：同键（含已停用行）跳过不重复插入，导入操作可安全重放
            Long existing = wordRepository.getBaseMapper().selectCount(
                    new LambdaQueryWrapper<GuardWord>()
                            .eq(GuardWord::getCategory, w.getCategory())
                            .eq(GuardWord::getWord, w.getWord().strip())
                            .eq(GuardWord::getMatchMode, w.getMatchMode().toUpperCase(Locale.ROOT)));
            if (existing != null && existing > 0) {
                skipped++;
                continue;
            }
            GuardWord row = new GuardWord();
            row.setCategory(w.getCategory());
            row.setWord(w.getWord().strip());
            row.setMatchMode(w.getMatchMode().toUpperCase(Locale.ROOT));
            row.setAction(w.getAction().toUpperCase(Locale.ROOT));
            row.setEnabled(1);
            row.setVersion(version);
            row.setRemark(w.getRemark());
            row.setCreatedBy(operator == null || operator.isBlank() ? "admin" : operator);
            row.setCreatedAt(LocalDateTime.now());
            row.setUpdatedAt(LocalDateTime.now());
            wordRepository.save(row);
            inserted++;
        }
        long finalVersion = refreshAndBroadcast(version, "batch-import");
        log.info("词库批量导入完成：version={} inserted={} skipped={}", finalVersion, inserted, skipped);
        return finalVersion;
    }

    /**
     * 停用词条（enabled=0，不删行留审计）：误杀处置的标准路径——运营发现误杀先停用止血，
     * 再决定是否改动作或删除（删除走 DB 运维，管理 API 不提供删行，审计不可断）。
     *
     * @param wordId   词条主键
     * @param operator 操作人
     * @return 新词库版本号
     */
    public long disableWord(long wordId, String operator) {
        GuardWord word = wordRepository.getById(wordId);
        if (word == null) {
            throw new IllegalStateException("词条不存在：id=" + wordId);
        }
        // 版本审计行先行，记录停用理由（操作人即理由主体）
        long version = bumpVersion("停用词条 " + word.getWord() + "（" + word.getCategory() + "）",
                operator);
        word.setEnabled(0);
        word.setVersion(version);
        word.setUpdatedAt(LocalDateTime.now());
        wordRepository.updateById(word);
        return refreshAndBroadcast(version, "disable-word");
    }

    /**
     * 调整词条处置动作（BLOCK ↔ SUSPICIOUS）：误杀缓释的运营路径——
     * 涉政/暴恐硬红线词若误杀率高，可先降为 SUSPICIOUS（进复核而非直拦），观察后定夺。
     *
     * @param wordId   词条主键
     * @param action   新处置动作（合法集外拒绝）
     * @param operator 操作人
     * @return 新词库版本号
     */
    public long updateAction(long wordId, String action, String operator) {
        String normalized = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        if (!ACTIONS.contains(normalized)) {
            throw new IllegalArgumentException("处置动作非法：" + action + "（合法值：BLOCK/SUSPICIOUS）");
        }
        GuardWord word = wordRepository.getById(wordId);
        if (word == null) {
            throw new IllegalStateException("词条不存在：id=" + wordId);
        }
        long version = bumpVersion("调整词条动作 " + word.getWord() + "："
                + word.getAction() + " → " + normalized, operator);
        word.setAction(normalized);
        word.setVersion(version);
        word.setUpdatedAt(LocalDateTime.now());
        wordRepository.updateById(word);
        return refreshAndBroadcast(version, "update-action");
    }

    /**
     * 全量词条列表（管理界面数据源，含停用行——运营要看全貌）。
     *
     * <p>返回 {@link com.ai.dto.GuardWordView.Word} 只读视图（tasks 0.12：entity 不出
     * service 层），字段与实体 1:1 由 DTO 显式声明。
     */
    public List<GuardWordView.Word> listWords() {
        return GuardWordView.fromWords(wordRepository.list(new LambdaQueryWrapper<GuardWord>()
                .orderByAsc(GuardWord::getCategory)
                .orderByAsc(GuardWord::getWord)));
    }

    /**
     * 版本审计历史（倒序，回滚排查用）。
     *
     * <p>返回 {@link com.ai.dto.GuardWordView.Version} 只读视图（tasks 0.12）。
     */
    public List<GuardWordView.Version> listVersions(int limit) {
        return GuardWordView.fromVersions(versionRepository.list(
                new LambdaQueryWrapper<GuardWordVersion>()
                        .orderByDesc(GuardWordVersion::getVersion)
                        .last("LIMIT " + Math.max(1, Math.min(limit, 200)))));
    }

    /**
     * 参数合法集校验 + 词条文本规整。
     *
     * @return 去空白后的词条文本
     */
    private String requireValid(String category, String word, String matchMode, String action) {
        if (category == null || !CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("机审标签非法：" + category
                    + "（合法值：content-political/porn/violence/abuse）");
        }
        if (word == null || word.strip().isEmpty()) {
            throw new IllegalArgumentException("词条文本不能为空");
        }
        if (word.strip().length() > MAX_WORD_LEN) {
            throw new IllegalArgumentException("词条文本超长（≤" + MAX_WORD_LEN + "）：" + word.strip().length());
        }
        if (matchMode == null || !MATCH_MODES.contains(matchMode.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("匹配模式非法：" + matchMode + "（合法值：EXACT/FUZZY）");
        }
        if (action == null || !ACTIONS.contains(action.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("处置动作非法：" + action + "（合法值：BLOCK/SUSPICIOUS）");
        }
        return word.strip();
    }

    /**
     * 版本递增 + 审计行落库（改动语义上的第一步）。
     *
     * @param changeDesc 改动摘要
     * @param operator   操作人
     * @return 新版本号
     */
    private long bumpVersion(String changeDesc, String operator) {
        Long maxVersion = versionRepository.list(new LambdaQueryWrapper<GuardWordVersion>()
                .orderByDesc(GuardWordVersion::getVersion)
                .last("LIMIT 1"))
                .stream().findFirst().map(GuardWordVersion::getVersion).orElse(0L);
        long next = maxVersion + 1;
        GuardWordVersion row = new GuardWordVersion();
        row.setVersion(next);
        row.setChangeDesc(changeDesc.length() > 255 ? changeDesc.substring(0, 255) : changeDesc);
        row.setCreatedBy(operator == null || operator.isBlank() ? "admin" : operator);
        row.setCreatedAt(LocalDateTime.now());
        versionRepository.save(row);
        return next;
    }

    /**
     * 本机刷新 + Redis 广播（改动语义上的收尾步）。
     *
     * <p>刷新失败不阻断改动结果返回（DB 已是事实源，本机旧缓存由轮询兜底收敛）；
     * 广播无返回值（PUBLISH 即忘），丢失场景同样由轮询兜底——这就是双保险的意义。
     *
     * @param version 本次改动版本号
     * @param reason  触发原因（日志）
     * @return 版本号（透传）
     */
    private long refreshAndBroadcast(long version, String reason) {
        try {
            libraryService.refresh(reason);
        } catch (Exception e) {
            log.warn("词库本机刷新失败（等轮询兜底）：{}", e.getClass().getSimpleName());
        }
        try {
            redisTemplate.convertAndSend(com.ai.common.RedisKeys.GUARD_WORD_REFRESH_CHANNEL,
                    String.valueOf(version));
        } catch (Exception e) {
            log.warn("词库热更新广播失败（等轮询兜底）：{}", e.getClass().getSimpleName());
        }
        return version;
    }
}
