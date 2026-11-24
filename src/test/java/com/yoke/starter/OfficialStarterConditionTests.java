package com.yoke.starter;

import java.util.Set;

import com.yoke.tool.ChatTools;
import com.yoke.tool.SharedToolkit;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.spring.boot.AgentscopeAutoConfiguration;
import io.agentscope.spring.boot.openai.OpenAIAutoConfiguration;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 实证 AgentScope 官方核心 starter 自动配置的三个条件注解，这些测试用于教学，也用于回归：
 * 框架升级后只要行为变了（开关语义、原型作用域、让位规则），这里就会变红。
 *
 * <ul>
 *   <li>{@code @ConditionalOnProperty}：{@code agentscope.agent.enabled} 是总开关，缺省等于关；</li>
 *   <li>{@code @ConditionalOnMissingBean}：用户自己的同类型 Bean 优先；</li>
 *   <li>{@code @Scope("prototype")}：Memory 和 Toolkit 每次注入都是新实例，跨对象共享必须显式传递。</li>
 * </ul>
 */
@SuppressWarnings("removal") // 官方 starter 的 Memory 在 AgentScope 中已标记待删除，这里就是要测它
class OfficialStarterConditionTests {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OpenAIAutoConfiguration.class, AgentscopeAutoConfiguration.class))
            .withPropertyValues("agentscope.model.provider=openai", "agentscope.openai.model-name=gpt-test",
                    "agentscope.openai.api-key=sk-test");

    // ---- @ConditionalOnProperty：总开关 ----

    @Test
    void 开关缺省时只有Model没有Agent_Memory_Toolkit() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(Model.class);
            assertThat(context).doesNotHaveBean(ReActAgent.class);
            assertThat(context).doesNotHaveBean(io.agentscope.core.memory.Memory.class);
            assertThat(context).doesNotHaveBean(Toolkit.class);
        });
    }

    @Test
    void 开关显式关闭和缺省效果相同() {
        runner.withPropertyValues("agentscope.agent.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(ReActAgent.class);
            assertThat(context).doesNotHaveBean(io.agentscope.core.memory.Memory.class);
            assertThat(context).doesNotHaveBean(Toolkit.class);
            assertThat(context).hasSingleBean(Model.class);
        });
    }

    @Test
    void 开关打开后多出一个单例Agent和两个原型Bean() {
        runner.withPropertyValues("agentscope.agent.enabled=true").run(context -> {
            assertThat(context).hasSingleBean(ReActAgent.class);
            assertThat(context.isSingleton("agentscopeReActAgent")).as("Agent 是单例").isTrue();
            assertThat(context.isPrototype("agentscopeMemory")).as("Memory 是原型").isTrue();
            assertThat(context.isPrototype("agentscopeToolkit")).as("Toolkit 是原型").isTrue();
        });
    }

    @Test
    void 没有Model时即使开关打开Agent也静默不存在() {
        // provider 写错（或 openai.enabled=false）时 Model 不创建，@ConditionalOnBean(Model) 让 Agent 也跟着消失，没有任何报错
        runner.withPropertyValues("agentscope.agent.enabled=true", "agentscope.model.provider=typo").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(Model.class);
            assertThat(context).doesNotHaveBean(ReActAgent.class);
        });
    }

    // ---- @ConditionalOnMissingBean：用户 Bean 优先 ----

    @Test
    void 用户自己的Model优先_官方的OpenAI模型让位() {
        Model mine = mock(Model.class);
        runner.withBean("myModel", Model.class, () -> mine).run(context -> {
            assertThat(context).hasSingleBean(Model.class);
            assertThat(context.getBean(Model.class)).isSameAs(mine);
        });
    }

    @Test
    void 用户自己的Toolkit优先_官方原型Toolkit让位且官方Agent用的就是它() {
        Toolkit mine = new Toolkit();
        mine.registerTool(new ChatTools());
        runner.withPropertyValues("agentscope.agent.enabled=true").withBean("myToolkit", Toolkit.class, () -> mine)
                .run(context -> {
                    assertThat(context).hasSingleBean(Toolkit.class);
                    assertThat(context).doesNotHaveBean("agentscopeToolkit");
                    assertThat(context.getBean(Toolkit.class)).isSameAs(mine);
                    // 用户 Bean 优先的另一面：官方单例 Agent 会直接用上它，于是这些工具就挂在一个没有任何权限收紧的 Agent 上
                    assertThat(context.getBean(ReActAgent.class).getToolkit().getToolNames()).containsExactlyInAnyOrderElementsOf(mine.getToolNames());
                    assertThat(mine.getToolNames()).isNotEmpty();
                });
    }

    @Test
    void 用户自己的Memory和Agent同样让位() {
        io.agentscope.core.memory.Memory myMemory = new io.agentscope.core.memory.InMemoryMemory();
        try (ReActAgent myAgent = ReActAgent.builder().name("mine").model(mock(Model.class)).build()) {
            runner.withPropertyValues("agentscope.agent.enabled=true")
                    .withBean("myMemory", io.agentscope.core.memory.Memory.class, () -> myMemory)
                    .withBean("myAgent", ReActAgent.class, () -> myAgent)
                    .run(context -> {
                        assertThat(context).hasSingleBean(io.agentscope.core.memory.Memory.class);
                        assertThat(context.getBean(io.agentscope.core.memory.Memory.class)).isSameAs(myMemory);
                        assertThat(context).hasSingleBean(ReActAgent.class);
                        assertThat(context.getBean(ReActAgent.class)).isSameAs(myAgent);
                    });
        }
    }

    // ---- @Scope("prototype")：原型作用域的坑 ----

    @Configuration(proxyBeanMethods = false)
    static class TwoConsumers {

        static class A {
            @Autowired
            Toolkit toolkit;
        }

        static class B {
            @Autowired
            Toolkit toolkit;
        }

        @Bean
        A a() {
            return new A();
        }

        @Bean
        B b() {
            return new B();
        }
    }

    @Test
    void 直接注入原型Toolkit_每个使用者拿到的是不同的实例() {
        runner.withPropertyValues("agentscope.agent.enabled=true").withUserConfiguration(TwoConsumers.class).run(context -> {
            Toolkit inA = context.getBean(TwoConsumers.A.class).toolkit;
            Toolkit inB = context.getBean(TwoConsumers.B.class).toolkit;

            assertThat(inA).isNotSameAs(inB);
            // 坑：在 A 的 Toolkit 上注册工具，B 看不到，官方 Agent 里的那一份也看不到
            inA.registerTool(new ChatTools());
            assertThat(inA.getToolNames()).isNotEmpty();
            assertThat(inB.getToolNames()).as("B 拿到的是另一个 Toolkit，注册对它无效").isEmpty();
            assertThat(context.getBean(ReActAgent.class).getToolkit().getToolNames()).as("官方 Agent 自己的 Toolkit 也没有这些工具")
                    .isEmpty();
        });
    }

    @Test
    void 每次getBean都得到新的Memory和Toolkit() {
        runner.withPropertyValues("agentscope.agent.enabled=true").run(context -> {
            assertThat(context.getBean(io.agentscope.core.memory.Memory.class))
                    .isNotSameAs(context.getBean(io.agentscope.core.memory.Memory.class));
            assertThat(context.getBean(Toolkit.class)).isNotSameAs(context.getBean(Toolkit.class));
        });
    }

    // ---- Yoke 的做法：SharedToolkit ----

    @Test
    void SharedToolkit是单例包装_每次拿到同一份模板_且不会和官方原型Toolkit撞车() {
        Toolkit template = new Toolkit();
        template.registerTool(new ChatTools());
        Set<String> expected = Set.copyOf(template.getToolNames());

        runner.withPropertyValues("agentscope.agent.enabled=true")
                .withBean(SharedToolkit.class, () -> new SharedToolkit(template))
                .run(context -> {
                    // 同时存在官方原型 Toolkit 和 SharedToolkit：按 Toolkit 类型注入仍然只有一个候选，不会 NoUniqueBean
                    assertThat(context.getBeanNamesForType(Toolkit.class)).containsExactly("agentscopeToolkit");
                    assertThat(context.getBean(SharedToolkit.class).toolkit()).isSameAs(template);
                    assertThat(context.getBean(SharedToolkit.class).toolkit()).isSameAs(context.getBean(SharedToolkit.class).toolkit());
                    assertThat(context.getBean(SharedToolkit.class).toolkit()).isNotSameAs(context.getBean(Toolkit.class));
                    assertThat(Set.copyOf(context.getBean(SharedToolkit.class).toolkit().getToolNames())).isEqualTo(expected);
                });
    }
}
