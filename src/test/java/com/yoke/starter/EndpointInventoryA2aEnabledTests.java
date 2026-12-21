package com.yoke.starter;

import com.yoke.support.EndpointInventory;
import com.yoke.support.RedisIntegrationTest;
import com.yoke.support.StubModelConfiguration;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 把 A2A 服务端和远端转发都打开之后，端点清单恰好多出三个，且都是 Yoke 自己的控制器
 * （受 token、读体顺序、@SafeId 约束，见 A2aServerEndToEndTests）。官方 A2A starter 的根路径 POST 不在其中。
 */
@SpringBootTest(properties = {
        "yoke.a2a.server.enabled=true",
        "yoke.a2a.server.token=unit-test-token-0123456789",
        "yoke.a2a.remote.url=http://127.0.0.1:1"})
@ActiveProfiles("test")
@Import(StubModelConfiguration.class)
class EndpointInventoryA2aEnabledTests extends RedisIntegrationTest {

    @Autowired
    ApplicationContext context;

    @Test
    void 开启A2A后端点清单只多出Yoke自己的三个() {
        assertThat(EndpointInventory.handlerMethods(context)).containsExactlyInAnyOrder(
                "POST /api/chat", "POST /api/chat/stream",
                "GET /.well-known/agent-card.json", "POST /a2a", "POST /api/chat/remote",
                "GET /actuator", "GET /actuator/health", "GET /actuator/health/**", "GET /actuator/info",
                "GET /actuator/metrics", "GET /actuator/metrics/{requiredMetricName}", "GET /actuator/prometheus");
    }
}
