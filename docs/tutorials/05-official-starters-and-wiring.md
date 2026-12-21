# Yoke in Practice 05: Official Starters & Wiring Decisions — What to Pull In and What to Keep Out (Spring Boot 4.1 + AgentScope 2.0.5)

- When integrating AgentScope into Spring Boot, do you casually add the official starters one by one to your dependencies, expecting them to work out of the box and save boilerplate?
- Have you checked what they actually activate? Some official starters quietly expose unauthenticated HTTP endpoints the moment they land on your classpath—without a single line of configuration. Worse still, even if you explicitly set `agentscope.agent.enabled` to `false`, another starter can silently bypass that switch behind your back.
- Even subtler traps hide underneath: an official endpoint documented as "100% stateless" leaked one user's conversation into the next user's context across three independent requests in our tests; and adding a second model provider starter can compile and boot cleanly, only to blow up with `NoClassDefFoundError` the first time you touch SSE streaming.
- AgentScope ships 12 official starters in total. Which ones can you safely pull in, which ones must be kept out, and how do you make the build automatically reject someone casually adding a forbidden dependency later? In this lesson, we unpack them one by one.

> All code in this lesson comes from the Yoke repository: `https://github.com/sinabs/spring-agent-scope`. Every source path shown below can be matched directly against the codebase.

Across the first four lessons, we deliberately steered clear of AgentScope's Spring Boot starters, taking only the **model** from them and wiring everything else ourselves (per-request `HarnessAgent` instances, Redis state, tools, A2A, and Nacos). In this lesson, we circle back to audit every official starter: what each one does for you, and why Yoke keeps most of them out.

Let's start with the conclusion, because it runs counter to most "turn everything on" tutorials: **in AgentScope, none of the official protocol starters (`chat-completions`, `agui`, `admin`, `a2a`) should be enabled in Yoke**. Not because they do not work, but because they ship **ready-made HTTP entry points**: they have no authentication, run on an officially wired singleton agent instead of our permission-hardened one, bypass ID validation, and in several cases let every caller share a single conversation. Every boundary Yoke tightened across Lessons 01 through 04 would be quietly bypassed by a single dependency line. This lesson is therefore not about "how to turn them all on," but about how to evaluate them, keep them out, and lock that boundary down with automated tests.

## 1. Two Wiring Approaches

- **Approach A: Official starter auto-configuration.** Pull in the starters, configure `agentscope.*`, and the Spring container populates `Model`, `Memory`, `Toolkit`, and `ReActAgent`, while protocol starters tack on ready-made HTTP endpoints. The upside is near-zero code; the trade-off is that the starter dictates how your agent behaves (singleton lifecycle, tool registration, and where session state lives).
- **Approach B: Manual wiring.** Depend only on the core libraries (`agentscope-core`, `agentscope-harness`, and extension modules) and assemble every component yourself inside `@Configuration` classes. The upside is full control over every detail; the trade-off is writing and testing that wiring yourself.

Yoke follows a **hybrid approach**: the model comes from the official starter, while the agent itself is assembled manually. Across code and configuration, this comes down to just three places.

First, the dependency declarations—only two official starters sit on the production classpath:

```groovy
// build.gradle
implementation libs.agentscope.starter          // Core: binds agentscope.* into properties objects
implementation libs.agentscope.openai.starter   // Model: creates the Model bean based on provider
```

Second, `AgentConfiguration`, which only **consumes** the starter's output (`Model`, `AgentscopeProperties`) and builds the factory that creates a fresh agent per request:

```java
// src/main/java/com/yoke/config/AgentConfiguration.java
@Bean
public HarnessAgentFactory harnessAgentFactory(
        Model model, DistributedStore distributedStore, AgentscopeProperties properties,
        YokeProperties yoke, SharedToolkit toolkit, ObjectProvider<MiddlewareBase> middlewares) {
    AgentProperties agent = properties.getAgent();
    Path workspace = Path.of(yoke.workspace());
    List<SubagentDeclaration> subagents = YokeSubagents.programmatic();
    YokeSubagents.prepareWorkspace(workspace, subagents);
    return new HarnessAgentFactory(
            agent.getName(), agent.getSysPrompt(), agent.getMaxIters(),
            model, distributedStore, workspace, yoke.compaction(),
            middlewares.orderedStream().toList(), toolkit.toolkit(), subagents);
}
```

Third, `application.yml`, which explicitly disables the official singleton agent while keeping the model and base agent properties for the factory to read:

```yaml
# src/main/resources/application.yml
agentscope:
  model:
    provider: openai
  openai:
    model-name: gpt-4.1-mini
  agent:
    enabled: false    # Disable official singleton agent; name/sys-prompt/max-iters are still read by the factory
    name: Yoke
    sys-prompt: 你是一个乐于助人的 AI 助手，请用简洁清晰的中文回答。
    max-iters: 10
```

These two approaches support **gradual transition**: our custom wiring reuses the starter's `Model` bean directly, and if you ever want to switch one piece back to an official implementation later, it is a single wiring change.

## 2. Full Inventory & Evaluation of Official Starters

Under `agentscope-spring-boot-starters`, AgentScope provides 12 starters across four categories: core (`agentscope-spring-boot-starter`), model providers (`openai`, `dashscope`, `anthropic`, `gemini`, `ollama`), protocols (`chat-completions-web`, `agui`, `admin`, `a2a`), and infrastructure (`nacos`, plus `jev`, which is unrelated to chat). After reading every auto-configuration class and `AutoConfiguration.imports` file, and starting each starter in an isolated sandbox, here is the full evaluation matrix:

| Starter | Trigger Condition | What It Adds | Depends on Official `ReActAgent` | Authentication | Yoke's Verdict |
| --- | --- | --- | --- | --- | --- |
| `core` (`agentscope-spring-boot-starter`) | `agentscope.agent.enabled=true` creates `Memory`, `Toolkit` (prototype), and `ReActAgent` (singleton) | Beans only, no endpoints | Creates it | N/A | **Use**, keep switch `false` |
| `openai` | `agentscope.model.provider=openai` | `Model` | No | N/A | **Use** |
| `dashscope` / `anthropic` / `gemini` / `ollama` | Same pattern; only DashScope also matches when `provider` is missing | `Model` | No | N/A | Test classpath only |
| `chat-completions-web` | `agentscope.chat-completions.enabled`, **on by default** | `POST /v1/chat/completions` | Yes | None | Do not use |
| `agui` | No switch; active as soon as it is on the classpath | `POST /agui/run`, `/agui/run/{agentId}` | Yes (registers agents by bean name) | None | Do not use |
| `admin` | `agentscope.admin.enabled`, off by default | 15 mappings under `/v1/admin/*`, 11 `agentscope-*` Actuator endpoints | Operates on registered live agents | Reads: none; writes require `write-enabled`, token optional | Do not use |
| `a2a` | `agentscope.a2a.server.enabled`, **on by default** | `POST /`, `GET /.well-known/agent-card.json` | Yes (fails startup without it) | None | Do not use; hand-written |
| `nacos` | Three auto-configurations: `a2a` (off), `prompt` (off), `ReActAgent` bean (**on by default**) | Registry, resolver, prompt listener | Yes | N/A | Do not use; hand-written |
| `jev` | `agentscope.jev.enabled`, **on by default**; fails startup without an API key | Jev decision-model client | No | N/A | Do not use (unrelated to chat) |

Two points in this matrix warrant special attention:

- **Spring Boot 4.1 compatibility**: All 12 starters resolve cleanly on Spring Boot 4.1.2. All 8 non-provider starters were verified by booting them in a sandbox (`a2a` requires `agentscope.agent.enabled=true`; `jev` requires a key), and the remaining four provider starters were verified for `Model` wiring via `ProviderSwitchTests`. Notably, `chat-completions-web` declares the legacy `spring-boot-starter-web:4.0.3`, which Spring Boot's BOM automatically aligns to `4.1.2`.
- **Watch out for `matchIfMissing = true` ("on by default")**: `chat-completions`, `a2a`, `jev`, and the `ReActAgent` auto-configuration inside `nacos` all default to enabled—meaning **the moment the dependency enters your classpath, it activates without a single line of configuration**.

## 3. Three Conditional Annotations and the Prototype Scope Trap

The official core starter contains only one auto-configuration class (`AgentscopeAutoConfiguration`) and three beans, yet it gathers three of the easiest Spring Boot auto-configuration pitfalls in one place. Look straight at the source:

### ① `@ConditionalOnProperty`: Master Switch and Silent Disappearance

All three beans in the core starter (`agentscopeMemory`, `agentscopeToolkit`, `agentscopeReActAgent`) are gated on `agentscope.agent.enabled=true`, which defaults to off. Turning it on registers one singleton `ReActAgent` alongside prototype-scoped `Memory` and `Toolkit` beans (the official `Memory` is already marked `@Deprecated(forRemoval = true)`):

```java
// AgentScope source: io/agentscope/spring/boot/AgentscopeAutoConfiguration.java
@Bean
@ConditionalOnMissingBean
@ConditionalOnBean(Model.class)
@ConditionalOnProperty(prefix = "agentscope.agent", name = "enabled", havingValue = "true")
public ReActAgent agentscopeReActAgent(
        Model model, Memory memory, Toolkit toolkit, AgentscopeProperties properties) {
    AgentProperties config = properties.getAgent();
    return ReActAgent.builder()
            .name(config.getName())
            .sysPrompt(config.getSysPrompt())
            .model(model)
            .toolkit(toolkit)
            .maxIters(config.getMaxIters())
            .build();
}
```

Notice the silent trap attached here: `agentscopeReActAgent` also carries `@ConditionalOnBean(Model.class)`. If a misspelled `provider` prevents `Model` from being created, `ReActAgent` **quietly disappears without raising any error**, even when the switch is set to `true`.

### ② `@ConditionalOnMissingBean`: The Flip Side of User-Bean Precedence

All four official beans (`Model`, `Memory`, `Toolkit`, `ReActAgent`) carry `@ConditionalOnMissingBean`: if you define a bean of the same type, the official bean backs off.

Its flip side is easy to miss: look at the signature of `agentscopeReActAgent` above—it injects `Toolkit` directly by type from the container. If you register a `Toolkit` bean yourself and the official switch is later enabled, the official singleton agent grabs your `Toolkit`, attaching all of your business tools to a singleton agent **with no permission hardening at all**.

(As an aside, the official singleton agent's own default `Toolkit` is empty, so flipping the official agent on by itself does not spontaneously grant file-reading or web access; the real hazards come from missing authentication, shared sessions, unvalidated IDs, and the case above where you hand it your own tools.)

### ③ `@Scope("prototype")`: Direct Injection Is Not Sharing

Because `Memory` and `Toolkit` hold mutable state and are not thread-safe, AgentScope registers them with prototype scope:

```java
// AgentScope source: io/agentscope/spring/boot/AgentscopeAutoConfiguration.java
@Bean
@ConditionalOnProperty(prefix = "agentscope.agent", name = "enabled", havingValue = "true")
@ConditionalOnMissingBean
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public Toolkit agentscopeToolkit() {
    return new Toolkit();
}
```

The trap: **if two business classes each `@Autowired` a `Toolkit`, each receives its own separate instance**—calling `registerTool(...)` in class A is invisible to class B and to the official agent, turning your registration into a wasted call.

Yoke's solution is a thin singleton `record` wrapper that registers all business tools and external MCP tools into a single template inside `ToolConfiguration`, steering completely clear of by-type `Toolkit` injection:

```java
// src/main/java/com/yoke/tool/SharedToolkit.java
public record SharedToolkit(Toolkit toolkit) {

}
```

```java
// src/main/java/com/yoke/config/ToolConfiguration.java
@Bean
public SharedToolkit sharedToolkit(
        ChatTools chatTools, WeatherTool weatherTool, RetrieveTool retrieveTool, McpConnections mcp) {
    Toolkit template = new Toolkit();
    template.registerTool(chatTools);
    template.registerTool(weatherTool);
    template.registerTool(retrieveTool);
    mcp.registerInto(template);
    return new SharedToolkit(template);
}
```

- **No collisions**: Because it is not a `Toolkit` bean, it never triggers `NoUniqueBeanDefinitionException` even alongside the official prototype `Toolkit`, and the official agent can never accidentally pick it up.
- **Concurrency-safe**: Both `HarnessAgent.Builder.build()` and `ReActAgent.Builder.build()` immediately call `toolkit.copy()`. Built-in tools are registered onto the per-request copy, so the read-only post-startup template is never mutated.

## 4. Why Protocol Starters Cannot Simply Be Turned On

In an isolated sandbox project built on `core + openai`, I mounted each protocol starter one by one with `agentscope.agent.enabled=true` and pointed the model at a local mock server (returning a fixed `FAKE-REPLY` and recording every incoming request). Five classes of issues emerged in testing:

**1. No authentication—requests go straight to the model.** Taking `chat-completions` as an example:

```
POST /v1/chat/completions  {"model":"x","messages":[{"role":"user","content":"hi"}]}
=> 200 modelHits+1 body={"choices":[{"finish_reason":"stop","index":0,"message":{"role":"assistant","content":"FAKE-REPLY"}}],...}
```

Without any credentials, the model was called directly; swap in a real model and anyone can drain your quota. AG-UI (`POST /agui/run/agentscopeReActAgent`) and the A2A starter (`POST /`) likewise responded `200` directly.

**2. The official singleton agent lets every caller share one conversation.** The `chat-completions` documentation claims it is "100% stateless, creating a new agent per request," and its comments even assume the container supplies a prototype-scoped `ReActAgent`. In reality, the core starter registers a **singleton**. Firing three unrelated requests in sequence caused the message count arriving at the mock server to keep climbing:

```
chat-completions   modelSawRoles=2 → 4 → 6
a2a starter        modelSawRoles=2 → 4   (the two requests used contextId alice and bob)
agui               modelSawRoles=2 → 2
```

Both `chat-completions` and the A2A starter passed all prior callers' history to the next caller—a **cross-user session leak** (AG-UI did not accumulate history under the same test). By contrast, Yoke builds a fresh `HarnessAgent` per request and isolates history in Redis by `(userId, sessionId)`.

**3. Bypasses `@SafeId`.** Passing a path-traversal string as AG-UI's `threadId` was accepted verbatim:

```
POST /agui/run/agentscopeReActAgent  {"threadId":"../../etc/x",...}
=> 200  data: {"type":"RUN_STARTED","threadId":"../../etc/x",...
```

**4. `agentscope.agent.enabled=false` is not a hard switch.** This is the most insidious catch: `AgentscopeNacosReActAgentAutoConfiguration` inside the `nacos` starter sets `matchIfMissing = true` and **never inspects `agentscope.agent.enabled` at all**. Merely placing the `nacos` starter on the classpath puts a `nacosPromptReActAgent` bean definition into the container, which in turn activates `@ConditionalOnBean(ReActAgent.class)` in other starters. Pairing it with the `a2a` starter causes startup to fail outright:

```
Parameter 1 of method nacosPromptReActAgent in ...AgentscopeNacosReActAgentAutoConfiguration
required a bean of type 'io.agentscope.core.memory.Memory' that could not be found.
```

(Pulling in the `a2a` starter alone without a `ReActAgent` similarly fails startup because `AgentRunner` is missing.) **Adding one starter changes the behavior of another starter, and the master switch you turned off cannot stop it.**

**5. Additional hidden risks:**

- **`admin` has no read auth and cannot manage Yoke's agents anyway**: Although off by default, turning it on exposes read endpoints (such as `GET /v1/admin/sessions`) without authentication; with `write-enabled=true` and no `write-token`, write endpoints (for instance, `POST /v1/admin/sessions/Assistant:abort`, which returned `202` in testing) are also unauthenticated. Moreover, it only manages registered live agents—Yoke's per-request `HarnessAgent` instances are never registered, so the session list always returned `[]`.
- **`a2a` starter route conflicts and misleading Agent Card**: Its card route is also `GET /.well-known/agent-card.json`, causing startup to fail with `Ambiguous mapping` alongside Yoke's `A2aApi`. Its card also hard-codes `streaming: true` and exposes the machine's LAN address directly in `url`.
- **Client-supplied tools and dead settings**: In the source code, the `chat-completions` controller holds an `OpenAIToolConverter`, letting request bodies inject `tools`; meanwhile, the AG-UI starter's `cors-*` properties are never read anywhere in code.

One-sentence takeaway: **The official protocol starters assume there is a gateway out front and a globally shared singleton `ReActAgent` behind**; enabling them as-is dismantles every boundary built in Lessons 02 through 04.

## 5. Item-by-Item Verdicts and Safe Adoption Patterns

| Entry Point / Starter | Verdict | Core Reason | Safe Adoption Pattern |
| --- | --- | --- | --- |
| `chat-completions` | Do not pull in | Unauthenticated, singleton agent leaks sessions across callers, no `@SafeId` | Write your own controller reusing only the converters; route through `HarnessAgentFactory`, authenticate before reading the body, validate with `@SafeId`, and add the route to the endpoint inventory test |
| `AG-UI` | Do not pull in starter | Exposes unauthenticated `AguiRestController` as soon as it is on the classpath; skips `threadId` validation | **Depend only on the `agentscope-extensions-agui` extension library**, wiring `@SafeId` and the factory yourself in `ChatController.stream` + `AguiStreamCodec` (already implemented in Lesson 01 Bonus) |
| `admin` | Do not pull in | Unauthenticated reads, optional write token, and cannot manage per-request agents | Use the four controlled Actuator endpoints behind a gateway for operations; if session queries are genuinely needed, build an authenticated read-only endpoint over Redis `(userId, sessionId)` |
| `a2a` | Do not pull in; hand-write | Unauthenticated, missing `RuntimeContext` causes cross-caller session leaks, card hard-codes `streaming`, route conflict | Keep the hand-written `A2aController` + `A2aGateway` + `YokeAgentRunner` from Lesson 04 |
| `nacos` | Do not pull in; hand-write | Split configuration prefixes, slow listener cache, swallowed registration failures, injects a `ReActAgent` bean | Keep the hand-written `NacosConfiguration` + `NacosPromptMiddleware` from Lesson 04 |
| `jev` | Do not pull in | Unrelated to chat, on by default, fails startup without an API key | Not needed |

(For AG-UI, depending only on the `agentscope-extensions-agui` library and wiring it through `ChatController.stream` + `AguiStreamCodec` was already implemented in Lesson 01 Bonus; A2A and Nacos continue using the hand-written `A2aGateway`, `YokeAgentRunner`, and `NacosConfiguration` from Lesson 04.)

Two details tucked inside the source code are worth inspecting directly alongside Yoke's code:

**First, for the `a2a` starter, "no `ReActAgent` singleton in the container" does not equal safety.** Reading its auto-configuration reveals two wiring branches: one looks for a `ReActAgent`, and the other (`agentRunnerWithBuilder`) looks for a **`ReActAgent.Builder` bean**. If someone ever registers a `Builder` bean in the container down the road, the starter's root JSON-RPC endpoint immediately picks it up and serves unauthenticated traffic. Yoke never registers a Builder as a Spring bean; instead, `HarnessAgentFactory.create()` constructs a fresh builder on every request and locks down every permission:

```java
// src/main/java/com/yoke/config/HarnessAgentFactory.java
public HarnessAgent create() {
    return HarnessAgent.builder()
            .name(name)
            .sysPrompt(sysPrompt)
            .maxIters(maxIters)
            .model(model)
            .workspace(workspace)
            .distributedStore(distributedStore)
            .compaction(compactionConfig())
            .middlewares(middlewares)
            .toolkit(toolkit)
            .subagents(subagents)
            .disableFilesystemTools()
            .disableShellTool()
            .disableWebTools()
            .toolsConfig(YokeSubagents.toolsConfig())
            .build();
}
```

**Second, three differences between the official `nacos` starter and Yoke's manual wiring:**

1. **Unified configuration**: The official starter splits config into `agentscope.nacos.*` and the higher-precedence `agentscope.a2a.nacos.*` (making a third prefix alongside Spring Cloud Nacos). Yoke consolidates everything under `yoke.nacos.*`, establishes one shared connection, and probes fail-fast whenever either switch is enabled.
2. **Prompt freshness**: The official starter subscribes via `NacosPromptListener` and only reads the prompt once when creating a prototype `nacosPromptReActAgent` (Lesson 04 measured 8–18 seconds of listener cache lag). Yoke pulls directly on every turn with a 2-second timeout fallback.
3. **Visible registration failures**: The official `AgentRegistry` chain swallows registration exceptions into a single `ERROR` log line. Yoke calls `NacosA2aRegistry` directly on `ApplicationReadyEvent`, throwing an exception and halting startup on failure:

```java
// src/main/java/com/yoke/config/NacosConfiguration.java
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("${yoke.nacos.a2a.enabled:false} or ${yoke.nacos.prompt.enabled:false}")
public class NacosConfiguration {

    @Bean(destroyMethod = "shutdown")
    public AiService nacosAiService(YokeProperties yoke) {
        return NacosSupport.connect(yoke.nacos(), yoke.workspace());
    }

    @Bean
    @ConditionalOnProperty(prefix = "yoke.nacos.prompt", name = "enabled", havingValue = "true")
    public NacosPromptMiddleware nacosPromptMiddleware(AiService nacosAiService, YokeProperties yoke) {
        return new NacosPromptMiddleware(nacosAiService, yoke.nacos().prompt().key(), yoke.nacos().prompt().timeout());
    }

    @Bean(destroyMethod = "deregister")
    @ConditionalOnProperty(prefix = "yoke.nacos.a2a", name = "enabled", havingValue = "true")
    public Registration nacosA2aRegistration(AiService nacosAiService, YokeProperties yoke,
            ObjectProvider<AgentScopeA2aServer> server) {
        return new Registration(new NacosA2aRegistrar(nacosAiService, yoke.nacos().a2a().registerAsLatest()), server);
    }

    // Inner class Registration listens for ApplicationReadyEvent and registers directly via NacosA2aRegistrar -> NacosA2aRegistry
}
```

```yaml
# src/main/resources/application.yml
yoke:
  nacos:
    server-addr: ${YOKE_NACOS_ADDR:127.0.0.1:8848}
    a2a:
      enabled: false
    prompt:
      enabled: false
      key: yoke-system-prompt
      timeout: 2s
```

## 6. Switching Providers and the Cost of Multi-Provider Classpaths

### 6.1 Three Changes to Switch Models, and Four Edge Cases Straight from the Source

Switching models requires updating three places in lockstep: the model starter dependency in `build.gradle`, `agentscope.model.provider`, and the matching `agentscope.<provider>.*` settings.

Why have we repeatedly pointed out that "only DashScope activates when `provider` is omitted"? Comparing the OpenAI and DashScope auto-configuration source makes it immediately clear:

```java
// AgentScope source: io/agentscope/spring/boot/openai/OpenAIAutoConfiguration.java
@Bean
@ConditionalOnProperty(prefix = "agentscope.model", name = "provider", havingValue = "openai")
@ConditionalOnProperty(
        prefix = "agentscope.openai",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
@ConditionalOnMissingBean(Model.class)
public OpenAIChatModel openAIChatModel(
        OpenAIProperties properties,
        ObjectProvider<OpenAIChatModelBuilderCustomizer> customizerObjectProvider) { ... }
```

```java
// AgentScope source: io/agentscope/spring/boot/dashscope/DashScopeProviderCondition.java
final class DashScopeProviderCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String provider = context.getEnvironment().getProperty("agentscope.model.provider");
        return provider == null
                || provider.isBlank()
                || "dashscope".equals(provider.trim().toLowerCase(Locale.ROOT));
    }
}
```

The remaining providers (`anthropic`, `gemini`, `ollama`) all follow OpenAI and demand an exact `havingValue` match. Only DashScope writes its own `DashScopeProviderCondition`, treating a missing `provider` as a default match. Four practical edge cases follow directly from this:

1. **Provider configs do not step on each other**: Even if configuration keeps `model-name` and `api-key` blocks for multiple providers, only the one selected by `agentscope.model.provider` activates and builds a `Model`.
2. **Omitting `provider` falls into DashScope**: If the DashScope starter is on the classpath and you forget `provider` while configuring only OpenAI keys, startup validates `agentscope.dashscope.api-key` and fails—or silently switches to DashScope if a DashScope key happens to exist in the host's environment variables.
3. **Misspelling `provider` produces no error from the official starters**: Typo `openai` as `opnai`, and none of the five auto-configurations match; the official starter silently creates no `Model`. Yoke catches typos at startup because `AgentConfiguration.harnessAgentFactory(Model model, ...)` requires a mandatory `Model` bean.
4. **Per-provider off-switch and custom bean precedence**: Explicitly setting `agentscope.<provider>.enabled=false` suppresses `Model` creation for the selected provider; meanwhile, a user-defined `Model` bean overrides every official starter via `@ConditionalOnMissingBean(Model.class)`.

(To continuously verify that "only one `Model` is active even when all five starters coexist," Yoke keeps the other four starters in `testImplementation`—out of the production artifact—and guards them with `ProviderSwitchTests`.)

### 6.2 Size and Conflict Costs of Bundling Multiple Providers

In the sandbox project, I stacked the other four provider starters on top of Yoke's production dependencies one by one and measured runtime JAR count, `bootJar` size, and cold-start latency:

| Configuration | Runtime JAR Count | `bootJar` Size | Median `SpringApplication.run` |
| --- | --- | --- | --- |
| `core + openai` (Yoke baseline) | 140 | 75.1 MB | 1109 ms |
| `+ dashscope` | 148 (+8, +5.2 MB) | | |
| `+ anthropic` | 153 (+13, +23.3 MB) | | |
| `+ gemini` | 167 (+27, +10.8 MB) | | |
| `+ ollama` | 142 (+2, +0.09 MB) | | |
| `+ all four above` | 185 (+45) | 114.5 MB (+39.4 MB) | 1220 ms (approx. +110 ms) |

> Note: Both artifacts were cold-started across 7 alternating runs each, and their timing ranges overlapped (`1087–1219 ms` vs. `1198–1460 ms`), so the ~110 ms delta falls within normal variance. **The deterministic cost is `+39.4 MB` in artifact size and `+45` dependency JARs.** (Protocol starters themselves only weigh tens to a couple hundred KB—their cost is exposure surface, not size.)

Even more dangerous than artifact bloat is **transitive dependency major-version mixing**. `agentscope-core` depends directly on `okhttp` 5.3.2, while the DashScope SDK declares `okhttp`, `okhttp-sse`, and `logging-interceptor` at 4.12.0 (and the Spring Boot BOM does not manage `okhttp`). Gradle resolves `okhttp` up to 5.3.2, leaving `okhttp-sse`—which `core` never declared—pinned at 4.12.0. Connecting with a minimal SSE probe crashes on the spot:

```
Exception in thread "OkHttp Dispatcher" java.lang.NoClassDefFoundError: okhttp3/internal/Util
	at okhttp3.internal.sse.RealEventSource.processResponse(RealEventSource.kt:69)
```

If you genuinely switch production to DashScope, in addition to swapping the starter dependency and properties, you must add version alignment constraints in your build script (once aligned, the SSE probe receives streamed events cleanly):

```groovy
// build.gradle (extra version alignment constraints required when switching to the DashScope provider; Yoke defaults to openai and omits this block)
dependencies {
    constraints {
        implementation('com.squareup.okhttp3:okhttp-sse:5.3.2')
        implementation('com.squareup.okhttp3:logging-interceptor:5.3.2')
    }
}
```

This is also why Yoke insists on placing only the single active provider on the production classpath, rather than introducing a half-baked `-Pprovider=...` build flag.

## 7. Transitive Dependency Governance (Gradle Perspective)

Many older articles use Maven `<exclusions>` to strip `spring-boot-autoconfigure` from every starter one by one. Under Gradle with dual BOMs, verify three facts first:

1. **`spring-boot-autoconfigure` is marked `optional` in every official starter's POM**: Gradle does not propagate optional dependencies by default, so the runtime classpath already carries only Spring Boot's own `spring-boot-autoconfigure`.
2. **Version conflicts are resolved by Gradle's highest-version selection and unified by the dual BOMs**: Cross-module version differences across `jackson-databind`, `reactor-core`, `micrometer-core`, `slf4j-api`, `httpclient5`, and others converge automatically with no manual exclusions needed.
3. **The only dependency requiring an explicit `exclude` is `agentscope-extensions-redis`**: It pulls in both Redisson and Lettuce clients, whereas Yoke uses Jedis exclusively:

```groovy
// build.gradle
dependencies {
    implementation platform(libs.spring.boot.dependencies)
    implementation platform(libs.agentscope.bom)
    // ...
    implementation(libs.agentscope.redis) {
        exclude group: 'org.redisson'
        exclude group: 'io.lettuce'
    }
}
```

To ensure key libraries (`SpringBootApplication`, `ReActAgent`, Jackson, Reactor, OkHttp, Jedis) appear exactly once on the classpath and that the excluded Redisson and Lettuce clients never sneak back in, `DependencyGovernanceTests` checks both automatically on every build so future upgrades cannot silently regress.

## 8. External Dependency Failure Policy Tiers

Yoke interacts with six categories of external dependencies. Failure strategies are tiered by a single rule—**whether availability can be verified at startup**: **problems verifiable at startup never wait for the first user request; per-request external instability degrades gracefully (with rate-limited `WARN` logs) or returns a redacted error**:

| Dependency | Policy | Behavior When Unavailable | Code Location | Guard Test |
| --- | --- | --- | --- | --- |
| Redis | Fail-fast | Startup fails with redacted URI; runtime disconnect marks health `DOWN` | `RedisConfiguration.jedis` calls `ping` at startup | `RedisFailFastTests`, `RedisHealthConfigurationTests` |
| Nacos (when either switch is on) | Fail-fast | Probe failure aborts startup; error contains no credentials | `NacosSupport.connect` | `NacosSupportTests`, `NacosIntegrationTests` |
| MCP servers (when configured) | Fail-fast | Handshake failure aborts startup; already-connected servers close in reverse order | `McpConnections.connect` | `McpStartupTests`, `McpConnectionsTests` |
| Nacos Prompt pull (per turn) | Degrade | Keeps built-in system prompt; categorized, rate-limited `WARN` logs | `NacosPromptMiddleware` (`timeout` + fallback) | `NacosPromptMiddlewareTests` |
| Embedding service | Degrade | Falls back to keyword search; if all channels fail, replies "retrieval service temporarily unavailable" | `HybridRetrievePort`, `RetrieveTool` | `HybridRetrievePortTests`, `KnowledgeConfigurationTests` |
| Remote A2A agent (per request) | Explicit error | Returns `502` / `504` with no addresses or credentials | `RemoteAgentClient` | `RemoteAgentClientTests` |

Look at both representative patterns in source. First, **startup fail-fast**—probe right when constructing the bean, and throw a redacted `IllegalStateException` if unreachable so an unhealthy instance never boots:

```java
// src/main/java/com/yoke/config/RedisConfiguration.java
try {
    jedis = RedisClient.create(uri);
    jedis.ping();
} catch (RuntimeException e) {
    if (Objects.nonNull(jedis)) {
        jedis.close();
    }
    throw new IllegalStateException("无法连接 Redis（" + redact(uri)
            + "），请确认 Redis 已启动：...（原因：" + e.getClass().getSimpleName() + "）");
}
```

Second, **per-request graceful degradation—never disguising a complete outage as "nothing found"**:

```java
// src/main/java/com/yoke/knowledge/retrieve/HybridRetrievePort.java
List<List<Passage>> succeeded = outcomes.stream()
        .filter(outcome -> Objects.isNull(outcome.error()))
        .map(Outcome::passages)
        .toList();
if (succeeded.isEmpty()) {
    return Mono.error(outcomes.getFirst().error()); // Propagate error when all channels fail so RetrieveTool returns "retrieval service temporarily unavailable"
}
return Mono.just(fuse(succeeded, topK));            // If one channel times out, fuse results from the remaining successful channels
```

## 9. Two Automated Gates: Endpoint Inventory and Classpath Checks

None of the "do not enable, do not pull in" rules above should rely on verbal agreements or docs alone. They belong in two automated gates that **fail the build immediately if anyone casually drops in an unwanted dependency**.

### Gate 1: Pinning Runtime HTTP Mappings and Exposed Surface

The mechanism is straightforward: boot the full application context, enumerate every `AbstractHandlerMethodMapping` in the Spring container (covering both business controllers and Actuator endpoints), **exclude Spring Boot's built-in `BasicErrorController` by fully qualified type** (comparing only simple class names would let a custom business controller of the same name slip past), and perform an **exact set assertion** against an allowlist:

- **Business endpoints (2)**: `POST /api/chat`, `POST /api/chat/stream`
- **Controlled Actuator endpoints (7)**: `GET /actuator`, `GET /actuator/health`, `GET /actuator/health/**`, `GET /actuator/info`, `GET /actuator/metrics`, `GET /actuator/metrics/{requiredMetricName}`, `GET /actuator/prometheus`

(With both the A2A server and remote forwarding turned on, the set is permitted to contain **exactly 3** additional endpoints—Yoke's own A2A mappings.)

At the same time, Gate 1 enforces three baselines:

1. **Protocol paths strictly return 404**: `/v1/chat/completions`, `/agui/run`, `/agui/run/default`, `/v1/admin/sessions`, `/actuator/agentscope-agents`, `POST /`, and `/.well-known/agent-card.json` must all return `404`.
2. **No hidden beans allowed**: The container must not contain `ReActAgent`, `ReActAgent.Builder`, `AgentRunner`, `AgentScopeA2aServer`, or the official prototype `Memory` / `Toolkit` beans.
3. **No accidental static files**: The project's own `static/`, `public/`, `resources/`, and `META-INF/resources/` directories must contain no files that would be exposed directly.

> Scope note: This check also confirms there are no `RouterFunction` beans, no bean names starting with `/`, and that URL handler mappings are restricted to `/**` and `/webjars/**`. However, it does **not** cover paths registered directly via servlets or filters (`ServletRegistrationBean`, `@WebServlet`), welcome pages, or static assets bundled inside third-party dependency JARs. (See `EndpointInventoryTests` in the repository for full details.)

### Gate 2: Locking Down Auto-Configurations and Production Runtime Dependencies

Off-by-default starters like `admin` will not trip the default endpoint inventory gate and must be caught at the classpath layer. Meanwhile, because the other four model provider starters live in `testImplementation`, the test classpath naturally contains them—if someone accidentally changes `dashscope` to `implementation`, scanning only the test classpath would miss it.

We therefore add a small configuration-cache-compatible task in `build.gradle` that writes the production `runtimeClasspath` JAR names out to a manifest file:

```groovy
// build.gradle
def runtimeJarsList = layout.buildDirectory.file('generated/runtime-classpath/runtime-jars.txt')
def writeRuntimeJars = tasks.register('writeRuntimeJars') {
    def files = configurations.runtimeClasspath.incoming.files
    inputs.files(files)
    outputs.file(runtimeJarsList)
    doLast {
        def out = runtimeJarsList.get().asFile
        out.parentFile.mkdirs()
        out.setText(files.files.collect { it.name }.sort().join('\n') + '\n', 'UTF-8')
    }
}
sourceSets.test.output.dir(runtimeJarsList.map { it.asFile.parentFile }, builtBy: writeRuntimeJars)
```

With that manifest available, build-time tests (`StarterClasspathTests` in the repository) enforce two invariants simultaneously:

1. **Auto-configuration allowlist**: Calls Spring Boot's own `ImportCandidates.load(AutoConfiguration.class, ...)` (following the framework's exact loading rules, including inline `#` comments) and asserts that every `io.agentscope.` auto-configuration class on the classpath matches the expected set exactly.
2. **Production runtime starter allowlist**: Reads `runtime-jars.txt` and asserts that the only `agentscope-*-starter` JARs packaged into production are `agentscope-spring-boot-starter` and `agentscope-openai-spring-boot-starter`—with zero occurrences of `dashscope`, `anthropic`, `gemini`, `ollama`, or `okhttp-sse`.

## 10. Negative Verification

To make sure these gates are not decorative assertions that always stay green, we ran deliberate negative mutations—intentionally breaking key configs or dependencies, confirming the corresponding gate caught each one red-handed, and then reverting:

| Intentional Config or Dependency Mutation | Catching Gate |
| --- | --- |
| Change `agentscope.agent.enabled` to `true` in `application.yml` | Endpoint inventory gate (detects official singleton agent and prototype beans) |
| Add a `POST /v1/chat/completions` controller in main source code | Endpoint inventory gate (exact mapping set + protocol path 404 check) |
| Add `agentscope-chat-completions-web-starter` to dependencies | Classpath gate + endpoint inventory gate fail simultaneously |
| Add the off-by-default `agentscope-admin-spring-boot-starter` to dependencies | Classpath gate (endpoint inventory stays green; caught solely at the classpath layer) |
| Move the `dashscope` starter from `testImplementation` to `implementation` | Production runtime JAR allowlist check |
| Add `agentscope-a2a-spring-boot-starter` to dependencies | Application context startup fails immediately (missing `AgentRunner`) |
| Mark `AgentConfiguration`'s `Model` parameter as `@Nullable` | Provider-switch check (misspelled `provider` no longer triggers startup failure) |
| Place a static file inside `src/main/resources/static/` | Static resource directory check |
| Add a custom business controller mapped to `/error` in main source code | Endpoint inventory gate (confirms excluding `BasicErrorController` by type does not hide custom endpoints) |
| Remove the two `exclude` lines for Redisson and Lettuce in `build.gradle` | Transitive dependency check (detects excluded clients leaking onto the classpath) |

After reverting all ten changes and running `./gradlew clean build`, the full test suite passed green.

## 11. Pitfalls Log (Differences Between AgentScope / Spring Boot 4 and Older Articles)

- **Starter Spring Boot dependencies lag at 4.0.3** (at least in `chat-completions`): the dependency tree shows `spring-boot-starter-web:4.0.3 -> 4.1.2`. The old `spring-boot-starter-web` from older articles has been renamed `spring-boot-starter-webmvc` in Spring Boot 4; `chat-completions` still declares the legacy name and relies on Spring Boot's empty compatibility shim.
- **Documentation contradicts implementation**: The `chat-completions` starter's Javadoc states that it "assumes the core starter configures a prototype-scoped `ReActAgent`," whereas the core starter actually registers a singleton.
- **Maven `<exclusions>` from older articles** have no Gradle equivalent to copy (optional dependencies are not transitive)—copying them blindly achieves nothing.
- **On-by-default auto-configurations** (`chat-completions`, `a2a`, `jev`, and `nacos`'s `ReActAgent`): pulling in the dependency equals enabling the feature.
- **OkHttp major-version mixing** (see Section 6) and **official `Memory` marked for removal**.
- **The `a2a` starter's Agent Card leaks the host's LAN IP** (in the sandbox, `url` became the local network address plus port): that happens whenever `public-url` is not configured.

## 12. Series Recap: How the Five Lessons Connect

Looking back across all five lessons, they answer five sides of the same engineering question: **what does it take to put an agent safely in front of real traffic?**

| Lesson | Focus | Key Decisions | Pinning Tests |
| --- | --- | --- | --- |
| `01 & Bonus` | Core & Streaming (AG-UI) | Fresh agent per request; depend only on the `agentscope-extensions-agui` library without its starter; keep framework types out of external contracts | `ChatControllerTests`, `AguiStreamCodecTests`, `ArchitectureTests` |
| `02` | Harness Engineering Layer | Never share `Builder`; store state in Redis keyed by `(userId, sessionId)`; lock down tool permissions at wiring time; fail fast at startup | `RestartRecoveryTests`, `RedisFailFastTests`, `ToolPermissionTests` |
| `03` | Tools & Knowledge Layer | Inject business context by type; treat model tool inputs as untrusted; put retrieval behind a degradable port; allow read-only MCP tools only; tighten sub-agents via deny list | `ToolPermissionTests` (exact set), `SubagentTests`, `HybridRetrievePortTests` |
| `04` | Interoperability Layer | Enabling A2A exposes an unauthenticated entry point, so default off with Bearer token and auth-before-body-read ordering; default Nacos off with startup probes | `A2aServerEndToEndTests`, `A2aDisabledByDefaultTests`, `ActuatorExposureTests` |
| `05` | Official Starters & Wiring Decisions | Take only `Model` from official starters; keep every protocol starter out; guard against "on by default" and switches that do not truly disable beans | `StarterClasspathTests`, `EndpointInventoryTests`, `ProviderSwitchTests` |

Three recurring threads run through all five lessons:

1. **Create fresh per request; keep state external.** From `Flux.using` in Lesson 01, to Redis and unshared `Builder`s in Lesson 02, to `SharedToolkit` relying on Harness's copy semantics in Lesson 03, to rejecting the official singleton agent in this lesson—it is the same design surfacing four times: an agent is a cheap disposable object; only immutable objects and external stores should be shared.
2. **Closed by default; anything exposed is constrained and pinned by tests.** The exact tool-set assertions in Lesson 03, off-by-default A2A and exact Actuator endpoint assertions in Lesson 04, and the endpoint inventory and classpath allowlists in this lesson all turn "what must never exist" into a failing assertion.
3. **Read the source, run the experiment, never trust assumptions.** Every single "I assumed it worked like X" moment was corrected by source code or live tests: `Builder` accumulates middleware across calls, sub-agents do not inherit the web-tools toggle, the framework turns failures into normal-looking replies, the official Nacos listener cache is slow, and the official starter's "stateless" endpoint actually shared sessions across callers.

## 13. Series Finale: What We Actually Walk Away With

With this, the five-lesson **AgentScope Java × Spring Boot in Practice** series is complete. Looking back, we did not stack flashy demos; instead, we centered on one plain engineering question—**how do you evolve a chatting agent demo, step by step, into a Spring Boot service with clear boundaries that you can confidently ship and evolve?**—and put five pillars in place:

1. **Core & Streaming Boundary (Lesson 01 & Bonus)**: Moving from making users stare at a blank page for ten seconds to streaming thoughts in real time over SSE using the standard AG-UI contract; never letting framework types leak into external HTTP contracts; pulling in only the protocol extension library rather than an unauthenticated starter, keeping session validation, request tightening, and agent lifecycle firmly in your own hands.
2. **Production Runtime Boundary (Lesson 02)**: Upgrading from `ReActAgent` to `HarnessAgent` and working through the non-reusable `Builder` trap; externalizing session state to Redis keyed by `(userId, sessionId)` with startup fail-fast; controlling context compaction cleanly by message count; shutting off filesystem, shell, web, and cross-user read tools at wiring time.
3. **Capability Extensions & Security Guardrails (Lesson 03)**: Giving the agent "hands" (custom tools, read-only HTTP MCP, controlled sub-agents) and a "bookshelf" (degradable hybrid retrieval + content-digest-stable citation IDs); establishing the iron rule that **every model-supplied argument is untrusted**—injecting business identity by type to prevent spoofing, never using `eval` in a calculator, and pinning both main and sub-agent tool visibility to exact sets.
4. **Multi-Agent Interoperability & Governance (Lesson 04)**: Breaking out of single-instance isolation with A2A (Agent Card + `message/send`) and wiring Nacos for service discovery and prompt hot-reload; holding the line against unauthenticated exposure—everything off by default, strong Bearer tokens, auth-before-bounded-body-read, same-origin enforcement with redirects disabled, fail-fast startup probes, and Actuator locked down to four controlled endpoints.
5. **Official Starters & Wiring Discipline (Lesson 05)**: Auditing all 12 official starters, keeping only "core + the single active model provider," and blocking every protocol starter that introduces unauthenticated entry points or singleton session leaks; seeing through the flip sides of conditional annotations and prototype scope, avoiding multi-provider artifact bloat and transitive major-version mixing (such as `okhttp-sse`), and welding boundaries shut at build time with endpoint inventory and production classpath allowlists.

Over five lessons, Yoke grew from a minimal chat kernel into a complete service skeleton with externalized state, strict permissions, tools and knowledge retrieval, cross-service interoperability, and architectural boundaries defended by automated tests. When you carry it into your own production environment, you only need to wrap the outer edge with your team's existing **unified authentication and authorization, rate limiting and quotas, and real-model evaluation and load testing** to handle production traffic steadily.

All source code, configuration, and tests across the entire series live in the Yoke repository (`https://github.com/sinabs/spring-agent-scope`), ready to cross-reference lesson by lesson. Hopefully this engineering practice—read the source, draw hard boundaries, and pin them with tests—helps you avoid production pitfalls and run your agents reliably.

---
[← Previous: Lesson 04 — Interoperability](04-interoperability-a2a-nacos.md) | [Back to README](../../README.md)
