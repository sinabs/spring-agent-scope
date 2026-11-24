package com.yoke.support;

import java.util.List;

import com.yoke.config.YokeProperties;
import org.jspecify.annotations.NonNull;

/**
 * 测试用的 {@link YokeProperties} 工厂：只在这里调用全参构造器，给 YokeProperties 加字段时只需改这一处。
 */
public final class TestYokeProperties {

    private TestYokeProperties() {
    }

    /** 默认实例：本机 Redis 地址、默认压缩参数、不启用向量检索 / MCP / A2A / Nacos。 */
    public static @NonNull YokeProperties defaults(@NonNull String workspace) {
        return withRedisUri("redis://127.0.0.1:6379", workspace);
    }

    /** 只覆盖 Redis 连接串。 */
    public static @NonNull YokeProperties withRedisUri(@NonNull String uri, @NonNull String workspace) {
        return new YokeProperties(new YokeProperties.Redis(uri, "yoke:"), new YokeProperties.Compaction(30, 10), workspace,
                new YokeProperties.Knowledge(new YokeProperties.Knowledge.Embedding(null, null, null, null, null)),
                new YokeProperties.Mcp(List.of()), YokeProperties.A2a.disabled(), YokeProperties.Nacos.disabled());
    }
}
