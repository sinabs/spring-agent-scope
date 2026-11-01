package com.yoke.starter;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 守住「类路径上有哪些 AgentScope 的自动配置」。
 *
 * <p>协议类 starter（chat-completions、AG-UI、admin、A2A、Nacos、Jev）一旦进了类路径，
 * 它们的自动配置（部分是缺省就开启的）会立刻生效。这里扫描所有 {@code AutoConfiguration.imports}，
 * 把 {@code io.agentscope} 下的自动配置类精确固定下来，多一个少一个都会失败。
 * 测试类路径比生产多四家模型 starter（见 build.gradle），所以期望集合里有它们；协议类一个都不在。
 */
class StarterClasspathTests {

    private static final String IMPORTS = "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";

    private static Set<String> agentscopeAutoConfigurations() throws IOException {
        Set<String> result = new TreeSet<>();
        for (URL url : Collections.list(Thread.currentThread().getContextClassLoader().getResources(IMPORTS))) {
            try (var in = url.openStream()) {
                for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                    String name = line.strip();
                    if (name.startsWith("io.agentscope.")) {
                        result.add(name);
                    }
                }
            }
        }
        return result;
    }

    @Test
    void 类路径上的AgentScope自动配置精确等于约定() throws IOException {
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
    void 协议类和基础设施类starter的自动配置一个都不在() throws IOException {
        Set<String> found = agentscopeAutoConfigurations();
        for (String forbidden : new String[] {".chat.", ".agui.", ".admin.", ".a2a.", ".nacos.", ".jev."}) {
            assertThat(found).as("含 %s 的自动配置不能出现", forbidden).noneMatch(name -> name.contains(forbidden));
        }
    }
}
