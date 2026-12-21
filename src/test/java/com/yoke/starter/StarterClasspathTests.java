package com.yoke.starter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import cn.hutool.core.util.StrUtil;
import org.junit.jupiter.api.Test;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 守住「类路径上有哪些 AgentScope 的自动配置」与「生产运行期有哪些 starter」。
 *
 * <p>协议类 starter（chat-completions、AG-UI、admin、A2A、Nacos、Jev）一旦进了类路径，
 * 它们的自动配置（部分是缺省就开启的）会立刻生效。这里直接复用 Spring Boot 自己的
 * {@link ImportCandidates#load} 读取所有 {@code AutoConfiguration.imports}（含行内 {@code #} 注释处理），
 * 把 {@code io.agentscope} 下的自动配置类精确固定下来，多一个少一个都会失败。
 * 同时读取构建期导出的生产 {@code runtimeClasspath} 清单，保证另外四家模型 starter 只留在测试类路径、不进生产包。
 */
class StarterClasspathTests {

    private static Set<String> agentscopeAutoConfigurations() {
        Set<String> result = new TreeSet<>();
        for (String name : ImportCandidates.load(AutoConfiguration.class, Thread.currentThread().getContextClassLoader())) {
            if (name.startsWith("io.agentscope.")) {
                result.add(name);
            }
        }
        return result;
    }

    private static Set<String> runtimeJars() throws IOException {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream("runtime-jars.txt")) {
            assertThat(Objects.nonNull(in)).as("build.gradle 的 writeRuntimeJars 应生成 runtime-jars.txt").isTrue();
            Set<String> jars = new TreeSet<>();
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                if (StrUtil.isNotBlank(line)) {
                    jars.add(line.strip());
                }
            }
            return jars;
        }
    }

    @Test
    void 类路径上的AgentScope自动配置精确等于约定() {
        assertThat(agentscopeAutoConfigurations()).containsExactlyInAnyOrder(
                "io.agentscope.spring.boot.AgentscopeAutoConfiguration",
                "io.agentscope.spring.boot.openai.OpenAIAutoConfiguration",
                // 下面四家只在测试类路径上，用于 ProviderSwitchTests
                "io.agentscope.spring.boot.dashscope.DashScopeAutoConfiguration",
                "io.agentscope.spring.boot.anthropic.AnthropicAutoConfiguration",
                "io.agentscope.spring.boot.gemini.GeminiAutoConfiguration",
                "io.agentscope.spring.boot.ollama.OllamaAutoConfiguration");
    }

    @Test
    void 协议类和基础设施类starter的自动配置一个都不在() {
        Set<String> found = agentscopeAutoConfigurations();
        for (String forbidden : new String[] {".chat.", ".agui.", ".admin.", ".a2a.", ".nacos.", ".jev."}) {
            assertThat(found).as("含 %s 的自动配置不能出现", forbidden).noneMatch(name -> name.contains(forbidden));
        }
    }

    @Test
    void 生产运行期类路径只含核心和OpenAI两个starter() throws IOException {
        Set<String> jars = runtimeJars();
        Set<String> starters = new TreeSet<>();
        for (String jar : jars) {
            if (jar.startsWith("agentscope-") && jar.contains("starter")) {
                starters.add(jar.replaceFirst("-\\d.*$", ""));
            }
        }
        assertThat(starters).containsExactlyInAnyOrder(
                "agentscope-spring-boot-starter",
                "agentscope-openai-spring-boot-starter");
        for (String testOnly : new String[] {"dashscope", "anthropic", "gemini", "ollama", "okhttp-sse"}) {
            assertThat(jars).as("生产运行期不应包含 %s", testOnly).noneMatch(jar -> jar.contains(testOnly));
        }
    }
}
