package com.yoke.starter;

import java.io.IOException;
import java.util.Collections;

import org.junit.jupiter.api.Test;

import org.springframework.boot.SpringBootVersion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 传递依赖治理的回归（Gradle 视角）：版本只由两个 BOM 决定，同一个库不会有两个版本的 jar 同时在类路径上。
 *
 * <p>AgentScope 的各 starter 把 {@code spring-boot-autoconfigure} 声明成 optional，所以它根本不会传递进来，
 * 不需要 Maven 式的 {@code <exclusions>}；真正要盯住的是：被 BOM 改写版本后仍然只有一份，
 * 以及 build.gradle 里排除的 Redisson / Lettuce 确实没进来。
 */
class DependencyGovernanceTests {

    private static int copiesOnClasspath(String className) throws IOException {
        String resource = className.replace('.', '/') + ".class";
        return Collections.list(Thread.currentThread().getContextClassLoader().getResources(resource)).size();
    }

    @Test
    void 关键库在类路径上只有一份() throws IOException {
        for (String type : new String[] {"org.springframework.boot.autoconfigure.SpringBootApplication",
                "io.agentscope.core.ReActAgent", "io.agentscope.spring.boot.AgentscopeAutoConfiguration",
                "com.fasterxml.jackson.databind.ObjectMapper", "tools.jackson.databind.ObjectMapper",
                "reactor.core.publisher.Mono", "okhttp3.OkHttpClient", "redis.clients.jedis.RedisClient"}) {
            assertThat(copiesOnClasspath(type)).as("%s 只能来自一个 jar", type).isEqualTo(1);
        }
    }

    @Test
    void SpringBoot的自动配置包与Boot版本一致() {
        String autoconfigure = org.springframework.boot.autoconfigure.SpringBootApplication.class.getPackage().getImplementationVersion();
        assertThat(autoconfigure).isEqualTo(SpringBootVersion.getVersion());
    }

    @Test
    void Jackson2的各模块被BOM对齐到同一个版本() {
        assertThat(com.fasterxml.jackson.databind.cfg.PackageVersion.VERSION)
                .hasToString(com.fasterxml.jackson.core.json.PackageVersion.VERSION.toString());
        assertThat(com.fasterxml.jackson.dataformat.yaml.PackageVersion.VERSION)
                .hasToString(com.fasterxml.jackson.core.json.PackageVersion.VERSION.toString());
    }

    @Test
    void 被排除的Redisson和Lettuce没有进类路径() {
        assertThatThrownBy(() -> Class.forName("org.redisson.Redisson")).isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName("io.lettuce.core.RedisClient")).isInstanceOf(ClassNotFoundException.class);
    }
}
