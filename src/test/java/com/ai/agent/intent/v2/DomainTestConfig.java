package com.ai.agent.intent.v2;

import com.ai.config.AiCsProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** 读取和部署相同的领域配置，每次创建新的绑定对象，避免测试之间相互污染。 */
public final class DomainTestConfig {
    private DomainTestConfig() {
    }

    /** @return 实际发布的 YAML，经 Spring 占位符解析和类型化绑定。 */
    public static AiCsProperties load(String... overrides) {
        var env = new StandardEnvironment();
        try {
            for (String override : overrides) {
                new YamlPropertySourceLoader().load(override, new ClassPathResource(override))
                        .forEach(env.getPropertySources()::addFirst);
            }
            var yaml = new ClassPathResource("domain-agents.yml");
            new YamlPropertySourceLoader().load("domains", yaml).forEach(env.getPropertySources()::addLast);
            return Binder.get(env).bind("ai.cs", AiCsProperties.class).get();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
