package com.ai.arch;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.core.RedisTemplate;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 分层架构门禁（tasks 0.12，5 条规则全量版）：把 CONSTITUTION §7.1 的分层约束变成可执行测试。
 *
 * <p>真实教训（2026-12-06）：TurnController 曾直接注入 TurnRepository / TurnEventRepository
 * 做 SSE 归属校验与补漏，越过 service 层直连 repository，靠人工 code review 没拦住。
 * 2026-12-09 补全判据要求的 5 条：④ entity 不出 controller（真实存量违规两处——
 * TurnController/AdminGuardWordController 直接序列化 ORM 实体出站，已改 DTO 收口）、
 * ⑤ repository 实现类必须继承 BaseRepository（统一仓储基座，防旁路自建仓储）。
 *
 * <p>本测试在每次构建时强制：
 * <ul>
 *   <li>controller 层不得依赖 repository / mapper 层；</li>
 *   <li>controller 层不得直连 Redis 基础设施（RedisTemplate / 监听容器），中间件访问只在 service；</li>
 *   <li>repository 层不得被 service 之外的任何业务层依赖；</li>
 *   <li>entity 不得被 controller 依赖（对外只出 dto，HTTP 契约由 DTO 显式声明）；</li>
 *   <li>repository 包内实现类必须继承 BaseRepository。</li>
 * </ul>
 *
 * <p><b>反向验证纪律</b>：每条规则上线前须「故意写一处违规 → 测试变红 → 撤销」取证，
 * 证明门禁真实生效而非空跑（判据原文要求）。
 */
class ArchConventionsTest {

    private static final String CONTROLLER = "com.ai.controller..";
    private static final String SERVICE = "com.ai.service..";
    private static final String REPOSITORY = "com.ai.repository..";
    private static final String MAPPER = "com.ai.mapper..";
    private static final String ENTITY = "com.ai.entity..";

    private static JavaClasses productionClasses() {
        return new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("com.ai");
    }

    /**
     * 规则①：controller 不得依赖 repository / mapper。
     * 教训来源：TurnController 直连 TurnRepository（见类注释）。
     */
    @Test
    void controllersMustNotDependOnRepositoriesOrMappers() {
        ArchRule rule = noClasses().that().resideInAPackage(CONTROLLER)
                .should().dependOnClassesThat().resideInAnyPackage(REPOSITORY, MAPPER);
        rule.check(productionClasses());
    }

    /**
     * 规则②：controller 不得直连 Redis 基础设施。
     * 中间件访问（RedisTemplate / 监听容器）收敛在 service 层，HTTP 层只做协议转换。
     */
    @Test
    void controllersMustNotTouchRedisInfrastructureDirectly() {
        ArchRule rule = noClasses().that().resideInAPackage(CONTROLLER)
                .should().dependOnClassesThat()
                .areAssignableTo(RedisTemplate.class)
                .orShould().dependOnClassesThat()
                .areAssignableTo(RedisMessageListenerContainer.class);
        rule.check(productionClasses());
    }

    /**
     * 规则③：只有 service（含 agent/channel 同性质的编排层）可依赖 repository。
     * 渠道服务（com.ai.channel..）与 agent 运行时属「编排业务的服务层」：
     * 渠道入站必须做身份映射/去重/落库，依赖 repository 是职责本体而非越界。
     */
    @Test
    void onlyServicesMayDependOnRepositories() {
        ArchRule rule = noClasses().that().resideOutsideOfPackages(SERVICE, REPOSITORY, "com.ai.agent..", "com.ai.channel..")
                .and().resideOutsideOfPackages("com.ai.config..")
                .should().dependOnClassesThat().resideInAPackage(REPOSITORY);
        rule.check(productionClasses());
    }

    /**
     * 规则④（tasks 0.12 判据）：entity 不得被 controller 依赖——对外只出 dto。
     *
     * <p>为什么重要：ORM 实体的字段演进会未经评审泄漏到 HTTP 契约（加一列内部
     * debug 字段就被静默带出）；DTO 是显式契约，出什么字段由 code review 把关。
     * 真实存量违规两处（2026-12-09 排查）：TurnController.getTurn 返回 Turn、
     * AdminGuardWordController 管理端点返回 GuardWord/GuardWordVersion、批量导入
     * 请求体用 List&lt;GuardWord&gt;——均已改 TurnView/GuardWordView/WorItem 收口。
     */
    @Test
    void entitiesMustNotLeakIntoControllers() {
        ArchRule rule = noClasses().that().resideInAPackage(CONTROLLER)
                .should().dependOnClassesThat().resideInAPackage(ENTITY);
        rule.check(productionClasses());
    }

    /**
     * 规则⑤（tasks 0.12 判据）：repository 包内实现类必须继承 BaseRepository。
     *
     * <p>为什么重要：统一仓储基座是「换 ORM / 加读写分离 / 加租户兜底校验 /
     * 慢查询埋点」的横切落点，旁路自建仓储会让横切能力出现缺口（某个 Repository
     * 悄悄绕过基建约定）。
     *
     * <p>谓词说明：ArchUnit 1.3.0 无 areConcreteClasses()，用「非接口」等价表达
     * （repository 包约定只有接口 + BaseRepository 抽象基类 + 具体实现，包内不出现
     * enum/record 等其他形态；BaseRepository 是抽象类天然不满足 beAssignableTo 自身
     * 的 concrete 判定——beAssignableTo 对抽象基类同样成立，但抽象类无意义故排除：
     * 此处以 areNotInterfaces 收窄到具体类与抽象类，BaseRepository 自身 assignable
     * 成立不会误报）。
     */
    @Test
    void repositoryImplementationsMustExtendBaseRepository() {
        ArchRule rule = classes().that().resideInAPackage(REPOSITORY)
                .and().areNotInterfaces()
                .should().beAssignableTo(com.ai.repository.BaseRepository.class);
        rule.check(productionClasses());
    }
}
