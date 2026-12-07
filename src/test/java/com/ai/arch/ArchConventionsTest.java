package com.ai.arch;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.core.RedisTemplate;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 分层架构门禁（tasks 0.12 最小版）：把 CONSTITUTION §7.1 的分层约束变成可执行测试。
 *
 * <p>真实教训（2026-12-06）：TurnController 曾直接注入 TurnRepository / TurnEventRepository
 * 做 SSE 归属校验与补漏，越过 service 层直连 repository，靠人工 code review 没拦住。
 * 此后本测试在每次构建时强制：
 * <ul>
 *   <li>controller 层不得依赖 repository / mapper 层；</li>
 *   <li>controller 层不得直连 Redis 基础设施（RedisTemplate / 监听容器），中间件访问只在 service；</li>
 *   <li>repository 层不得被 service 之外的任何业务层依赖。</li>
 * </ul>
 */
class ArchConventionsTest {

    private static final String CONTROLLER = "com.ai.controller..";
    private static final String SERVICE = "com.ai.service..";
    private static final String REPOSITORY = "com.ai.repository..";
    private static final String MAPPER = "com.ai.mapper..";

    private static JavaClasses productionClasses() {
        return new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("com.ai");
    }

    @Test
    void controllersMustNotDependOnRepositoriesOrMappers() {
        ArchRule rule = noClasses().that().resideInAPackage(CONTROLLER)
                .should().dependOnClassesThat().resideInAnyPackage(REPOSITORY, MAPPER);
        rule.check(productionClasses());
    }

    @Test
    void controllersMustNotTouchRedisInfrastructureDirectly() {
        ArchRule rule = noClasses().that().resideInAPackage(CONTROLLER)
                .should().dependOnClassesThat()
                .areAssignableTo(RedisTemplate.class)
                .orShould().dependOnClassesThat()
                .areAssignableTo(RedisMessageListenerContainer.class);
        rule.check(productionClasses());
    }

    @Test
    void onlyServicesMayDependOnRepositories() {
        // service 层是唯一允许依赖 repository 的业务层（repository 互查与框架内部除外）
        // 渠道服务（com.ai.channel..）与 agent 运行时同属「编排业务的服务层」：
        // 渠道入站必须做身份映射/去重/落库，依赖 repository 是其职责本体而非越界
        ArchRule rule = noClasses().that().resideOutsideOfPackages(SERVICE, REPOSITORY, "com.ai.agent..", "com.ai.channel..")
                .and().resideOutsideOfPackages("com.ai.config..")
                .should().dependOnClassesThat().resideInAPackage(REPOSITORY);
        rule.check(productionClasses());
    }
}
