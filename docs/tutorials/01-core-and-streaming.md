# Yoke in Practice 01: Streaming Agent Reasoning with SSE (Spring Boot 4.1 + AgentScope 2.0)

- Does your AI endpoint leave users staring at a blank screen for ten seconds?
- The model is busy the whole time—thinking a step, calling a tool, reading the result, thinking the next step—yet the frontend sees nothing.
- The hard part of an endpoint that "thinks out loud" is not returning a stream. It is that the framework emits fine-grained fragments, tool arguments arrive sliced into half-baked JSON, and errors cannot simply drop the connection.
- This lesson builds it end to end while holding one hard line: not a single framework type leaks into your public HTTP contract.

By the end of this lesson, Yoke exposes two endpoints: `POST /api/chat` (synchronous, returning the whole reply at once, already in place) and `POST /api/chat/stream` (SSE streaming, added here).

You will walk away with four things: how the synchronous and streaming endpoints share the exact same reasoning pipeline; why you have to reassemble fragmented events yourself; why failures should emit an `error` event instead of closing the connection; and how a single-module project uses ArchUnit to turn "no framework types leak out" into a failing test.

> All code in this lesson comes from the Yoke repository: <https://github.com/sinabs/spring-agent-scope> (Spring Boot 4.1.2, AgentScope Java 2.0.4, JDK 25, Gradle, single-module). The run outputs in Section 8 come from a real LLM (`deepseek-v4-1-flash-260910` on Volcengine Ark over the OpenAI-compatible protocol; prompts and replies are translated to English here, while timestamps, call IDs, token counts, and measurements come straight from the real run). The raw framework event sequence in Section 3 needs the model to split arguments on cue, so it uses a stub model from the test suite; each section notes which one it uses.

Most people can write their first agent endpoint in ten lines: take a sentence, call the model once, wait until it finishes, return the whole text. It works, but the experience is rough—if the model thinks for ten seconds, the user stares at a blank page for ten seconds.

This lesson does three things:

1. Clarify the four concepts in AgentScope's minimal core (`Agent`, `Msg`, `Model`, `ReAct`) and wire up the synchronous endpoint;
2. Add a streaming endpoint, `POST /api/chat/stream`, so the agent pushes text, tool calls, and tool results to the frontend as it reasons—while enforcing a strict boundary so framework types never leak into the public HTTP contract;
3. Give the agent a real weather lookup tool (calling the open-source Open-Meteo API) and watch a real `toolCall` and `toolResult` flow out of the stream.

## 1. Four Core Concepts: Agent, Msg, Model, and ReAct

### Agent: Driving the Loop

The agent drives the entire execution. In AgentScope Java v2, the most common one is `io.agentscope.core.ReActAgent`, constructed via a builder:

```java
// src/main/java/com/yoke/config/AgentConfiguration.java
return ReActAgent.builder()
        .name(agent.getName())
        .sysPrompt(agent.getSysPrompt())
        .maxIters(agent.getMaxIters())
        .model(model)
        .stateStore(stateStore);
```

Notice this returns a `Builder`, not an `Agent`. Yoke's approach is to configure the builder once at startup and share it globally; each request calls `build()` to get a fresh agent and calls `close()` when finished. We will come back to why later.

### Msg: Unified Message Abstraction

User input, model replies, and tool return values are all represented by `io.agentscope.core.message.Msg`. A `Msg` has a role (`MsgRole`) and a list of `ContentBlock` items: plain text is `TextBlock`, a model requesting a tool is `ToolUseBlock`, and a tool's return value is `ToolResultBlock`. Common subclasses are `UserMessage` and `AssistantMessage`, so constructing a user message is simply `new UserMessage("Hello")`.

### Model: Abstracting the LLM

`io.agentscope.core.model.Model` is a narrow interface with a single core method:

```java
Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options)
```

Messages and tool schemas go in; a stream of incremental responses comes out. Notice that `Model` is streaming by nature—a synchronous call merely folds that stream into one complete message. That is what makes sharing a single reasoning pipeline between synchronous and streaming endpoints possible.

In Yoke, you do not instantiate the model yourself: `agentscope-openai-spring-boot-starter` reads `agentscope.openai.*` properties and creates the `Model` bean. Switching to DashScope or Anthropic is just a dependency and configuration change. In tests, implementing `Model` directly gives you an offline stub with no network calls.

### ReAct: Alternating Reasoning and Acting

ReAct is a loop:

1. Send conversation history and tool descriptions to the model (reason);
2. The model either responds directly with text—ending the loop—or emits one or more tool calls;
3. The agent executes the tools (act) and appends the results to history as new messages;
4. Go back to step 1 until the model stops calling tools or hits `maxIters` (configured as 10 in Yoke).

So "one conversation turn" inside the framework is actually multiple model calls plus multiple tool calls. That also explains why a streaming turn produces more events than you might expect: every model round and every tool invocation emits its own events.

## 2. Two Endpoints: Synchronous `/api/chat` and Streaming `/api/chat/stream`

Yoke exposes two endpoints backed by the same reasoning pipeline; the only difference is how the result is delivered:

| | `POST /api/chat` | `POST /api/chat/stream` |
| --- | --- | --- |
| Return type | `Mono<ChatResponse>`, one JSON object | `Flux<ServerSentEvent<ChatEvent>>`, SSE stream |
| When output arrives | Once, after the entire ReAct loop finishes | Pushed incrementally while reasoning |
| Translation layer | `MessageCodec` (thin, stateless) | `MessageCodec.toInput` + `EventCodec` (stateful) |
| On error | HTTP 500 | HTTP 200, final event in stream is `error` |
| Best suited for | Scripts, batch jobs, callers that do not care about progress | Chat UIs, frontends showing tool calls in progress |

Look at the synchronous endpoint first—its core is just a few lines (in this lesson, constructing and reading `Msg` moved into the codec, explained below):

```java
// src/main/java/com/yoke/controller/ChatController.java
return Mono.using(
        agentBuilder::build,
        agent -> agent.call(MessageCodec.toInput(request.message()), contextOf(sessionId))
                .map(reply -> new ChatResponse(sessionId, MessageCodec.toText(reply))),
        ReActAgent::close);
```

`agent.call(...)` returns `Mono<Msg>`, emitting a single value once the whole ReAct loop completes. `RuntimeContext` carries `userId` and `sessionId`, which the agent uses to load and save history in the shared `AgentStateStore`: a fresh agent instance with the same `sessionId` picks up right where the last one left off. That is what makes "new agent per request" work.

## 3. Why Stream, and How Events Arrive Fragmented

The problem with synchronous calls is straightforward: time-to-first-token equals total reasoning latency. It hurts most when tools are involved—the model says "Let me check", runs a tool, and then gives an answer, while the user sees nothing the entire time.

AgentScope Java v2 provides `ReActAgent.streamEvents(List<Msg>, RuntimeContext)`, returning `Flux<AgentEvent>`. The older `StreamableAgent.stream(...)` that returned coarse-grained `Event` objects is already marked `@Deprecated(forRemoval = true)` in AgentScope Java v2, with Javadoc explicitly directing migration to `streamEvents`.

`AgentEvent` (package `io.agentscope.core.event`) is a fine-grained event hierarchy—its `@JsonSubTypes` annotation lists 31 subtypes in the source code. We only care about a handful of categories:

| Event | Meaning | Key fields |
| --- | --- | --- |
| `TextBlockStart / Delta / End` | Start, incremental chunk, and end of a text block | `delta` |
| `ToolCallStart / Delta / End` | A tool call initiated by the model | `toolCallId`, `toolCallName`, `delta` (argument JSON fragments) |
| `ToolResultStart / TextDelta / End` | Execution result of a tool | `toolCallId`, `delta`, `state` |
| `ModelCallEnd` | Completion of one model call | `usage` (`ChatUsage`) |
| `HintBlock` | A hint appended by the framework | `hintSource`, `hint` |
| `AgentResult` | The final complete `Msg` | `result` |
| `AgentEnd` | End of the entire agent invocation | No domain fields |

There are also `ThinkingBlock*` (reasoning trace), `RequireUserConfirm` (human confirmation), `ExceedMaxIters`, and others. Yoke does not expose those in this lesson and simply ignores them.

### An Actual Event Sequence

We wrote a quick probe using a stub `Model`: on its first call it emits a short sentence and then splits a tool call across two chunks (`{"ci` and `ty":"Beijing"}`); on its second call, after seeing the tool result, it outputs the conclusion. The tool is a toy `get_weather` (replaced with a real Open-Meteo call in Section 8). Printing every event from `streamEvents` produces (text translated from the Chinese probe):

```
AgentStartEvent
ModelCallStartEvent
TextBlockStartEvent    BlockId=text
TextBlockDeltaEvent    Delta=Let me check
TextBlockEndEvent
ToolCallStartEvent     ToolCallId=c1 ToolCallName=get_weather
ToolCallDeltaEvent     ToolCallId=c1 ToolCallName=get_weather Delta={"ci
ToolCallDeltaEvent     ToolCallId=c1 ToolCallName=null        Delta=ty":"Beijing"}
ToolCallEndEvent       ToolCallId=c1 ToolCallName=get_weather
ModelCallEndEvent      Usage=...
ToolResultStartEvent   ToolCallId=c1 ToolCallName=get_weather
ToolResultTextDeltaEvent  Delta="Sunny Beijing"
ToolResultEndEvent     State=SUCCESS
ModelCallStartEvent
TextBlockStartEvent / TextBlockDeltaEvent(Beijing) / TextBlockDeltaEvent( is sunny) / TextBlockEndEvent
ModelCallEndEvent
AgentResultEvent
AgentEndEvent
```

Several concrete facts jump out of this run—and directly drive the design of `EventCodec`:

1. **Arguments only appear in deltas.** `ToolCallEndEvent` carries only `toolCallId`, `toolCallName`, and `replyId`—no arguments. To get the full argument JSON, you must concatenate every delta yourself.
2. **The tool name is not guaranteed on every event.** The second delta has `ToolCallName=null`. In this run the end event happened to carry the name, but you cannot count on it. Whenever any event provides a name, cache it and backfill from the cache when missing.
3. **Tool results are fragmented too.** One `ToolResultStart`, one or more `ToolResultTextDelta`, and one `ToolResultEnd` with `state`. `state` comes from the `ToolResultState` enum: `success`, `error`, `interrupted`, `denied`, `running`.
4. **Usage is split across model calls.** A turn with two model calls emits two `ModelCallEndEvent`s; reporting per-turn usage means summing them.
5. **`AgentResultEvent` immediately precedes `AgentEndEvent`** and carries the final complete `Msg` (the `streamEvents` Javadoc specifies this too). So the final reply inside our completion event should come from `AgentResultEvent`, not from concatenating every text delta: the intermediate "Let me check" is process narration, not the final answer, and the synchronous endpoint returns only the final answer as well.
6. **Tool result text is JSON-serialized.** When the tool returns the string `Sunny Beijing`, the delta contains `"Sunny Beijing"` with quotes around it. That is what the framework's result converter emits. Yoke passes it through verbatim and documents this behavior on `ChatEvent.ToolResult` instead of stripping quotes on its own.

One more Reactor-level note: synchronous `call()` and streaming `streamEvents()` share the same internal `buildAgentStream`. They run through the exact same reasoning pipeline, with identical middleware and state-store behavior. Continuing a streaming session on the synchronous endpoint carries the history straight over (`ChatHistoryTests` explicitly verifies this).

## 4. MessageCodec and EventCodec

Can we just serialize `AgentEvent` straight to the frontend? No, for at least three reasons:

- The fragments are too granular—every frontend would have to reassemble tool arguments itself;
- Framework events carry internal fields (`id`, `createdAt`, `replyId`, `source`), so upgrading the framework changes your wire protocol;
- Framework classes bleed into your HTTP contract, turning any framework upgrade or replacement into an API breaking change.

So we put two translators in between, both in `com.yoke.codec`.

### MessageCodec: Stateless

```java
// src/main/java/com/yoke/codec/MessageCodec.java
public static List<Msg> toInput(String text) {
    return List.of(new UserMessage(text));
}

public static String toText(Msg reply) {
    return reply.getTextContent();
}
```

It is thin and mainly serves `/api/chat`: wrapping user text into `Msg` on the way in (`toInput`) and extracting text from the reply `Msg` on the way out (`toText`). The streaming endpoint only uses `toInput`; the output side switches to `EventCodec` below. Thin as it is, `MessageCodec` serves as the sole doorway for `Msg`, keeping `Msg` out of controllers altogether. Pure static methods, no state—nothing else to it.

### EventCodec: Stateful, One per Request

```java
// src/main/java/com/yoke/codec/EventCodec.java (excerpt)
case ToolCallDeltaEvent e -> {
    rememberName(e.getToolCallId(), e.getToolCallName());
    toolArguments.computeIfAbsent(e.getToolCallId(), id -> new StringBuilder()).append(e.getDelta());
    yield List.of();
}
case ToolCallEndEvent e -> {
    rememberName(e.getToolCallId(), e.getToolCallName());
    StringBuilder arguments = toolArguments.remove(e.getToolCallId());
    String json = Optional.ofNullable(arguments)
            .map(StringBuilder::toString)
            .filter(StrUtil::isNotBlank)
            .orElse("{}");
    yield List.of(new ChatEvent.ToolCall(e.getToolCallId(), nameOf(e.getToolCallId()), json));
}
```

The signature of `decode(AgentEvent)` is "one framework event in, zero or more public events out": while fragments are still arriving it returns an empty list; once complete it emits one assembled event. Outside, `concatMapIterable(codec::decode)` hooks it into the `Flux`.

A few design choices:

- **Why stateful.** Buffering fragments naturally requires state. Keying the buffers by `toolCallId` keeps parallel tool calls from mixing (covered by a unit test verifying parallel tool calls accumulate independently by ID).
- **Why not thread-safe and not reusable.** Events for a single request are delivered sequentially by the framework, so an individual instance needs no locking. Reusing an instance across requests would bleed token usage and buffers into someone else's turn, so the contract is "one fresh instance per request." The controller creates it inside `Flux.using`'s resource function—one instance per subscription (`ChatController.stream`). A unit test verifies that fresh per-request instances do not interfere with one another.
- **Why `switch` pattern matching.** `AgentEvent` is an abstract class, not `sealed`, so there is a `default -> List.of()` branch meaning "ignore any event we do not recognize." If a future framework version introduces new event types, the stream simply ignores them instead of crashing.
- **Default to `{}` when there are no arguments.** A zero-parameter tool produces no deltas; sending an empty string would make `JSON.parse` fail on the frontend, so blank/absent arguments become `{}`.

## 5. A Closed Public Event Protocol

The public event model lives in `com.yoke.model.ChatEvent` as a `sealed interface` with six `record` types:

```java
// src/main/java/com/yoke/model/ChatEvent.java (excerpt)
public sealed interface ChatEvent {

    default String eventName() {
        return switch (this) {
            case TextDelta ignored -> "textDelta";
            case ToolCall ignored -> "toolCall";
            case ToolResult ignored -> "toolResult";
            case Hint ignored -> "hint";
            case Done ignored -> "done";
            case Error ignored -> "error";
        };
    }

    record TextDelta(String text) implements ChatEvent {}
    record ToolCall(String id, String name, String arguments) implements ChatEvent {}
    record ToolResult(String id, String name, String state, String output) implements ChatEvent {}
    record Hint(String source, String text) implements ChatEvent {}
    record Done(String sessionId, String text, Usage usage) implements ChatEvent {}
    record Error(String message) implements ChatEvent {}
}
```

Two points are worth calling out.

**Closed.** The payoff of `sealed` is in `eventName()`'s `switch`: there is no `default`, so the compiler checks exhaustiveness. If someone adds a new event variant later and forgets to add its event name here, compilation fails—it is impossible to push an unnamed event over the wire. For frontend consumers, it is also a guarantee: these are the only event types, and every stream ends with either `done` or `error`.

**Faithful to AgentScope Java v2.** Because `AgentEvent` provides text deltas, tool calls, tool results, per-call token usage, and `HintBlockEvent`, every one of these six events maps to a real source: `Hint` comes from `HintBlockEvent`, and `Done`'s usage sums the `ModelCallEndEvent`s. Nothing was invented out of thin air—and while `ThinkingBlock*` exists, it is out of scope for this lesson and deliberately left unexposed.

`Error` collides in simple name with `java.lang.Error`. Nesting it inside an interface is valid Java at the cost of qualifying references as `ChatEvent.Error`. I kept it anyway because it maps 1-to-1 to the SSE `error` event name.

## 6. The SSE Endpoint: Contract in ChatApi, Implementation in the Controller

Following the project convention, the HTTP contract and all API documentation live on `ChatApi`:

```java
// src/main/java/com/yoke/api/ChatApi.java
@PostMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
Flux<ServerSentEvent<ChatEvent>> stream(@Valid @RequestBody ChatRequest request);
```

We return `Flux<ServerSentEvent<ChatEvent>>` rather than `Flux<ChatEvent>` because only `ServerSentEvent` lets us set the SSE `event:` field, which allows frontends to subscribe per type with `addEventListener('toolCall', ...)`. Each `ChatEvent` variant is a record, so Spring Boot 4's default Jackson serializes its components directly without extra annotations.

The controller implementation:

```java
// src/main/java/com/yoke/controller/ChatController.java
return Flux.using(
                agentBuilder::build,
                agent -> {
                    EventCodec codec = new EventCodec(sessionId);
                    return agent.streamEvents(MessageCodec.toInput(request.message()), contextOf(sessionId))
                            .concatMapIterable(codec::decode);
                },
                ReActAgent::close)
        .onErrorResume(error -> {
            log.warn("Streaming chat failed, sessionId={}", sessionId, error);
            return Flux.just(new ChatEvent.Error(describe(error)));
        })
        .map(event -> ServerSentEvent.builder(event).event(event.eventName()).build());
```

Session ID generation was extracted into a private helper, `resolveSessionId`, shared by both the synchronous and streaming endpoints rather than duplicated.

### Why Manage the Agent with Flux.using

The synchronous endpoint uses `Mono.using` and the streaming endpoint uses `Flux.using`. Its three arguments are: how to create the resource, how to produce the stream from it, and how to release it. It guarantees **the cleanup function runs no matter how the stream terminates**:

- Normal completion;
- Error;
- Subscriber cancellation (Spring cancels the subscription when the client disconnects; I did not verify this over a real socket—unit tests simulate it with `dispose()`).

Cancellation is routine in streaming: users close browser tabs. Writing `agent = build(); return agent.streamEvents(...).doFinally(agent::close)` works too if written carefully, but `using` makes creation and cleanup a structural pair that is harder to forget. Unit tests verify `agent.close()` is invoked for all three termination paths.

### Errors: Emit an error Event Instead of Dropping the Connection

Once an SSE response begins (HTTP 200 has already been sent), you can no longer change the status code; throwing an exception mid-stream abruptly tears down the connection and leaves the frontend with a generic network error and no reason. `onErrorResume` turns the exception into an `error` event and completes the stream cleanly. Ordering matters: `onErrorResume` sits **outside** `Flux.using`, so the agent closes first and the `error` event goes out afterward.

One caveat up front: the `error` event contains the exception's raw message without redaction, so do not render its payload directly to end users. In addition, the guarantee of "always ends with `done` or `error`" relies on AgentScope Java v2 always emitting a terminal event when a stream finishes; there is no fallback guard in code. That is acceptable for internal tooling, but before shipping to external users you should replace the error text with fixed copy and keep details in server logs.

### Known Limitations

Shared by both endpoints:

- **Concurrent requests for the same session are not serialized.** Once each request builds its own agent instance, an instance's internal execution gate cannot coordinate other instances. There is no queuing yet; callers must avoid sending concurrent requests for the same session.

Specific to streaming `/api/chat/stream`:

- **Failures return HTTP 200 plus an `error` event.** Because the status code is already on the wire, monitoring that only watches HTTP status codes will miss failures. Track `error` events or logs instead (the controller logs a `warn` before converting to an event).
- **`error` carries raw, unredacted exception messages.** In Section 8's real output you can see it expose the upstream error body and request ID. Acceptable internally; replace with a fixed message before exposing publicly and keep details in logs.
- **No fallback guard for "always `done` or `error`."** It relies on AgentScope Java v2 always emitting a completion event at the end of a stream.
- **On stream cancellation, whether partial dialogue was saved to history depends on framework persistence timing.** I have not verified this behavior.
- **Frontends cannot use browser-native `EventSource`.** `EventSource` only supports `GET`, while this endpoint is `POST`; read the stream via `fetch`.
- **Both `toolCall.arguments` and `toolResult.output` are strings.** `arguments` is stringified JSON that the frontend has to `JSON.parse`; when a tool returns a string, `output` still carries surrounding JSON quotes.

Specific to synchronous `/api/chat`:

- **No intermediate visibility.** The caller waits until the entire ReAct loop completes, with no visibility into model rounds or tool calls—waiting longest when reasoning is deep or multiple tools run.
- **Errors return HTTP 500.** The response body contains only the generic error payload with no cause; details stay in server logs. This is the exact opposite of streaming: sync naturally avoids leaking internal errors, while streaming puts that responsibility on you.
- **Yoke sets no per-call timeout.** There is no timeout configuration in the repo; if the model stalls, the connection hangs until the caller's HTTP client or gateway cuts it off.

## 7. Enforcing Boundaries in a Single Module with ArchUnit

If "no framework types leak out" relies purely on discipline, it will break within two months: during a crunch, someone puts a `ChatUsage` straight into `ChatEvent`. Multi-module projects enforce dependency direction at compile time (the `model` module has no AgentScope dependency, so importing it fails to compile). Yoke is a single-module project with no compile-time isolation between packages, so we encode the dependency rules as ArchUnit tests:

```java
// src/test/java/com/yoke/ArchitectureTests.java (excerpt)
// Public events and request/response models must not depend on the framework
@ArchTest
static final ArchRule 对外事件和请求响应模型不依赖框架 = noClasses().that().resideInAPackage("com.yoke.model..")
        .should().dependOnClassesThat().resideInAPackage("io.agentscope..");

// Controllers may only depend on framework types needed for agent assembly
@ArchTest
static final ArchRule 控制器只能依赖Agent装配相关的框架类型 = noClasses().that().resideInAPackage("com.yoke.controller..")
        .should().dependOnClassesThat(FRAMEWORK_OUTSIDE_ALLOWED_LIST);

// Framework message and event types may only appear in codec
@ArchTest
static final ArchRule 框架的消息和事件类型只能出现在codec里 = noClasses()
        .that().resideOutsideOfPackage("com.yoke.codec..")
        .should().dependOnClassesThat().resideInAnyPackage("io.agentscope.core.message..", "io.agentscope.core.event..");
```

Four rules in total: `model` and `api` cannot touch `io.agentscope..` at all; controllers need `ReActAgent.Builder` to assemble agents, so they are allowed `ReActAgent`, `ReActAgent$Builder`, `RuntimeContext`, and `RuntimeContext$Builder` and no other AgentScope types; `Msg` and event packages may only appear inside `codec`.

A real snag we hit right away: my first allowlist omitted `RuntimeContext$Builder`, and the rule immediately failed, pointing to `RuntimeContext.builder().userId(...)` inside `contextOf`. ArchUnit tracks dependencies per class, and a nested `Builder` is its own class. That also confirmed the rule has teeth.

**Verify that your rules actually fail.** I ran three negative checks: temporarily adding an `io.agentscope.core.message.Msg` field to `ChatEvent`, adding a private method returning `Msg` to the controller, and adding an `AgentEvent` constant to `ChatApi`. Each corresponding rule turned red, and reverted to green once removed.

Compared with a multi-module build, ArchUnit in a single module avoids splitting modules and maintaining inter-module dependency declarations; the downside is that enforcement happens at test time rather than compile time (relying on CI to run tests) and you maintain the allowlist manually. For a runnable service rather than a published library, that trade-off is worth it.

## 8. Running Locally

### Connecting a Real Model

Yoke gets its `Model` from the official starter using the OpenAI-compatible protocol, so any service compatible with chat completions works. Here we use Volcengine Ark:

- Base URL: `https://ark.cn-beijing.volces.com/api/v3`
- Model: `deepseek-v4-1-flash-260910`
- API key: provided via the `ARK_API_KEY` environment variable, referenced in config only as `${ARK_API_KEY:}`—**real keys never enter the repository**

These three settings (base URL, model name, and which environment variable holds the key) are already configured in `application-local.yml`, so you do not need to export the URL or model name—just supply the key:

```yaml
# src/main/resources/application-local.yml
agentscope:
  openai:
    api-key: ${ARK_API_KEY:}
    base-url: https://ark.cn-beijing.volces.com/api/v3
    model-name: deepseek-v4-1-flash-260910
```

When no profile is specified, `local` is active by default, so starting the app takes only:

```bash
sdk env                      # switch to JDK 25
export ARK_API_KEY=...       # your Volcengine Ark API key
./gradlew bootRun
```

Look for `Started YokeApplication` in the startup logs. Every output below comes from sending real requests to this running process (Chinese prompts and model replies are translated to English for readability; timestamps, call IDs, token counts, and measurements are preserved verbatim from the real run).

### Streaming Request

```bash
curl -N -X POST localhost:8080/api/chat/stream \
  -H 'Content-Type: application/json' \
  -d '{"sessionId":"demo","message":"Introduce yourself in one sentence."}'
```

`-N` disables curl's output buffering; otherwise the stream looks like it arrived all at once. Response (HTTP 200, `text/event-stream`):

```
event:textDelta
data:{"text":"I am"}

event:textDelta
data:{"text":" a"}

event:textDelta
data:{"text":" helpful AI"}

event:textDelta
data:{"text":" assistant who"}

event:textDelta
data:{"text":" can answer"}

event:textDelta
data:{"text":" questions and"}

event:textDelta
data:{"text":" handle"}

event:textDelta
data:{"text":" tasks"}

event:textDelta
data:{"text":" clearly and concisely."}

event:done
data:{"sessionId":"demo","text":"I am a helpful AI assistant who can answer questions and handle tasks clearly and concisely.","usage":{"inputTokens":51,"outputTokens":62,"totalTokens":113}}
```

A few things to notice:

- The reply arrives in small chunks from the model, each as a `textDelta`; concatenating them in arrival order gives the typewriter effect on the frontend;
- Chunk boundaries are decided by the model provider—neither per character nor per word—so do not rely on them;
- `done.text` holds the complete reply, and `usage` is the cumulative token usage across all model calls in the turn;
- This prompt needed no tools, so there is no `toolCall` or `toolResult`. The next section triggers them.

### Synchronous Request Continuing the Same Session

```bash
curl -X POST localhost:8080/api/chat \
  -H 'Content-Type: application/json' \
  -d '{"sessionId":"demo","message":"What did I just ask you to do?"}'
```

```
status=200 content-type=application/json
{"sessionId":"demo","reply":"You just asked me to introduce myself in one sentence."}
```

The first turn was streaming and the second was synchronous, yet the model remembers the previous turn. That is concrete proof that "fresh agent per request + history in a shared state store" holds up: both endpoints share one reasoning pipeline and keep sessions continuous.

### Blank `message`

```
POST /api/chat/stream  {"message":" "}
status=400 content-type=application/json
{"timestamp":"2026-11-02T09:11:53.102Z","status":400,"error":"Bad Request","path":"/api/chat/stream"}
```

Validation rejects the request before it ever reaches the controller, triggering no model call.

### Model Errors: How the Two Endpoints Differ

To trigger a real upstream failure, I temporarily overrode the model name to a nonexistent `no-such-model-xyz` via the `AGENTSCOPE_OPENAI_MODEL_NAME` environment variable (without editing any config file). Streaming endpoint:

```
status=200 content-type=text/event-stream

event:error
data:{"message":"HTTP transport error during streaming: HTTP request failed with status 404 | {\"error\":{\"code\":\"InvalidEndpointOrModel.NotFound\",\"message\":\"The model or endpoint no-such-model-xyz does not exist or you do not have access to it. Request id: …\",\"param\":\"\",\"type\":\"Not Found\"}} | Response body: {…same as above…}"}
```

(The text after `Request id` and the duplicated response body are elided.) The HTTP status is 200, the stream closes cleanly, and the caller simply reads the `error` event.

Sending the exact same failure to the synchronous endpoint:

```
POST /api/chat  {"message":"Hello"}
status=500 content-type=application/json
{"timestamp":"2026-11-02T09:12:14.454Z","status":500,"error":"Internal Server Error","path":"/api/chat"}
```

The contrast is clear: sync returns 500 and keeps the cause in server logs; streaming returns 200 and puts the cause straight into the event. You can also see what "unredacted" from Section 6 looks like in practice: the upstream error payload, model name, and request ID went straight to the client.

### Giving the Agent a Real Tool: Weather Lookup

Talking about `toolCall` and `toolResult` in the abstract is dry—let's give the agent a real tool. We picked the open-source [Open-Meteo](https://open-meteo.com) API: no signup, no API key. It first geocodes a city name to latitude/longitude (supporting both Chinese and English names) and then fetches current weather by coordinates. The tool lives in `com.yoke.tool.WeatherTool`:

```java
// src/main/java/com/yoke/tool/WeatherTool.java (excerpt; descriptions and replies are in Chinese in the repo)
@Tool(name = "get_weather", readOnly = true, concurrencySafe = true,
        description = "Call when the user asks about a city's current weather, temperature, whether it is cold, or whether to bring an umbrella. "
                + "The model does not know real-time weather; do not answer from memory. Returns current conditions only, no forecast. "
                + "If the city cannot be found or the service is unavailable, it returns the reason—tell the user honestly.")
public String getWeather(
        @ToolParam(name = "city", description = "City name in Chinese or English, e.g., Beijing, Shanghai") String city) {
    if (StrUtil.isBlank(city)) {
        return "Please provide a city name.";
    }
    // ... first findPlace (geocode city name to coordinates), then fetchCurrent (get current weather), and format a summary
}
```

Several design decisions worth noting:

- **Write `description` around *when* to call the tool, not as a feature list.** The model uses it to decide whether to invoke the tool; "do not answer from memory" pushes back against the model's habit of guessing.
- **Return plain text on failure instead of throwing.** Unknown city, upstream 500, non-JSON response, or connection failure all return a human-readable sentence so the model can answer honestly; throwing an exception fails the entire turn.
- **Treat `city` as untrusted user input (passed through the model).** It enforces a length limit and URL-encodes the value with `URLEncoder` before building the request URL, so input like `a&b=c` cannot inject extra query parameters (asserted in unit tests). Upstream base URLs are hardcoded, and redirects are disabled.
- **The tool instance is shared across all requests.** `build()` copies the `Toolkit`, but the tool instances inside remain the same objects. So the tool class must hold no per-request state; both `HttpClient` and `JsonMapper` are thread-safe.
- **The tool makes synchronous blocking HTTP calls.** Because virtual threads are enabled in this project, blocking is acceptable; a 5-second connect timeout and 10-second request timeout prevent calls from hanging indefinitely.

Register it once on the shared builder so every per-request agent inherits it:

```java
// src/main/java/com/yoke/config/AgentConfiguration.java
Toolkit toolkit = new Toolkit();
toolkit.registerTool(weatherTool);
return ReActAgent.builder()
        // ...
        .toolkit(toolkit)
        .stateStore(stateStore);
```

Now ask something that requires the tool:

```bash
curl -N -X POST localhost:8080/api/chat/stream \
  -H 'Content-Type: application/json' \
  -d '{"sessionId":"w1","message":"What is the weather like in Beijing right now? Do I need an umbrella?"}'
```

Response (real model + real Open-Meteo; dozens of `textDelta` events arrived, middle ones elided):

```
event:toolCall
data:{"id":"call_00_t5avownksgidbtitrpvphjt2","name":"get_weather","arguments":"{\"city\": \"Beijing\"}"}

event:toolResult
data:{"id":"call_00_t5avownksgidbtitrpvphjt2","name":"get_weather","state":"success","output":"\"Beijing (Beijing, China) current conditions: Clear, temperature 12.0°C, feels like 9.6°C, relative humidity 61%, wind speed 7.8 km/h, observed at 2026-11-02T19:15 (local time). Data from Open-Meteo.\""}

event:textDelta
data:{"text":"Current"}

event:textDelta
data:{"text":" weather in"}

…(middle chunks elided)

event:textDelta
data:{"text":" latest"}

event:textDelta
data:{"text":" forecast"}

event:textDelta
data:{"text":"."}

event:done
data:{"sessionId":"w1","text":"Current conditions in Beijing (Nov 2, 19:15):\n\n- Weather: Clear\n- Temperature: 12.0°C, feels like ~9.6°C\n- Humidity: 61%, wind speed 7.8 km/h\n\n**No umbrella needed**—there is no precipitation right now. Since it is already evening and temperatures will continue to drop, consider wearing a jacket if you head out.\n\nNote that this reflects current conditions only and does not include a forecast; if you plan to be out late or head out tomorrow morning, check the latest forecast.","usage":{"inputTokens":902,"outputTokens":220,"totalTokens":1122}}
```

Compare this with our earlier breakdown:

- Here the model called the tool right away, with no `textDelta` before `toolCall`;
- `arguments` inside `toolCall` is complete JSON text, ready for the frontend to `JSON.parse`;
- `toolResult.output` is the JSON-serialized string returned by the tool, carrying an extra layer of quotes—matching Section 3;
- `usage` is the sum of both model calls (deciding to call the tool, then answering after reading the result). The 902 input tokens are much larger than the 51 tokens without tools earlier. I did not benchmark the breakdown separately, but the straightforward explanation is that every model call includes the tool schemas and the second call also includes the tool result—the more tools you register, the heavier that overhead gets;
- `done.text` contains only the final reply, not the tool call itself.

The synchronous endpoint uses the exact same tool—you just skip the intermediate events and receive the final reply:

```
POST /api/chat  {"sessionId":"w2","message":"What is the temperature in Shanghai right now?"}
status=200
{"sessionId":"w2","reply":"Shanghai is currently clear at **15.9°C** (feels like **14.8°C**), humidity 72%, wind speed 9.0 km/h (observed 2026-11-02 19:15 local time).\n\nIt feels a bit cool, so consider taking a jacket if you go out tonight."}
```

Now check the tool failure path by asking about a nonexistent city:

```
event:toolCall
data:{"id":"call_00_73bxlj5jl7f7m8zosqi233y7","name":"get_weather","arguments":"{\"city\": \"Zxqvbnmlkj\"}"}

event:toolResult
data:{"id":"call_00_73bxlj5jl7f7m8zosqi233y7","name":"get_weather","state":"success","output":"\"No city named 'Zxqvbnmlkj' was found. Please check the spelling or try a more common name.\""}

event:textDelta
data:{"text":"Lookup failed"}
…
event:done
data:{"sessionId":"w3","text":"Lookup failed: no city named 'Zxqvbnmlkj' was found. That does not look like a real city name—it might be a typo.\n\nPlease double-check the city name or try a more common spelling (Chinese or English, e.g., Beijing or Shanghai), and I can check again.","usage":{"inputTokens":897,"outputTokens":148,"totalTokens":1045}}
```

Notice that `state` is still `success`. From the framework's perspective, "the tool returned a string without throwing" equals success; "city not found" is a business-level failure the framework knows nothing about. I expect `error` only when a tool throws an exception (not verified experimentally), so frontends cannot inspect `state` alone to judge whether data was found—either inspect `output` or make tools return structured data.

Two limitations to note:

- **Open-Meteo's free API is for non-commercial use only.** Commercial deployments must switch to its paid plan or a different provider.
- **Current conditions only, no forecast.** The tool description states this explicitly so the model admits it cannot answer "Will it rain tomorrow?" instead of making something up; I did not test that specific prompt.

As noted earlier, the raw event sequence in Section 3 came from a stub model printing framework events directly (a real model will not split arguments on cue like that) to show what the fragments look like; this section shows the translated public output.

One small encoding snag worth mentioning: `text/event-stream` has no default charset. When the response header omits `charset`, both IntelliJ IDEA's HTTP Client and `MockMvc` decode it as ISO-8859-1, turning non-ASCII characters (such as Chinese) into mojibake (`/api/chat` returns JSON, which defaults to UTF-8, so it is unaffected; `curl` prints raw bytes, so it is unaffected too). The server adds `charset=UTF-8` to `/api/chat/stream` via an interceptor in `SseCharsetConfiguration`; tests still pass `UTF_8` explicitly to `getContentAsString(UTF_8)`.

## 9. Test Coverage

Aside from the manual checks in Section 8, every automated test runs against stubs—no real model calls and no real network traffic:

- `EventCodecTests`: text delta ordering, fragment reassembly, tool-name backfill, parallel tool calls, usage accumulation, and isolation between separate codec instances;
- `ChatControllerTests`: `close` on normal stream completion, pushing `error` and closing on failure, calling `close` on `dispose()` (simulating client disconnect), and generating a server-side `sessionId` surfaced in `done` when omitted;
- `ChatControllerWebTests`: blank `message` on the streaming endpoint returns 400; successful responses have `Content-Type: text/event-stream` with the expected event names and order;
- `ChatHistoryTests`: after a streaming turn, both the next streaming turn and the synchronous endpoint with the same `sessionId` receive prior context while different sessions stay isolated; another test makes the stub model throw through a real `ReActAgent` and asserts the stream ends with `error` and no `done`;
- `WeatherToolTests`: replaces Open-Meteo with a local fake HTTP server, covering normal summaries, geocoding-then-weather chaining, escaping special characters, nonexistent cities, skipping HTTP calls for blank or overly long city names, friendly messages on upstream 500 / non-JSON / missing fields / connection refusal, and weather-code-to-text mapping;
- `AgentConfigurationTests`: two consecutive `build()` calls both produce agents equipped with `get_weather`;
- `ArchitectureTests`: the four package boundary rules described above.

I also ran mutation checks against the critical paths: disabling name caching in `EventCodec` breaks five unit tests; stopping usage accumulation breaks the usage test; replacing `Flux.using`'s release callback with a no-op breaks all three `close` tests; removing `onErrorResume` breaks the `error` test; removing `.stateStore(...)` from the shared builder breaks two history tests; removing `.toolkit(...)` breaks `AgentConfigurationTests`; and removing `URLEncoder` in `WeatherTool` breaks the special-character test.

## 10. Takeaways and What's Next

1. Four concepts: `Agent` drives the ReAct loop, `Msg` unifies messages, `Model` is a narrow streaming interface, and synchronous calls simply fold the stream;
2. `streamEvents` is AgentScope Java v2's streaming entry point (the older `stream(...)` is deprecated); events are fine-grained, arguments arrive only in deltas, names can be null, and you have to reassemble them yourself;
3. `MessageCodec` (stateless) and `EventCodec` (stateful, one per request) form the translation layer, with public events modeled as a closed `sealed interface` + `record` set;
4. Build a fresh agent per request and wrap it in `Flux.using` so completion, error, and cancellation all call `close`; turn errors into an `error` event instead of dropping the connection;
5. In a single module, use ArchUnit to turn "no framework types leak out" into a failing test, keep the allowlist exact, and verify the rules with negative checks.

**Next up (Lesson 01 Extra):** The `EventCodec` and `textDelta`/`toolCall`/`done` event format built here are a custom protocol we designed and implemented ourselves. It works and keeps our boundary clean, but has an unavoidable drawback: only our own frontend understands it—add a second frontend or another agent and you have to negotiate the event table all over again. The extra lesson, *SSE vs. AG-UI*, replaces this custom translator with AgentScope's official AG-UI adapter so the streaming endpoint speaks standard AG-UI events; `EventCodec` and `ChatEvent` retire, while the boundary rules, agent cleanup, and session semantics stay.

Right now the agent is still bare-bones: one weather tool, no tightened permissions, no task management, and the tool is hardcoded in wiring. Next comes a small step—swapping our custom SSE format for the standard AG-UI protocol (*SSE vs. AG-UI*). After that we enter the Harness engineering layer: looking at what AgentScope's harness adds to this agent and how to bring it in without breaking the boundary we drew today.

---
[← Back to README](../../README.md) | [Next: Lesson 01 Extra — SSE vs. AG-UI →](01-extra-sse-and-ag-ui.md)
