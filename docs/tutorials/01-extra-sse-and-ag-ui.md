# Yoke in Practice 01 Extra: SSE vs. AG-UI — Stop Hand-Rolling Event Protocols (Spring Boot 4.1 + AgentScope 2.0)

- Does your streaming endpoint talk to the frontend through a custom event table you invented yourself: `textDelta`, `toolCall`, `toolResult`, `hint`, `done`, ...?
- When a second frontend plugs in, you have to walk through that table all over again. When a second agent joins, you do it again — and the meaning of half the fields lives only in tribal knowledge.
- That is exactly what we did in [Lesson 01](01-core-and-streaming.md): a homegrown `EventCodec` that buffered fragments, backfilled missing tool names, and accumulated token usage — stateful, one instance per request, and something we had to re-check every time the framework upgraded.
- The takeaway of this lesson: SSE is the transport, AG-UI is the contract, and event translation belongs to the official adapter. Authentication, session rules, and closing the agent remain your job — the official starter does not handle them for you, so we pull in only the library, not the starter.

> This is an extra (companion) lesson to [Lesson 01](01-core-and-streaming.md). All code comes from the Yoke repository: [https://github.com/sinabs/spring-agent-scope](https://github.com/sinabs/spring-agent-scope) (Spring Boot 4.1.2, AgentScope Java 2.0.4, JDK 25, Gradle).

By the end of this lesson, you will take away four things: what SSE and AG-UI each are and why they should be separated; a mapping table from our old custom events to AG-UI events; the four steps to wire in the official adapter and where each piece lands in Yoke; and why we do not pull in the official AG-UI starter, along with the known limitations of this change.

## 1. Why Stop Defining Custom Events

First, separate the two terms: **SSE is the transport; AG-UI is the contract.**

SSE (Server-Sent Events) only specifies how a server pushes text messages to a browser one at a time: `Content-Type: text/event-stream`, where each event is one or more `data:` lines followed by a blank line. It says nothing about what is inside those lines. In [Lesson 01](01-core-and-streaming.md), we sent our own `ChatEvent` over that transport — `textDelta`, `toolCall`, `toolResult`, `hint`, `done`, `error` — and used the SSE `event:` field as the event name.

That setup works and keeps package boundaries intact, but it carries real costs:

1. **Only your team understands the protocol.** The frontend has to hand-write a parser from your documentation; switch frontend frameworks and you rewrite it, with no off-the-shelf client library to lean on.
2. **You have to maintain the translation layer yourself.** Framework events are very fine-grained: tool arguments arrive in fragments, names can be empty, and token usage is scattered across individual model calls. `EventCodec`'s job was to buffer and translate all of that — stateful, one instance per request, and fragile whenever the framework upgrades.
3. **A second agent forces you to renegotiate the protocol.** When one frontend connects to two agents, what `done` carries and what `hint` is called end up relying on informal conventions.

AG-UI (Agent-User Interaction Protocol) turns "what an agent pushes to the frontend" into a public contract: lifecycle, text, tool calls, and custom events all have fixed names and fields, so frontends can use off-the-shelf AG-UI clients. AgentScope 2.0.4 ships the protocol models, event encoder, and `AguiAgentAdapter` (which converts `ReActAgent`'s event stream into AG-UI events) in `agentscope-extensions-agui`. Our job is to wire the adapter in and retire our homegrown translation layer.

## 2. AG-UI Event Model at a Glance

The table below lists only the event types Yoke actually emits (see the references at the end for the full specification). Every event is a JSON object whose kind lives in the `type` field:

| Category | `type` | Description |
| --- | --- | --- |
| Lifecycle | `RUN_STARTED` | First event of a run; carries `threadId`, `runId`, and echoes `input` |
| Lifecycle | `RUN_FINISHED` | Normal completion; carries only `threadId` and `runId` |
| Lifecycle | `RUN_ERROR` | Failure; carries `message`, `code`, and `timestamp` |
| Text | `TEXT_MESSAGE_START` / `TEXT_MESSAGE_CONTENT` / `TEXT_MESSAGE_END` | Start, incremental chunk (`delta`), and end of a text message |
| Tools | `TOOL_CALL_START` / `TOOL_CALL_ARGS` / `TOOL_CALL_END` | A tool call initiated by the model; arguments arrive as `delta` fragments in `TOOL_CALL_ARGS` |
| Tools | `TOOL_CALL_RESULT` | Tool execution result, matched to the call via `toolCallId` |
| Custom | `CUSTOM` | Carries `name` and `value`; the protocol's extension hook for applications |
| Fallback | `RAW` | Framework events without a built-in converter in the adapter land here |

Two rules to keep in mind:

- **`RUN_FINISHED` and `RUN_ERROR` are mutually exclusive.** A run ends with one or the other. The adapter's `emitRunFinishedAfterError` defaults to `false`, so on error it emits only `RUN_ERROR` and does not follow up with `RUN_FINISHED`. The official manual notes that these two terminal events are mutually exclusive; you should only turn this flag on for legacy clients that still expect a finish event after an error.
- **There is no "final full text" event.** `RUN_FINISHED` carries neither the reply text nor token usage. The client builds the complete reply by concatenating `TEXT_MESSAGE_CONTENT` `delta` values in order; token usage is sent as a `CUSTOM` event.

## 3. Mapping Old Events to AG-UI Events

| Lesson 01 Custom Event | AG-UI Event | Notes |
| --- | --- | --- |
| `textDelta` | `TEXT_MESSAGE_START` / `TEXT_MESSAGE_CONTENT` / `TEXT_MESSAGE_END` | Incremental text moves to `delta` instead of `text`, bracketed by explicit start and end events |
| `toolCall` (name and arguments already assembled) | `TOOL_CALL_START` / `TOOL_CALL_ARGS` / `TOOL_CALL_END` | No longer assembled on the server: arguments stream as JSON fragments in `TOOL_CALL_ARGS` for the client to concatenate |
| `toolResult` | `TOOL_CALL_RESULT` | Matched via `toolCallId`; `content` is a quoted string; the old `state` field is gone |
| `hint` | `CUSTOM` with `name` = `hint` | `value` contains `source` and `text`, produced by our own `HintEventConverter` |
| `done` | `RUN_FINISHED` + `CUSTOM` (`name` = `token_usage`) | Final text is no longer repeated; usage becomes one `CUSTOM` event per model call; `sessionId` is determined by the request's `threadId` instead of being returned by the server in `done` |
| `error` | `RUN_ERROR` | **HTTP status is still 200 and errors travel in-stream**; the stream terminates normally rather than dropping the connection — unchanged |

The request body changed as well: the old endpoint accepted `{"sessionId", "message"}` (`ChatRequest`), while the new endpoint accepts standard AG-UI `RunAgentInput`. The synchronous endpoint `/api/chat` keeps its request and response format unchanged, except `sessionId` now enforces the same validation rule as `threadId` (see Section 5). This is a **breaking change to the external protocol** — the old private events are replaced outright, with no coexistence period.

## 4. Four Steps to Integrate

### Step 1: Pull in Only the Library, Not the Starter

```groovy
// build.gradle
    // AG-UI protocol library: pull in only the library itself (event models, adapter, encoder),
    // not the official agui starter (its endpoints have no auth and use a singleton Agent)
    implementation libs.agentscope.agui
```

`libs.agentscope.agui` maps to `io.agentscope:agentscope-extensions-agui` in `gradle/libs.versions.toml`, with its version managed by `agentscope-bom` so no version number is written here. Checking the dependency tree with `./gradlew dependencies --configuration runtimeClasspath` confirms the library brings in no transitive dependencies of its own (`agentscope-core` is provided), and `agentscope-agui-spring-boot-starter` does not appear anywhere in the tree.

On the Jackson side: `jackson-databind 2.21.7` (`com.fasterxml`) is already brought in by `agentscope-core`, and AG-UI's request and event types carry Jackson 2 annotations, while Spring Boot 4 uses `tools.jackson` 3.1.7. Both coexist — that was already the case and nothing changed here. This leaves one hard rule: **do not let Spring's Jackson 3 serialize or deserialize `AguiEvent` or `RunAgentInput`.** Accept the request body as a `String` and parse it using AgentScope's own JSON codec; encode events into strings via `AguiEventEncoder` before handing them to Spring to write out.

### Step 2: Configure the Adapter

```java
// src/main/java/com/yoke/config/AguiConfiguration.java
    @Bean
    public AguiAdapterConfig aguiAdapterConfig() {
        return AguiAdapterConfig.builder()
                .emitStateEvents(false)
                .emitTokenUsage(true)
                .enableReasoning(false)
                .toolMergeMode(ToolMergeMode.AGENT_ONLY)
                .addEventConverter(new HintEventConverter())
                .build();
    }

    @Bean
    public AguiStreamCodec aguiStreamCodec(AguiAdapterConfig config) {
        return new AguiStreamCodec(config);
    }
```

Why each option is set this way:

- `emitStateEvents(false)`: AG-UI defines a set of state-synchronization events that Yoke does not use. The default is `true`, so turn it off explicitly.
- `emitTokenUsage(true)`: Off by default. Turning it on emits a `CUSTOM` event named `token_usage` after every model call — the only usage output in the new protocol.
- `enableReasoning(false)`: Do not expose thinking/reasoning traces externally (also the default; set explicitly to state intent).
- `toolMergeMode(ToolMergeMode.AGENT_ONLY)`: Use only server-registered tools. The default is `MERGE_EXTERNAL_PRIORITY`, which merges tools declared by the client in `tools` with the agent's tools and lets **the client win on name collisions**, routing calls to those tools back to the client for execution. Step 4's `parse` already drops client-supplied `tools`, so this is a second layer of defense: if someone later passes `tools` through to support a feature like `resume`, a client still cannot override `get_weather`. Relying on `parse` alone would leave nothing guarding this at wiring time, and tool-inventory tests would not catch it. Note that `ToolMergeMode` lives in `io.agentscope.core.tool`, outside the `agui` package, so it is unaffected by Section 8's ArchUnit allowlist.
- `addEventConverter(new HintEventConverter())`: Registers our custom converter (see the next step).
- `emitRunFinishedAfterError` and `runTimeout`: Left at defaults. See Section 2 for `emitRunFinishedAfterError`. `runTimeout` defaults to 10 minutes.

`AguiAdapterConfig` is declared as a bean in the `config` package, matching `AgentConfiguration`; `AguiStreamCodec` is wired right alongside it so the controller only depends on the codec.

### Step 3: `HintEventConverter`

During reasoning, the framework can inject hints (such as iteration-limit warnings) via `HintBlockEvent`. The adapter has no built-in converter for it, so unhandled it falls back to `RAW`. We turn it into a named `CUSTOM` event:

```java
// src/main/java/com/yoke/codec/HintEventConverter.java
public final class HintEventConverter implements AgentEventConverter {

    /** Name of the CUSTOM event; part of the external protocol. */
    public static final String EVENT_NAME = "hint";

    @Override
    public Set<Class<? extends AgentEvent>> eventTypes() {
        return Set.of(HintBlockEvent.class);
    }

    @Override
    public void convert(AgentEvent event, AguiStreamContext context) {
        HintBlockEvent hint = (HintBlockEvent) event;
        // Default missing source/text to empty string so external fields are never null
        HintPayload value = new HintPayload(
                Optional.ofNullable(hint.getHintSource()).orElse(""),
                Optional.ofNullable(hint.getHint()).orElse(""));
        context.emit(new AguiEvent.Custom(context.getThreadId(), context.getRunId(), EVENT_NAME, value));
    }

    /** Payload of the hint event; field names match the external JSON keys. */
    public record HintPayload(String source, String text) {
    }
}
```

`eventTypes()` declares which framework event classes this converter handles, and `convert` pushes events onto the AG-UI stream via `context.emit`. It lives in the `codec` package because `HintBlockEvent` belongs to `io.agentscope.core.event`, which the rule from [Lesson 01](01-core-and-streaming.md) restricts to `codec`. `value` is a `record` rather than `Map.of("source", ..., "text", ...)` so the compiler checks external field names and prevents typos. The class is stateless and shared across all requests.

### Step 4: `AguiStreamCodec` and the Controller

`AguiStreamCodec` replaces `EventCodec`, but its job is completely different: it no longer translates framework events (the adapter does that). It only does three things.

Lombok generates the constructor, and the parsed `RunAgentInput` is wrapped in a `StreamRequest`:

```java
// src/main/java/com/yoke/codec/AguiStreamCodec.java (excerpt)
@RequiredArgsConstructor
public final class AguiStreamCodec {

    /** Error code for RUN_ERROR. Matches the adapter's own value for unknown exceptions; not public in the library. */
    static final String INTERNAL_ERROR_CODE = "INTERNAL_ERROR";

    @NonNull
    private final AguiAdapterConfig config;
    // ...
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class StreamRequest {

        private final RunAgentInput input;
        // threadId() and runId() delegate to input
    }
}
```

`StreamRequest`'s constructor is private, so only `parse` can create it and `stream` only accepts a `StreamRequest` — an unvalidated `RunAgentInput` can never reach the adapter. At the same time, the controller only sees this type from `codec` and never touches AG-UI classes (which ArchUnit forbids).

**1. `parse`: parse and validate the request body**

```java
// src/main/java/com/yoke/codec/AguiStreamCodec.java
    public StreamRequest parse(String body) {
        if (StrUtil.isBlank(body)) {
            throw new InvalidStreamRequestException("请求体不能为空");
        }
        RunAgentInput parsed = readInput(body);
        if (!SafeId.Validator.isSafe(parsed.getThreadId())) {
            throw new InvalidStreamRequestException("threadId 必须是 1~64 位的字母、数字或 _.-，且不能全是点");
        }
        if (StrUtil.isBlank(parsed.getRunId())) {
            throw new InvalidStreamRequestException("runId 不能为空");
        }

        List<AguiMessage> messages = parsed.getMessages();
        if (messages.isEmpty()) {
            throw new InvalidStreamRequestException("messages 不能为空");
        }
        AguiMessage last = messages.getLast();
        if (Objects.isNull(last) || !last.isUserMessage()) {
            throw new InvalidStreamRequestException("messages 的最后一条必须是 user 消息");
        }
        if (StrUtil.isBlank(last.getTextContent())) {
            throw new InvalidStreamRequestException("最后一条 user 消息必须有非空白的文本内容");
        }
        // Rebuild rather than reusing parsed: the adapter feeds all of messages to the Agent,
        // while history already lives in the state store and must not be fed again; client fields
        // such as tools and state must also be dropped. RunAgentInput is immutable, so use its builder.
        // Rebuild the message too, keeping only its text with a server-generated id: passing it through
        // verbatim lets client-supplied toolCalls/toolCallId turn into ToolUseBlocks in history, and
        // lets client-supplied ids become Msg ids in history.
        AguiMessage userMessage = AguiMessage.userMessage(UUID.randomUUID().toString(), last.getTextContent());
        RunAgentInput input = RunAgentInput.builder()
                .threadId(parsed.getThreadId())
                .runId(parsed.getRunId())
                .messages(List.of(userMessage))
                .build();
        return new StreamRequest(input);
    }

    /**
     * Parses into {@link RunAgentInput}. Its constructor requires non-null {@code threadId} and {@code runId},
     * throwing {@link NullPointerException} (wrapped by Jackson) when missing; normalize all failures to 400.
     */
    private RunAgentInput readInput(String body) {
        RunAgentInput parsed;
        try {
            parsed = JsonUtils.getJsonCodec().fromJson(body, RunAgentInput.class);
        } catch (RuntimeException e) {
            throw new InvalidStreamRequestException("请求体不是合法的 RunAgentInput（threadId、runId、messages 必填）", e);
        }
        if (Objects.isNull(parsed)) {
            throw new InvalidStreamRequestException("请求体不是合法的 JSON 对象");
        }
        return parsed;
    }
```

**2. `stream` and `encode`: run the adapter and encode each event as a single line of JSON**

```java
// src/main/java/com/yoke/codec/AguiStreamCodec.java
    /**
     * Runs the Agent through the adapter and encodes AG-UI events as SSE data text (one JSON line per event).
     * Does not close the Agent or recover from errors; both are the caller's responsibility.
     */
    public Flux<String> stream(ReActAgent agent, StreamRequest request, RuntimeContext context) {
        return new AguiAgentAdapter(agent, config)
                .run(request.input, context)
                .map(this::encode);
    }

    /**
     * Encodes out-of-adapter failures (Agent creation or event encoding errors) as error events;
     * the exception message is passed through verbatim and unredacted.
     * Failures during Agent execution are converted to {@code RUN_ERROR} by the adapter itself and never reach here.
     *
     * <p>By the time execution reaches this method, the request has already passed validation, so any failure is
     * strictly a server-side error. {@code code} is fixed to {@code INTERNAL_ERROR} rather than mirroring the
     * adapter's exception-type mapping (which tags a config-error {@code IllegalStateException} as invalid input).
     *
     * <p>If no event has been emitted yet, a {@code RUN_STARTED} is prepended so every stream starts with it;
     * unlike the adapter, it does not echo {@code input}. {@code emitRunFinishedAfterError} is not consulted and
     * no {@code RUN_FINISHED} is appended (Yoke disables it too). An already-started text message is not closed
     * with {@code TEXT_MESSAGE_END}; that only happens on mid-stream encoding failure, which is exceedingly rare.
     *
     * @param started whether at least one event has already been emitted
     */
    public Flux<String> encodeError(StreamRequest request, Throwable error, boolean started) {
        String message = Optional.ofNullable(error.getMessage())
                .filter(StrUtil::isNotBlank)
                .orElseGet(() -> error.getClass().getSimpleName());
        String runError = encode(new AguiEvent.RunError(request.threadId(), request.runId(), message, INTERNAL_ERROR_CODE));
        if (started) {
            return Flux.just(runError);
        }
        return Flux.just(encode(new AguiEvent.RunStarted(request.threadId(), request.runId())), runError);
    }

    /** encodeToJson prepends a leading space (so {@code data:} becomes {@code data: {...}}); trim it, as the SSE spec allows no space after the colon. */
    private String encode(AguiEvent event) {
        return encoder.encodeToJson(event).trim();
    }
```

Note that `encodeToJson` returns a string with **a leading space** (the library's comment explains it is there so Spring's `data:` combines with it to form `data: {...}`). We call `.trim()`, so on the wire each line is `data:{...}` with no space after the colon. The SSE specification allows omitting the space after the colon, and our tests assert this format.

**3. `encodeError`: turn out-of-stream exceptions into `RUN_ERROR`**

The adapter converts exceptions thrown during execution into `RUN_ERROR` itself, but it cannot catch failures that happen outside the adapter — such as `agentBuilder.build()` failing. `encodeError` is the fallback for those cases.

After reading the adapter's `errorEvents` and `mapErrorCode`, I decided where the fallback should match the adapter and where it should intentionally diverge:

- **Sequence: match the adapter.** When the adapter errors out before emitting any event, it emits `RUN_STARTED` first and then `RUN_ERROR`. When agent creation fails, nothing has been emitted yet, so we also prepend `RUN_STARTED`; clients can safely rely on every stream starting with it. The controller tracks whether any event has been emitted with an `AtomicBoolean` allocated inside `Flux.defer`, giving each subscription its own flag: if it lived outside `defer`, subscribing to the same `Flux` a second time (say, if retries are added later) would inherit `true` from the previous run and skip `RUN_STARTED`.
- **Error code: do not mirror verbatim.** I initially copied `mapErrorCode`, then switched back to a fixed `INTERNAL_ERROR`. The only failures that can reach this fallback are agent creation and encoding errors — after the request has already passed validation — so any failure here is strictly a server-side problem. Mirroring `mapErrorCode` would tag an `IllegalStateException` from a bad configuration as `INVALID_INPUT_ERROR`, making the client think its own request was invalid. The `TIMEOUT` and `INTERRUPTED` branches are unreachable on this path anyway.

A few other minor differences from the adapter are documented in the Javadoc: the synthetic `RUN_STARTED` does not echo `input`; `emitRunFinishedAfterError` is not read (Yoke configures it as `false`, so runtime behavior matches); and if encoding fails partway through a text message, `RUN_ERROR` follows `TEXT_MESSAGE_START` directly without a closing `TEXT_MESSAGE_END` — rare enough that we leave it unhandled.

The controller looks much the same as in [Lesson 01](01-core-and-streaming.md):

```java
// src/main/java/com/yoke/controller/ChatController.java
    @Override
    public Flux<ServerSentEvent<String>> stream(String body) {
        // Validation errors throw here, before the stream opens, producing HTTP 400 instead of an in-stream error
        AguiStreamCodec.StreamRequest request = aguiCodec.parse(body);

        return Flux.defer(() -> {
                    // Track whether any event has been emitted: if not (e.g., Agent creation fails),
                    // prepend RUN_STARTED. Allocated inside defer so each subscription gets fresh state.
                    AtomicBoolean started = new AtomicBoolean();
                    return Flux.using(
                                    agentBuilder::build,
                                    agent -> aguiCodec.stream(agent, request, contextOf(request.threadId())),
                                    ReActAgent::close)
                            .doOnNext(data -> started.set(true))
                            .onErrorResume(error -> {
                                log.warn("流式对话出错，threadId={}", request.threadId(), error);
                                return aguiCodec.encodeError(request, error, started.get());
                            });
                })
                .map(data -> ServerSentEvent.builder(data).build());
    }
```

It is the same `Flux.using` lifecycle: create, use, `close()`. The adapter does **not** close the agent for you (I checked both the adapter and protocol library: zero `close` calls), so this wrapper cannot be removed. `parse` runs synchronously before returning the `Flux` (outside `defer`), and validation failures throw `InvalidStreamRequestException` annotated with `@ResponseStatus(BAD_REQUEST)`, which Spring MVC turns into HTTP 400 — before any stream starts and without creating an agent.

The HTTP contract still lives in `ChatApi`:

```java
// src/main/java/com/yoke/api/ChatApi.java
    @PostMapping(path = "/stream",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<ServerSentEvent<String>> stream(@RequestBody String body);
```

Accepting the body as a `String` keeps every `io.agentscope` type out of `ChatApi`'s signature, so the ArchUnit rule from [Lesson 01](01-core-and-streaming.md) still holds.

Do not omit `consumes` — it is the easiest thing to miss when changing a parameter from `ChatRequest` to `String`. Previously, `@RequestBody ChatRequest` could only be handled by JSON converters, so the endpoint effectively accepted only JSON. Once the parameter becomes `String`, `StringHttpMessageConverter` accepts any media type, including `text/plain`. A `text/plain` POST is a CORS "simple request": the browser skips preflight, allowing any web page to use a user's browser to start a conversation against an intranet Yoke instance — burning tokens and writing into any session it chooses. Worse, `text/plain` without an explicit charset is decoded as ISO-8859-1, turning Chinese characters into garbled text. Adding `consumes` rejects all such requests with 415. On the response side, SSE emits only `data:` lines with no `event:` name; the event type lives in the JSON `type` field. `SseCharsetConfiguration` remains untouched and continues to append `charset=UTF-8` to `/api/chat/stream`.

## 5. Request Body and Validation

The request body is a standard AG-UI `RunAgentInput`. The minimal valid request (asking *"Introduce yourself in one sentence"*):

```json
{"threadId":"smoke-1","runId":"r1","messages":[{"id":"m1","role":"user","content":"用一句话介绍你自己"}]}
```

`Content-Type` must be `application/json`, otherwise the server returns 415 (see the end of Step 4). All other validation rules (any violation returns 400 before the stream is opened):

- **`threadId` is required and must satisfy `@SafeId`**: letters, digits, `_`, `.`, `-`, 1 to 64 characters, and not all dots. The adapter passes `threadId` straight through as `sessionId`, and Yoke's convention is for the state store to address sessions by `userId` and `sessionId`; without validation, values like `../x` could collide with another session (this branch uses in-memory storage, and the rule is put in place ahead of the storage backend in later lessons). The rule is defined once in the `SafeId` annotation in the `model` package: the sync endpoint's `ChatRequest.sessionId` uses the annotation, while the streaming endpoint's `threadId` bypasses Bean Validation and calls `SafeId.Validator.isSafe` directly. Because both endpoints share the same history, they must accept the same set of IDs — in the initial draft only streaming validated it, so a session created on `/api/chat` with `user:42` could not be continued on `/api/chat/stream`. When used as an annotation, `null` and blank values pass because sync `sessionId` is optional (blank is treated as omitted and creates a new session on the server). Also note that because `threadId` is parsed straight into `RunAgentInput`, Jackson coerces JSON numbers or booleans into strings (`123` becomes `"123"`), which satisfy the rule and are accepted; objects and arrays fail deserialization and return 400.
- **`runId` is required and must not be blank.** `RunAgentInput`'s constructor requires non-null `threadId` and `runId`, throwing `NullPointerException` (wrapped by Jackson) when omitted; `readInput` normalizes all parse failures into 400. Blank strings pass the constructor, so we check for blank explicitly. Standard AG-UI clients always send a `runId`, so the server does not generate one.
- **`messages` must not be empty**, and every message must have `id` and `role` (`AguiMessage`'s constructor requires both to be non-null). Jackson accepts a JSON `null` element (for example `"messages":[null]`), so we must null-check the last element before accessing it; otherwise it throws an NPE and returns 500.
- **The last message must be a `user` message with non-blank text.** Only plain-text `content` is supported for now; multimodal content blocks are unsupported and are rejected as having no text.

Once validation passes, `parse` keeps only **the last user message**, builds a fresh `RunAgentInput` for the adapter, and drops `tools`, `context`, `state`, `forwardedProps`, and `resume`. Why:

1. Conversation history lives in the state store (Yoke's convention: a new agent per request, history keyed by session in `AgentStateStore` — an in-memory implementation on this branch). The adapter converts **all** of `input.messages` into `Msg` instances and feeds them to the agent; forwarding the client's full transcript would duplicate history and let a client forge "things the assistant said."
2. Letting `tools` through would allow clients to attach tools to the agent; `state`, `forwardedProps`, and `resume` serve no purpose in Yoke, so dropping them keeps the surface minimal.
3. Even the last user message cannot be forwarded as-is: we extract only its text and reconstruct it with `AguiMessage.userMessage` and a server-generated `id`. `AguiMessage` also has `toolCalls` and `toolCallId` fields, and the adapter's `AguiMessageConverter` turns `toolCalls` into `ToolUseBlock`s inside the `USER` `Msg` written to history. If a client includes `toolCalls` on a user message, history ends up with a tool call that has no matching tool result: OpenAI-compatible APIs reject that with HTTP 400 ("tool_calls without a corresponding tool message"), permanently breaking every subsequent turn in that session. The same applies to `id`: an empty, oversized, or repeated client-supplied `id` would be saved verbatim as the `Msg` id in history.

I verified empirically how the adapter behaves when those fields are empty: empty lists and empty maps cause no errors (see the `RUN_STARTED` `input` echo in Section 6).

## 6. Observed Event Streams

Every sample below notes its source. Outputs from scripted models are the adapter-encoded JSON lines, one event per line; on the wire each line is prefixed with `data:`. Everywhere `...` appears, I elided repetitive lines or field values for brevity; everything else is verbatim.

> These outputs were recorded before item 3 in Section 5 was implemented. After that change, `input.messages[0].id` echoed in `RUN_STARTED` is a server-generated UUID rather than `m1` or `m-1` from the request; every other field is unchanged. The samples below were not re-recorded.

### Plain Text (Real Model)

Request: `{"threadId":"smoke-1","runId":"r1","messages":[{"id":"m1","role":"user","content":"用一句话介绍你自己"}]}` (*"Introduce yourself in one sentence"*). Events in order (blank lines between `data:` lines omitted here):

```
data:{"type":"RUN_STARTED","threadId":"smoke-1","runId":"r1","input":{"threadId":"smoke-1","runId":"r1","messages":[{"id":"m1","role":"user","content":"用一句话介绍你自己","toolCalls":[],"toolCallId":null,"textContent":"用一句话介绍你自己","userMessage":true,"assistantMessage":false,"systemMessage":false,"toolMessage":false}],"tools":[],"context":[],"state":{},"forwardedProps":{},"resume":[]}}
data:{"type":"TEXT_MESSAGE_START","threadId":"smoke-1","runId":"r1","messageId":"a204e2b6ee344cdd9a6366df784f048f-text","role":"assistant"}
data:{"type":"TEXT_MESSAGE_CONTENT","threadId":"smoke-1","runId":"r1","messageId":"a204e2b6ee344cdd9a6366df784f048f-text","delta":"我是"}
data:{"type":"TEXT_MESSAGE_CONTENT","threadId":"smoke-1","runId":"r1","messageId":"a204e2b6ee344cdd9a6366df784f048f-text","delta":"乐于"}
data:{"type":"TEXT_MESSAGE_CONTENT","threadId":"smoke-1","runId":"r1","messageId":"a204e2b6ee344cdd9a6366df784f048f-text","delta":"助人的 AI"}
... (7 more CONTENT events: " 助手，可以用", "简洁清晰", "的中文回答", "你的问题，也能", "帮你查实时", "天气", "。")
data:{"type":"TEXT_MESSAGE_END","threadId":"smoke-1","runId":"r1","messageId":"a204e2b6ee344cdd9a6366df784f048f-text"}
data:{"type":"CUSTOM","threadId":"smoke-1","runId":"r1","name":"token_usage","value":{"delta":{"inputTokens":378,"outputTokens":24,"cachedTokens":256,"cacheCreationTokens":0,"reasoningTokens":0,"toolUsePromptTokens":0,"totalTokens":402,"time":1.152},"cumulative":{...},"modelCall":{...}}}
data:{"type":"RUN_FINISHED","threadId":"smoke-1","runId":"r1"}
```

(I did not save the full `cumulative` and `modelCall` payloads from that live run, hence the ellipses; see the complete scripted-model sample below for their exact shape.)

A few observations: `messageId` has the form `<replyId>-text`; `RUN_STARTED`'s `input` echoes the request along with derived fields such as `textContent` and `userMessage`; `token_usage` arrives after `TEXT_MESSAGE_END` and before `RUN_FINISHED`; `RUN_FINISHED` carries only `threadId` and `runId`. `cachedTokens` is 256, meaning the request hit provider-side prompt caching (reported by the model service, not cached by Yoke).

### Weather Tool (Real Model)

Prompt: `"北京现在天气怎么样？"` (*"What is the weather in Beijing right now?"*). The real model split the tool arguments into tiny fragments:

```
(In every line below, the fixed "threadId":"smoke-2","runId":"r2" is omitted and replaced with ...)
data:{"type":"RUN_STARTED",...,"input":{...}}
data:{"type":"TOOL_CALL_START",...,"toolCallId":"call_00_uusrn99odoi536p4i3u70pnn","toolCallName":"get_weather"}
data:{"type":"TOOL_CALL_ARGS",...,"toolCallId":"call_00_uusrn99odoi536p4i3u70pnn","delta":"{"}
data:{"type":"TOOL_CALL_ARGS",...,"delta":"\""}
data:{"type":"TOOL_CALL_ARGS",...,"delta":"city"}
data:{"type":"TOOL_CALL_ARGS",...,"delta":"\""}
data:{"type":"TOOL_CALL_ARGS",...,"delta":": "}
data:{"type":"TOOL_CALL_ARGS",...,"delta":"\""}
data:{"type":"TOOL_CALL_ARGS",...,"delta":"北京"}
data:{"type":"TOOL_CALL_ARGS",...,"delta":"\""}
data:{"type":"TOOL_CALL_ARGS",...,"delta":"}"}
data:{"type":"TOOL_CALL_END",...,"toolCallId":"call_00_uusrn99odoi536p4i3u70pnn"}
data:{"type":"CUSTOM",...,"name":"token_usage","value":{...}}          <- 1st model call: totalTokens 432, reasoningTokens 14
data:{"type":"TOOL_CALL_RESULT",...,"toolCallId":"call_00_uusrn99odoi536p4i3u70pnn","content":"\"北京（中国 北京市）当前：晴，气温 12.3°C，体感 9.8°C，相对湿度 47%，风速 3.6 km/h，观测时间 2026-11-03T11:00（当地时间）。数据来自 Open-Meteo。\"","role":"tool","messageId":"<id>:<toolCallId>"}
data:{"type":"TEXT_MESSAGE_START",...}
data:{"type":"TEXT_MESSAGE_CONTENT",...}                              <- final reply from 2nd model call (several chunks)
data:{"type":"TEXT_MESSAGE_END",...}
data:{"type":"CUSTOM",...,"name":"token_usage","value":{...}}          <- delta totalTokens 614; cumulative inputTokens 886, outputTokens 160, totalTokens 1046
data:{"type":"RUN_FINISHED",...}
```

Two things stand out here: first, `TOOL_CALL_ARGS` chunks can be as small as a single quote character, so the client must reassemble them itself; second, one turn with two model calls produces two `token_usage` events, each carrying both per-call `delta` and running `cumulative` totals, so the server no longer needs to accumulate usage. `TOOL_CALL_RESULT`'s `content` is a **quoted string** — the tool's return string was serialized once more, matching what we saw in [Lesson 01](01-core-and-streaming.md).

### Tool Call (Scripted Model, Arguments Split in Two)

In `AguiStreamEventTests`, a scripted model calls a local `city_info` tool with no network access. Output (the `RUN_STARTED` `input` echo is shown in a later sample and omitted here):

```
{"type":"TOOL_CALL_START","threadId":"t-events","runId":"run-test","toolCallId":"call_1","toolCallName":"city_info"}
{"type":"TOOL_CALL_ARGS","threadId":"t-events","runId":"run-test","toolCallId":"call_1","delta":"{\"city\":\"北"}
{"type":"TOOL_CALL_ARGS","threadId":"t-events","runId":"run-test","toolCallId":"call_1","delta":"京\"}"}
{"type":"TOOL_CALL_END","threadId":"t-events","runId":"run-test","toolCallId":"call_1"}
{"type":"TOOL_CALL_RESULT","threadId":"t-events","runId":"run-test","toolCallId":"call_1","content":"\"北京：晴，25 度\"","role":"tool","messageId":"e65f1829a69b468e81673280d2967422:call_1"}
{"type":"TEXT_MESSAGE_START","threadId":"t-events","runId":"run-test","messageId":"6dd97e2a05484c98b305fd6cbf9eeed2-text","role":"assistant"}
{"type":"TEXT_MESSAGE_CONTENT","threadId":"t-events","runId":"run-test","messageId":"6dd97e2a05484c98b305fd6cbf9eeed2-text","delta":"北京晴"}
{"type":"TEXT_MESSAGE_END","threadId":"t-events","runId":"run-test","messageId":"6dd97e2a05484c98b305fd6cbf9eeed2-text"}
{"type":"RUN_FINISHED","threadId":"t-events","runId":"run-test"}
```

Also, when a model returns a complete tool call in one shot (unchunked), the events I observed on the scripted model were `TOOL_CALL_START`, `TOOL_CALL_END`, and `TOOL_CALL_RESULT` — with **no** `TOOL_CALL_ARGS`. So `TOOL_CALL_ARGS` does not appear for every tool call, and clients must not rely on it.

### `hint` (Scripted Model)

In tests, a mocked agent emits a `HintBlockEvent` (*"Approaching maximum iteration limit"*), which `HintEventConverter` turns into:

```
{"type":"RUN_STARTED","threadId":"s-1","runId":"run-test","input":{"threadId":"s-1","runId":"run-test","messages":[{"id":"m-1","role":"user","content":"hi","toolCalls":[],"toolCallId":null,"textContent":"hi","userMessage":true,"assistantMessage":false,"systemMessage":false,"toolMessage":false}],"tools":[],"context":[],"state":{},"forwardedProps":{},"resume":[]}}
{"type":"CUSTOM","threadId":"s-1","runId":"run-test","name":"hint","value":{"source":"iteration","text":"已接近最大迭代次数"}}
{"type":"RUN_FINISHED","threadId":"s-1","runId":"run-test"}
```

### `RUN_ERROR` (Scripted Model, Real Agent)

When the scripted model stream throws `IllegalStateException("模型服务不可用")` (*"Model service unavailable"*), running through a real `ReActAgent` and the adapter produces:

```
{"type":"RUN_STARTED","threadId":"t-events","runId":"run-test","input":{"threadId":"t-events","runId":"run-test","messages":[{"id":"m-1","role":"user","content":"你好","toolCalls":[],"toolCallId":null,"textContent":"你好","userMessage":true,"assistantMessage":false,"systemMessage":false,"toolMessage":false}],"tools":[],"context":[],"state":{},"forwardedProps":{},"resume":[]}}
{"type":"RUN_ERROR","threadId":"t-events","runId":"run-test","message":"模型服务不可用","code":"INVALID_INPUT_ERROR","timestamp":1793675253304}
```

No `RUN_FINISHED` follows, and the HTTP status is still 200. Notice `code` comes from the adapter's exception-type mapping: both `IllegalArgumentException` and `IllegalStateException` map to `INVALID_INPUT_ERROR`, timeouts map to `TIMEOUT_ERROR`, thread interruption maps to `INTERRUPTED_ERROR`, and everything else maps to `INTERNAL_ERROR` (from reading the source; only the case above was exercised in tests). Here a model-service outage gets tagged as "invalid input" — more on this in Known Limitations below. Our own fallback (`encodeError`) does not use that mapping: an `IllegalStateException` thrown while creating the agent comes out as `INTERNAL_ERROR`, with the same `RUN_STARTED`, `RUN_ERROR` sequence.

### Plain-Text Stream on Scripted Model (Full `RUN_STARTED` Echo)

To show the full shape of `RUN_STARTED`'s `input` echo and `token_usage`, here is a complete scripted-model run (three text deltas, with usage attached to the final model call):

```
{"type":"RUN_STARTED","threadId":"t-events","runId":"run-test","input":{"threadId":"t-events","runId":"run-test","messages":[{"id":"m-1","role":"user","content":"你好","toolCalls":[],"toolCallId":null,"textContent":"你好","userMessage":true,"assistantMessage":false,"systemMessage":false,"toolMessage":false}],"tools":[],"context":[],"state":{},"forwardedProps":{},"resume":[]}}
{"type":"TEXT_MESSAGE_START","threadId":"t-events","runId":"run-test","messageId":"268ee95d732a49adbd08b7dbb4953a5d-text","role":"assistant"}
{"type":"TEXT_MESSAGE_CONTENT","threadId":"t-events","runId":"run-test","messageId":"268ee95d732a49adbd08b7dbb4953a5d-text","delta":"你"}
{"type":"TEXT_MESSAGE_CONTENT","threadId":"t-events","runId":"run-test","messageId":"268ee95d732a49adbd08b7dbb4953a5d-text","delta":"好"}
{"type":"TEXT_MESSAGE_CONTENT","threadId":"t-events","runId":"run-test","messageId":"268ee95d732a49adbd08b7dbb4953a5d-text","delta":"呀"}
{"type":"TEXT_MESSAGE_END","threadId":"t-events","runId":"run-test","messageId":"268ee95d732a49adbd08b7dbb4953a5d-text"}
{"type":"CUSTOM","threadId":"t-events","runId":"run-test","name":"token_usage","value":{"delta":{"inputTokens":10,"outputTokens":3,"cachedTokens":0,"cacheCreationTokens":0,"reasoningTokens":0,"toolUsePromptTokens":0,"totalTokens":13,"time":0.0},"cumulative":{"inputTokens":10,"outputTokens":3,"cachedTokens":0,"cacheCreationTokens":0,"reasoningTokens":0,"toolUsePromptTokens":0,"totalTokens":13,"time":0.0},"modelCall":{"replyId":"268ee95d732a49adbd08b7dbb4953a5d"}}}
{"type":"RUN_FINISHED","threadId":"t-events","runId":"run-test"}
```

`input.messages` has only one entry — the direct result of the server taking only the last user message. `tools`, `context`, `state`, `forwardedProps`, and `resume` are all empty.

### Invalid Requests (Real Model)

- `threadId` set to `../x`: HTTP 400;
- Last message `role` set to `assistant`: HTTP 400.

Both return Spring's default error JSON; the response body does **not** tell the caller which specific field failed (`InvalidStreamRequestException`'s message stays in the exception and is not written into the response body).

### Continuing a Conversation and Shared History Across Endpoints (Real Model)

Sending a second request with the same `threadId` (`smoke-1`) asking `"我上一个问题是什么？"` (*"What was my previous question?"*) returned *"Your previous question was: 'Introduce yourself in one sentence'"*. Calling the synchronous endpoint `/api/chat` with `sessionId` set to `smoke-1` and asking `"重复一下我最早问你的那句话"` (*"Repeat the very first thing I asked you"*) answered accurately as well. Both streaming and synchronous endpoints share the exact same history: `threadId` is `sessionId`.

## 7. Why Not Use the Official AG-UI Starter

AgentScope also ships `agentscope-agui-spring-boot-starter`, which gives you a `POST /agui/run` endpoint out of the box. Convenient — yet our evaluation across all protocol starters reaches the same conclusion: pull in none of them, AG-UI included. Point by point (from reading the AgentScope source code and testing in a sandbox):

1. **No authentication.** As soon as the starter is on the classpath, `AguiRestController` is exposed; in the sandbox, a request with no credentials returned 200 and invoked the model.
2. **Who closes the agent.** Neither the adapter nor the protocol library contains any `close()` call, and checking the starter source confirmed none there either. Yoke creates an agent per request and relies on `Flux.using` to guarantee cleanup; the starter does not do this for you (I did not exhaustively verify every detail of the starter's own agent lifecycle).
3. **`server-side-memory` conflicts with our state store.** The starter's `serverSideMemory` switch defaults to `false`; when enabled, it keeps agent instances in **in-process memory** keyed by `threadId` (per the property Javadoc: up to 1,000 sessions, evicted after 30 minutes of inactivity by default). Yoke stores history in its own `AgentStateStore` (in-memory on this branch, switched to Redis in later lessons) isolated by session — running two competing sources of truth only invites trouble.
4. **`threadId` is used directly as `sessionId`, unvalidated, bypassing `@SafeId`.** Verified in a later-lesson sandbox: `../../etc/x` was accepted verbatim, and you cannot add `@SafeId` to that controller.
5. **`runTimeout` is never read.** As noted earlier, this is not just a starter issue — it is the current state of the entire AgentScope `agui` library.

So the decision here is to depend only on the protocol library and write our own controller, keeping authentication hooks, validation, and agent creation/closing in our own hands. To be clear: Yoke itself still has **no authentication system**, so this new endpoint is unauthenticated just like `/api/chat`. Writing our own controller does not magically add authentication; it simply avoids stacking another pre-baked unauthenticated endpoint on top.

## 8. Changes to Boundary Constraints

`ChatEvent` (the sealed event hierarchy in `model`) and `EventCodec` have been deleted, along with `EventCodecTests`. `MessageCodec` remains for the synchronous endpoint. The four existing rules in `ArchitectureTests` stay unchanged, and two new ones are added:

```java
// src/test/java/com/yoke/ArchitectureTests.java
    @ArchTest
    static final ArchRule AGUI协议类型只能出现在codec和config里 = noClasses()
            .that().resideOutsideOfPackages("com.yoke.codec..", "com.yoke.config..")
            .should().dependOnClassesThat().resideInAPackage("io.agentscope.core.agui..");

    @ArchTest
    static final ArchRule config只能依赖适配器配置这几个AGUI类型 = noClasses()
            .that().resideInAPackage("com.yoke.config..")
            .should().dependOnClassesThat(AGUI_OUTSIDE_CONFIG_ALLOWED_LIST);
```

The first rule states that AG-UI protocol types may appear only in `codec` and `config`. The second tightens `config` further: only `AguiAdapterConfig` and its `Builder` are permitted there, via the `CONFIG_AGUI_ALLOWED` allowlist. In testing, `AguiConfiguration` needed only those two — `AgentEventConverter` did not need to be allowed, so it was left out.

The controller's allowlist **did not grow**: adapter creation and execution are encapsulated inside `codec`, so the controller still depends only on `ReActAgent`, `ReActAgent.Builder`, and `RuntimeContext`. The `api` and `model` packages remain completely free of `io.agentscope`.

## 9. Known Limitations

- **Concurrent requests for the same session are not serialized.** With one agent instance per request, an instance's internal execution gate no longer coordinates with other instances; callers must ensure only one request is in flight per session at a time. Same as in [Lesson 01](01-core-and-streaming.md).
- **`RUN_ERROR`'s `message` is the raw, unredacted exception message.** Do not display it directly to end users.
- **Misleading error codes.** The adapter maps `IllegalStateException` to `INVALID_INPUT_ERROR`, which is the wrong label for a model-service outage. This happens on the adapter path and we cannot change it; failures outside the adapter (our fallback path) are always `INTERNAL_ERROR`. As a result, the exact same `IllegalStateException` yields `INVALID_INPUT_ERROR` when thrown mid-run and `INTERNAL_ERROR` when thrown during agent creation.
- **Mid-encoding failures do not emit `TEXT_MESSAGE_END`.** If encoding fails after a text message has already started, the fallback emits only `RUN_ERROR`.
- **`TOOL_CALL_ARGS` appears only when the model streams arguments in fragments.** When the scripted model returns a complete tool call in one piece, no `TOOL_CALL_ARGS` event is emitted.
- **Plain-text `content` only.** Multimodal content blocks are rejected.
- **`runTimeout` has no effect.** Nothing in AgentScope reads it, so there is no execution-time guard.
- **Persistence of partial turns on cancellation is untested.** I only verified that cancelling the subscription closes the agent; whether partially generated output is written to history depends on the framework's save timing and is **unverified**.
- **`/api/chat`'s `sessionId` now also goes through `@SafeId`.** Non-blank values like `user:42` that used to be accepted now return 400, so legacy sessions created with such IDs can no longer be accessed via the synchronous endpoint. A blank `sessionId` still starts a new session.
- **Multimodal content is discarded.** The last user message is reconstructed from its text only; if multimodal support is added later, this code will have to change too.
- **`threadId` is now required.** The old endpoint created a new session when `sessionId` was omitted; AG-UI expects the client to generate `threadId`, and omitting it returns 400.
- **Frontend compatibility is unverified.** I have not connected a real AG-UI frontend client to this endpoint — only event fields and ordering were verified.

## 10. Test Coverage

The full suite has 76 tests using stub models with no network access, and `./gradlew build` is green. Tests relevant to this lesson:

- `AguiStreamCodecTests`: Request parsing and validation. Valid requests; rejection when `runId` is missing, `null`, empty, or blank; invalid JSON and empty body; missing or empty `messages`; `null` element inside `messages`; last message not `user`; last `user` message without text; message missing `id` or `role`; a set of illegal `threadId` values (missing, empty, containing spaces, containing slashes, `../x`, all dots, Chinese characters, 65 characters long, JSON object type); boundary values for valid `threadId`s. Plus one wiring check: the adapter config's `toolMergeMode` is `AGENT_ONLY`.
- `AguiStreamEventTests`: Real `ReActAgent` with a scripted model verifying adapter output. Plain-text sequence (including concatenating `delta`s to form the full reply), encoded output has no leading space and is a single line, tool-call sequence (fragmented arguments), cumulative totals in `CUSTOM token_usage`, and model failure ending with `RUN_ERROR` without `RUN_FINISHED`.
- `ChatControllerTests`: Event ordering and termination; forwarding only the last user message to the agent; forged `toolCalls` and `id` on a user message never reach the agent (the `Msg` delivered to the agent has no `ToolUseBlock` and its id is not the client-supplied one); invalid request throws without creating an agent; missing `runId` throws without creating an agent; agent closed on normal completion; mid-stream error pushes `RUN_ERROR` and closes the agent; agent creation failure prepends `RUN_STARTED` and finishes with `RUN_ERROR` (`code` = `INTERNAL_ERROR`); re-subscribing to the same `Flux` starts from `RUN_STARTED` every time; `hint` converted to `CUSTOM`; agent closed on cancellation.
- `ChatControllerWebTests`: Under MockMvc, a batch of invalid request bodies all return 400 without creating an agent; `text/plain` request body returns 415 without creating an agent; invalid `sessionId` values on the synchronous endpoint (`user:42`, `a/b`, `../x`, all dots, spaces, Chinese characters, 65 characters) return 400; response contains only `data:` lines with no `event:`; `Content-Type` includes `charset=UTF-8`.
- `ChatHistoryTests`: Real agent with a fake model that records incoming messages. Following a streaming call, both the next streaming turn with the same `threadId` and a call to the synchronous endpoint see the previous turn, while different sessions stay isolated; the server feeds only the last user message while history comes from the state store; when the model throws, the stream terminates with `RUN_ERROR`.
- `ArchitectureTests`: The rules from Section 8.

**Mutation checks** (deliberately breaking the implementation to see which tests turn red, then reverting and confirming everything passes again):

| Mutation | Tests Turned Red |
| --- | --- |
| Remove `HintEventConverter` registration | `ChatControllerTests` hint-to-`CUSTOM` test (1 test) |
| Change `threadId` validation to a null check only | `AguiStreamCodecTests` illegal-`threadId` test, `ChatControllerWebTests` invalid-body 400 test (2 tests) |
| Feed the entire client `messages` list to the adapter | `ChatControllerTests` "last message only" test, `ChatHistoryTests` "feed last message only" test (2 tests) |
| Forward the last user message verbatim without rebuilding | `ChatControllerTests` "forged tool calls and message ID do not reach agent" test (ran only this 1 test, not the full suite) |
| Move `started` outside `defer` (shared across subscriptions) | `ChatControllerTests` "re-subscribing starts from RUN_STARTED every time" test (ran only this 1 test, not the full suite) |

## 11. What We Learned

1. SSE is the transport; AG-UI is the contract. A homegrown event table leaves you with a protocol only your own team understands and a translation layer you have to maintain forever; adopting a public contract lets frontends use existing clients.
2. Integrating the official adapter takes four steps: depend only on `agentscope-extensions-agui`, configure `AguiAdapterConfig`, write an `AgentEventConverter` for hints, and use `AguiStreamCodec` to parse requests and encode events. The controller's `Flux.using` agent lifecycle stays unchanged.
3. Old and new events are not a one-to-one mapping: `done` and the repeated final text are gone, usage moves to `CUSTOM token_usage`, `sessionId` comes from the request's `threadId`, `RUN_FINISHED` and `RUN_ERROR` are mutually exclusive, and errors still travel in-stream over HTTP 200.
4. Client input must be tightened: accept only `application/json` (a `String` parameter otherwise accepts anything, and `text/plain` skips CORS preflight); validate `threadId` with the same `SafeId` rule as sync `sessionId`; keep only the last user message, reconstructed from text alone with a server-generated `id`; drop `tools` and other client fields, backed up by `AGENT_ONLY` on the adapter; and fail with 400 before opening the stream.
5. Hand-written fallbacks should match the official adapter's event sequence (prepending `RUN_STARTED`) so clients do not have to handle two protocols, while setting error codes based on the actual path: once validation has passed, fallback errors are always `INTERNAL_ERROR`.
6. Skip the official starter: it exposes a ready-made, unauthenticated endpoint that bypasses your validation. Pulling in only the library and writing your own controller keeps every boundary guarded by ArchUnit.

## References

- AgentScope AG-UI Manual: [https://java.agentscope.io/v2/zh/integration/protocol/agui](https://java.agentscope.io/v2/zh/integration/protocol/agui)
- AG-UI Events Documentation: [https://docs.ag-ui.com/concepts/events](https://docs.ag-ui.com/concepts/events)
- AG-UI Introduction: [https://docs.ag-ui.com/quickstart/introduction](https://docs.ag-ui.com/quickstart/introduction)
- Official Examples: [https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/agui](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/agui)
- This Repository: [https://github.com/sinabs/spring-agent-scope](https://github.com/sinabs/spring-agent-scope)

---

[← Previous: Lesson 01 — Core & Streaming](01-core-and-streaming.md) | [Back to README](../../README.md) | [Next: Lesson 02 — Harness Layer →](02-harness-engineering.md)
