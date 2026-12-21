# Yoke in Practice 04: Interoperability — A2A Collaboration and Nacos Wiring (Spring Boot 4.1 + AgentScope 2.0.5)

- Can your agent only be called by your own frontend right now? What do you do when another team's agent wants to call yours, yours needs to call theirs, or changing a single line of the system prompt still requires a full redeployment?
- How does an external agent discover where your agent lives, what it can do, and how to invoke it? One "business card" plus one RPC method is enough for two agents that know nothing about each other to collaborate — so what actually goes into that card?
- Once you open an external endpoint, how do you stop random callers from invoking it or knocking it over with a huge payload? Conversely, when your service calls someone else's agent, how do you stop a tampered card from redirecting your messages and bearer token somewhere else?
- Can you store the system prompt in a configuration center so edits take effect on the very next turn without restarting or redeploying? And if the configuration center goes down, does chat keep working? By the end of this lesson, you will know how to build all of this — and see how every step behaves against a real model.

> All code in this lesson comes from the Yoke repository: [https://github.com/sinabs/spring-agent-scope](https://github.com/sinabs/spring-agent-scope) (Spring Boot 4.1.2, AgentScope Java 2.0.5, JDK 25, Gradle, single module). Every command output below was captured from real runs: Redis and Nacos are real containers launched with `docker compose`, and the second half of Section 7 runs against a real model (`deepseek-v4-1-flash` on Volcengine Ark).
>
> Starting from this lesson, AgentScope has been upgraded from 2.0.4 (used in earlier lessons) to 2.0.5, with all tests passing on the new version.

At the end of the previous lesson, Yoke could hold conversations and invoke tools on its own, but it was an island: other agents could not find it, it could not call other agents, and tweaking the system prompt meant rebuilding and redeploying. In this lesson, we connect it to the network:

```mermaid
flowchart LR
    Frontend["Frontend Caller"]
    External["External Agent"]

    subgraph Yoke["Yoke Service (Spring Boot)"]
        direction TB
        A2aServer["A2A Server (Bearer Auth & Body Limit)"]
        Factory["HarnessAgentFactory (Per-request Agent)"]
        Actuator["Actuator (health / info / metrics / prometheus)"]
        A2aClient["A2A Client (Same-Origin & No-Redirect)"]
    end

    Remote["Remote A2A Agent"]

    subgraph Infra["Infrastructure"]
        direction LR
        Redis["Redis (Session State & Health Check)"]
        Nacos["Nacos 3.x (A2A Registry/Discovery & Prompt Hot Reload)"]
    end

    Frontend -->|"/api/chat"| Factory
    Frontend -->|"/api/chat/remote"| A2aClient
    External -->|"GET /.well-known/agent-card.json"| A2aServer
    External -->|"POST /a2a"| A2aServer
    A2aServer --> Factory
    A2aClient -->|"message/send"| Remote
    Factory <-->|"Session State"| Redis
    Actuator -.->|"PING"| Redis
    A2aServer -.->|"Register / Deregister"| Nacos
    A2aClient -.->|"Discover Agent Card"| Nacos
    Factory -.->|"Pull Prompt per Turn"| Nacos
```

What this lesson builds maps one-to-one to the sections below:

1. **What A2A is**: a protocol for two unfamiliar agent services to call each other, whose minimal working form is a public "business card" (Agent Card) plus a synchronous call method (`message/send`);
2. **A2A server**: exposing Yoke as an A2A service that others can call while keeping risk to a minimum in an unauthenticated app;
3. **A2A client**: wrapping an external A2A agent as a local call while preventing a tampered card from redirecting requests elsewhere;
4. **Nacos**: registering Yoke's card in Nacos so others can discover it, probing on startup, and keeping all switches off by default;
5. **Prompt hot reload**: storing the system prompt in Nacos so edits take effect on the next turn, and why we skip the official listener;
6. **Observability**: exposing health and metrics endpoints with Actuator — strictly four endpoints, pinned down by tests.

## 1. What A2A Is and How to Add the Dependencies

A2A (Agent2Agent) solves one problem: how two agent services that know nothing about each other invoke one another. Its minimal usable form consists of just two things:

- **Agent Card**: a JSON document served at the fixed path `/.well-known/agent-card.json` declaring the agent's name, description, version, service URL, supported capabilities (streaming? push notifications?), skill list, and **whether authentication is required and what scheme it uses**;
- **JSON-RPC endpoint**: callers `POST` a `message/send` request carrying a message and receive a reply synchronously.

Let's clear up the protocol version first — this was the first pitfall I hit: AgentScope currently implements **A2A 0.3**, not 1.0. There are two pieces of evidence: `AgentScopeAgentCardConverter` hard-codes `protocolVersion` to `"0.3.0"` (found by reading the source), and the A2A SDK version in `agentscope-dependencies-bom` (`a2a-client.version`) is `0.3.3.Final` (also from reading the source). The Agent Card fetched at runtime indeed contains `"protocolVersion": "0.3.0"` (see the measured output in Section 7). The AgentScope A2A manual page does not mention the protocol version, so do not expect to learn this from the docs. **Newer AgentScope releases have moved to A2A 1.0 and dropped 0.3; always check the manual for the version you are upgrading to.**

Here are the dependencies we add (`gradle/libs.versions.toml` declares only the coordinates; versions are managed by the AgentScope BOM):

```groovy
// build.gradle
implementation libs.agentscope.a2a.server   // agentscope-extensions-a2a-server
implementation libs.agentscope.a2a.client   // agentscope-extensions-a2a-client
implementation libs.agentscope.nacos.a2a    // agentscope-extensions-nacos-a2a, pulls in nacos-client
implementation libs.spring.boot.starter.actuator
implementation libs.micrometer.registry.prometheus
```

I checked the dependency side effects with `./gradlew dependencies --configuration runtimeClasspath`: Spring Boot's BOM upgrades a few transitive dependencies declared by `nacos-client` (`jackson-databind` 2.18.4 → 2.21.7, `micrometer-core` 1.12.8 → 1.17.2, `httpclient5` 5.4.4 → 5.6.5, `snakeyaml` 2.0 → 2.6). The full test suite passes under this combination. There is no logging framework conflict, though `nacos-client` ships its own Logback/Log4j2 adapters and prints a few `Nacos Logging Adapter` INFO lines at startup.

There is another side effect we must handle: **the Nacos client writes logs to `~/logs/nacos` and caches service snapshots in `~/nacos` by default**, which mixes files with any other Nacos-based application on the same machine. Reading `nacos-client`'s logging setup and `CacheDirUtil` shows that the JVM system properties `JM.LOG.PATH` and `JM.SNAPSHOT.PATH` control both locations. Yoke therefore points them under `yoke.workspace/nacos` **before creating the first client** (`NacosSupport.redirectClientFiles`, respecting any property that is already set). Verified in practice: after this change, running the full test suite leaves file modification times in `~/logs/nacos` untouched and writes logs under `<temp-workspace>/nacos/logs`; in reverse verification, removing the redirection causes the corresponding test to fail.

## 2. Exposing HarnessAgent as an A2A Server

### Wiring: Hand-Written Instead of the Official Starter

AgentScope ships `agentscope-a2a-spring-boot-starter`, which auto-exposes endpoints once you configure `agentscope.a2a.server.*`. Reading its auto-configuration source reveals three issues: it creates an `AgentRunner` only when a `ReActAgent` or `ReActAgent.Builder` bean is present in the container; its built-in `A2aJsonRpcController` has no authentication and performs no identifier validation; and `AgentScopeAgentCardConverter` hard-codes `capabilities.streaming` to `true` (not configurable). Yoke builds a **per-request `HarnessAgent`** through `HarnessAgentFactory` rather than using `ReActAgent`, so the starter cannot wire into it anyway.

We therefore wire the server by hand: we use only `AgentScopeA2aServer` and `AgentRunner` from the server module and expose the HTTP endpoints ourselves. The trade-off is clear: the starter saves boilerplate, but authentication, input validation, and an honest Agent Card all have to be added by us, which requires owning the endpoints. You cannot enable both approaches at once; Yoke does not include the starter, so there is no conflict. Lesson 05 walks through the full landscape of official starters.

### Plugging In HarnessAgent: Implementing AgentRunner

The `AgentRunner` interface has only four methods:

```java
String getAgentName();
String getAgentDescription();
Flux<AgentEvent> streamEvents(List<Msg> requestMessages, AgentRequestOptions options);
void stop(String taskId);
```

It takes framework `Msg` objects and returns a `Flux<AgentEvent>`, decoupled from any concrete agent type — so `HarnessAgent` fits cleanly. The core of Yoke's implementation (`src/main/java/com/yoke/a2a/runner/YokeAgentRunner.java`) looks like this:

```java
// src/main/java/com/yoke/a2a/runner/YokeAgentRunner.java
return Flux.using(
                agentFactory::create,
                agent -> agent.streamEvents(MessageCodec.toInput(text), contextOf(userId, sessionId))
                        .ofType(AgentResultEvent.class)
                        .map(YokeAgentRunner::textOnly),
                HarnessAgent::close, false)   // eager=false: deliver results to caller before closing the agent
        .timeout(timeout)
        .doOnError(error -> { /* log stack trace internally; record only a fixed external message */ });
```

Pay attention to the final `false` argument (`eager=false`) in `Flux.using`: by default, `Flux.using` runs cleanup *before* signaling completion downstream. Because `HarnessAgent.close()` does heavy work and has a non-trivial chance of throwing, the default mode turns an already-succeeded A2A call into a failure. Passing `false` delivers the result to the caller first and closes the agent afterwards, logging any close error instead. `YokeAgentRunnerTests.关闭Agent失败也不把已经成功的调用变成失败` pins down this behavior; in reverse verification, removing `false` makes it fail.

Every invocation creates a fresh agent from the same factory and closes it on completion, error, or cancellation. Its tool list, sub-agents, and permission restrictions are identical to `/api/chat` — **the A2A entry point never exposes extra tools**. A test (`A2A入口看到的工具清单与HTTP接口完全一致`) proves this by routing both an HTTP call and an A2A call to the same model, comparing the exact tool sets received by the model, and asserting that `read_file`, `execute`, `web_fetch`, and the like are absent.

Three deliberate tightenings address behaviors we found in the framework source that AgentScope does not enforce for us:

1. **Downgrade all inbound messages to a single user message**. When the framework converts A2A parts back into `Msg` objects, it reads self-reported roles from part metadata (such as `_agentscope_msg_role`, found by reading the source). Passing parts through verbatim would let a remote caller forge system messages or tool results. We extract only `getTextContent()` and assemble a single user message. Because the framework converts `data` parts into text, our test asserts that a forged `role=system` payload only ever reaches the model as a user message.
2. **Forward only the final result event, with text blocks only**, stripping reasoning/thinking blocks. Our test has the stub model return a thinking block plus a text block and asserts that only the text block is returned externally.
3. **Never swallow failures and never leak internals**, covered in the error-handling section below.

`stop(taskId)` is intentionally a no-op: we expose only synchronous `message/send`, so there are no in-flight background tasks to cancel separately and `tasks/cancel` is not exposed. Leaving it empty is honest, not an omission.

### Making the Agent Card Tell the Truth

The framework's card converter hard-codes `streaming` to `true`, even though we serve synchronous calls only. If a card advertises capabilities we do not support, remote clients will try streaming and fail. We therefore overwrite the published card during assembly (`A2aServerConfiguration.publishedCard`):

```java
// src/main/java/com/yoke/config/A2aServerConfiguration.java
AgentCapabilities honest = new AgentCapabilities(false, false, false, ...);
return new AgentCard.Builder(card).capabilities(honest).build();
```

The card registered in Nacos is this corrected version as well (verified by a test that reads it back from Nacos and asserts `streaming == false`). The gateway also rejects `message/stream` and `tasks/resubscribe` (returning `-32004` unsupported operation) and forces `blocking` to `true`; otherwise a caller passing `blocking: false` enters the framework's async task branch and gets back a `Task` that has to be polled.

### Mapping Sessions and Reusing @SafeId Validation

Reading the source shows that `AgentScopeAgentExecutor` reads `userId` and `sessionId` solely from `message.metadata` and **completely ignores `contextId`**, leaving missing values as empty strings. Because Yoke builds session slots from `(userId, sessionId)`, passing values through unchecked causes three problems:

- Missing `sessionId`: falls into a single shared session named after the agent, mixing context across callers;
- Containing `/`: `(a, "b/c")` and `("a/b", c)` collide on the same slot;
- Containing `..`: `userId` is used as a workspace directory name and could escape the workspace root.

Session mapping therefore cannot be left to the framework. We close all three gaps in three steps:

**Step 1: Extract the `@SafeId` rule into a reusable static method** (`src/main/java/com/yoke/model/SafeId.java`). HTTP endpoints keep validating via annotation, while the A2A gateway calls `SafeId.Validator.isSafe` directly so the rule lives in one place:

```java
// src/main/java/com/yoke/model/SafeId.java
final class Validator implements ConstraintValidator<SafeId, String> {

    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Pattern ALL_DOTS = Pattern.compile("\\.+");

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        return StrUtil.isBlank(value) || isSafe(value);
    }

    /** Non-null and valid (1-64 alphanumeric characters plus _ . -, not all dots). */
    public static boolean isSafe(String id) {
        return Objects.nonNull(id) && SAFE_ID.matcher(id).matches() && !ALL_DOTS.matcher(id).matches();
    }
}
```

**Step 2: Map and validate at the A2A gateway** (`normalize` in `src/main/java/com/yoke/a2a/A2aGateway.java`):

- Reject any request containing `taskId` up front (task resumption is unsupported; use `contextId` to continue a conversation);
- Resolve `sessionId` with the fallback chain `metadata.sessionId` → `message.contextId` → newly generated UUID;
- Validate both `userId` and `sessionId`; throw `IllegalArgumentException` on invalid input so the outer `handle` method maps it uniformly to JSON-RPC `-32602`;
- Write the resolved `sessionId` back into **both `metadata.sessionId` and `message.contextId`** — the former is read by the framework executor, and the latter is echoed in the response so the caller can send it back to continue the conversation:

```java
// src/main/java/com/yoke/a2a/A2aGateway.java
if (hasValue(message.get("taskId"))) {
    throw new IllegalArgumentException("不支持接续任务（taskId），延续对话请使用 contextId");
}
String userId = textOrNull(metadata, "userId");
String sessionId = textOrNull(metadata, "sessionId");
if (StrUtil.isBlank(sessionId)) {
    sessionId = textOrNull(message, "contextId");
}
if (StrUtil.isNotBlank(userId) && !SafeId.Validator.isSafe(userId)) {
    throw new IllegalArgumentException("userId 格式不合法：...");
}
if (StrUtil.isNotBlank(sessionId) && !SafeId.Validator.isSafe(sessionId)) {
    throw new IllegalArgumentException("sessionId（或 contextId）格式不合法：...");
}
if (StrUtil.isBlank(sessionId)) {
    sessionId = UUID.randomUUID().toString();
}
metadata.put("sessionId", sessionId);   // Read by AgentScopeAgentExecutor
message.put("contextId", sessionId);    // Echoed in the response for the caller to continue the session
```

**Step 3: Keep a second line of defense inside `YokeAgentRunner`** (`src/main/java/com/yoke/a2a/runner/YokeAgentRunner.java`). Even if something bypasses the gateway and invokes the runner directly, it still fills defaults (`default` for `userId`, a fresh UUID for `sessionId`) and validates again. Both layers have dedicated tests:

```java
// src/main/java/com/yoke/a2a/runner/YokeAgentRunner.java
userId = resolveId(options.getUserId(), DEFAULT_USER_ID, "userId");
sessionId = resolveId(options.getSessionId(), UUID.randomUUID().toString(), "sessionId");

private static String resolveId(String value, String fallback, String field) {
    if (StrUtil.isBlank(value)) {
        return fallback;
    }
    if (!SafeId.Validator.isSafe(value)) {
        throw new IllegalArgumentException(field + " 格式不合法：...");
    }
    return value;
}
```

### Handling Errors: Never Make a Failure Look Like a Success

Reading the blocking branch of `AgentScopeAgentExecutor` reveals a nasty surprise: when the stream errors out, the framework wraps `"Handle Agent execute error: " + t.getMessage()` into a normal **Agent text message** and enqueues it, and the outer catch block appends another `"Agent execution failed: " + e.getMessage()`. The caller receives what looks like a successful reply containing raw exception text — simultaneously swallowing the failure (making the caller think it succeeded) and leaking internal details.

We fix this in two steps so exceptions stay in server logs and callers always receive JSON-RPC `-32603`:

**Step 1: Record failures in a bounded ledger inside the runner.** In `doOnError`, log the stack trace and store only a fixed message keyed by `taskId` in a bounded `LinkedHashMap` (capped at 1,024 entries to prevent unbounded growth):

```java
// src/main/java/com/yoke/a2a/runner/YokeAgentRunner.java
private static final int MAX_FAILURES = 1024;

private final Map<String, String> failures = new LinkedHashMap<>() {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
        return size() > MAX_FAILURES;
    }
};

// Inside streamEvents(...):
.doOnError(error -> {
    log.warn("A2A 调用出错，taskId={} sessionId={}", taskId, sessionId, error);
    recordFailure(taskId, error instanceof TimeoutException ? "智能体执行超时" : "智能体执行失败");
});
```

**Step 2: Rewrite the response in the gateway by `taskId`.** Once the framework returns a `SendMessageResponse`, if its `taskId` appears in the ledger, replace the entire reply with a `-32603` error response and omit `result`:

```java
// src/main/java/com/yoke/a2a/A2aGateway.java
if (response instanceof SendMessageResponse sent && sent.getResult() instanceof Message message) {
    var failure = runner.takeFailure(message.getTaskId());
    if (failure.isPresent()) {
        return rpcError(id, new InternalError(failure.get()));
    }
}
return new Reply(200, toJson(response), null);
```

The test `执行失败映射成JSON_RPC错误且不泄露内部信息` makes the stub model throw `"模型服务不可用"` ("model service unavailable") and asserts that the response contains neither that text, nor `IllegalStateException`, nor a `result` field (a failure must never masquerade as a success).

### Without Authentication: Off by Default Plus Minimal Safeguards

Up to this point, Yoke has **no authentication system**. Turning on A2A immediately exposes an **unauthenticated entry point equivalent to `/api/chat`** — sharing the same tools and Redis history, while letting callers claim any `metadata.userId` and read someone else's sessions. The framework's own handler chain even contains `// TODO add user when support authenticate` (in `JsonRpcTransportWrapper.buildServerCallContext`, found by reading the source).

We therefore put "four layers of defense + three hardenings" in place:

1. **Off by default, explicit risk documentation, unchanged tool permissions**: `@ConditionalOnProperty` guards all A2A beans and endpoints (`A2aDisabledByDefaultTests` asserts all endpoints return 404 by default, backed by reverse verification); `A2aApi`, `ChatApi`, both READMEs, and `application.yml` explicitly document the risk; the endpoint reuses the exact same `HarnessAgentFactory`.
2. **Optional Bearer token (minimum 16 characters)**: when `yoke.a2a.server.token` (env var `YOKE_A2A_TOKEN`) is configured, anything shorter than 16 characters fails startup immediately (without printing the token itself); leaving it blank allows unauthenticated calls and logs a WARN. The Agent Card stays public (callers must read it first to learn how to authenticate) and declares matching `securitySchemes` / `security`; the token is never logged and never appears in `toString`.

```java
// src/main/java/com/yoke/config/A2aServerConfiguration.java
@ConditionalOnProperty(prefix = "yoke.a2a.server", name = "enabled", havingValue = "true")
public class A2aServerConfiguration {

    static void requireStrongToken(YokeProperties.A2a.Server server) {
        if (server.tokenConfigured() && server.token().length() < YokeProperties.A2a.Server.MIN_TOKEN_LENGTH) {
            throw new IllegalStateException("yoke.a2a.server.token 太短（至少 "
                    + YokeProperties.A2a.Server.MIN_TOKEN_LENGTH + " 个字符，当前 "
                    + server.token().length() + " 个）。...");
        }
    }
}
```

During verification, both sides are SHA-256 hashed and compared with `MessageDigest.isEqual` (constant time, without leaking token length). Missing or wrong tokens return HTTP 401 with `WWW-Authenticate: Bearer`. Before forwarding downstream, the `Authorization` header is stripped so the framework cannot carry it into the call context:

```java
// src/main/java/com/yoke/a2a/A2aGateway.java
private boolean tokenRejected(Map<String, String> headers) {
    if (Objects.isNull(tokenDigest)) {
        return false;
    }
    String header = headers.entrySet().stream()
            .filter(entry -> "authorization".equalsIgnoreCase(entry.getKey()))
            .map(Map.Entry::getValue).findFirst().orElse(null);
    if (Objects.isNull(header) || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
        return true;
    }
    // Hash both sides before comparing: fixed length, constant time, does not leak token length
    return !MessageDigest.isEqual(tokenDigest, sha256(header.substring(7).trim()));
}

// Before forwarding in dispatch(...):
forwardedHeaders.keySet().removeIf(name -> name.equalsIgnoreCase("authorization"));
```

3. **Authenticate before reading the body + request body size cap (default 256 KB)**: the controller does not let Spring pre-buffer the request body; it accepts `HttpServletRequest` directly and enforces three ordered steps — authenticate first → check declared `Content-Length` → read with a byte cap. Oversized bodies get HTTP 413 (JSON-RPC `-32600`), and the cap still applies when no token is configured (`/api/chat` has no such custom cap, as noted in `ChatApi`):

```java
// src/main/java/com/yoke/controller/A2aController.java
@Override
public ResponseEntity<String> message(HttpServletRequest request) {
    Map<String, String> headers = headersOf(request);
    A2aGateway.Reply reply = gateway.preflight(headers, request.getContentLengthLong());
    if (Objects.isNull(reply)) {
        String body;
        try {
            body = gateway.readBody(request.getInputStream());
        } catch (IOException e) {
            return respond(gateway.unreadable());
        }
        reply = Optional.ofNullable(body).map(text -> gateway.handle(text, headers)).orElseGet(gateway::tooLarge);
    }
    return respond(reply);
}
```

```java
// src/main/java/com/yoke/a2a/A2aGateway.java
public Reply preflight(Map<String, String> headers, long declaredLength) {
    if (tokenRejected(headers)) {
        return unauthorized();
    }
    if (declaredLength > maxBodyBytes) {
        return tooLarge();
    }
    return null;
}

public String readBody(InputStream in) throws IOException {
    byte[] data = in.readNBytes(maxBodyBytes + 1);
    if (data.length > maxBodyBytes) {
        return null;
    }
    return new String(data, StandardCharsets.UTF_8);
}
```

`A2aControllerBodyLimitTests` uses an infinite input stream that counts how many bytes are consumed: for missing token, invalid token, and oversized declared `Content-Length`, bytes read is strictly `0`; for oversized chunked streams, bytes read never exceeds the cap plus a single buffer chunk. Four reverse verifications (reading the body before auth, skipping auth in `preflight`, skipping declared-length checks in `preflight`, and removing the read cap) all turn the suite red.

4. **Remaining boundaries (stated plainly)**:
   - **Transport security and public root URL**: `public-url` defaults to plaintext `http://localhost:<port>`, so production must use HTTPS or terminate TLS at a gateway. Startup validates the `http(s)://` scheme and host (rejecting userinfo or query parameters, without echoing the raw value on error) and preserves any reverse-proxy sub-path prefix when appending `/a2a`.
   - **Limits of a static shared token**: a static Bearer token stops random port scanners from abusing the service, but it cannot stop a token holder from impersonating any `userId`. True identity isolation waits for a proper user/auth system.
   - **Long-term memory boundary (discovered against the real model)**: calls without `metadata.userId` all run under the `default` user. If a caller tells the agent "Remember my name is Xiaoming", the model invokes `memory_save` into `default`'s long-term memory, and **it still remembers under a completely different `sessionId`** (see the real-model run in Section 7). Because long-term memory is auto-injected per user, any caller holding the token can influence subsequent answers for `default`. This lesson keeps `memory_save` enabled, so this is a known boundary of the current design.

## 3. Wrapping a Remote A2A Agent as a Local Call

`A2aAgent` (from `agentscope-extensions-a2a-client`) wraps a remote A2A service into a local `Agent` you can `call` directly, but using it raw hits four pitfalls: in-memory history grows without bound, session identifiers are never sent, a tampered Agent Card can redirect requests (SSRF / token leakage), and the HTTP client follows redirects by default. `RemoteAgentClient` wraps it to address all four.

We expose this through an explicit endpoint `POST /api/chat/remote` (`RemoteChatApi`) rather than registering it as a model tool:

- **Prompt-injection defense**: exposing a remote agent as a tool feeds untrusted remote output straight into our model's context, where prompt injection could steer subsequent reasoning — and it would also change the exact tool set pinned by tests. An explicit endpoint returns the remote reply verbatim to the caller.
- **Target comes strictly from configuration**: the request body accepts only `sessionId` and `message` (any extra `url` or `agentName` fields are ignored). The endpoint is not registered at all unless `yoke.a2a.remote.url` or `agent-name` is configured. Note that it is still an unauthenticated forwarder that attaches your token on your behalf (a confused deputy), so production deployments must place it behind a gateway.

### 1. New A2aAgent per Request, with an Interceptor for Session and Token

Two critical details only show up when you read the source:

- **Never reuse `A2aAgent`, but do reuse the underlying `HttpClient`**: `A2aAgent` holds an internal `InMemoryMemory` and re-sends **every** message in that memory on each `call`, so reusing an instance makes requests grow monotonically and leaks history across sessions. Conversely, creating a fresh JDK `HttpClient` on every request spawns a new `SelectorManager` platform thread and connection pool each time. `RemoteAgentClient` therefore constructs one stateless `NoRedirectHttpClient` up front and shares it across requests (releasing both the messaging and card-fetching pools cleanly on shutdown via `@Bean(destroyMethod = "close")`), while instantiating a lightweight `A2aAgent` per request and leaving session continuity to the remote server keyed by `sessionId`.
- **The official `A2aAgent` does not send session IDs**: the A2A `Message` built by `MessageConvertUtil.convertFromMsg` has no top-level `contextId`, and its `metadata` is nested by message ID, so the server never sees `sessionId`. The workaround is a transport-layer `ClientCallInterceptor` that injects both `contextId` and `metadata.sessionId` before `message/send` goes out, and attaches `Authorization: Bearer` at the same time (checking the bytecode confirmed that declaring `securitySchemes` in the card does not make the SDK attach credentials automatically — the interceptor is the only exit point; the config object's `toString()` also keeps only `scheme://host[:port]`, stripping paths and queries; removing the session injection breaks the end-to-end session-continuity test):

```java
// src/main/java/com/yoke/a2a/RemoteAgentClient.java
private A2aAgent prepare(String sessionId) {
    AgentCard card = cardResolver.getAgentCard(agentName);
    if (Objects.isNull(card)) {
        throw new IllegalStateException("没有取到远端的 Agent Card");
    }
    if (Objects.nonNull(pinnedOrigin) && !cardStaysInOrigin(card)) {
        throw new RemoteAgentException("远端 Agent Card 声明的服务地址与配置的地址不一致，已拒绝调用", false, null);
    }
    JSONRPCTransportConfig transport = new JSONRPCTransportConfig(httpClient);
    transport.setInterceptors(List.of(new SessionAndAuth(sessionId, token)));
    return A2aAgent.builder()
            .name(agentName)
            .agentCard(card)
            .a2aAgentConfig(A2aAgentConfig.builder().withTransport(JSONRPCTransport.class, transport).build())
            .build();
}

private static final class SessionAndAuth extends ClientCallInterceptor {
    // ...
    @Override
    public @NonNull PayloadAndHeaders intercept(@NonNull String methodName, @Nullable Object payload,
            @Nullable Map<String, String> headers, @Nullable AgentCard agentCard, @Nullable ClientCallContext context) {
        Object forwarded = payload;
        if (payload instanceof SendMessageRequest request && StrUtil.isNotBlank(sessionId)) {
            Message original = request.getParams().message();
            Map<String, Object> metadata = new HashMap<>(
                    Optional.ofNullable(original.getMetadata()).orElse(Map.of()));
            metadata.put("sessionId", sessionId);
            Message message = new Message.Builder(original).contextId(sessionId).metadata(metadata).build();
            MessageSendParams params = request.getParams();
            forwarded = new SendMessageRequest(request.getId(),
                    new MessageSendParams(message, params.configuration(), params.metadata()));
        }
        Map<String, String> allHeaders = new HashMap<>(Optional.ofNullable(headers).orElse(Map.of()));
        if (StrUtil.isNotBlank(token)) {
            allHeaders.put("Authorization", "Bearer " + token);
        }
        return new PayloadAndHeaders(forwarded, allHeaders);
    }
}
```

### 2. Two Card Sources, One Selection Path

The remote Agent Card can come from either Nacos discovery or a direct well-known URL. Selection is centralized in `A2aClientConfiguration.cardSource`, failing fast on contradictory configuration instead of silently falling back:

```java
// src/main/java/com/yoke/config/A2aClientConfiguration.java
public static CardSource cardSource(YokeProperties yoke) {
    YokeProperties.A2a.Remote remote = yoke.a2a().remote();
    boolean byName = StrUtil.isNotBlank(remote.agentName());
    if (byName && yoke.nacos().a2a().enabled()) {
        return CardSource.NACOS;      // If url is also set, ignore url and log a WARN
    }
    if (byName) {
        throw new IllegalStateException("配置了 yoke.a2a.remote.agent-name（按名字从 Nacos 发现远端），"
                + "但 yoke.nacos.a2a.enabled 没有开启；要么开启 Nacos，要么改用 yoke.a2a.remote.url 直连");
    }
    return CardSource.WELL_KNOWN;     // Only url is set: use well-known direct fetch
}
```

### 3. Preventing SSRF and Token Leakage: Full Same-Origin Check + No Redirects

With well-known direct connections, the remote host authors its own Agent Card. A tampered card could redirect subsequent `message/send` requests — along with your Bearer token — to an internal network service or a third-party host. We block two bypass paths:

**Gate 1: Check every address in the card, not just `card.url`.** Inspecting the A2A SDK's `ClientBuilder` bytecode shows that it inserts `preferredTransport -> card.url` and every entry from `additionalInterfaces` (via `putIfAbsent`) into the same lookup map, then selects whichever transport the client supports (JSONRPC). A remote card could keep `url` same-origin, set `preferredTransport` to something else (such as `GRPC`), and slip an off-origin JSONRPC endpoint into `additionalInterfaces` — causing the client to call the attacker's URL instead.

`cardStaysInOrigin` therefore errs on the side of strictness: `preferredTransport` must be `JSONRPC` (or blank), and `card.url` plus **every** entry in `additionalInterfaces` must share the exact same origin as the configured URL. In `originOf`, a `null` host (for example, a hostname containing an underscore, where both sides would otherwise turn into `null:80` and falsely match) throws immediately:

```java
// src/main/java/com/yoke/a2a/RemoteAgentClient.java
private boolean cardStaysInOrigin(AgentCard card) {
    try {
        String preferred = card.preferredTransport();
        if (StrUtil.isNotBlank(preferred) && !"JSONRPC".equalsIgnoreCase(preferred)) {
            return false;
        }
        if (!pinnedOrigin.equals(originOf(card.url()))) {
            return false;
        }
        if (Objects.nonNull(card.additionalInterfaces())) {
            for (var each : card.additionalInterfaces()) {
                if (!pinnedOrigin.equals(originOf(each.url()))) {
                    return false;
                }
            }
        }
        return true;
    } catch (RuntimeException e) {
        return false;
    }
}

public static String originOf(String url) {
    if (StrUtil.isBlank(url)) {
        return "";
    }
    URI uri = URI.create(url);
    if (Objects.isNull(uri.getScheme()) || Objects.isNull(uri.getHost())) {
        throw new IllegalArgumentException("无法从地址中解析出协议和主机");
    }
    int port = uri.getPort() > 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    return (uri.getScheme() + "://" + uri.getHost() + ":" + port).toLowerCase();
}
```

The trade-off is that remote services using split internal/external hostnames — or configuring `localhost` while the card declares `127.0.0.1` — will be rejected (simply set `yoke.a2a.remote.url` to match the origin declared in the card). Nacos discovery mode does not enforce same-origin checks; its trust boundary is Nacos itself.

**Gate 2: Disable HTTP redirects for both card fetching and message sending.** The official `JdkA2AHttpClient` uses `Redirect.NORMAL` — in testing, when a remote server responded to `POST /a2a` with a `307`, the entire request body was replayed to a trap server. We therefore implemented `NoRedirectHttpClient` (`Redirect.NEVER`, treating 3xx as failure, and adding a per-request timeout), and shared it with `NoRedirectCardResolver` for fetching cards as well:

```java
// src/main/java/com/yoke/a2a/NoRedirectHttpClient.java
public class NoRedirectHttpClient implements A2AHttpClient {

    public NoRedirectHttpClient(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }
    // In send(...), only 2xx counts as success; 3xx redirects are treated as failures
}
```

```java
// src/main/java/com/yoke/a2a/NoRedirectCardResolver.java
public class NoRedirectCardResolver implements AgentCardResolver {

    private final NoRedirectHttpClient http;
    private final String baseUrl;

    public NoRedirectCardResolver(String baseUrl, Duration timeout) {
        this.baseUrl = baseUrl;
        this.http = new NoRedirectHttpClient(timeout);
    }

    @Override
    public AgentCard getAgentCard(String agentName) {
        return A2A.getAgentCard(http, baseUrl, "/.well-known/agent-card.json", Map.of());
    }
}
```

Our test suite spins up a "trap" server that counts incoming requests and captures `Authorization` headers: across `additionalInterfaces` bypass attempts, non-JSONRPC preferred transports, same-host different-port cards, and `307` redirects on either card fetch or message send, the trap server receives strictly `0` requests. `A2aClientWiringTests` also pins down that the production bean is wired with `NoRedirectCardResolver`, and every check has reverse verification.

### 4. Two-Layer Timeouts and Error Redaction

`Mono.timeout` only cancels the reactive subscriber, while the official HTTP client sets no request timeout at all; switching to `NoRedirectHttpClient` ensures the underlying HTTP request is aborted on time too. Because both layers share the same duration (30 seconds by default), they race each other — so `isTimeout` recognizes both timeout exception types and maps them to HTTP 504 (all other errors map to HTTP 502). External error messages never expose URLs, credentials, or raw remote stack traces:

```java
// src/main/java/com/yoke/a2a/RemoteAgentClient.java
public Mono<String> ask(String sessionId, String message) {
    return Mono.fromCallable(() -> prepare(sessionId))
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(agent -> agent.call(MessageCodec.toInput(message)))
            .map(MessageCodec::toText)
            .timeout(timeout)
            .onErrorMap(error -> !(error instanceof RemoteAgentException), this::wrap);
}

private RemoteAgentException wrap(Throwable error) {
    boolean timedOut = isTimeout(error); // Recognizes both TimeoutException and HttpTimeoutException
    log.warn("调用远端 A2A Agent 失败：{}", error.toString());
    return new RemoteAgentException(timedOut ? "调用远端 Agent 超时（" + timeout.toSeconds() + " 秒）"
            : "调用远端 Agent 失败（" + error.getClass().getSimpleName() + "）", timedOut, error);
}
```

## 4. Wiring Nacos: A2A Registration, Startup Probe, and Three Switches

Nacos 3.x carries three categories of AI data — Agent Cards, Prompts, and Skills — over a single gRPC channel via the unified `AiService` client. This lesson wires `nacos-a2a` and Prompts; Skills are not wired.

### 1. Container Setup and Three Environment Pitfalls

We pin the server image to `nacos/nacos-server:v3.2.1-2026.03.30`, matching the exact build number of the `nacos-client` pulled in by AgentScope to avoid AI gRPC protocol drift across 3.x minor builds (the image is ~1.26 GB; a fresh container is ready in ~6–9 seconds). Standing up Nacos 3 locally revealed three easy pitfalls, all captured directly in `docker-compose.yml`:

1. **Three non-empty auth environment variables are still required even with authentication disabled** (and `NACOS_AUTH_TOKEN` must decode from Base64 to at least 32 bytes), otherwise the startup script exits immediately with `exit 255`;
2. **Setting `NACOS_AUTH_ENABLE=false` alone is not enough**: the admin endpoint `/v3/admin/ai/prompt` still returns 401 unless you also disable `NACOS_AUTH_ADMIN_ENABLE` and `NACOS_AUTH_CONSOLE_ENABLE` (in production, enable all three and replace the placeholder keys with real secrets);
3. **Port collision and the gRPC offset rule**: the container's separate console port `8080` is mapped to host `18080` so it does not collide with Yoke on `8080`; the client always computes the gRPC port as `main port + 1000` (`8848 → 9848`), so our `NacosCompose` test helper explicitly allocates a pair of free ports separated by 1,000 before starting compose.

```yaml
# docker-compose.yml
  nacos:
    image: nacos/nacos-server:v3.2.1-2026.03.30
    environment:
      MODE: standalone
      NACOS_AUTH_ENABLE: "false"
      NACOS_AUTH_ADMIN_ENABLE: "false"
      NACOS_AUTH_CONSOLE_ENABLE: "false"
      NACOS_AUTH_TOKEN: eW9rZS1sb2NhbC1kZXYtb25seS1ub3QtYS1zZWNyZXQtMDEyMzQ1Njc4OQ==
      NACOS_AUTH_IDENTITY_KEY: yoke-dev
      NACOS_AUTH_IDENTITY_VALUE: yoke-dev
    ports:
      - "127.0.0.1:${NACOS_PORT:-8848}:8848"
      - "127.0.0.1:${NACOS_GRPC_PORT:-9848}:9848"
      - "127.0.0.1:${NACOS_CONSOLE_PORT:-18080}:8080"
```

### 2. Independent Switches, Directory Redirection, and Startup Probe

`yoke.nacos.a2a.enabled` and `yoke.nacos.prompt.enabled` are both off by default and independent of one another; enabling either one creates the shared `AiService`. Creation does two extra things: it redirects Nacos client log and snapshot directories into the workspace, and probes the server by calling `getAgentCard` with a random agent name. A `404` (`NacosException.NOT_FOUND`) confirms that both the gRPC channel and the 3.x AI module are alive; any other exception fails startup immediately with an error message that omits credentials and detaches the raw exception `cause`:

```java
// src/main/java/com/yoke/nacos/NacosSupport.java
public static AiService connect(YokeProperties.Nacos nacos, String workspace) {
    redirectClientFiles(workspace); // Point JM.LOG.PATH / JM.SNAPSHOT.PATH to workspace/nacos
    AiService service = null;
    try {
        service = AiFactory.createAiService(clientProperties(nacos));
        probe(service);
        return service;
    } catch (NacosException e) {
        shutdownQuietly(service);
        throw new IllegalStateException(failureMessage(nacos, e.getErrCode(), e.getClass().getSimpleName()));
    } catch (RuntimeException e) {
        shutdownQuietly(service);
        throw new IllegalStateException(failureMessage(nacos, -1, e.getClass().getSimpleName()));
    }
}

static void probe(AiService service) throws NacosException {
    try {
        service.getAgentCard("yoke-probe-" + UUID.randomUUID());
    } catch (NacosException e) {
        if (e.getErrCode() != NacosException.NOT_FOUND) {
            throw e;
        }
    }
}
```

> Note: When a port is unreachable and a password is configured, the third-party `nacos-client` logs its own ERROR line containing `password=S3***********yz` (exposing the first and last two characters). That happens inside the client library outside Yoke's control; do not use weak passwords in production, and raise the `com.alibaba.nacos` log level if needed.

### 3. A2A Registration and Shutdown Deregistration

We deliberately do **not** call `AgentScopeA2aServer.postEndpointReady()` as shown in the manual: reading the source reveals that `AgentRegistryService` swallows registration failures into an ERROR log, leaving the application looking healthy while completely undiscoverable. Instead, Yoke calls `NacosA2aRegistry` directly on `ApplicationReadyEvent` (once the HTTP port is listening) so any failure aborts startup, and deregisters the endpoint on shutdown via `@Bean(destroyMethod = "deregister")`:

```java
// src/main/java/com/yoke/config/NacosConfiguration.java
@Bean(destroyMethod = "deregister")
@ConditionalOnProperty(prefix = "yoke.nacos.a2a", name = "enabled", havingValue = "true")
public Registration nacosA2aRegistration(AiService nacosAiService, YokeProperties yoke,
        ObjectProvider<AgentScopeA2aServer> server) {
    return new Registration(new NacosA2aRegistrar(nacosAiService, yoke.nacos().a2a().registerAsLatest()), server);
}
```

```java
// src/main/java/com/yoke/nacos/NacosA2aRegistrar.java
public synchronized void register(AgentCard card) {
    // Parse host/port/path/tls from the corrected publishedCard so registration matches what we publish
    NacosA2aRegistryProperties props = NacosA2aRegistryProperties.builder().setAsLatest(registerAsLatest).build();
    props.addTransport(NacosA2aRegistryTransportProperties.builder()
            .transport(TransportProtocol.JSONRPC.asString()).host(uri.getHost()).port(endpointPort)
            .path(uri.getPath()).supportTls(tls).build());
    new NacosA2aRegistry(aiService).registerAgent(card, props);
    // Record the registered endpoint for deregistration on shutdown...
}

public synchronized void deregister() {
    if (Objects.isNull(registered)) {
        return;
    }
    aiService.deregisterAgentEndpoint(registered.name(), endpoint);
    registered = null;
}
```

Deregistration is verified at two layers: one test keeps the client connection open and calls only `deregister` (the server removes the endpoint asynchronously — one measurement took ~642 ms to reach zero — so the test polls); the other, `NacosRegistrationLifecycleTests`, specifically pins the `destroyMethod = "deregister"` wiring (removing it turns the test red). An end-to-end test inside the same JVM also registers the agent, discovers itself through Nacos via `agent-name`, and completes a round-trip chat.

## 5. Prompt Hot Reload — and Why We Skip the Official Listener

### Wiring: Appending the Latest Prompt from Nacos on Every Turn

AgentScope's `MiddlewareBase` exposes an `onSystemPrompt(Agent, RuntimeContext, String currentPrompt)` hook returning `Mono<String>`, chained sequentially across middleware beans. Because `AgentConfiguration` already collects every `MiddlewareBase` bean via `ObjectProvider<MiddlewareBase>`, registering `NacosPromptMiddleware` automatically applies it to every newly built `HarnessAgent` — and to any sub-agents it spawns (asserted by `PromptMiddlewareSubagentTests`) — with zero changes to the factory.

The implementation enforces four rules:

- **Append, never replace**: Harness itself injects workspace, tool, and skill instructions into the system prompt; replacing it would wipe all of that out;
- **No duplicate concatenation**: if the current prompt already contains the fetched section, return it unchanged;
- **Bounded elastic thread + timeout fallback**: run the blocking gRPC pull on `boundedElastic` with a `timeout` (default 2 seconds). If Nacos is unreachable, times out, lacks the prompt, or returns a null/blank `getTemplate()`, fall back to the current prompt so conversations never stall (note that `Mono.timeout` only cancels the reactive wait, so during a prolonged outage each turn still occupies one `boundedElastic` thread until the gRPC call itself times out);
- **Rate-limited warnings by category**: log at most one WARN per minute for "prompt missing" and separately one per minute for "Nacos error/timeout", demoting repeated events to debug to avoid log storms:

```java
// src/main/java/com/yoke/nacos/NacosPromptMiddleware.java
@Override
public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String currentPrompt) {
    return Mono.fromCallable(() -> aiService.getPrompt(key))
            .subscribeOn(Schedulers.boundedElastic())
            .timeout(timeout)
            .flatMap(prompt -> Mono.justOrEmpty(prompt.getTemplate()))
            .map(latest -> merge(currentPrompt, latest))
            .switchIfEmpty(Mono.fromSupplier(() -> {
                warnLimited(lastMissingWarn, "Nacos 里的 Prompt 没有内容，沿用内置提示词（key={}）", key);
                return currentPrompt;
            }))
            .onErrorResume(error -> {
                if (error instanceof NacosException nacos && nacos.getErrCode() == NacosException.NOT_FOUND) {
                    warnLimited(lastMissingWarn, "Nacos 里没有这个 Prompt，沿用内置提示词（key={}）", key);
                } else {
                    warnLimited(lastUnavailableWarn, "从 Nacos 拉取 Prompt 失败或超时，沿用内置提示词（key={}，原因：{}）",
                            key, error.getClass().getSimpleName());
                }
                return Mono.just(currentPrompt);
            });
}

static String merge(String current, String latest) {
    if (StrUtil.isBlank(latest)) {
        return current;
    }
    String addition = latest.strip();
    if (Objects.nonNull(current) && current.contains(addition)) {
        return current;
    }
    String base = Optional.ofNullable(current).filter(StrUtil::isNotBlank)
            .map(text -> text.stripTrailing() + "\n\n").orElse("");
    return base + addition;
}
```

**Trust boundary**: instructions appended at the end carry strong weight with the model. **Whoever can write this prompt key in Nacos can alter the behavior of both the main agent and its sub-agents.** Enable Nacos authentication and restrict write permissions in production.

### Why We Do Not Use the Official NacosPromptListener

AgentScope provides `NacosPromptListener` (in the `nacos-prompt` module), which the manual describes as "local cache + automatic push, so the next `getPrompt(...)` immediately returns the new version." I ran a one-off manual benchmark against the real container (`v3.2.1-2026.03.30` server + matching client):

```
After publishing 1.0.2:
LISTENER after 1s  [第二版提示词]  direct=[第三版提示词]
LISTENER after 8s  [第二版提示词]  direct=[第三版提示词]
LISTENER after 18s [第三版提示词]  direct=[第三版提示词]
```

*(Here `第二版提示词` is the v2 prompt and `第三版提示词` is the newly published v3 prompt.)*

Calling `AiService.getPrompt(key)` directly returned v3 immediately after publish, whereas the listener's cache took **8 to 18 seconds** to catch up (one-off manual measurement, not turned into an automated test). Yoke therefore drops the `nacos-prompt` module and pulls directly via `AiService.getPrompt(key)` on each turn, trading one gRPC round-trip for predictability.

### Verified Behavior: Next Turn Picks Up the Update

The end-to-end test `Prompt热更新_改完下一轮对话就用新版本且不重复拼接` runs four steps against a real Nacos container:

1. Publish version `1.0.0` (`"【热更新版本一】…"`, "hot-reload v1") via the admin API `POST /nacos/v3/admin/ai/prompt`;
2. First turn: verify the system prompt received by the stub model contains the built-in prompt plus "version one", appearing exactly once;
3. Publish version `1.0.1` ("version two");
4. Subsequent turns (polling every 200 ms, up to 10 s; two runs measured propagation delays of 270 ms and 25 ms): verify the system prompt now contains "version two" and no longer contains "version one", again appearing exactly once.

Another test verifies that a missing prompt falls back cleanly to the built-in system prompt (`{{x}}` template variable rendering is not used; we read the raw `getTemplate()`).

## 6. Exposing Observability Endpoints Without Exposing Too Much

We add `spring-boot-starter-actuator` and `micrometer-registry-prometheus`, expose strictly four endpoints, and disable health details:

```yaml
# src/main/resources/application.yml
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
  endpoint:
    health:
      show-details: never
  info:
    env:
      enabled: true     # Echo only static properties prefixed with info.*
```

- **Pin the exposed surface with an exact set** (`ActuatorExposureTests`): assert that the links returned by `/actuator` (minus `self`) match exactly these four endpoints (including path variants), and send requests to 13 sensitive endpoints (`env`, `heapdump`, `threaddump`, `beans`, `configprops`, `mappings`, `loggers`, `shutdown`, etc.) asserting every single one returns 404. Changing `include: "*"` or `show-details: always` immediately breaks the test.
- **Hand-written Jedis health indicator**: because Yoke uses Jedis directly rather than Spring Data Redis, Spring Boot does not auto-configure a Redis health indicator. We add one ourselves (note that in Boot 4 the package moved to `org.springframework.boot.health.contributor.HealthIndicator`), reporting only `UP` / `DOWN` with no connection string or exception details:

```java
// src/main/java/com/yoke/config/RedisHealthConfiguration.java
@Configuration(proxyBeanMethods = false)
public class RedisHealthConfiguration {

    @Bean
    public HealthIndicator redisHealthIndicator(RedisClient jedis) {
        return () -> {
            try {
                jedis.ping();
                return Health.up().build();
            } catch (RuntimeException e) {
                return Health.down().build();
            }
        };
    }
}
```

- **Interaction with unauthenticated deployments**: Actuator shares the main HTTP port and has no authentication either. `health` and `info` are harmless, but `metrics` and `prometheus` expose JVM and request-path telemetry; in production put them behind a gateway (or move them to an internal port via `MANAGEMENT_SERVER_PORT` — not verified here).

## 7. Local Walkthrough: Exercising the Wiring with Real Redis and Nacos

The outputs below come from running `docker compose up -d redis nacos` (Redis 7.4, Nacos `v3.2.1-2026.03.30`) with the app started against a stub model, the A2A server enabled with a token (`demo-token-123`), both Nacos A2A registration and Prompt switches enabled, and `yoke.a2a.remote.url` pointed at itself.

Agent Card (excerpt, public):

```
$ curl -s localhost:8080/.well-known/agent-card.json
"name": "yoke", "url": "http://127.0.0.1:8080/a2a", "version": "1.0.0",
"capabilities": {"streaming": false, "pushNotifications": false, "stateTransitionHistory": false},
"skills": [{"id": "chat", "name": "通用问答", ...}],
"securitySchemes": {"bearer": {"scheme": "bearer", "type": "http", ...}}, "security": [{"bearer": []}],
"preferredTransport": "JSONRPC", "protocolVersion": "0.3.0"
```

Missing token — rejected:

```
$ curl -i -X POST localhost:8080/a2a -H 'Content-Type: application/json' -d '{...message/send...}'
HTTP/1.1 401
WWW-Authenticate: Bearer
{"error":"unauthorized"}
```

With token, sending two turns under the same `contextId` — the response echoes `contextId` back (excerpt; the stub model replies `ok`):

```
{"jsonrpc":"2.0","id":"1","result":{"role":"agent","parts":[{"text":"ok",...,"kind":"text"}],
 "contextId":"demo-1","taskId":"0f93dbae-...","kind":"message"}}
```

Invalid identifier and streaming request:

```
contextId = ../etc       → {"error":{"code":-32602,"message":"sessionId（或 contextId）格式不合法：只能包含字母、数字、下划线、点和短横线，长度 1 到 64，且不能全是点"}}
method = message/stream  → {"error":{"code":-32004,"message":"This operation is not supported"}}
```

Calling itself via `/api/chat/remote` (client fetches Card → `message/send` → reply):

```
$ curl -X POST localhost:8080/api/chat/remote -H 'Content-Type: application/json' \
    -d '{"sessionId":"demo-2","message":"经 A2A 转发的一句话"}'
{"sessionId":"demo-2","reply":"ok"}
```

In Nacos, the registered endpoint appears under the `agent-endpoints` group (`ipCount: 1`). Sending `SIGTERM` to the app logs `已从 Nacos 注销 Agent yoke 的端点` ("deregistered endpoint for Agent yoke from Nacos"), and querying Nacos again shows `ipCount` back at `0`. Actuator checks:

```
$ curl -s localhost:8080/actuator | ...   ['health','health-path','info','metrics','metrics-requiredMetricName','prometheus','self']
$ curl -s localhost:8080/actuator/health   {"groups":["liveness","readiness"],"status":"UP"}
$ curl -s localhost:8080/actuator/info     {"app":{"name":"Yoke"}}
$ curl -s localhost:8080/actuator/prometheus | grep -m1 jvm_memory_used_bytes
jvm_memory_used_bytes{application="yoke",area="heap",id="G1 Eden Space"} 9437184.0
$ curl -o /dev/null -w '%{http_code}' localhost:8080/actuator/env      404
```

To be completely clear: everything above proves the wiring; the stub model always replies `ok`.

### Running It Again Against a Real Model

Next, we switch to a real model (`deepseek-v4-1-flash` on Volcengine Ark), start the app with the `local` profile alongside real Redis and Nacos containers via `docker compose up -d`, enable the A2A server with a Bearer token, and turn on both Nacos registration and Prompt hot reload. Only representative parts of the model replies are summarized below.

**A2A server entry point** (`message/send`, where the same `contextId` maps to the same session):

| Scenario | Result |
| --- | --- |
| Missing token / wrong token | HTTP 401 in both cases; request never reaches the model |
| `contextId` = `../etc` | `-32602`, reporting that IDs may contain only letters, digits, underscores, dots, and hyphens |
| `message/stream` | `-32004`, unsupported operation |
| Math: "Calculate `(1.5 + 2) * 4 / 7` using a tool" | Calls `calculate`, replies `2`; asking "What was the result of my previous calculation?" under the same `contextId` continues the conversation accurately |
| Knowledge base: "Why is stdio transport disallowed? Check the knowledge base first" | Calls `retrieve`, cites `[tools-and-permissions.md#354b5072]` using the stable passage ID instead of transient counters like `[1]` |
| Clock: "What time is it in New York right now?" | Calls `get_current_time`, returns current New York time |
| No `userId`, asking "List my notes" | Returns the 3 notes belonging to the `default` user |
| `metadata.userId=alice` | Returns Alice's 2 notes |
| `metadata.userId=../etc` | `-32602`; request never reaches the model |

**A2A client** (`POST /api/chat/remote`, targeting itself via Nacos discovery with `agent-name` and no `url`): startup logs show `Remote A2A agent source: Nacos (agent-name=Yoke)`. Asking "Calculate `12 * 34` using a tool" returns `408`. Under one `sessionId`, saying "Remember my name is Xiaoming and my lucky number is 7" and then asking "What is my name?" returns the right answer — confirming that the client's session ID reached the server. Asking "What is my name?" under a **different** `sessionId` still gets the right answer, which is the long-term memory boundary noted earlier: `memory_save` wrote to the `default` user rather than scoping to a single session.

**Prompt hot reload** (publishing `yoke-system-prompt` directly via the Nacos admin API, using a fresh session for every query):

| Published version | Observed behavior |
| --- | --- |
| `1.0.0`: "The last line of every reply must be a standalone line: Passphrase: Blue Whale." (`口令：蓝鲸。`) | First query after publish (1.2 s) did not have it yet; second query (~3 s) ended with `口令：蓝鲸。` |
| `1.0.1`: Changed passphrase to "Dolphin" (`海豚`) | First query (1.4 s) still returned "Blue Whale"; ~4 s later it switched to `口令：海豚。` with no trace of "Blue Whale" |
| `1.0.2`: "Always answer in English, never in Chinese." | Model switched to answering in English. The built-in prompt instructs "answer concisely in Chinese", and the appended rule overrode it |

Two takeaways here. First, the first one or two queries right after publishing still saw the old prompt due to server-side propagation delay (1 to 4 seconds); once propagated, the model followed the new rule. Second, **appended rules can override the built-in system prompt**, confirming the trust-boundary point above: whoever can write this key can rewrite the agent's behavior, not just tack on a harmless note.

**Fallback during a Nacos outage**: after publishing a 4th version `1.0.3` (switching back from English-only to the "Dolphin" passphrase) and confirming it took effect, I stopped the Nacos container with `docker stop`. Conversations kept working smoothly: three queries completed in 1.4 to 1.9 seconds with no passphrase (falling back to the built-in prompt) and no errors. After running `docker start`, the passphrase reappeared about 14 seconds later (on the 3rd query), with no application restart required.

**Failure behavior**: during real-model runs, the upstream model connection occasionally dropped mid-stream (`SSLException: bad_record_mac`). The A2A server mapped it cleanly to the fixed `-32603` error (`智能体执行失败`), writing the stack trace to server logs without leaking raw exception details to the caller — matching the design in Section 2. On another occasion when the weather tool could not reach Open-Meteo, the tool returned a plain-language message and the model honestly replied that the weather service was currently unavailable.

## 8. Pitfalls and Lessons Learned

1. **Multiple mismatches between the manual and the source code.** The A2A manual shows `.transportProperties(new JsonRpcTransportProperties())` and `.agentRegistry(myRegistry)`, but `JsonRpcTransportProperties` does not exist in the source — the real APIs are `withTransport(TransportProperties)` and `withAgentRegistry(AgentRegistry)`. The manual also names `agentscope-spring-boot-starter-a2a-server`, whereas the actual artifact ID is `agentscope-a2a-spring-boot-starter`. On the Nacos page, `new NacosAgentCardResolver(props, "translator-agent")` is actually `new NacosAgentCardResolver(props)` / `(AiService)` in source, with the agent name passed later to `getAgentCard(name)`.
2. **`TransportProperties` is a record built via `TransportProperties.builder("JSONRPC").host(..).port(..).path(..).supportTls(..).build()`.** Its `host` and `port` directly determine the URL inside the Agent Card, which is why we need a `public-url` property; otherwise the card advertises `localhost`.
3. **The A2A protocol version is 0.3**, see Section 1.
4. **The official `A2aAgent` does not send session IDs**, so we have to inject them via an interceptor; see Section 3.
5. **`SpringApplicationBuilder.properties(...)` sets lowest-priority default properties.** My Nacos integration tests initially passed `yoke.a2a.remote.agent-name` through it, only to have it shadowed by the blank default in `application.yml` — causing `/api/chat/remote` to return 404 and fail-fast startup tests to pass unexpectedly. Switching to command-line arguments fixed it. Related tip: passing the same `--k=v` twice concatenates the values with a comma, so my `start()` helper merges arguments first.
6. **Inspecting the "last model call" in tests picks up background calls.** After a turn finishes, `HarnessAgent` runs memory-extraction calls against the same model (with a system prompt starting with `"You are a memory extraction assistant…"`). In the prompt hot-reload test, `model.received.getLast()` grabbed those background calls, which naturally lacked our prompt. I changed the assertion to locate the call matching the user's message whose system prompt contains the built-in prompt.
7. **Spring Boot 4 package moves**: `HealthIndicator` moved to `org.springframework.boot.health.contributor`, and MockMvc test auto-configuration lives in `org.springframework.boot.webmvc.test.autoconfigure`.
8. **JSON-RPC serialization.** Our controller returns `ResponseEntity<String>`, serialized by the A2A SDK's own Jackson 2 `ObjectMapper`. Boot 4's web layer defaults to Jackson 3; I did not test letting Spring's message converters serialize the SDK objects directly (unverified) — I simply avoided betting on it.
9. **`Flux.using` cleans up before delivering results by default.** Initially the A2A runner called `Flux.using(agentFactory::create, ..., HarnessAgent::close)`. Whenever `HarnessAgent.close()` threw an exception, an already-succeeded call was rewritten into a `-32603` failure. Passing `eager=false` delivers the reply first and closes afterwards.
10. **Checking same-origin on `card.url` alone can be bypassed.** When selecting a transport, the A2A SDK inserts `preferredTransport -> url` and every `additionalInterfaces` entry into the same map, so a remote card can leave `url` same-origin and point an `additionalInterfaces` JSONRPC entry elsewhere. Every address in the card is now checked (Section 3).
11. **The card-fetching side followed redirects too — and initially had no test.** I replaced the messaging HTTP client first while leaving card fetching on the official resolver; every test used it, so reverting the wiring left all tests green. Adding `A2aClientWiringTests` pinned down that production wires `NoRedirectCardResolver`.
12. **Enforcing body size limits only inside the gateway does nothing.** When a controller uses `@RequestBody String`, Spring reads the entire body into memory *before* authentication runs, allowing unauthenticated callers to buffer arbitrarily large payloads. The controller must skip pre-reading and enforce authenticate → declared length → capped read in strict order (Section 2).
13. **The prompt middleware initially waited synchronously on Nacos with no timeout.** If Nacos hung, every single turn hung with it. Now it runs on `boundedElastic` with a timeout, and both timeouts and fetch errors share the same fallback path (Section 5).
14. **The Nacos console port collided with Yoke on `8080`.** At first the console was also mapped to host `8080`; `curl` was actually hitting the Nacos console and returning baffling 500s. Mapping it to `18080` solved it.
15. **Asserting "non-text parts are ignored" was wrong.** The framework converts `data` parts to text, which immediately failed the test; the assertion was corrected to verify that forged `role=system` payloads only ever appear as user messages.
16. **Setting reactive timeout and HTTP timeout to the same duration causes a race.** During reverse verification, the "504 on timeout" test flaked to 502, exposing the race; the error wrapper now recognizes both timeout exceptions as timeouts.
17. **The Nacos client writes to the user's home directory by default.** `~/logs/nacos` and `~/nacos` mix with other Nacos projects on the same host. Yoke redirects both into the workspace. One early reverse-verification run before that check was wired appended a few lines to `~/logs/nacos` — the last pollution before the fix; files from other projects were untouched.
18. **"Endpoint disappears after app shutdown" does not prove deregistration.** Because Nacos also evicts ephemeral instances when a client disconnects, checking zero endpoints after shutdown is not enough. We added a test that keeps the client connected and calls only `deregister`, plus a wiring test for `destroyMethod`.
19. **Prompt hot-reload tests cannot assert immediately.** There is a brief server-side propagation delay between publishing and the next turn seeing the new version; without polling, running the whole test class occasionally observed the old version. Polling every 200 ms up to 10 seconds eliminated the flake.
20. **Reverse verification itself can mislead you.** My first mutation-check script matched failing test names with a regex that missed methods taking `@TempDir` parameters, making several checks look like "no test failed" when the script had simply missed them. The process also uncovered three genuine test gaps that are now fixed: the runner's ID validation was shadowed by the gateway and uncovered, text-only tightening lacked a test, and deregistration was confounded by connection teardown. In addition, the `getTemplate() == null` guard cannot be distinguished by mutation because the resulting `NullPointerException` hits the same fallback branch and only changes the log category, so `NacosPromptMiddlewareTests.Prompt没有内容_getTemplate为null_也走兜底而不是抛异常` verifies only "does not throw".

## 9. Testing and Verification

We added 101 new tests; a full `./gradlew build` runs **433 tests, 0 failures, 0 skipped** (all 332 tests from the first three lessons continue to pass; Docker-backed tests exercise both real Redis and real Nacos). Highlights:

- `A2aServerEndToEndTests` (16 tests, including body limits and 401/413 ordering over real HTTP): real HTTP, real framework pipeline, real Redis — covering Agent Card, auth, session continuity, `metadata` precedence, `@SafeId` rejection, protocol tightening, error mapping, identical tool inventory, and token redaction from logs;
- `RemoteAgentEndToEndTests`, `RemoteAgentClientTests`: end-to-end card discovery, session continuity, same-origin checks (including `additionalInterfaces`, preferred transport, and trap server), no-redirect enforcement, timeouts, and error wrapping;
- `NacosIntegrationTests`: startup probe, fail-fast on failure, prompt hot reload, registration/deregistration, and Nacos discovery; `NacosRegistrationLifecycleTests` and `PromptMiddlewareSubagentTests`: shutdown deregistration wiring and sub-agent inheritance of the prompt middleware;
- `ActuatorExposureTests`, `A2aDisabledByDefaultTests`, `A2aNacosPropertiesTests`, `YokeAgentRunnerTests`, plus 4 new ArchUnit rules in `ArchitectureTests` (`a2a` may use only A2A protocol types and official A2A extensions; `a2a.runner` and `nacos` each have exact type allowlists rather than blanket exemptions).

Automated tests never call a real model or the public internet; the real-model verification in Section 7 was run manually and is not checked in as an automated test.

**Reverse verification** (actually mutating the critical line, running the target test, confirming it turns red, then reverting) covered **63 checks** (plus 1 indistinguishable check noted in Pitfalls and excluded from the count), every single one failing its corresponding test:

- **Auth and entry point**: auth always allowing, skipping token length check, reading body before auth in the controller, skipping auth or declared-length check in `preflight`, uncapped body read, disabling body limit, enabling A2A by default, omitting `securitySchemes` when token is set, leaking password or token in `toString`;
- **Sessions and identifiers**: skipping `sessionId` / `userId` validation in gateway or runner, not echoing `contextId`, not binding `UserContext`, not rejecting streaming, not forcing `blocking`;
- **Results and errors**: not rewriting failures, skipping text-only tightening in runner, not fixing `streaming` on the Card, removing timeout, not closing the agent, dropping `eager=false` on agent close;
- **Client**: skipping same-origin check, skipping `additionalInterfaces` check, skipping preferred-transport check, following redirects, swapping back to the official transport client or card resolver, following redirects during card fetch, letting `originOf` accept a null host, omitting session ID, omitting Bearer token, skipping error wrapping, silently falling back between card sources;
- **Nacos**: removing startup probe, leaking password in error messages, skipping deregistration, removing `destroyMethod`, removing Nacos client directory redirection;
- **Prompt and middleware**: removing deduplication, dropping fallback on fetch failure, replacing instead of appending, removing the prompt timeout;
- **Observability and architecture**: setting `include: "*"`, hard-coding Redis health to `UP`, and intentionally violating each of the 4 new ArchUnit rules once.

## 10. What Was Not Verified

- **Real-model behavior at scale**: automated tests all use stub models; the real-model run in Section 7 was manual, with only one or two tries per scenario and no checked-in test (it requires an API key and external network access). Appended prompt rules were followed every time once propagated, but the sample size is tiny — whether they hold across varied phrasing and long conversations is **unverified**.
- **Model-service connection stability**: real calls occasionally dropped with `SSLException: bad_record_mac`. Two checks were run: sending calls 2.5 and 5 minutes apart dropped 3 out of 6 times with no clear link to idle duration — drops clustered, often failing 0.1 s after an immediately preceding call — whereas 15 consecutive streaming `curl` calls (each opening a fresh connection) against the same endpoint all succeeded. That points away from general network flakiness and toward the Java streaming connection side, but the root cause remains **unidentified**.
- **Other A2A implementations**: we only tested Yoke's client against Yoke's server (0.3 SDK to 0.3 SDK). Interoperability with other languages or vendor A2A implementations is **unverified**. A2A 1.0 is **not supported**.
- **Other Nacos versions and authenticated Nacos**: only `v3.2.1-2026.03.30` server + `3.2.1-2026.03.30` client was tested. Older 3.x servers or Nacos 2.x (which should fail the startup probe) are **unverified**. The username/password login flow with Nacos authentication enabled is **unverified** (we only verified credentials do not leak in our error messages).
- **Skill hosting (`nacos-skill`)**: not wired in.
- **Concurrency and load testing**: the A2A entry point is blocking (the framework's handler chain is synchronous) and relies on virtual threads for concurrency, with no load test; concurrent requests for the same session are still not serialized.
- **Long-term memory ownership**: A2A callers that omit `userId` all share the `default` user's long-term memory and can instruct the model to write to it (observed in Section 7). This lesson does not restrict that.
- **Moving Actuator to a separate port via `MANAGEMENT_SERVER_PORT`, and stopping Redis to verify `/actuator/health` returns 503**: unverified.
- **Nacos client directory redirection**: log directory redirection was directly observed in practice, whereas `JM.SNAPSHOT.PATH` came from reading bytecode. No new files appeared in `~/nacos` during the full test suite, but we did not construct a scenario that explicitly forces snapshot writes, so this item is **partially verified**.
- **Scope of same-origin enforcement**: applies only to well-known direct URLs; Nacos discovery mode has no equivalent check.
- **The 8–18 s lag of `NacosPromptListener`**: a one-off manual measurement on a single version pair, not an automated test.

## 11. Takeaways and What Is Next

- A2A comes down to an Agent Card plus `message/send`. AgentScope implements 0.3, and `AgentRunner` is not tied to `ReActAgent`, so `HarnessAgent` plugs in cleanly — the keys are **creating and closing an agent per request** and passing `eager=false` to `Flux.using` so close failures never turn a succeeded call into an error.
- The official starter is convenient, but it skips authentication, validation, and an honest Agent Card. Because Yoke has no authentication layer yet, hand-wiring lets us keep full control over the endpoints.
- **Enabling A2A exposes an unauthenticated entry point**: off by default, documented risks, optional Bearer token, and unchanged tool permissions are all non-negotiable — and each one is pinned by tests.
- The framework turns errors into "successful replies", ignores `contextId`, and its official client omits session IDs — every one of these came from reading the source and running real tests, not from the docs.
- Nacos runs over a single gRPC channel, stays off by default, probes fail-fast at startup, and keeps credentials out of error messages.
- Prompt hot reload **works on Nacos `v3.2.1-2026.03.30` with the matching client**, but the official listener's cache lags by ~8–18 seconds while direct pulls see updates immediately.
- Verified against a real model: appended prompts are followed once propagated and can override built-in instructions (making write access to the prompt key equivalent to controlling agent behavior); chat continues unaffected when Nacos stops and recovers automatically ~14 seconds after restart; A2A callers can also trigger long-term memory writes, which remains open in this lesson.
- Pinning the exposed surface with exact-set tests extends the same philosophy: turn "things that must not exist" into assertions that fail the build.

Next up is **Official Starters & Wiring**: up to now we have deliberately bypassed AgentScope's Spring Boot starters and wired almost everything except the model ourselves. In the next lesson, we go back and audit every official starter one by one — what each one gives you, when it is safe to adopt directly, and how to decide in an architecture like Yoke that builds a fresh agent per request.

## References

- Project repository (Yoke — every code path in this lesson maps to this repo): [https://github.com/sinabs/spring-agent-scope](https://github.com/sinabs/spring-agent-scope)
- AgentScope Java documentation: [https://java.agentscope.io](https://java.agentscope.io)
- Nacos official documentation: [https://nacos.io](https://nacos.io)

---
[← Previous: Lesson 03 — Tools & Knowledge](03-tools-and-knowledge.md) | [Back to README](../../README.md) | [Next: Lesson 05 — Official Starters & Wiring →](05-official-starters-and-wiring.md)
