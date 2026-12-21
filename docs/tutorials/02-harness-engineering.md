# Yoke in Practice 02: The Harness Layer — Putting an Agent Kernel Inside Production Boundaries (Spring Boot 4.1 + AgentScope + Redis)

- Does your agent keep conversation history in memory—losing everything on restart and talking past itself across multiple replicas?
- After switching to `HarnessAgent`, have you actually counted which tools it registers by default?
- When you set the compaction token threshold to `0`, does that disable it or turn on dynamic mode?
- Against a real model with a 6-message trigger, how many times does compaction fire over 8 turns, and which message actually holds the summary?
- Bottom line of this lesson: we replaced `ReActAgent` with `HarnessAgent`. History now lives in Redis, surviving restarts and shared across replicas. File, shell, and web tools are disabled at assembly time rather than blocked at runtime. Compaction was verified end-to-end against a real model, and the summary lands in the first message of `context`.

> All code in this lesson comes from the Yoke repository (Spring Boot 4.1.2, AgentScope Java, JDK 25, Gradle, single module). All runtime outputs are from real runs: Redis is a real container started via `docker compose`, and the model is a real LLM (Volcengine Ark, OpenAI-compatible API).

By the end of the previous lesson, Yoke had an agent capable of streaming output, with history stored in `InMemoryAgentStateStore`. Note that the streaming path already differs from the original Lesson 01: the custom `EventCodec` and private event schema (`textDelta`, `toolCall`, `done`, ...) from Lesson 01 were replaced in Lesson 01 Extra with standard AG-UI events backed by the official `AguiAgentAdapter`. This lesson builds on top of Lesson 01 Extra, so whenever we mention the streaming endpoint below, we mean the AG-UI version of `POST /api/chat/stream`. That setup had three flaws: history was lost on restart, replicas did not share state, and long conversations would eventually overflow the context window. Zooming out further, a whole set of production concerns were still unaddressed: who records how long each call takes? Can the model read files on the server or run shell commands?

None of these belong to the "reasoning loop" itself; they are about putting the reasoning loop inside production boundaries. AgentScope assigns the former to `ReActAgent` and the latter to `HarnessAgent`. This lesson migrates Yoke from `ReActAgent` to `HarnessAgent` and covers:

1. Clarifying the division of responsibilities between `HarnessAgent` and `ReActAgent`, and the three objects they share;
2. Addressing sessions by `(userId, sessionId)`, moving state to Redis, and failing fast at startup;
3. Compaction, middleware, and permission trade-offs;
4. A pitfall you only discover by reading the source code: `HarnessAgent.Builder` cannot be shared the way `ReActAgent.Builder` can.

## 1. HarnessAgent vs. ReActAgent: Thin Wrapper, Heavy Engineering

Start with dependencies. Harness does not live in the core artifact; it has its own coordinates, both managed by AgentScope's BOM. Yoke follows its rule of declaring versions only in `libs.versions.toml`:

```toml
# gradle/libs.versions.toml
agentscope-harness = { module = "io.agentscope:agentscope-harness" }
agentscope-redis = { module = "io.agentscope:agentscope-extensions-redis" }
```

```groovy
// build.gradle
implementation libs.agentscope.harness
implementation libs.agentscope.redis
```

Neither dependency carries a version number; `agentscope-bom` manages both.

`HarnessAgent` is declared as `public class HarnessAgent implements Agent, AutoCloseable`. Notice it is **not** a subclass of `ReActAgent`—it holds a `ReActAgent delegate`. The entire reasoning loop (calling the model, parsing tool calls, executing tools, calling the model again) is delegated to the kernel; Harness works outside the kernel and during assembly. What it adds falls into a few buckets:

- Workspace: `AGENTS.md`, `MEMORY.md`, memory files, and session dumps;
- Built-in tools for filesystem, shell, web, and more;
- Sub-agents, skills, and plan mode;
- Compaction (automatic summarization when the context approaches capacity);
- Attaching a suite of middleware at assembly time and wiring up storage.

In short, it is a "thin wrapper, heavy engineering" design: runtime semantics stay the same, and what changes is how much gets wired inside `build()`. I ran a one-off measurement (the exact count is not pinned in tests; `ToolPermissionTests` only compares sets): using a stub model that records the tool list, building a `HarnessAgent` with nothing disabled, and invoking `call` once, the model received **23** tools in total: `agent_list`, `agent_send`, `agent_spawn`, `edit_file`, `execute`, `glob_files`, `grep_files`, `list_files`, `load_skill_through_path`, `memory_get`, `memory_save`, `memory_search`, `read_file`, `session_history`, `session_list`, `session_search`, `task_cancel`, `task_list`, `task_output`, `wait_async_results`, `web_fetch`, `web_search`, and `write_file`. All of these built-in tools are registered by Harness at assembly time, not shipped with the kernel.

For Yoke's controller, the type change is minimal:

```java
// src/main/java/com/yoke/controller/ChatController.java
private final HarnessAgentFactory agentFactory;

// eager=false: deliver the reply before closing the agent so close failures are only logged
// instead of turning an already succeeded turn into a 500
return Mono.using(
        agentFactory::create,
        agent -> agent.call(MessageCodec.toInput(request.message()), contextOf(userId, sessionId))
                .map(reply -> new ChatResponse(sessionId, MessageCodec.toText(reply))),
        HarnessAgent::close,
        false);
```

`HarnessAgent` exposes the same `call(List<Msg>, RuntimeContext)` and `streamEvents(List<Msg>, RuntimeContext)` signatures as `ReActAgent`, so the `call` lines in the synchronous endpoint barely change. Managing the lifecycle with `Mono.using` stays the same too, except for the extra trailing `false`.

That `false` came out of code review. By default, `Mono.using` / `Flux.using` runs in **eager** mode: it runs cleanup (`close()`) *before* delivering the completion signal downstream, and any exception thrown during cleanup becomes `onError`. `HarnessAgent.close()` is far heavier than `ReActAgent.close()`—it shuts down MCP clients and waits for global async-write quiescence (see Section 12)—so the chance of throwing is much higher. In eager mode, the reply has already been produced, yet an exception from `close()` turns the sync endpoint into a 500. The streaming endpoint gets it even worse: after `RUN_FINISHED` has already been emitted, the outer `onErrorResume` appends a `RUN_ERROR`, violating the contract that the two are mutually exclusive and causing clients that check the final event to treat a succeeded turn as failed. Passing `false` delivers the result first and closes afterward; any exception from `close()` is logged and dropped by Reactor. Two tests guard this behavior: they make a mocked `close()` throw and assert that the sync endpoint still returns normally while the streaming endpoint ends with `RUN_FINISHED` and no `RUN_ERROR`. Negative verification: removing those two `false` arguments turns both tests red.

The streaming endpoint changes even less. Lesson 01 used a hand-written `EventCodec` to translate framework events from `streamEvents`. Since Lesson 01 Extra, translation goes through the official `AguiAgentAdapter`, which accepts the `Agent` interface, so `HarnessAgent` drops straight in. In `AguiStreamCodec`, the only change is replacing the parameter type `ReActAgent` with `Agent`:

```java
// src/main/java/com/yoke/controller/ChatController.java
return Flux.using(
        agentFactory::create,
        agent -> aguiCodec.stream(agent, request, contextOf(DEFAULT_USER_ID, request.threadId())),
        HarnessAgent::close,
        false);
```

The wire events stay the same (`RUN_STARTED`, `TEXT_MESSAGE_*`, `TOOL_CALL_*`, `RUN_FINISHED`, with hints on `CUSTOM name=hint` and usage on `CUSTOM name=token_usage`; there is no `done` event from Lesson 01 and the client concatenates the text deltas—see Lesson 01 Extra for details). One difference from Lesson 01: the AG-UI request body has no user identifier, so the streaming endpoint always runs under the `default` user, with `threadId` serving as the session ID. This shows up in the Redis key layout in Section 4 (`yoke:session:default/{threadId}:...`).

The ArchUnit allow-list is updated accordingly: in Lesson 01, the controller package could only depend on `ReActAgent`, `ReActAgent$Builder`, and `RuntimeContext`; now it allows `HarnessAgent` and `RuntimeContext`. AG-UI protocol types (`io.agentscope.core.agui..`) remain restricted to `codec` and `config` (a rule added in Lesson 01 Extra). `Builder` disappears from the controller altogether because, for the reason explained next, it is encapsulated inside the factory. The allow-list still admits only what the controller genuinely needs—`Msg` and framework events remain off-limits.

## 2. First Big Pitfall: HarnessAgent.Builder Cannot Be Shared

The core pattern from Lesson 01 was "share a single `ReActAgent.Builder` and call `build()` on every request." My initial plan was to swap it straight to `HarnessAgent.Builder`. Before writing code, I read `HarnessAgent.Builder.build()` and found that it holds an `inner` (`ReActAgent.Builder`) and repeatedly calls `middleware(...)` and `toolkit(...)` on it during `build()`. Meanwhile, `ReActAgent.Builder.middleware` simply appends to a list:

```java
// AgentScope ReActAgent.Builder
public Builder middleware(MiddlewareBase middleware) {
    this.middlewares.add(middleware);
    return this;
}
```

Every time you call `build()` on the same `HarnessAgent.Builder`, another batch of middleware gets appended to the inner builder. I verified this with a minimal test (sharing one builder, calling `build()` three times, and printing the kernel's middleware count):

```
round 0 middlewares=13
round 1 middlewares=24
round 2 middlewares=35
```

Each request adds 11 more middleware instances—compaction, memory consolidation, workspace injection, all of which run on every turn—causing duplicate execution and steadily growing latency. That is a textbook slow leak. It does not crash immediately (each request creates a fresh instance and old ones are garbage-collected), but sharing a builder assumes `build()` is side-effect-free, and Harness violates that assumption.

The fix is straightforward: share the immutable ingredients and create a fresh builder per request. Yoke wraps this in `HarnessAgentFactory`:

```java
// src/main/java/com/yoke/config/HarnessAgentFactory.java
public HarnessAgent create() {
    return HarnessAgent.builder()
            .name(name)
            .sysPrompt(sysPrompt)
            .maxIters(maxIters)
            .model(model)
            .toolkit(toolkit)
            .workspace(workspace)
            // Session state comes from here: without an explicit stateStore,
            // Harness uses distributedStore.agentStateStore()
            .distributedStore(distributedStore)
            .compaction(compactionConfig())
            .middlewares(middlewares)
            // Permission trade-off: an external-facing agent gets no file, shell, or web tools
            .disableFilesystemTools()
            .disableShellTool()
            .disableWebTools()
            .disableSubagents()
            // Passing an explicit ToolsConfig disables workspace tools.json (see Section 9)
            .toolsConfig(toolsConfig())
            .build();
}
```

The model, store, workspace path, and middleware instances are created once at startup and shared; each request constructs only a new builder and agent. `toolsConfig()` also builds a fresh `ToolsConfig` on each call because it is a mutable JavaBean and should not be shared across requests.

A test guards against middleware accumulation:

```java
// src/test/java/com/yoke/YokeApplicationTests.java
@Test
void 日志中间件挂在每个新建的Agent上且不会越积越多() {
    ...
    for (int i = 0; i < sizes.length; i++) {
        try (HarnessAgent agent = factory.create()) {
            var middlewares = agent.getDelegate().getMiddlewares();
            assertThat(middlewares).containsOnlyOnce(logging);
            sizes[i] = middlewares.size();
        }
    }
    assertThat(sizes[1]).isEqualTo(sizes[0]);
    assertThat(sizes[2]).isEqualTo(sizes[0]);
}
```

Negative verification: temporarily removing `.middlewares(middlewares)` turns this test red.

## 3. Three Shared Objects: RuntimeContext, Workspace, and AgentStateStore

Because agent instances are disposable, what really matters is which objects outlive them and where their data lives. `HarnessAgent` has three:

**`RuntimeContext`**: the per-call invocation context carrying `userId`, `sessionId`, and optional arbitrary attributes. It determines which "slot" a call lands in; the framework keys storage by `(userId, sessionId)`.

**`Workspace`**: the local directory used by `HarnessAgent`. Yoke configures it with `yoke.workspace` (default `~/.yoke/workspace`, redirected to a temporary directory in tests). After a few runs, the directory layout is partitioned by user:

```
ws/alice/{agents, default, memory}
ws/bob/{agents, default, memory}
ws/carol/MEMORY.md, ws/carol/memory/2026-11-01.md ...
```

The workspace consists of **local files**—it does not go into Redis and is not shared across replicas. This limitation is worth stating plainly: raw messages offloaded before compaction and long-term memory consolidation results land here by default. Session history itself (`AgentState`) lives in Redis, so any replica can continue a conversation, but memory files consolidated on one replica are invisible to other replicas. Making the workspace distributed requires Harness's remote filesystem spec, which is a separate topic and not covered in this lesson.

**`AgentStateStore`**: storage for session state—conversation messages, tool activation state, permission context, and related metadata. Lesson 01 used `InMemoryAgentStateStore`. Replacing it is the focus of this lesson.

## 4. State Storage: distributedStore Precedence

`HarnessAgent.Builder` offers two storage hooks: `stateStore(AgentStateStore)` and `distributedStore(DistributedStore)`. `DistributedStore` is an all-in-one bundle interface providing session state, a file key-value store, sandbox snapshots, sandbox execution locks, and more. Reading `build()` reveals the exact precedence:

```java
// AgentScope HarnessAgent.Builder.build() (excerpt)
if (distributedStore != null) {
    if (stateStoreOverride == null) {
        stateStoreOverride = distributedStore.agentStateStore();
        inner.stateStore(stateStoreOverride);
    }
    ...
}
...
if (effectiveSession == null) {
    effectiveSession = new JsonFileAgentStateStore(defaultStateDir(resolvedAgentId));
    inner.stateStore(effectiveSession);
}
```

The order is: an explicit `stateStore(...)` wins first, then `distributedStore.agentStateStore()`, and finally a fallback to a local `JsonFileAgentStateStore` under `~/.agentscope/state/<agentId>/` (overridable via the `agentscope.state.home` system property).

This hides a second pitfall that only surfaced during negative verification: **if you forget to configure `distributedStore`, your conversation-history tests will still pass.** On a single machine, the fallback JSON file store happily preserves history across requests and even across restarts. Every test stays green while the data quietly lands on local disk—and vanishes as soon as you deploy multiple replicas. When I removed `.distributedStore(...)` as a negative check, all of the history tests still passed; only two tests I added specifically for storage placement failed:

```java
// src/test/java/com/yoke/controller/ChatHistoryTests.java
@Test
void 历史真的写进了Redis而不是本机文件() {
    String session = uniqueId("in-redis");
    controller.chat(new ChatRequest(session, "写进Redis的一句话", "erin")).block();
    // Key layout: {key-prefix}session:{userId}/{sessionId}:{state-key}
    assertThat(RedisCompose.keys("yoke:session:erin/" + session + ":*")).isNotEmpty();
}
```

This test bypasses the application and checks Redis directly with an independent client. The restart-recovery test includes the same assertion. The takeaway: to verify *where* data landed, never rely solely on checking that the data is still there.

## 5. Redis: Configuration, Fail-Fast, and Shutdown

### Dependencies

`agentscope-extensions-redis` is already in AgentScope's BOM, and Jedis is a compile dependency of it, so you do not need to declare Jedis manually. Two details are worth noting:

- The extension also pulls in `redisson` and `lettuce-core` (because it supports all three clients), while Yoke only uses Jedis. I excluded both in `build.gradle`:

```groovy
// build.gradle
implementation(libs.agentscope.redis) {
    exclude group: 'org.redisson'
    exclude group: 'io.lettuce'
}
```

After excluding them, `./gradlew clean build` passes completely (including all real-Redis tests for history, restart recovery, and compaction), and neither library appears on `runtimeClasspath`. Without the exclusion, Spring Boot's BOM also bumps Lettuce from the 6.4.2 declared by AgentScope up to 7.5.2—an unused yet mismatched dependency version.

- Both Spring Boot's BOM and AgentScope's BOM resolve Jedis to 7.4.1, so there is no version conflict and we keep it as is.

### Connection URI and Startup Ping

`RedisDistributedStore.fromJedis(UnifiedJedis, String keyPrefix)` is the static factory, taking the key prefix as its second argument. Note that in Jedis 7, `JedisPooled` is `@Deprecated` in favor of `RedisClient.create(uri)`—both implement `UnifiedJedis`:

```java
// src/main/java/com/yoke/config/RedisConfiguration.java
@Bean(destroyMethod = "close")
public RedisClient jedis(YokeProperties properties) {
    String uri = properties.redis().uri();
    if (!SCHEME.matcher(uri).matches()) {
        throw new IllegalStateException("yoke.redis.uri 必须是 redis:// 或 rediss:// 开头的连接串；"
                + "生产环境通过环境变量 YOKE_REDIS_URI 提供。当前值：" + redact(uri));
    }
    RedisClient jedis = null;
    try {
        jedis = RedisClient.create(uri);
        jedis.ping();
    } catch (RuntimeException e) {
        if (Objects.nonNull(jedis)) {
            jedis.close();
        }
        // Omit the original exception as cause: Jedis echoes malformed URIs verbatim in its message,
        // which could leak credentials
        throw new IllegalStateException("无法连接 Redis（" + redact(uri)
                + "），请确认 Redis 已启动：本地研发先执行 docker compose up -d，"
                + "其他环境检查 yoke.redis.uri（原因：" + e.getClass().getSimpleName() + "）");
    }
    log.info("Redis 连接正常：{}", redact(uri));
    return jedis;
}

@Bean
public DistributedStore distributedStore(RedisClient jedis, YokeProperties properties) {
    return RedisDistributedStore.fromJedis(jedis, properties.redis().keyPrefix());
}
```

The leading `SCHEME` check addresses the pitfall in the next subsection—note its position: if the format is invalid, fail immediately with a redacted URI without creating the client. Three design choices matter here:

1. **Startup `ping`**: if Redis is unreachable, throw during bean creation so the application refuses to start. Waiting until the first user request produces a much worse failure mode for operations ("service is up, every chat call returns 500").
2. **`destroyMethod = "close"`**: Spring cleanly closes the connection pool on shutdown.
3. **`redact`**: neither error messages nor startup logs may leak passwords from the URI. My first implementation used `URI.getUserInfo()`, but code review caught a bug: if a password contains an unencoded `@` (such as `redis://:p@ss@host`), `URI.create` succeeds while `getUserInfo()` returns `null`, causing the URI to be returned verbatim with the password exposed. The fix avoids URI parsing altogether and replaces everything from `://` through the **last** `@` with `***` (`replaceFirst("(?<=://).*@", "***@")`, greedy match—better to over-mask than leak). Unit tests cover malformed URIs with `@`, `/`, `?`, and `#` in the password; reverting to the old implementation fails them. In addition, the startup exception deliberately **omits the original `cause`**, because Jedis echoes malformed URIs verbatim in its exception messages.

### Configuration

```yaml
# src/main/resources/application.yml
yoke:
  # HarnessAgent workspace: offloaded pre-compaction messages and memory files live here
  # (local disk only; not stored in Redis with session history)
  workspace: ${user.home}/.yoke/workspace
  redis:
    # Unified prefix for all Redis keys; connection uri is defined per profile with no default
    key-prefix: "yoke:"
    # Examples of uri formats (provided via YOKE_REDIS_URI in profile files; commented out here):
    # Local, no password:        redis://127.0.0.1:6379
    # Password only:             redis://:your-password@redis.example.com:6379
    # Username + password (ACL): redis://yoke:your-password@redis.example.com:6379
    # Specific DB (default 0):   redis://127.0.0.1:6379/2
    # Password + DB:             redis://:your-password@redis.example.com:6379/2
    # TLS:                       rediss://:your-password@redis.example.com:6380
    # URL-encode special characters like @ / : in passwords (e.g. p@ss -> p%40ss)
  compaction:
    # Compact once conversation reaches trigger-messages, keeping the last keep-messages verbatim;
    # invalid values <= 0 fall back to 30 / 10
    trigger-messages: 30
    keep-messages: 10
```

The connection URI is split by profile (`application.yml` only holds the prefix and commented URI examples): `local` defaults to `redis://127.0.0.1:6379`, `prod` reads `YOKE_REDIS_URI` with no default, and `test` leaves it unset for the test base class to inject.

Here is the third pitfall: in `application-prod.yml` I wrote `uri: ${YOKE_REDIS_URI}`, assuming a missing environment variable would fail startup the same way `OPENAI_API_KEY` does. In reality, when binding to `@ConfigurationProperties`, **unresolved placeholders are kept verbatim**—`uri` receives the literal string `"${YOKE_REDIS_URI}"`, and `RedisClient.create` throws a cryptic `Illegal character in path at index 1: ${YOKE_REDIS_URI}`. My first fail-fast test actually passed because it only checked that the stack trace contained `"YOKE_REDIS_URI"`—a classic test passing for the wrong reason.

The fix is validating the URI format explicitly. At first I put `@Pattern` on `YokeProperties`, which produced clean `APPLICATION FAILED TO START` output with property name and reason. Code review caught a credential leak there too: Spring Boot's binding failure analyzer prints the **raw property value** (`Value: "..."`), so a mistyped scheme with credentials such as `http://:secret@h` dumps the password straight into the startup log. I removed `@Pattern` and moved the check into the Redis client `@Bean` method so only the redacted value is logged:

```java
// src/main/java/com/yoke/config/RedisConfiguration.java
private static final Pattern SCHEME = Pattern.compile("rediss?://.+", Pattern.CASE_INSENSITIVE);

if (!SCHEME.matcher(uri).matches()) {
    throw new IllegalStateException("yoke.redis.uri 必须是 redis:// 或 rediss:// 开头的连接串；"
            + "生产环境通过环境变量 YOKE_REDIS_URI 提供。当前值：" + redact(uri));
}
```

When the environment variable is missing, the innermost exception in the actual output is now:

```
Caused by: java.lang.IllegalStateException: yoke.redis.uri 必须是 redis:// 或 rediss:// 开头的连接串；生产环境通过环境变量 YOKE_REDIS_URI 提供。当前值：${YOKE_REDIS_URI}
```

For the same reason, `YokeProperties.Redis` is a record whose auto-generated `toString()` would print the raw URI (meaning any log line printing the config object would leak the password), so I overrode `toString()` to emit the redacted URI and covered it with a test. The trade-off is losing Boot's tidy `APPLICATION FAILED TO START` banner and getting a long outer `UnsatisfiedDependencyException` chain; in return, passwords never reach the logs. Tests assert all three parts of the message (property name, diagnostic text, and environment variable name), and a separate test passes a password-bearing invalid scheme to verify the password never appears anywhere in the startup failure output.

### When Redis Is Unreachable

Starting the application against a port with no Redis listening (`6390`) produces this real log excerpt:

```
Factory method 'jedis' threw exception with message: 无法连接 Redis（redis://127.0.0.1:6390），请确认 Redis 已启动：本地研发先执行 docker compose up -d，其他环境检查 yoke.redis.uri（原因：JedisConnectionException）
```

This message sits at the innermost cause, wrapped in six or seven layers of `UnsatisfiedDependencyException` with a long stack trace. A friendlier polish would be registering a `FailureAnalyzer` so Spring prints a short `APPLICATION FAILED TO START` summary; this lesson does not add one.

## 6. Multi-Tenant Sessions: Non-Empty (userId, sessionId) Pairs

Slot addressing rules have to be read straight from the source. In `ReActAgent.activateSlotForContext`:

```java
String sid = ctx != null ? ctx.getSessionId() : null;
if (sid == null || sid.isBlank()) {
    sid = defaultSessionId;     // Defaults to the agent's name
}
String slot = slotKey(uid, sid); // Empty userId becomes "__anon__"
```

In other words, the framework is **lenient** about half-empty pairs: a missing `sessionId` falls into one shared session named after the agent (`HarnessAgent.ensureSessionDefaults` does the same using `getName()`), and a missing `userId` falls into an anonymous user. Nothing throws an error, yet every caller hitting those defaults silently shares the same conversation history.

Yoke's rule is therefore simple: **never hand a half-empty pair to the framework.** On the HTTP contract, `ChatRequest` adds an optional `userId` (three record components plus a two-argument constructor to preserve existing callers). In the controller:

```java
// src/main/java/com/yoke/controller/ChatController.java
private static String resolveUserId(ChatRequest request) {
    return Optional.ofNullable(request.userId())
            .filter(StringUtils::hasText)
            .orElse(DEFAULT_USER_ID);
}
```

When `sessionId` is omitted, the server generates a UUID (already in place since Lesson 01). That gives four combinations:

| Request | Result |
| --- | --- |
| `userId` + `sessionId` | Uses that exact pair |
| `sessionId` only | Belongs to the `default` user (legacy client behavior unchanged) |
| `userId` only | Creates a new session for that user; new session ID returned in the response |
| Neither | Creates a new session under the `default` user |

The rules and rationale live in `ChatApi`'s Javadoc (the contract lives on the interface, not the controller). Both identifiers also pass format validation via a custom `@SafeId` constraint (letters, digits, `_`, `.`, `-`, 1 to 64 characters, and not all dots). That is necessary because the framework joins slots as `userId/sessionId`—otherwise `(a, "b/c")` and `("a/b", c)` would collide on the same slot—and because `userId` becomes a workspace directory name, where `..` would traverse out of the directory. Invalid values return 400; missing or blank values are allowed. One limitation must be stated candidly: **there is no authentication yet, so `userId` is self-declared by the caller.** Anyone can pass someone else's `userId` and read their session. This is *slot addressing*, not *identity verification*; the latter waits for a real user system.

Here is a real demo against a real model on the same running service, backed by Redis via `/api/chat`:

```
-- alice, turn 1 (introduces herself as "Xiaoming")
{"sessionId":"demo-1","reply":"好的，小明，已经记住了。以后我会用这个名字称呼你。"}
-- alice, turn 2 (fresh Agent instance; history loaded from Redis)
{"sessionId":"demo-1","reply":"你叫小明。"}
-- bob, same sessionId ("demo-1")
{"sessionId":"demo-1","reply":"我目前没有关于你身份的记录——长期记忆（MEMORY.md）和过往会话里都搜不到你的姓名、角色或偏好信息。... (remaining environment clues and follow-up questions omitted)"}
-- sessionId only (default user)
{"sessionId":"demo-2","reply":"你好！我这边没有收到具体要做的事情，只有一句「这是旧客户端的请求」。... (follow-up questions omitted)"}
-- userId only (new session generated)
{"sessionId":"4cc0e644-2d6e-49bb-9050-80b46a097664","reply":"你好！你的消息好像没发完——「我只带了用户」后面还想说什么？... (follow-up questions omitted)"}
```

On turn 2, Alice's call answers "Your name is Xiaoming" (`你叫小明`)—on a brand-new `HarnessAgent` instance, so the history can only have come from Redis. Bob calls with the exact same `demo-1` session ID and has no knowledge of that name: isolation works. The last two requests have no prior history, so the model responds literally; the point is that the server routes them to the `default` user and to a newly generated session ID respectively. Inspecting Redis immediately afterward shows:

```
yoke:session:alice/demo-1:_keys
yoke:session:alice/demo-1:agent_state
yoke:session:alice/demo-1:agent_state:ver
yoke:session:bob/demo-1:_keys
yoke:session:bob/demo-1:agent_state
yoke:session:bob/demo-1:agent_state:ver
yoke:session:carol/4cc0e644-2d6e-49bb-9050-80b46a097664:_keys
yoke:session:carol/4cc0e644-2d6e-49bb-9050-80b46a097664:agent_state
yoke:session:carol/4cc0e644-2d6e-49bb-9050-80b46a097664:agent_state:ver
yoke:session:default/demo-2:_keys
yoke:session:default/demo-2:agent_state
yoke:session:default/demo-2:agent_state:ver
yoke:store:idx:coordination
yoke:store:idx:memory
yoke:store:item:coordination   (4 keys)
yoke:store:item:memory
```

Session keys follow the layout `{prefix}session:{userId}/{sessionId}:{stateKey}`, where `:ver` holds the version number for optimistic concurrency and `_keys` indexes all state keys belonging to that session. The `yoke:store:*` keys belong to Harness's file key-value store—provided by the same `distributedStore`—which appeared here because the model invoked a memory tool.

### What Is Actually Stored in Redis

The output above only listed key names without inspecting values. Sending two separate turns to `alice / demo-redis` (where turn 1 asks for Beijing's weather and triggers `get_weather`) and querying Redis directly gives:

```
redis-cli --scan --pattern '*'
yoke:session:alice/demo-redis:_keys
yoke:session:alice/demo-redis:agent_state
yoke:session:alice/demo-redis:agent_state:ver
```

There are only three keys per session, each serving a distinct role:

| Key | Type | Content |
| --- | --- | --- |
| `…:agent_state` | String | A single JSON document containing the full agent state (~3.3 KB after two turns) |
| `…:agent_state:ver` | String | Version counter, observed at `2` (saved once per turn), used for optimistic concurrency |
| `…:_keys` | Set | Names of all state keys in this session; observed with one member: `agent_state` |

One detail differed from what I expected: **there is no separate Redis list key for messages** (the `memory_messages:list` pattern seen elsewhere in the source does not appear on this path). Conversation history sits inside the `context` array of the `agent_state` JSON document. Deleting a session uses `_keys` to locate every key to remove.

Here is the actual `agent_state` value (long strings truncated; field names and structure verbatim):

```json
{
 "session_id": "demo-redis",
 "user_id": "alice",
 "summary": "",
 "context": [
  { "role": "USER", "id": "f4997c08-…", "name": null, "timestamp": "2026-11-05 12:02:15.226",
    "content": [ { "type": "text", "text": "北京现在天气怎么样？一句话回答" } ] },
  { "role": "ASSISTANT", "name": "Yoke",
    "content": [
      { "type": "thinking", "thinking": "The user asks about Beijing weather. Use get_weather tool." },
      { "type": "tool_use", "id": "call_00_…", "name": "get_weather", "input": { "city": "北京" }, "state": "allowed" } ],
    "usage": { "inputTokens": 2271, "outputTokens": 52, "reasoningTokens": 13, "totalTokens": 2323, "time": 1.282 } },
  { "role": "TOOL", "name": "Yoke",
    "content": [ { "type": "tool_result", "id": "call_00_…", "name": "get_weather", "state": "success",
                   "output": [ { "type": "text", "text": "\"北京（中国 北京市）当前：晴，气温 15.1°C，…" } ] } ] },
  { "role": "ASSISTANT", "name": "Yoke",
    "content": [ { "type": "text", "text": "北京现在晴，气温 15.1°C（体感约 10.6°C），湿度 24%，风速 11.5 km/h。" } ],
    "usage": { "inputTokens": 2398, "outputTokens": 35, "cachedTokens": 2176, "totalTokens": 2433 } },
  { "role": "USER", "content": [ { "type": "text", "text": "谢谢，再见" } ] },
  { "role": "ASSISTANT", "content": [ { "type": "text", "text": "不客气，再见！有需要随时找我。👋" } ] }
 ],
 "reply_id": "ddd2075a…",
 "cur_iter": 0,
 "shutdown_interrupted": false,
 "permission_context": { "mode": "default", "allow_rules": {}, "deny_rules": {}, "ask_rules": {} },
 "tool_context": { "max_cache_files": 100, "max_cache_bytes": 25000.0, "activated_groups": [], "spawn_registry": {} },
 "tasks_context": { "tasks": [] },
 "plan_mode_context": { "plan_active": false, "current_plan_file": null }
}
```

Four observations stand out:

- **One tool call occupies three messages**: `ASSISTANT` (with `tool_use`), `TOOL` (with `tool_result`), and a second `ASSISTANT` message with the final reply. Section 7's message-count compaction counts these `context` entries.
- **Model `thinking` blocks are persisted too**, along with per-call token usage on every `ASSISTANT` message. As history grows, this JSON document grows with it, and every turn reads and writes the whole blob.
- **The `summary` field**: I initially assumed compaction wrote the summary here. In a real compaction run (see Section 7), it stayed an empty string; the summary is actually stored as the first `USER` message in `context`, followed by the retained recent messages.
- **No system prompt is stored** in the payload; it is injected fresh at assembly time on every request.

These details come from a single real run under Yoke's current assembly; other `HarnessAgent` configurations (such as enabling sub-agents or additional memory features) may create other keys.

Next, I stopped the entire application, started it again, and resumed Alice's session:

```
-- continuing alice/demo-1 after restart
{"sessionId":"demo-1","reply":"记得。你的名字已经写进长期记忆里了，重启后依然能读到：\n\n- `MEMORY.md#1` — 用户的名字是「小明」（2026-11-05 告知，要求记住）\n- `memory/2026-11-05.md#3` — 同一条（当日记录）\n\n所以下次开新会话，我也能直接叫出你的名字。"}
```

This reply pulled the name from long-term memory (`MEMORY.md`), so looking at the reply text alone cannot tell you whether conversation history or memory files answered the question. Checking Redis settles it: before the restart, `yoke:session:alice/demo-1:agent_state` had 6 messages in `context` (two turns including thinking and tool calls); after the restart and one more question, it had 12—the original 6 were reloaded and the new turn appended 6 more. History genuinely survived the restart. The automated test verifies this using two completely independent Spring contexts: it closes the first context, asserts the Redis keys are still present, starts a brand-new second context, and asserts that the model receives the pre-restart messages.

## 7. Compaction: Message-Count Compaction

Long conversations will eventually overflow the context window. `CompactionConfig` controls when compaction triggers and how much it retains. Yoke compacts purely on message count, wired to two settings:

```java
// src/main/java/com/yoke/config/HarnessAgentFactory.java
CompactionConfig compactionConfig() {
    return CompactionConfig.builder()
            .triggerMessages(compaction.triggerMessages())
            .triggerTokens(Integer.MAX_VALUE)
            .keepTokens(0)
            .keepMessages(compaction.keepMessages())
            .build();
}
```

Both `Integer.MAX_VALUE` and `0` need explanation because you will not figure them out from the docs—only from the source:

- Setting `triggerTokens` to **`0` does not disable it; it activates dynamic mode**, computing the threshold from the model's context window minus a reserve (falling back to 160,000 tokens if the model does not report its window size). To trigger strictly on message count, you cannot pass `0`; passing `Integer.MAX_VALUE` ensures the token threshold never fires first. Compaction triggers when *either* the message count or the token threshold is reached.
- `keepTokens` defaults to **`-1` (dynamic)**. Only setting it to `0` makes the framework switch to `keepMessages`.

Defaults are 30 messages to trigger and 10 messages kept. Validation lives in the record's compact constructor:

```java
// src/main/java/com/yoke/config/YokeProperties.java
public Compaction {
    // keepMessages > 0 and keepMessages < triggerMessages already implies triggerMessages > 0
    if (keepMessages <= 0 || keepMessages >= triggerMessages) {
        log.warn("压缩配置不合法（trigger-messages={}, keep-messages={}），回落到默认值 {} / {}",
                triggerMessages, keepMessages, DEFAULT_TRIGGER_MESSAGES, DEFAULT_KEEP_MESSAGES);
        triggerMessages = DEFAULT_TRIGGER_MESSAGES;
        keepMessages = DEFAULT_KEEP_MESSAGES;
    }
}
```

In addition to falling back when values are `<= 0`, I added one extra guard: **if `keepMessages >= triggerMessages`, fall back to the defaults as well.** Because `findMessageBasedCutoff` returns `0` whenever the message count does not exceed the keep count, compaction gets skipped silently with no error—another form of silent failure.

Testing happens at two levels. `YokePropertiesTests` uses `Binder` to verify defaults, valid overrides, and fallback on invalid values. `CompactionTests` lowers the settings to trigger at 6 and keep 2: one test sends 6 turns and asserts that the stub model receives a summarization prompt containing `SESSION INTENT`; another sends 8 turns, records the message count of each turn's tool-bearing reasoning call, and asserts that the final turn has fewer messages than the peak seen earlier. Without `.compaction(...)`, that sequence grows linearly as `[2, 4, 6, 8, 10, 12, 14, 16]` and both tests fail; with compaction enabled, it drops back down. Note that you cannot simply inspect "the last model call": after replying, the framework asynchronously issues tool-less memory-consolidation calls that pollute the count—my first draft fell into this trap and always observed 2 messages.

Because the compaction summary request itself goes through the model, tests can inspect it directly in the stub model's recorded requests without extra mocking. For the same reason, post-reply async memory-consolidation calls have no tools attached, so tests must select "the last **tool-bearing** call" to identify the actual reasoning turn; taking the very last call yields an empty tool list.

### Running Compaction Against a Real Model

The automated tests use a stub model. To see how compaction behaves for real, I ran against a real model (Volcengine Ark) with the threshold lowered to trigger at 6 and keep 2 (`YOKE_COMPACTION_TRIGGER_MESSAGES=6`, `YOKE_COMPACTION_KEEP_MESSAGES=2`), sent 8 turns in a single session, and read `context` length directly from Redis a few seconds after each turn:

```
Turn 1  4 msgs
Turn 2  4 msgs
Turn 3  4 msgs
Turn 4  5 msgs
Turn 5  6 msgs
Turn 6  6 msgs
Turn 7  6 msgs
Turn 8  4 msgs
```

Instead of climbing `[2, 4, 6, 8, ...]` as in the uncompacted stub run, the count stayed capped between 4 and 6 messages. Each compaction writes two lines to the application log (excerpt from the run):

```
16:16:10 Compaction triggered: total=7 msgs / 477 tokens, cutoff=5, keeping=2 msgs
16:16:16 Compaction complete: 7 msgs → 1 summary + 2 tail = 3 total
16:16:43 Compaction triggered: total=8 msgs / 2221 tokens, cutoff=5, keeping=3 msgs
16:16:51 Compaction complete: 8 msgs → 1 summary + 3 tail = 4 total
```

Compaction triggered **12 times across 8 turns**—more times than there were turns. The reason is that a real model produces far more than 2 messages per turn: this model called `memory_save` on nearly every turn to record what the user said, yielding a user message, a thinking assistant message with `tool_use`, a tool result, and a final reply—plus asynchronous memory consolidation after the reply. With a threshold of 6, compaction fired almost every turn. Also notice that the kept tail is sometimes 3 instead of the configured 2 (as in the second pair above): the cutoff avoids splitting a tool call from its tool result.

After compaction, the first entry in `context` is a `USER` message—not the `summary` field, which stayed empty throughout. Excerpt of its content:

```
You are in the middle of a conversation that has been summarized.

The full conversation history has been saved to cmp/agents/Yoke/sessions/compact-1.jsonl should you need to refer back to it for details.

A condensed summary follows:

<summary>
## SESSION INTENT
The user wants the AI to recall/recite everything it remembers about them (long-term memory test): ...
## SUMMARY
- **Pending question (immediate task):** ...
- **Hiking thread (active):** User plans to go hiking this weekend. ...
```

This matches the `SESSION INTENT` header asserted in `CompactionTests`: the stub test and the real model go through the exact same summarization prompt structure. The full pre-compaction transcript is offloaded to `sessions/{sessionId}.jsonl` inside the workspace, so compaction moves old history to disk rather than deleting it—remembering that this file stays in the local workspace, not Redis. On turn 8 ("What do you remember about me?"), the model answered from `MEMORY.md` (long-term memory), starting with "Here is what I currently remember about you (from long-term memory `MEMORY.md`)": facts were preserved across compaction, with their source shifting from session history to the memory file.

That real run also surfaced two issues unrelated to compaction but worth recording:

- **Turn 6 returned 503.** The log showed `AsyncRequestTimeoutException`. Because the synchronous endpoint returns `Mono`, Spring MVC applies its default 30-second async request timeout—and a real model call plus a compaction summary (another LLM call) plus memory consolidation can exceed 30 seconds. A stub model will never trigger this. I did not change the timeout in this lesson, only recorded it: in production, either raise `spring.mvc.async.request-timeout` or accept that compaction turns can be slow.
- **Turn 8 failed on the first attempt with 500.** The log showed `SSLException: bad_record_mac` from the model endpoint—a transient network error that succeeded on retry and had nothing to do with Yoke's code.

Keep in mind this was a one-off live measurement: counts were read a few seconds after each turn while async memory consolidation could still append messages afterward, so the exact numbers (4, 5, 6) are not guaranteed to repeat identically. What is solidly confirmed is that the count stays bounded around the threshold, along with the log format and summary structure above.

## 8. Middleware: An Interface in AgentScope

`MiddlewareBase` is an **interface** (`public interface MiddlewareBase`), so custom middleware uses `implements MiddlewareBase`. All five hooks come with default pass-through implementations delegating to `next`; implementations override only the ones they care about:

| Hook | Interception point | Pattern |
| --- | --- | --- |
| `onAgent` | Entire agent invocation | Onion |
| `onReasoning` | Reasoning phase | Onion |
| `onActing` | Tool execution | Onion |
| `onModelCall` | Raw model call | Onion |
| `onSystemPrompt` | System prompt | Pipeline (sequential transform) |

"Onion" means each hook receives `next`, decides whether and when to invoke it, and can run logic before and after; higher `order()` sits further out (default `1`). Because hooks return `Flux<AgentEvent>`, before/after logic must live inside the reactive chain.

Yoke's `LoggingMiddleware` overrides three hooks, all routed through a shared `traced` helper:

```java
// src/main/java/com/yoke/middleware/LoggingMiddleware.java
private static Flux<AgentEvent> traced(
        String phase, Agent agent, RuntimeContext ctx, String detail, Supplier<Flux<AgentEvent>> call) {
    return Flux.defer(() -> {
        long start = System.nanoTime();
        String who = "agent=" + agent.getName() + " agentId=" + agent.getAgentId()
                + " userId=" + ctx.getUserId() + " sessionId=" + ctx.getSessionId();
        return call.get()
                .doOnError(error -> log.warn("{} 出错 {} {} 耗时={}ms 异常={}",
                        phase, who, detail, elapsedMillis(start), error.getClass().getSimpleName()))
                .doFinally(signal -> {
                    if (signal != SignalType.ON_ERROR) {
                        log.debug("{} {} {} {} 耗时={}ms", phase,
                                signal == SignalType.CANCEL ? "被取消" : "完成", who, detail, elapsedMillis(start));
                    }
                });
    });
}
```

Four details are worth pointing out:

- **`Flux.defer`**: timing must start at subscription time, not when the `Flux` is assembled. A dedicated test verifies that nothing is timed or logged before subscription.
- **`doFinally` instead of `doOnComplete` + `doOnCancel`**: my first version used the latter, and real runs logged `agent 完成` (completed) immediately followed by `agent 被取消` (cancelled) on every call. Downstream cancels upstream right after receiving the final element, and `doOnCancel` fires unconditionally. `doFinally` guarantees each subscription logs a terminal state exactly once.
- **Log names, never contents**: `onActing` logs only `ToolUseBlock::getName`, never tool arguments or outputs, which may contain private data or secrets. Error logs record only the exception's **class name**, never its message (exception messages can carry sensitive text too, and streaming's `RUN_ERROR` event already emits it verbatim once). Unit tests pass an argument containing `"银行卡密码是123456"` (a bank card PIN) and assert it never shows up in logs, and throw an exception whose message is `"密钥是 sk-secret"` to verify the message never reaches the logs.
- It is annotated with `@Component`, and `HarnessAgentFactory` collects all `MiddlewareBase` beans via `ObjectProvider<MiddlewareBase>` and attaches them to every newly built agent. Adding another middleware later is just registering a bean.

Real log output (under the `local` profile where `com.yoke` is at `DEBUG`):

```
DEBUG com.yoke.middleware.LoggingMiddleware - model 完成 agent=Yoke agentId=81dd239d-... userId=alice sessionId=demo-1 model=gpt-4.1-mini 耗时=35ms
```

Note that `agentId` is a random UUID generated per agent instance—it changes on every request—so the stable `agent=Yoke` name is logged alongside it, and `userId` + `sessionId` are what correlate calls across a session.

### OpenTelemetry: Not Wired in This Lesson

AgentScope ships `io.agentscope.core.tracing.OtelTracingMiddleware`, and both `opentelemetry-api` and `opentelemetry-reactor-3.1` are compile dependencies of `agentscope-core`, so the class is already on Yoke's classpath. Its constructor performs lazy initialization: the first `new` registers a global `ContextPropagationOperator` hook with Reactor (guarded by a `hookRegistered` flag so it runs once). Without an OTel SDK configured, each hook is essentially a no-op.

I chose not to attach it by default: actually emitting spans requires adding heavier dependencies (the OpenTelemetry SDK and an OTLP exporter) plus endpoint configuration, which is out of scope here, while mounting it without an SDK just registers an unused global Reactor hook. Because `HarnessAgentFactory` picks up every `MiddlewareBase` bean automatically, turning it on later only requires adding the SDK and declaring an `OtelTracingMiddleware` bean. I have **not verified this path end-to-end**—only confirmed that the class is present on the classpath.

## 9. Permission Trade-Offs: Disable at Assembly Time, Not Intercept at Runtime

Letting an external-facing agent read/write arbitrary server files or execute shell commands effectively hands the host over to prompt injection. Harness enables those tools by default, so Yoke shuts them down at assembly time with four switches plus a deny list:

```java
.disableFilesystemTools()
.disableShellTool()
.disableWebTools()
.disableSubagents()
.toolsConfig(toolsConfig())
```

The first two disable filesystem and shell tools; the third disables web search and fetch (outbound network requests driven by the model); the fourth disables sub-agents for a reason you only catch by reading the source: when `HarnessAgentBuilderSupport` builds a sub-agent, it forwards the parent's `disableFilesystemTools` and `disableShellTool`, **but does not forward `disableWebTools`**. The sub-agent falls back to defaults and registers `web_fetch` (which requires no API key and can fetch arbitrary URLs). Because sub-agents are enabled by default, the model could call `agent_spawn` to spin up a web-capable sub-agent and completely bypass the parent's web restriction. So we disable sub-agents completely for now; the next lesson introduces sub-agents deliberately and handles permission inheritance properly.

The difference between disabling at assembly time and blocking at runtime is simple: an unregistered tool does not exist to the model, so the model never tries to invoke it. Runtime interception waits for the model to call the tool and then rejects it, inviting repeated retries or creative workarounds.

Those four switches were in the first draft. Later code review uncovered two more vulnerabilities, both closed by the same `toolsConfig`:

```java
// src/main/java/com/yoke/config/HarnessAgentFactory.java
private static ToolsConfig toolsConfig() {
    ToolsConfig config = new ToolsConfig();
    config.setDeny(List.of("web_fetch", "web_search",
            "memory_get", "memory_search", "session_history", "session_list", "session_search"));
    return config;
}
```

**Vulnerability 1: read-side memory and session tools allow cross-user reads.** In the first version, I left memory and session tools enabled under the assumption that they only touched the agent's own memory and session. During code review, reading the AgentScope source showed that `memory_get` only checks that a path stays inside the **workspace root**—not inside the **current user's** directory—and `session_history` concatenates model-supplied `agentId` and `sessionId` values straight into a path without normalization. Because Harness partitions the workspace by `userId`, Alice can simply nudge the model into calling `memory_get("bob/MEMORY.md")` and read Bob's long-term memory. `@SafeId` from Section 6 cannot stop this: it validates HTTP request inputs, not arguments generated by the model for a tool call.

There are two ways to close it: `disableMemoryTools()` disables every `memory_*` and `session_*` tool together, removing `memory_save` as well. Yoke wants to keep `memory_save` (it only appends to fixed files under the current user, with no model-controlled path), so we use the deny list to block only the five read-side tools. I did not check whether `memory_search` leaks across users and denied it alongside the rest.

**Vulnerability 2: workspace `tools.json` can rewrite the tool list.** When no explicit `toolsConfig` is passed, Harness reads `tools.json` from the workspace root, which can allow or deny tools and even declare `stdio` MCP processes. In other words, anyone able to place a file in the workspace can override the assembly-time permissions. Passing an explicit `toolsConfig` causes Harness to ignore that file. I verified this directly: dropping `{"deny":["get_weather"]}` into the workspace made `get_weather` disappear when `toolsConfig` was omitted, and brought it back once `toolsConfig` was passed.

Listing `web_fetch` and `web_search` in the deny list duplicates `disableWebTools()` intentionally: keeping both ensures that if someone removes one later, the other still holds the line.

Tests verify permissions in two layers, designed specifically so that a framework rename cannot make the test silently pass:

```java
// src/test/java/com/yoke/ToolPermissionTests.java
private static final Set<String> FORBIDDEN = Set.of(
        "read_file", "write_file", "edit_file", "list_files", "glob_files", "grep_files",
        "execute", "web_search", "web_fetch",
        "agent_spawn", "agent_send", "agent_list", "task_cancel", "task_list", "task_output",
        "memory_get", "memory_search", "session_history", "session_list", "session_search");
```

The first test asserts that the tool list exposed to the model is non-empty and contains none of `FORBIDDEN`. The second builds a reference `HarnessAgent` with **nothing disabled** (using `@TempDir` for its workspace so it cleans up automatically) and asserts that the exact difference (`reference - production`) equals `FORBIDDEN`. If a future framework upgrade adds another filesystem tool, this test fails immediately and reminds us to disable it.

My first version of that test was a no-op: I computed `disabled = reference - production` and then asserted that `production` did not contain anything in `disabled`—a tautology that stayed green even when all `disable*` calls were deleted. Negative verification caught it and led to the "explicit set + reference difference equals that set" structure above.

Negative verification: removing `.disableSubagents()` turns both tests red.

`toolsConfig` is also guarded by `HarnessAgentToolsTests`. It boots a full Spring Boot context extending `RedisIntegrationTest` (backed by real Redis from Docker Compose in Section 10), points the workspace at a dedicated temporary directory, and pre-seeds a `tools.json` that denies `get_weather`:

```java
// src/test/java/com/yoke/config/HarnessAgentToolsTests.java
@Test
void 模型只能看到天气和必要的框架工具() {
    try (HarnessAgent agent = agentFactory.create()) {
        assertThat(agent.getToolkit().getToolNames())
                .containsExactlyInAnyOrder("get_weather", "memory_save", "load_skill_through_path", "wait_async_results");
    }
}

@Test
void 工作区里的toolsJson不生效() {
    try (HarnessAgent agent = agentFactory.create()) {
        assertThat(agent.getToolkit().getToolNames()).contains("get_weather");
    }
}
```

At first I tried testing this inside `HarnessAgentFactoryTests` with a mocked `DistributedStore`, and `create()` immediately threw a `NullPointerException`: that mock had only been used to verify the context could boot, never to construct an agent. Rather than cobbling together a fake store elaborate enough to survive `create()`, using real Redis was cleaner. Negative verification: removing `.toolsConfig(toolsConfig())` fails all four tests (both here and both in `ToolPermissionTests`).

It is worth calling out what this trade-off **did not** turn off. In production, the model sees exactly four tools: `get_weather`, `memory_save`, `load_skill_through_path`, and `wait_async_results` (I left `wait_async_results`, the async-result waiting tool, enabled). Of these, `memory_save` is the only tool that writes to disk: reading its source confirms it only appends to fixed paths (`MEMORY.md` and `memory/<date>.md`) inside the workspace—the model cannot choose the path, and no outbound web path remains—but appends have **no size limit**, so abuse can grow those two files indefinitely.

One unresolved issue remains: long-term memory is keyed by `userId`, and the streaming endpoint always runs as `default` (Section 1), so every AG-UI client shares one `MEMORY.md`, which the framework automatically injects into every request's context. Denying the read-side tools stops the model from actively reading files, but auto-injection is still active—see Section 12.

## 10. docker-compose and Test Infrastructure

A root `docker-compose.yml` pins the Redis image version and adds a healthcheck:

```yaml
# docker-compose.yml
services:
  redis:
    image: redis:7.4-alpine
    ports:
      - "127.0.0.1:${REDIS_PORT:-6379}:6379"
    healthcheck:
      test: ["CMD", "redis-cli", "ping"]
      interval: 2s
      timeout: 2s
      retries: 15
```

For local development, run `docker compose up -d` followed by `./gradlew bootRun`. Real output:

```
 Container spring-agent-scope-redis-1  Started
NAME                         IMAGE              COMMAND                  SERVICE   STATUS
spring-agent-scope-redis-1   redis:7.4-alpine   "docker-entrypoint.s…"   redis     Up (health: starting)
...
INFO com.yoke.config.RedisConfiguration - Redis 连接正常：redis://127.0.0.1:6379
INFO com.yoke.YokeApplication - Started YokeApplication in 0.795 seconds
```

The host port uses `${REDIS_PORT:-6379}` specifically for testing: integration tests use Testcontainers' `ComposeContainer` against the **same** file, so passing a free ephemeral host port via an environment variable avoids colliding with a developer's locally running Redis:

```java
// src/test/java/com/yoke/support/RedisCompose.java
compose = new ComposeContainer(new File("docker-compose.yml"))
        .withEnv("REDIS_PORT", String.valueOf(hostPort))
        .withExposedService(SERVICE, REDIS_PORT, Wait.forHealthcheck());
compose.start();
```

With this infrastructure in place, every test that touches Redis runs against a real Redis container rather than a stub—because only a real Redis proves that conversation history actually landed in Redis.

Result of `./gradlew build`: 134 tests, all passed, 0 skipped.

## 11. Pitfalls Log (AgentScope Java V2 / Spring Boot 4.1)

1. **`HarnessAgent.Builder` cannot be shared**: `build()` appends middleware to the internal builder, accumulating on every call (measured at 13, 24, 35). Yoke shares immutable components and creates a fresh builder per request.
2. **Compaction `0` does not mean disabled**: `triggerTokens=0` enables dynamic mode, and `keepTokens` defaults to `-1` (also dynamic). To compact purely by message count, set the token threshold to `Integer.MAX_VALUE` and `keepTokens` to `0`.
3. **Forgetting `distributedStore` fails silently**: Harness falls back to local `JsonFileAgentStateStore` (`~/.agentscope/state/<agentId>/`), so history tests still pass. You must query Redis keys directly to verify storage placement.
4. **Missing `sessionId` or `userId` fails silently**: they fall back to a shared session named after the agent and the `__anon__` user respectively. Always enforce a non-empty pair at the entry point.
5. **Unresolved `${ENV}` placeholders stay literal in `@ConfigurationProperties`**: unlike `@Value`, startup does not fail automatically. Validate the format yourself—and avoid binding-time validation annotations that print raw property values (see Section 5).
6. **`JedisPooled` is deprecated in Jedis 7**: use `RedisClient.create(uri)` instead.
7. **`agentscope-extensions-redis` pulls in Redisson and Lettuce**: Spring Boot's BOM also bumps Lettuce from AgentScope's declared 6.4.2 to 7.5.2. `RedisDistributedStore.fromJedis()` only needs Jedis, so both are excluded in `build.gradle` with the full test suite passing.
8. **The framework makes asynchronous model calls after replying** (memory consolidation, etc., with no tools attached), so tests cannot simply inspect "the last model call" to check the tool list or reasoning message count.
9. **Sub-agents do not inherit `disableWebTools`**: `HarnessAgentBuilderSupport` only forwards the filesystem and shell switches, so leaving sub-agents enabled bypasses web restrictions. Sub-agents are disabled entirely here.
10. **Validate session and user IDs**: the framework joins slots as `userId/sessionId` (allowing `/` causes slot collisions), and `userId` becomes a workspace directory name. Yoke rejects anything outside `@SafeId` (alphanumeric plus `_.-`, 1–64 chars, not all dots) at the entry point with 400.
11. **Read-side memory and session tools leak across users**: `memory_get` only checks against the workspace root, and `session_history` splices model-supplied IDs straight into a path. `@SafeId` cannot govern tool arguments from the model; block them at assembly time via `ToolsConfig`'s deny list (`disableMemoryTools()` would also remove `memory_save`).
12. **Without an explicit `toolsConfig`, workspace `tools.json` is active**: it can add/remove tools and declare `stdio` MCP processes, meaning anyone who can write to the workspace can alter permissions.
13. **`using` cleanup is eager by default**: an exception thrown by `close()` becomes `onError`, turning an already succeeded response into a failure. `HarnessAgent.close()` does substantial work, so always pass `eager=false`.

## 12. What Was Not Verified

- **Blocking inside `close()`**: `HarnessAgent.close()` calls the global static `awaitMirrorQuiescence(5, SECONDS)` and `awaitQuiescence(5, SECONDS)`, waiting for all in-flight asynchronous writes to settle. In single-request stub runs, call + `close` took 14–161 ms total, but under concurrency this couples independent requests globally (up to 5 seconds per wait) inside the `Mono.using`/`Flux.using` cleanup callback, running on whichever thread upstream ran on. I considered offloading cleanup to `boundedElastic` and decided against it for now: doing so requires rewriting controller lifecycle management and adding async assertions proving cleanup still happens on completion, error, and cancellation, without load-test evidence that this coupling is an actual bottleneck. It is documented candidly as a known limitation (and noted in `ChatApi`); no concurrency load test has been run, so we do not know whether it slows down request threads under high load. Passing `eager=false` (Section 1) fixes `close()` errors overriding successful replies, not the blocking itself.
- **Shared long-term memory across streaming callers**: because the AG-UI request body has no user identifier, the streaming endpoint always runs as `default`, so all AG-UI clients share one `MEMORY.md` that is automatically injected into context. Denying read-side tools in Section 9 blocked active tool reads, not auto-injection. Possible solutions include disabling the memory hook or workspace context injection, or reading `userId` from `forwardedProps` with `@SafeId` validation—not decided in this lesson.
- **Non-shared workspace**: as noted in Section 3, memory files created on one replica are not visible to other replicas.
- **Injecting an empty `List<MiddlewareBase>`**: I originally assumed startup would fail if no middleware beans existed, but Spring actually injects an empty list without error. I still switched to `ObjectProvider#orderedStream()` to make the intent explicit; the corresponding test is only a no-middleware startup smoke test and would not fail if reverted to `List`.
- **Concurrent requests for the same session**: still not serialized, carrying over the limitation from Lesson 01. Note that `HarnessAgent`'s class Javadoc states that calls to the same session serialize automatically, but that only applies **within a single instance**. Because Yoke creates a new instance per request, that guarantee does not hold here.
- **Single-node Redis only**: `RedisDistributedStore` also supports Sentinel and Cluster clients, which were not tested in this lesson.
- **OpenTelemetry** was not verified end-to-end.

## 13. What We Learned and What Is Next

This lesson moved Yoke from "a kernel that can hold a conversation" to "a service inside production boundaries":

- `HarnessAgent` is a thin runtime wrapper with heavy assembly-time engineering over `ReActAgent`. Runtime semantics stay the same, but **its `Builder` cannot be shared**—share immutable ingredients (model, store, configuration, middleware) and build fresh per request;
- Session slots are addressed by `(userId, sessionId)`, and the framework is silently lenient toward half-empty pairs, so the entry point must guarantee both are non-empty;
- State storage follows a precedence chain with a silent local-file fallback—**verify where data actually landed by querying the store directly**, not just checking that history still exists;
- Validate connection URI format and `ping` at startup so misconfiguration fails immediately, and always redact credentials in errors and logs;
- Compaction threshold semantics require reading the source (`0` means dynamic mode, not disabled);
- Middleware is an interface in AgentScope; logging middleware records names and timings, never tool contents or raw exception messages;
- Permission boundaries belong at assembly time, guarded by a reference-difference test so framework renames never break coverage silently. Because the model chooses tool arguments outside `@SafeId`'s reach, cross-user read tools must be denied outright and an explicit `ToolsConfig` must be passed so workspace `tools.json` stays inert;
- `HarnessAgent.close()` is heavy, so `using` must pass `eager=false` to keep cleanup failures from turning succeeded turns into errors.

The next lesson covers **Tools & Knowledge**: having shut off file, shell, and web tools in this lesson, the agent can currently only chat. Next, we give it custom business tools and retrieval over a knowledge base—and answer how to expose tools safely without opening up the filesystem.

---
[← Previous: Lesson 01 Extra — SSE vs. AG-UI](01-extra-sse-and-ag-ui.md) | [Back to README](../../README.md) | [Next: Lesson 03 — Tools & Knowledge →](03-tools-and-knowledge.md)
