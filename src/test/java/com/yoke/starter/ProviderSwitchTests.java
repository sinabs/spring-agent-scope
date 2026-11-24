package com.yoke.starter;

import java.nio.file.Path;

import com.yoke.config.AgentConfiguration;
import com.yoke.config.YokeProperties;
import com.yoke.support.TestYokeProperties;
import com.yoke.tool.SharedToolkit;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.anthropic.AnthropicChatModel;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.model.gemini.GeminiChatModel;
import io.agentscope.extensions.model.ollama.OllamaChatModel;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.DistributedStore;
import io.agentscope.spring.boot.AgentscopeAutoConfiguration;
import io.agentscope.spring.boot.anthropic.AnthropicAutoConfiguration;
import io.agentscope.spring.boot.dashscope.DashScopeAutoConfiguration;
import io.agentscope.spring.boot.gemini.GeminiAutoConfiguration;
import io.agentscope.spring.boot.ollama.OllamaAutoConfiguration;
import io.agentscope.spring.boot.openai.OpenAIAutoConfiguration;
import io.agentscope.spring.boot.properties.AgentscopeProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 换模型 starter 只改三处：依赖、{@code agentscope.model.provider}、对应的 {@code agentscope.<provider>.*}。
 * 五家 starter 的自动配置同时在类路径上（另外四家只在测试类路径里），每次只允许一个 Model 生效。
 * 这些测试不发真实请求，只验证装配结果。
 */
class ProviderSwitchTests {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OpenAIAutoConfiguration.class, DashScopeAutoConfiguration.class,
                    AnthropicAutoConfiguration.class, GeminiAutoConfiguration.class, OllamaAutoConfiguration.class,
                    AgentscopeAutoConfiguration.class));

    @Test
    void provider为openai时只有OpenAI一个Model() {
        runner.withPropertyValues("agentscope.model.provider=openai", "agentscope.openai.model-name=m",
                "agentscope.openai.api-key=sk-test").run(context -> {
                    assertThat(context.getBeansOfType(Model.class)).hasSize(1);
                    assertThat(context.getBean(Model.class)).isInstanceOf(OpenAIChatModel.class);
                });
    }

    @Test
    void provider为dashscope时只有DashScope一个Model() {
        runner.withPropertyValues("agentscope.model.provider=dashscope", "agentscope.dashscope.model-name=m",
                "agentscope.dashscope.api-key=sk-test").run(context -> {
                    assertThat(context.getBeansOfType(Model.class)).hasSize(1);
                    assertThat(context.getBean(Model.class)).isInstanceOf(DashScopeChatModel.class);
                });
    }

    @Test
    void provider为anthropic时只有Anthropic一个Model() {
        runner.withPropertyValues("agentscope.model.provider=anthropic", "agentscope.anthropic.model-name=m",
                "agentscope.anthropic.api-key=sk-test").run(context -> {
                    assertThat(context.getBeansOfType(Model.class)).hasSize(1);
                    assertThat(context.getBean(Model.class)).isInstanceOf(AnthropicChatModel.class);
                });
    }

    @Test
    void provider为gemini时只有Gemini一个Model() {
        runner.withPropertyValues("agentscope.model.provider=gemini", "agentscope.gemini.model-name=m",
                "agentscope.gemini.api-key=sk-test").run(context -> {
                    assertThat(context.getBeansOfType(Model.class)).hasSize(1);
                    assertThat(context.getBean(Model.class)).isInstanceOf(GeminiChatModel.class);
                });
    }

    @Test
    void provider为ollama时只有Ollama一个Model() {
        runner.withPropertyValues("agentscope.model.provider=ollama", "agentscope.ollama.model-name=m").run(context -> {
            assertThat(context.getBeansOfType(Model.class)).hasSize(1);
            assertThat(context.getBean(Model.class)).isInstanceOf(OllamaChatModel.class);
        });
    }

    @Test
    void 各家的配置前缀互不干扰_只有被选中的provider读自己的配置() {
        // 五家的配置都写了，只有 provider 指向的那一家生效
        runner.withPropertyValues("agentscope.model.provider=ollama", "agentscope.ollama.model-name=m",
                "agentscope.openai.model-name=m", "agentscope.openai.api-key=sk-test",
                "agentscope.dashscope.model-name=m", "agentscope.dashscope.api-key=sk-test").run(context -> {
                    assertThat(context.getBeansOfType(Model.class)).hasSize(1);
                    assertThat(context.getBean(Model.class)).isInstanceOf(OllamaChatModel.class);
                });
    }

    @Test
    void 不写provider时只有DashScope会被激活_其余各家都要显式指定() {
        // 陷阱：忘了写 provider，但配了 openai 的 key，结果官方会去找 DashScope 的 key 然后启动失败
        runner.withPropertyValues("agentscope.openai.model-name=m", "agentscope.openai.api-key=sk-test").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("agentscope.dashscope.api-key must be configured");
        });
    }

    @Test
    void 不写provider且配了DashScope的key_会悄悄用上DashScope() {
        runner.withPropertyValues("agentscope.dashscope.model-name=m", "agentscope.dashscope.api-key=sk-test",
                "agentscope.openai.model-name=m", "agentscope.openai.api-key=sk-test").run(context -> {
                    assertThat(context.getBeansOfType(Model.class)).hasSize(1);
                    assertThat(context.getBean(Model.class)).isInstanceOf(DashScopeChatModel.class);
                });
    }

    @Test
    void 选中的provider自己的enabled关掉后没有任何Model() {
        runner.withPropertyValues("agentscope.model.provider=openai", "agentscope.openai.enabled=false",
                "agentscope.openai.model-name=m", "agentscope.openai.api-key=sk-test").run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeansOfType(Model.class)).isEmpty();
                });
    }

    @Test
    void 用户自己的Model压过所有provider() {
        Model mine = mock(Model.class);
        runner.withPropertyValues("agentscope.model.provider=openai", "agentscope.openai.model-name=m",
                "agentscope.openai.api-key=sk-test").withBean("myModel", Model.class, () -> mine).run(context -> {
                    assertThat(context.getBeansOfType(Model.class)).hasSize(1);
                    assertThat(context.getBean(Model.class)).isSameAs(mine);
                });
    }

    @Test
    void provider拼错时官方静默不创建Model_Yoke的装配入口会明确报缺少Model(@TempDir Path workspace) {
        runner.withPropertyValues("agentscope.model.provider=opnai", "agentscope.openai.model-name=m",
                        "agentscope.openai.api-key=sk-test")
                .withBean(DistributedStore.class, () -> mock(DistributedStore.class))
                .withBean(SharedToolkit.class, () -> new SharedToolkit(new Toolkit()))
                .withBean(YokeProperties.class, () -> TestYokeProperties.defaults(workspace.toString()))
                .withBean(AgentscopeProperties.class, AgentscopeProperties::new)
                .withUserConfiguration(AgentConfiguration.class)
                .run(context -> {
                    // 官方 starter 对拼错的 provider 什么都不报，是 Yoke 的 HarnessAgentFactory 需要 Model 才把问题暴露在启动期
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("NoSuchBeanDefinitionException")
                            .hasStackTraceContaining("io.agentscope.core.model.Model");
                });
    }
}
