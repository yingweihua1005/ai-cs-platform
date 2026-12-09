package com.ai.guard;

import java.util.List;

/**
 * 词库供给接口（guard 包 ↔ 词库服务的边界，守卫增强 D-GM-5）。
 *
 * <p><b>为什么是接口</b>：词库事实源在 MySQL，加载与热更新要访问 repository / Redis，
 * 而 guard 包不得依赖 repository（ArchUnit 门禁）。实现放在 service 层
 * （{@code com.ai.service.GuardWordLibraryService}），guard 包的规则引擎只依赖本接口
 * 拿「当前自动机快照」——热更新对判定链路透明。
 *
 * <p><b>线程语义</b>：{@link #current()} 会被每轮判定的执行线程调用，
 * 实现必须无锁读取（内部用原子引用持快照），返回的 {@link GuardWordMatcher} 不可变。
 *
 * @author ai-cs-platform
 */
public interface WordLibrary {

    /**
     * 取当前生效的词库自动机快照。
     *
     * <p>热更新期间旧快照仍然完整可用（自动机对象原子替换引用），调用方无需加锁。
     *
     * @return 当前自动机（不为 null；空词库返回零命中实例）
     */
    GuardWordMatcher current();

    /**
     * 词库关闭时的空实现：匹配恒为空，不抛异常。
     *
     * @return 空词库实例（current() 返回零命中匹配器）
     */
    static WordLibrary empty() {
        return new WordLibrary() {
            @Override
            public GuardWordMatcher current() {
                return GuardWordMatcher.empty();
            }
        };
    }
}
