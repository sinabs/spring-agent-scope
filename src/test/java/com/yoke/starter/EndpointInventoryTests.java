package com.yoke.starter;

import com.yoke.tool.SharedToolkit;
import com.yoke.support.EndpointInventory;
import com.yoke.support.RedisIntegrationTest;
import com.yoke.support.StubModelConfiguration;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.executor.runner.AgentRunner;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.function.RouterFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 端点清单回归：启动完整上下文（默认配置），枚举所有 HTTP 映射，必须精确等于约定。
 * 以后引入 starter 多出了控制器入口（比如官方的 chat-completions、AG-UI、admin、A2A），这里会立刻变红，
 * 逼着改动者回答「它有认证吗、走的是收紧过的 Agent 吗、标识校验了吗」。
 *
 * <p>不覆盖的范围：Servlet / Filter 注册的路径（ServletRegistrationBean、@WebServlet）、欢迎页、
 * 依赖 jar 里自带的静态资源；本项目目录下的 static 资源由单独的一条测试检查。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(StubModelConfiguration.class)
class EndpointInventoryTests extends RedisIntegrationTest {

    @Autowired
    ApplicationContext context;

    @Autowired
    MockMvc mvc;

    @Test
    void 默认配置下所有HTTP映射精确等于约定() {
        assertThat(EndpointInventory.handlerMethods(context)).containsExactlyInAnyOrder(
                // Yoke 自己的业务入口
                "POST /api/chat", "POST /api/chat/stream",
                // Actuator：只暴露 health / info / metrics / prometheus（见 ActuatorExposureTests）
                "GET /actuator", "GET /actuator/health", "GET /actuator/health/**", "GET /actuator/info",
                "GET /actuator/metrics", "GET /actuator/metrics/{requiredMetricName}", "GET /actuator/prometheus");
    }

    @Test
    void 没有任何函数式路由和按Bean名映射的处理器() {
        assertThat(context.getBeansOfType(RouterFunction.class)).isEmpty();
        assertThat(context.getBeanNamesForType(Object.class)).as("没有以 / 开头的 Bean 名（BeanNameUrlHandlerMapping 的入口）")
                .noneMatch(name -> name.startsWith("/"));
    }

    @Test
    void 按URL模式映射的只有Boot默认的静态资源处理器() {
        assertThat(EndpointInventory.urlMappings(context)).containsExactlyInAnyOrder("/**", "/webjars/**");
    }

    @Test
    void 官方starter的协议入口一律不存在() throws Exception {
        // 路径来自 AgentScope 各 starter 的控制器映射：chat-completions、AG-UI、admin、A2A starter（根路径 POST）
        mvc.perform(post("/v1/chat/completions").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());
        mvc.perform(post("/agui/run").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());
        mvc.perform(post("/agui/run/default").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());
        mvc.perform(get("/v1/admin/sessions")).andExpect(status().isNotFound());
        mvc.perform(get("/actuator/agentscope-agents")).andExpect(status().isNotFound());
        // starter 的 JSON-RPC 入口在根路径；根路径没有任何处理器，返回 404（排除业务控制器的 400/401）
        mvc.perform(post("/").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());
        // Yoke 自己的 A2A 端点默认也不存在（A2aDisabledByDefaultTests 另有详细断言）
        mvc.perform(get("/.well-known/agent-card.json")).andExpect(status().isNotFound());
    }

    @Test
    @SuppressWarnings("removal") // 官方 starter 的 Memory 在 AgentScope 中已标记待删除，这里断言它没有被创建
    void 官方单例Agent_原型Memory_原型Toolkit都不在容器里() {
        // agentscope.agent.enabled=false：官方 starter 一个都不创建；Yoke 的工具模板包在 SharedToolkit 里，不是 Toolkit 类型
        assertThat(context.getBeanNamesForType(ReActAgent.class)).isEmpty();
        assertThat(context.getBeanNamesForType(io.agentscope.core.memory.Memory.class)).isEmpty();
        assertThat(context.getBeanNamesForType(Toolkit.class)).isEmpty();
        assertThat(context.getBeanNamesForType(SharedToolkit.class)).hasSize(1);
    }

    @Test
    void 本项目的资源目录里没有会被静态资源映射直接对外的文件() throws Exception {
        // /** 静态资源映射会把这几个目录下的文件原样对外，等于无认证入口；只看本项目自己的输出目录（file: 协议），不含依赖 jar
        for (String root : new String[] {"static", "public", "resources", "META-INF/resources"}) {
            for (java.net.URL url : java.util.Collections.list(getClass().getClassLoader().getResources(root))) {
                assertThat(url.getProtocol()).as("%s 不应出现在本项目的 classpath 目录里：%s", root, url).isNotEqualTo("file");
            }
        }
    }

    @Test
    void A2A服务端的Bean默认不存在() {
        // 手写的 A2A 服务端用的是 server 模块（在类路径上），所以这两个类型能直接引用；默认关闭时容器里不该有它们
        assertThat(context.getBeanNamesForType(AgentRunner.class)).isEmpty();
        assertThat(context.getBeanNamesForType(AgentScopeA2aServer.class)).isEmpty();
        // 官方 a2a starter 还有 agentRunnerWithBuilder 一条路：容器里有 ReActAgent.Builder Bean 就生效。Yoke 的 Builder 在 HarnessAgentFactory 里每请求现建，不是 Bean
        assertThat(context.getBeanNamesForType(ReActAgent.Builder.class)).isEmpty();
    }
}
