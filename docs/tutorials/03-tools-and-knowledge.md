# Yoke in Practice 03: Tools & Knowledge — Giving an Agent Hands and a Bookshelf (Spring Boot 4.1 + AgentScope 2.0)

- Can your agent only chat right now? When you want it to do math, tell the time, look up a user's own notes, or answer questions from your project documentation, how do you wire those capabilities in?
- The hard part is not wiring them in—it is doing so without wiring in vulnerabilities. Let the model fill in the user ID and it can read someone else's notes; build a calculator with `eval` and a single prompt turns into code execution; every external service you connect adds another place to be attacked.
- In this lesson we equip Yoke with a calculator, a clock, per-user notes, knowledge-base retrieval, external MCP servers, and sub-agents that split up work. Every piece was exercised against a real model, and we hit several subtle traps along the way: when an external MCP server's tool is not declared read-only, calling it silently ends the entire turn with an empty reply and no error; we disabled web tools, yet sub-agents re-enable them on their own while tests that only check the main agent stay green; when the knowledge base is queried multiple times, the model's citation numbers no longer match their sources.
- By the end you will take away: how to write a tool and safely pass who the current user is to it; how to turn a knowledge base into a model-callable retrieval tool with reliable citations; and how to pin down the exact set of tools the model can see with tests so nothing sneaks in unnoticed.

> All code in this lesson comes from the Yoke repository (Spring Boot 4.1.2, AgentScope Java 2.0.4, JDK 25, Gradle, single-module). In Section 9 ("Local Demo"), the calculation, typed-injection, and retrieval groups are real outputs from a **real model**. The two MCP groups and the tests referenced across chapters use a scripted stub model (`ScriptedModel`: first returns a tool call, then returns a single sentence after the tool result comes back), which proves that the tool really ran, its result was fed back, events were really pushed, and the permission boundaries genuinely hold. *(Note: Prompts, error messages, and the built-in knowledge docs in the repository are written in Chinese; they are translated into English in snippets and demo outputs below for readability unless the Chinese wording itself is under discussion.)*

At the end of Lesson 02, Yoke had production boundaries: Redis sessions, compaction, middleware, and assembly-time lockdown that turned off file, shell, web, and sub-agent tools plus denied the read-side memory and session tools—leaving the model with only 4 tools (`get_weather`, `memory_save`, `load_skill_through_path`, `wait_async_results`). The trade-off is that it can barely do anything besides chat. This lesson gives it two things—**hands** (tools) and a **bookshelf** (knowledge base)—and answers an unavoidable question: every capability you open adds attack surface and another permission boundary, so how do you add them without giving up security?

What this lesson builds maps one-to-one to the sections below:

1. **Tool system**: how to turn a Java method into a tool the model can call, what to write in `description`, and how to make network calls inside a tool without stalling other requests;
2. **Business context**: how to let a tool know who the current user is without letting the model touch it (typed injection);
3. **`calculate`**: how to build a safe calculator without `eval`;
4. **`retrieve`**: how to turn a knowledge base into a model-callable retrieval tool on a single channel, and how to design citation IDs so they never collide;
5. **Inside retrieval**: how to layer keyword, vector, and fusion retrieval, what happens when the embedding service goes down, and how to integrate Volcengine Ark's embedding model;
6. **MCP**: how to connect external MCP servers while holding the security boundary (HTTP transports only, read-only tools only);
7. **Sub-agents**: how to turn back on the sub-agents we disabled in Lesson 02, how to declare them, how to restrict their permissions, and how to block ID collisions;
8. **Tool inventory**: how to pin down the exact set of tools visible to the model with tests.

## 1. Tool System: Turning a Java Method into a Model-Callable Tool

Goal for this section: let the agent do arithmetic, tell the time, and list the current user's notes. Each capability is just an ordinary Java method—first let's see how the framework turns it into a tool the model can invoke.

In AgentScope, a tool is simply a method annotated with `@Tool`. `Toolkit.registerTool(obj)` scans the methods declared on that object and registers each `@Tool` method as a tool (source: `Toolkit.registerTool`, which iterates over `clazz.getDeclaredMethods()`, so it **only scans methods declared on that class itself**—inherited methods do not count).

Every attribute of `@Tool` and `@ToolParam` in the framework source looks like this:

```java
public @interface Tool {
    String name() default "";                 // Tool name; defaults to method name, snake_case recommended
    String description() default "";          // Sent to the model; drives when it decides to call the tool
    boolean strict() default false;           // Strict schema mode for models that enforce argument structure strictly
    boolean readOnly() default false;         // Read-only, no side effects; auto-approved in exploratory permission modes
    boolean concurrencySafe() default true;   // Safe to run concurrently with itself; serialized within a batch when false
    boolean externalTool() default false;     // Executed outside the framework; returned to caller as TOOL_SUSPENDED
    boolean stateInjected() default false;    // Injects AgentState; excluded from tool schema
    boolean returnDirect() default false;     // Returns tool output directly as the final reply without another model turn
    String[] dangerousFiles() default {};     // Extra sensitive filenames (empty uses defaults); calls require explicit approval
    String[] dangerousDirectories() default {};  // Extra sensitive directory names, same as above
    Class<? extends ToolResultConverter> converter() default DefaultToolResultConverter.class;  // Converts return value to result blocks
}

public @interface ToolParam {
    String name();                            // Required: Java does not keep parameter names by default; don't rely on -parameters
    boolean required() default true;          // Required by default; omitted optional params pass null (objects) or defaults (primitives)
    String description() default "";          // Parameter description sent to the model
}
```

Attributes Yoke actually uses:

- `@Tool`: `name`, `description`
- `@ToolParam`: `name`, `description`, plus `required = false` for optional parameters

The remaining attributes are not used in this lesson, so their behavior has not been verified. Taking `get_current_time` in `ChatTools` as an example:

```java
// src/main/java/com/yoke/tool/ChatTools.java
@Tool(name = "get_current_time",
        description = "Call when the user asks what time it is, today's date, or day of the week, "
                + "or when the current date is needed to answer. "
                + "The model does not know the current time—do not guess. Returns date-time with timezone offset.")
public String getCurrentTime(
        @ToolParam(name = "timezone", required = false,
                description = "IANA timezone name such as Asia/Shanghai or America/New_York; defaults to UTC when omitted") String timezone) {
```

**Write "when to use it" in `description`, not a feature list.**

The model decides whether to call a tool from this text. Writing "Calculator" is far worse than writing "Call when the user needs arithmetic (+, -, *, /), prices, ratios, or number checks; do not do mental math on large numbers or decimals." The latter tells the model both when to call the tool and when not to trust itself. `calculate`'s description also says "Returns the reason on invalid expressions; fix the expression and retry," because we return errors **as text** rather than throwing exceptions: given a clear error message, the model can correct its input and try again (see the actual output in Section 3).

### Making Network Calls Inside a Tool Without Blocking Other Requests

`retrieve` may trigger an HTTP call (to an embedding service), and `RestClient` is blocking. This subsection answers a practical question: if a tool makes a blocking call, will it stall the service?

First, separate two concepts that are easy to conflate—they are not mutually exclusive:

- **Tool method return type**: only decides how the framework collects the result. `ToolMethodInvoker.invokeAsync` branches three ways—`CompletableFuture`, `Mono`, and everything else treated as synchronous and wrapped in `Mono.fromCallable`. Both `String` and `Mono<String>` work. `retrieve` returns `Mono<String>` simply because `RetrievePort.retrieve` already returns a `Mono`, so the tool returns it directly instead of calling `block()` in the middle. The return type only says "the value arrives later"; it says nothing about which thread runs the code.
- **Which thread runs the blocking call**: returning a `Mono` does not make blocking code inside it non-blocking. A `Mono` is just a recipe—blocking code inside runs on whichever thread subscribes to it. To move it to another thread, you need an explicit `subscribeOn`.

```java
// src/main/java/com/yoke/tool/RetrieveTool.java: return the Mono from RetrievePort directly, no block()
public Mono<String> retrieve(
        @ToolParam(name = "query", description = "...") String query,
        @ToolParam(name = "top_k", required = false, description = "...") Integer topK) {
    // ...
    return port.retrieve(trimmed, limit).map(RetrieveTool::format)
            .onErrorResume(error -> { /* log full details, return a generic hint to the model */ });
}

// src/main/java/com/yoke/knowledge/embed/OpenAiEmbeddingClient.java: blocking HTTP lives here; subscribeOn does the actual isolation
@Override
public Mono<List<double[]>> embed(List<String> texts) {
    return Mono.fromCallable(() -> request(texts)).subscribeOn(Schedulers.boundedElastic());
}
```

So whether blocking code inside a tool ties up a request thread depends on the second point, not the return type. I ran a controlled experiment:

- In a throwaway test, issued the request from a virtual thread named `req-virtual` to simulate Tomcat's request thread;
- Had the scripted model invoke the real `RetrieveTool` and `VectorRetrievePort`, swapping only the embedding client for a fake;
- Recorded the current thread name and whether it was a virtual thread inside the fake client's blocking code;
- Tested both "with `subscribeOn(boundedElastic)`" and "without it".

One retrieval triggers two embedding calls: first embedding all passages to build the index, then embedding the query. That gives two thread observations per variant:

| Variant | Index-build thread | Query-embedding thread | Virtual thread? |
| --- | --- | --- | --- |
| With `subscribeOn` | `boundedElastic-1` | `boundedElastic-3` | Neither |
| Without `subscribeOn` | `boundedElastic-2` | `boundedElastic-2` | Neither |

The trailing number is just a worker ID in the elastic pool—which worker picks up a task is arbitrary, so landing on two different numbers (`-1` and `-3`) vs the same number (`-2`) means nothing. What matters is the prefix: all four recordings are `boundedElastic-*`, and none is `req-virtual`. Neither variant ran its blocking code on the request thread. That shows the framework already executes tool methods on the bounded elastic pool, so along the tool path `subscribeOn` made no difference.

Why keep it anyway? Because "blocking code never runs on the request thread" is currently guaranteed by the framework's internal scheduling, not by the client itself. By convention, a client that returns a `Mono` should isolate its own blocking I/O—otherwise the day someone subscribes to it elsewhere (say, warming up the index at startup) or the framework switches to invoking tools on the caller thread, the block lands on the caller. The cost of keeping it is a single extra thread hop, so I kept it.

The bounded elastic pool has a thread cap, so blocking calls must also have time bounds: `RestClient` is configured with a 5-second connect timeout and a 15-second read timeout (Section 5). If the embedding service hangs, a single call holds a thread for at most 15 seconds.

### Tool Groups: Not Used in This Lesson

`Toolkit` also supports tool groups (`createToolGroup`, `updateToolGroups`, etc., for dynamically enabling batches of tools per scenario). Yoke does not use them; I only confirmed in the source that those methods exist and **have not verified their behavior**.

## 2. Business Context: Letting a Tool Know Who the Current User Is Without Letting the Model Touch It

To answer "my notes", `list_my_notes` needs to know who "I" am. The most intuitive approach is to let the model pass `userId` as a tool parameter, which hands identity over to the model: prompt injection—or a plain hallucination—lets it read someone else's notes.

AgentScope solves this with **typed injection**: parameters on a tool method that do **not** carry `@ToolParam` are not populated from the model's arguments; the framework resolves them by parameter type. Its own built-in types (`RuntimeContext`, `Agent`, `AgentState`, `ToolEmitter`) are supplied directly. For any other parameter, `ToolMethodInvoker.isUserContextPojo` decides whether it is an application context object—if so, it fetches it by type via `RuntimeContext.get(Class)`; otherwise it treats it as a model argument. Note that this checks the **method parameter type**, not fields on a class. Here is `isUserContextPojo` from the source (with exception handling trimmed):

```java
private boolean isUserContextPojo(Parameter param) {
    if (param.getAnnotation(ToolParam.class) != null) {
        return false;                       // Annotated with @ToolParam: explicitly declared as a model argument
    }
    Class<?> type = param.getType();
    if (type.isPrimitive()) {
        return false;                       // Primitive type: always a model argument
    }
    if (ContentBlock.class.isAssignableFrom(type) || type == Msg.class) {
        return false;                       // Framework message types
    }
    String packageName = type.getPackage() != null ? type.getPackage().getName() : "";
    if (packageName.startsWith("java.") || packageName.startsWith("javax.")) {
        return false;                       // Standard types such as String, List, Map
    }
    return true;                            // Anything else is treated as an app-supplied context object
}
```

It works by exclusion: only parameters that pass all four checks return `true`.

`list_my_notes`'s `UserContext user` passes all four, so it is injected by type from `RuntimeContext`; `limit` on the same method carries `@ToolParam`, so it is excluded at the first check and comes from the model. Because there is no allowlist, any custom type without `@ToolParam` is handled this way—and if you forget to put it into `RuntimeContext`, the tool silently receives `null` with no exception. The tool must check for `null` itself:

```java
// src/main/java/com/yoke/model/UserContext.java
public record UserContext(String userId) { }

// src/main/java/com/yoke/tool/ChatTools.java
@Tool(name = "list_my_notes", description = "Call when the user asks for 'my notes'... Returns only the current user's notes; no user parameter is needed or accepted.")
public String listMyNotes(
        UserContext user,   // No @ToolParam: injected by type from RuntimeContext
        @ToolParam(name = "limit", required = false, description = "Maximum number of notes to return; default 5, cap 20") Integer limit) {
    if (Objects.isNull(user) || StrUtil.isBlank(user.userId())) {
        return "Cannot determine the current user; refused to return notes.";   // Fail closed, never fall back to a default user
    }
```

The controller puts `UserContext` into `RuntimeContext`:

```java
// src/main/java/com/yoke/controller/ChatController.java
return RuntimeContext.builder()
        .userId(userId)
        .sessionId(sessionId)
        .put(UserContext.class, new UserContext(userId))
        .build();
```

Three guarantees must hold: the model cannot see the parameter, the model cannot forge it, and missing context fails closed instead of falling back to a default user. All three are covered by unit tests:

- **Invisible to the model**: `ChatToolsTests` asserts that `list_my_notes`'s schema contains only `limit` and no `userId`;
- **Unforgeable**: in `ToolConversationTests`, the model deliberately slips in `userId=default`, yet the tool still receives `alice` from `RuntimeContext`;
- **Fail closed when missing**: in `ChatToolsTests`, when no `UserContext` is placed in the context, the tool refuses instead of falling back to `default`.

Every one of these was reverse-verified: breaking the corresponding production code turns the test red. In addition, `SubagentContextTests` verifies that calling `list_my_notes` from inside a sub-agent still receives the originating user.

> Note that this only stops **the model** from forging `userId`. `userId` itself is still self-reported by the HTTP caller (there is no authentication yet)—the same limitation carried over from Lessons 01 and 02 and documented in `ChatApi`.

## 3. `calculate`: Building a Safe Calculator

Goal for this section: have the model invoke a calculator for arithmetic instead of doing mental math. Models easily slip on large numbers or decimals; when a user asks for "3.5 times 4 divided by 7", code should compute the exact value and hand it back to the model to present. The hard part is the evaluator itself: `calculate`'s input comes from the model, whose input can come from end users or even external web pages. Any evaluator that can execute code (a script engine, `eval`, or an expression language) hands over code execution. So we keep the grammar small enough that there is nothing to abuse:

```
expr   := term (('+' | '-') term)*
term   := factor (('*' | '/') factor)*
factor := ('+' | '-') factor | number | '(' expr ')'
```

No variables, no functions, no exponentiation. `ExpressionEvaluator` evaluates using `BigDecimal` (`0.1 + 0.2` yields `0.3`) and enforces four guardrails: max expression length of 200 characters, max nesting depth of 32 for parentheses and unary signs, max 30 characters per number, and an explicit error on division by zero. Omitting exponentiation also keeps result digit count within the order of magnitude of the input—nothing like `9^9^9` can blow up memory. Here are the limits and division-by-zero check in code:

```java
// src/main/java/com/yoke/tool/ExpressionEvaluator.java
public static final int MAX_LENGTH = 200;          // Maximum expression length
static final int MAX_DEPTH = 32;                   // Maximum nesting depth for parentheses and unary signs
static final int MAX_NUMBER_LENGTH = 30;           // Maximum length of a single number

private BigDecimal term() {
    BigDecimal value = factor();
    while (true) {
        skipSpaces();
        if (accept('*')) {
            value = value.multiply(factor());
        } else if (accept('/')) {
            BigDecimal divisor = factor();
            if (divisor.signum() == 0) {
                throw new InvalidExpressionException("Division by zero is not allowed");
            }
            value = value.divide(divisor, DIVISION_PRECISION);
        } else {
            return value;
        }
    }
}

/** Increments depth on every parenthesis or unary sign; rejects immediately above the cap. */
private BigDecimal enter(Supplier<BigDecimal> rule) {
    if (++depth > MAX_DEPTH) {
        throw new InvalidExpressionException("Parentheses or unary signs nested too deeply (max " + MAX_DEPTH + " levels)");
    }
    try { return rule.get(); } finally { depth--; }
}
```

`expression()` handles addition and subtraction the same way as `term()`; `factor()` handles unary `+`/`-`, parentheses, and numbers.

Tests cover valid arithmetic (precedence, parentheses, unary negation, decimals) plus a suite of 23 invalid inputs (`Math.sqrt(4)`, `System.exit(0)`, `2 ** 3`, `1e3`, `0x10`, full-width `１＋２`, tabs, `1..2`, `.5`, `5.`, and so on), all rejected. I ran three reverse verifications: removing the division-by-zero check, the nesting-depth check, and the length check each turned its corresponding test red.

The error the model sees is plain human-readable text (Chinese in the repository; translated below), actual output:

```
{"type":"TOOL_CALL_RESULT","toolCallId":"call-1","content":"\"Cannot calculate: invalid character 'S' at position 1; only digits, + - * / and parentheses are supported\"","role":"tool"}
```

To the framework, the tool returned text normally: "cannot calculate" is a business result, not a tool crash, so the turn finishes cleanly (`ToolConversationTests` asserts this for `1 / 0`). Also note that `String` return values are serialized as JSON-quoted strings inside `TOOL_CALL_RESULT.content` (the default converter's behavior), whereas MCP tool results are not quoted.

## 4. `retrieve`: Turning a Knowledge Base into a Model-Callable Retrieval Tool

Goal for this section: let the model answer questions about Yoke itself. For example, "why is `stdio` transport not allowed?" lives only in Yoke's own docs, not in the model's training data—without looking it up, the model can only guess. We turn the docs in `src/main/resources/knowledge/` into a knowledge base and expose a `retrieve` tool: the model passes a query, the tool returns the most relevant passages with citation IDs, and the model answers with citations. This section covers where retrieval lives and how it is exposed to the model; how passages are ranked internally is in Section 5.

### Where Retrieval Lives: Application Layer, Not the Framework's `rag` Package

My initial plan was to use `agentscope-extensions-rag-simple` (`SimpleKnowledge`, `InMemoryStore`). After reading AgentScope's source code, I dropped it for two reasons:

1. `Knowledge`, `Document`, and `RetrieveConfig` are all annotated with `@Deprecated(forRemoval = true, since = "2.0.0")`, and `Knowledge`'s Javadoc is blunt: *The rag package is removed; integrate retrieval at the application layer.*
2. `agentscope-extensions-rag-simple/pom.xml` declares all of the following as regular dependencies—no `scope`, not `optional`: Qdrant client, Milvus SDK, `elasticsearch-java`, `postgresql`, `pgvector`, `pdfbox`, `poi-ooxml`, `tika-core`, `tika-parsers-standard-package`, `dashscope-sdk-java`, `openai-java`, `httpclient5`, `commons-lang3`, plus the `model-dashscope` and `model-ollama` extensions. Pulling in that entire stack just for an in-memory vector store and an embedding call is not worth it. (`Knowledge`, `Document`, and `RetrieveConfig` from item 1 all live in `agentscope-core`'s `core/rag` package.)

So retrieval lives in the application layer behind Yoke's own port:

```java
// src/main/java/com/yoke/knowledge/RetrievePort.java
public interface RetrievePort {
    Mono<List<Passage>> retrieve(String query, int topK);
}
```

The `com.yoke.knowledge` package (with subpackages `retrieve` for the three retrieval implementations and `embed` for embedding clients; `Passage` is an external-facing domain model and lives in `com.yoke.model`) **depends on nothing in `io.agentscope`**. An ArchUnit rule enforces this (`ArchitectureTests`):

```java
// src/test/java/com/yoke/ArchitectureTests.java
// Rule: the knowledge retrieval package must not depend on the framework
@ArchTest
static final ArchRule 知识库检索包不依赖框架 = noClasses().that().resideInAPackage("com.yoke.knowledge..")
        .should().dependOnClassesThat().resideInAPackage("io.agentscope..");
```

If any class under `com.yoke.knowledge` references anything under `io.agentscope`, the test fails. I dropped a `Toolkit` field into `KeywordRetrievePort` to verify, and the rule turned red. Swapping vector stores or ranking algorithms later requires zero changes to the agent or tool layer.

### How to Expose It to the Model: As a Tool, Without Auto-Injection

`RetrieveTool` wraps retrieval as a tool the model decides when to call, returning labelled passages:

```
[tools-and-permissions.md#354b5072] Source: Tools & Permissions
Tools & Permissions / Connecting MCP Servers
External MCP servers can be configured via yoke.mcp.servers...

[yoke-overview.md#21c23467] Source: Yoke Overview
...
```

Why the ID format is `doc-name#content-digest` instead of `[1]`, `[2]` is explained in the next two subsections.

**Use this single channel only—do not also turn on `knowledge()` auto-injection.** Enabling both channels retrieves twice for the same question, crowds the context with two potentially conflicting sets of passages, breaks citation numbering, and burns retrieval tokens on casual chitchat. "Single channel only" shows up in code by what we *don't* do: agent construction never calls `knowledge()`, and retrieval enters solely through `ToolConfiguration` registering `RetrieveTool` into the shared `Toolkit`:

```java
// src/main/java/com/yoke/config/ToolConfiguration.java
@Bean
public RetrieveTool retrieveTool(ObjectProvider<RetrievePort> port) {
    return new RetrieveTool(port.getIfAvailable());   // Still registered when no port exists; returns "not configured" on call
}
```

Another benefit of making retrieval a tool is letting the model decide whether to search, guided by `retrieve`'s description and defensive guards:

```java
// src/main/java/com/yoke/tool/RetrieveTool.java
@Tool(name = "retrieve",
        description = "Call when the question involves Yoke's own design, configuration, APIs, or usage and you are unsure of the answer—look it up before answering; "
                + "you must call this tool whenever the user explicitly asks to search the knowledge base or docs—never claim something is absent without searching; "
                + "do not call for small talk, general knowledge, or math. ... "
                + "If nothing is found, tell the user honestly and do not fabricate.")
public Mono<String> retrieve(@ToolParam(name = "query", ...) String query,
                             @ToolParam(name = "top_k", required = false, ...) Integer topK) {
    if (Objects.isNull(port)) {
        return Mono.just("The knowledge base is not configured and cannot be searched; answer from what you know and state that no lookup was performed.");   // Never throw
    }
    String trimmed = query.length() > MAX_QUERY_LENGTH ? query.substring(0, MAX_QUERY_LENGTH) : query;   // Truncate at 200 chars
    int limit = Optional.ofNullable(topK).map(value -> Math.clamp(value, 1, MAX_TOP_K)).orElse(DEFAULT_TOP_K);   // Default 3, cap 8
    return port.retrieve(trimmed, limit)
            .map(RetrieveTool::format)    // Prefix each passage with its stable ID; on empty result, instruct the model not to fabricate
            .onErrorResume(error -> {
                log.warn("Knowledge-base retrieval failed", error);   // Log details only; exception text may contain upstream addresses
                return Mono.just("Retrieval service is temporarily unavailable; please try again later or state that it could not be verified.");
            });
}
```

The sentence "you must call this tool whenever the user explicitly asks to search the knowledge base or docs..." was forced by the real-model demo in Section 9. Whether models consistently obey it has only been observed on the handful of prompts in Section 9; broader reliability is **unverified**. Every other guard is unit-tested: passing `top_k = Integer.MAX_VALUE` still caps at 8, and injecting an internal address into an upstream exception is asserted not to leak into the tool's return value.

### Citation IDs: Preventing Collisions Across Repeated Retrievals

The first version used the most obvious numbering: label each retrieval call's results `[1]`, `[2]`, ... and ask the model to cite them. Running a real model immediately exposed why that fails.

Models rarely search just once. They often rephrase and search again, and the `kb-researcher` sub-agent routinely ran multiple queries within a single delegation. Resetting the counter to `[1]` on every call created several different `[1]`s in the same turn, each pointing to a different passage. In real replies, citations came out as `[1]`, `[2]`, `[3]`, `[5]`, `[7]`—a string of numbers the reader could not map back to any search or passage, and when a sub-agent handed its summary back to the main agent, the main agent could not tell what those numbers referred to either.

The fix is to drop sequential counters and use each passage's own stable identifier—`Passage.id`. The first iteration of `Passage.id` was filename plus chunk index, such as `[api-usage.md#2]` (the next subsection explains why we changed it again). It points to the same passage throughout the conversation, never collides across repeated searches, stays identical whenever the same passage is matched again, and tells the user which file to open (`api-usage.md`). The trade-off is longer IDs that the model must copy verbatim, so both the tool description and `kb-researcher`'s prompt explicitly say "copy verbatim, do not rewrite to `[1]`".

```java
// src/main/java/com/yoke/tool/RetrieveTool.java
for (Passage passage : passages) {
    out.append("\n\n[").append(passage.id()).append("] Source: ").append(passage.source()).append('\n').append(passage.text());
}
```

A dedicated test runs two retrievals where one passage appears in both and each call has another unique passage, asserting that the shared passage keeps the same ID across calls and that `[1]`/`[2]` never appear. Reverse verification: reverting the format to per-call numbering turns 3 tests red (two in `RetrieveToolTests`, one in `ToolConversationTests`).

After that change I re-ran against a real model (a separate instance, just to verify citations): on a prompt where the main agent searched twice, the two results carried distinct IDs and the final reply cited `[api-usage.md#2]`, `[tools-and-permissions.md#1]`, and `[tools-and-permissions.md#4]`; on a prompt delegated to `kb-researcher`, every claim in the reply carried `[tools-and-permissions.md#4]`, with no more untraceable `[1]` or `[7]`. Each was run only once, so the sample is tiny—and that real-model check used the `filename#index` format; we have not re-run it against a real model after switching to content hashes below.

### Citation IDs Must Survive Redeploys Without Pointing at Wrong Text: Hash the Content, Not the Position

Right after that change, code review surfaced three flaws—all rooted in the fact that the model writes citation IDs verbatim into replies.

**1. Positional IDs point to the wrong text as soon as a doc is edited.** Citation IDs are saved in Redis conversation history along with replies and survive restarts and redeploys. `api-usage.md#2` meant "the 3rd chunk of this document": insert a `##` section near the top and redeploy, and `#2` silently becomes a different paragraph. Historical citations now point to the wrong text, and a fresh retrieval in the same session returns new text wearing the old ID, tricking the model into treating them as the same source. `Passage`'s Javadoc promised that the same ID always points to the same passage—positional indexing cannot keep that promise.

We switched to deriving the ID from the passage text:

```java
// src/main/java/com/yoke/knowledge/KnowledgeCorpus.java
private static Passage passage(String docId, String title, String text) {
    return new Passage(docId + "#" + digest(text), title, text);
}

/** First 4 bytes (8 hex chars) of SHA-256: enough to avoid collisions across dozens of passages without bloated citations. */
private static String digest(String text) {
    try {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(hash, 0, DIGEST_BYTES);
    } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException("JDK missing SHA-256", e);
    }
}
```

IDs now look like `[api-usage.md#689fb285]`. The same ID always refers to the exact same text; edit the text and the ID changes, so old citations at worst become unresolvable rather than silently pointing at the wrong paragraph. The trade-off is that the ID no longer tells you which section number it is. Tests cover both "insert a section at the top" (subsequent passage IDs stay unchanged) and "change a single character" (that passage's ID changes). Reverse verification: reverting to positional indexing turns the "insert a section" test red.

**2. Prefixing only by filename collides when two documents share a name.** The corpus loads via `classpath*:knowledge/*.md`, which finds matching files across *every* classpath root. If a dependency jar or test resources directory also contains an `api-usage.md`, both files share the same ID prefix. `HybridRetrievePort.fuse` deduplicates with `putIfAbsent(passage.id())`, so identical text would silently drop one copy, and even with different text users could not tell which `api-usage.md` a citation came from. Duplicate filenames across directories are a configuration bug, so loading now checks filenames and fails startup with the offending names listed. To make this testable, we extracted `load(List<Resource>)` and tested it with two `ByteArrayResource` instances sharing a filename to simulate two classpath roots.

**3. The format example happened to be a real passage.** The tool description, `kb-researcher`'s prompt, and the knowledge doc `tools-and-permissions.md` all used `[api-usage.md#2]` as their format example—which under the old numbering scheme was literally the "API Usage / Concurrency Limits" passage. Because the model is told to copy bracketed IDs verbatim, it could easily cite that passage without ever retrieving it—especially when asked "how does retrieval degrade", since the retrieved chunk of `tools-and-permissions.md` itself contained that example. We changed every example to an unmistakable placeholder (`[文档名.md#片段编号]` in the Chinese codebase; `[doc-name.md#passage-id]` in the English README) and added a test that loads the real corpus and asserts that neither the tool description, `kb-researcher.md`, nor any passage text contains any real passage's `[id]`. Reverse verification: pasting a real ID into `kb-researcher.md` turns the test red.

The review also caught two tests whose assertions were too loose to guard against regressions:

- `ToolConversationTests` had switched to a regex matching a single ID; the previous `.contains("[2] 来源：").doesNotContain("[3]")` proved `top_k=2` returned *exactly* two items, whereas the regex did not. It now counts formatted passage entries in the result and asserts exactly two. Reverse verification: making the tool ignore `top_k` and always return the cap of 8 turns the test red.
- The "no collision across repeated retrievals" test relied only on `doesNotContain("[1]")`, which would still pass if different passages got formatted with the exact same ID. It now extracts every ID in order across both results and asserts that among the four entries, only the shared passage repeats. Reverse verification: swapping `passage.id()` for `passage.source()` in the formatter turns the test red.

## 5. Inside Retrieval: Keywords, Vectors, Fusion, and What Happens When Embeddings Go Down

Goal for this section: make `retrieve` keep answering even when the embedding service is down, while combining multi-channel results sensibly when it is up.

The corpus consists of four short Chinese Markdown docs about Yoke under `src/main/resources/knowledge/*.md` (loaded at startup, chunked on `##` headings, and prefixed with `"Doc Title / Section Title"`). The chunker tracks fenced code blocks (```` ``` ```` and `~~~`) so lines starting with `#` inside a fence (for example a shell comment `# switch JDK first`) stay in the body instead of being parsed as headings. The first version lacked this check, which would corrupt every subsequent chunk's heading and drop the comment line; none of the four current docs contain code blocks, so it hadn't blown up yet and was caught in code review. Retrieval has three layers:

1. `KeywordRetrievePort`: in-process BM25, **always available as the fallback**. No Chinese word-segmentation dependency: runs of consecutive CJK characters are split into overlapping bigrams (`"检索"` → `"检索"`, `"知识库"` ("knowledge base") → `"知识"`, `"识库"`), while ASCII letters and digits are split by word and lowercased. The trade-off is lexical-overlap noise—passage #2 in the demo below is a real example.
2. `VectorRetrievePort`: in-memory passage embeddings ranked by cosine similarity top-K. Vectors are **not computed synchronously at startup**, so booting does not depend on an external service; the index is prebuilt in the background after the app is ready (see "When to Build the Vector Index" below). If index building fails, that query errors out and the next query retries—failures are never cached (tested).
3. `HybridRetrievePort`: multi-channel retrieval + RRF fusion, also responsible for degradation.

The keyword channel's Chinese bigram tokenization (`KeywordRetrievePort.tokenize`, CJK branch only):

```java
// Consecutive CJK characters: keep single chars as-is; slide 2-char windows for length >= 2
String run = lower.substring(i, end);
if (run.codePointCount(0, run.length()) == 1) {
    tokens.add(run);
} else {
    int[] points = run.codePoints().toArray();
    for (int j = 0; j + 1 < points.length; j++) {
        tokens.add(new String(points, j, 2));   // "知识库" → "知识", "识库"
    }
}
```

BM25 scoring needs each passage's token count. The first version re-summed every passage's term-frequency map on every query even though `tokens.size()` had already been computed and discarded during construction. It now stores `int[] lengths` in parallel with the frequency maps. To guard against index misalignment between the two arrays, we added a test: two passages each match the query term once, with the longer passage placed earlier in the list, asserting the shorter one ranks first (if lengths were misaligned, the original order would remain).

The vector channel's top-K filter (`VectorRetrievePort`) applies a minimum similarity floor below which passages are dropped:

```java
static final double DEFAULT_MIN_SCORE = 0.3;
// ...
return scored.stream()
        .filter(item -> item.score() >= minScore)
        .sorted(Comparator.comparingDouble(Scored::score).reversed())
        .limit(topK)
        .map(Scored::passage)
        .toList();
```

Without this threshold, asking an out-of-domain question still fills all K slots by cosine order, and the model cites irrelevant chunks instead of saying nothing matched (`VectorRetrievePortTests` has a dedicated test for this). `0.3` is a hard-coded constant; score distributions vary by embedding model, so re-check it whenever you switch models.

RRF (Reciprocal Rank Fusion) looks only at rank order, not raw scores: a passage's score is the sum of `1 / (60 + rank)` across channels, where 60 is the standard constant from the paper. That lets you fuse completely different scales like cosine similarity and BM25 directly. The implementation is tiny:

```java
// src/main/java/com/yoke/knowledge/retrieve/HybridRetrievePort.java
static List<Passage> fuse(List<List<Passage>> rankings, int topK) {
    Map<String, Double> scores = new LinkedHashMap<>();
    Map<String, Passage> byId = new LinkedHashMap<>();
    for (List<Passage> ranking : rankings) {
        for (int rank = 0; rank < ranking.size(); rank++) {
            Passage passage = ranking.get(rank);
            byId.putIfAbsent(passage.id(), passage);
            scores.merge(passage.id(), 1.0 / (RRF_K + rank + 1), Double::sum);   // 1 / (60 + rank)
        }
    }
    List<String> ids = new ArrayList<>(scores.keySet());
    ids.sort((a, b) -> Double.compare(scores.get(b), scores.get(a)));
    return ids.stream().limit(topK).map(byId::get).toList();
}
```

Before fusion, results are collected from every channel. Each channel catches its own failure and turns it into an `Outcome.failure`, preventing it from cancelling the other channels:

```java
// src/main/java/com/yoke/knowledge/retrieve/HybridRetrievePort.java
.flatMapSequential(channel -> channel.retrieve(query, candidates)
        .defaultIfEmpty(List.of())
        .map(Outcome::success)
        .onErrorResume(error -> {
            log.warn("One retrieval channel failed; falling back to remaining channels: ...");
            return Mono.just(Outcome.failure(error));
        }))
```

Channels are fired **concurrently** (`flatMapSequential`: subscribes in parallel, collects results in configured order). The original code used `concatMap`, which is serial—when the vector service stalled, the keyword fallback sat idle for the full 15-second read timeout before even starting. Switching to `flatMapSequential` fixed that; a test delays both channels by 500 ms and asserts total elapsed time stays under 900 ms.

### When to Build the Vector Index

The first version built the index lazily on the first `retrieve` call. Against an OpenAI-compatible endpoint that barely hurts—16 passages go out in one batch request. Against Volcengine Ark's multimodal endpoint, however, each text takes a separate HTTP request (see the end of this section): with concurrency 4 and a 15-second per-request read timeout, 16 passages mean 4 waves of requests, so in the worst case the first user's tool call waits nearly a minute—and worse as the corpus grows.

Now the index is prebuilt in the background once the application is ready. `RetrievePort` gained a default no-op `warmUp()`, `HybridRetrievePort` forwards it to every channel, and `VectorRetrievePort` subscribes to the index-building `Mono` on `boundedElastic`:

```java
// src/main/java/com/yoke/knowledge/retrieve/VectorRetrievePort.java
@Override
public void warmUp() {
    if (passages.isEmpty()) {
        return;
    }
    index().subscribeOn(Schedulers.boundedElastic())
            .subscribe(vectors -> log.info("Knowledge-base vector index ready: {} passages", vectors.size()), _ -> {
            });
}

// src/main/java/com/yoke/config/KnowledgeConfiguration.java
@Bean
public ApplicationListener<ApplicationReadyEvent> knowledgeIndexWarmUp(RetrievePort retrievePort) {
    return _ -> retrievePort.warmUp();
}
```

A few important details:

- Hooked to `ApplicationReadyEvent` rather than triggered inside a `@Bean` method: no outbound HTTP calls fire before the context finishes initializing. `ApplicationContextRunner` slice tests do not publish `ApplicationReadyEvent` either—for instance, the "uses hybrid retrieval when embeddings are configured" test sets a fake API key and the default URL, and triggering warmup inside the `@Bean` method would send real requests out to the internet.
- `index()` is still a single `cache()`d `Mono`, so a query arriving while warmup is still running awaits the same in-flight build instead of starting a duplicate one. Conversely, if warmup fails, any query waiting on it fails alongside it and `HybridRetrievePort` falls back to keywords.
- Warmup failure only logs a warning; startup succeeds normally, the failure is not cached, and the next query tries building again.

My first failure test asserted "after warmup fails, the first query immediately succeeds" and turned red: that query had attached to the still-in-flight warmup build that subsequently failed. That is the intended behavior—the test was wrong. I updated it to allow the immediately following query to fail alongside warmup, while requiring the subsequent query to succeed.

Tests: `VectorRetrievePortTests` asserts that right after `warmUp()` (before any query), all passages are already embedded, and a later query triggers only a single query-embedding call; `KnowledgeConfigurationTests` spins up a local fake Ark server, asserts that context refresh itself sends zero requests, then manually publishes `ApplicationReadyEvent` and asserts the fake server received the requests. Reverse verifications: turning the listener into a no-op or making `warmUp()` empty turns their respective tests red. Warmup has not been run against the real Volcengine Ark service.

### Degradation Policy

The rule is simple: if one channel fails, use the remaining ones; **if all channels fail, propagate the error** so the caller can distinguish "retrieval is broken" from "nothing matched"; return an empty list only when channels succeed with no hits. Wiring lives in `KnowledgeConfiguration`: the vector channel is added only when both `yoke.knowledge.embedding.model-name` and `api-key` are set; otherwise retrieval uses keywords alone. There are two embedding client implementations selected by `yoke.knowledge.embedding.protocol` (default `openai`): `OpenAiEmbeddingClient` calls OpenAI-compatible `POST {baseUrl}/embeddings` via `RestClient`, and `ArkEmbeddingClient` talks to Volcengine Ark's multimodal embedding model (next subsection). Both use a 5-second connect timeout and a 15-second read timeout so a dead embedding service fails fast and lets the upper layer fall back.

No test touches the external network: tests spin up the JDK's built-in `HttpServer` to stub `/embeddings` (including intentionally returning items out of order so the client must restore order by `index`) plus an always-500 server to prove the end-to-end flow still answers via keyword fallback. `application-test.yml` leaves `api-key` blank on purpose so tests never call an embedding service (pinned by `ProfilesTests`).

### Integrating Volcengine Ark's Embedding Model

Local development (`local` profile) runs against Volcengine Ark: chat uses `deepseek-v4-1-flash`, embeddings use `doubao-embedding-vision-251215`, and both share `ARK_API_KEY`. Initially I assumed swapping `base-url`, `model-name`, and `api-key` would be enough. Reading a working `ArkEmbeddingModel` in the Peliplat project showed otherwise: this model uses `POST /embeddings/multimodal`, which differs from OpenAI's `/embeddings` in three ways:

| | OpenAI-compatible | Ark vision model |
| --- | --- | --- |
| Path | `/embeddings` | `/embeddings/multimodal` |
| Request `input` | Array of strings, batchable | Array of content objects `[{"type":"text","text":"..."}]`, **not batchable**: sending multiple items fuses them into a single vector |
| Response | `data` is an array; reorder by `index` | `data` is a **single object**, no `index` |

Changing only the properties leaves Yoke calling `/embeddings`, failing every time, and silently falling back to keywords. The app boots, retrieval still returns answers, and only a few warnings ("One retrieval channel failed; falling back...") appear in logs while vector search never actually works. That is the exact same silent-fallback trap as forgetting `distributedStore` in Lesson 02—which is why our tests explicitly assert that the multimodal endpoint was actually hit.

So we added a second client and a `protocol` config property:

```java
// src/main/java/com/yoke/knowledge/embed/ArkEmbeddingClient.java
@Override
public Mono<List<double[]>> embed(List<String> texts) {
    return Flux.fromIterable(texts)
            .flatMapSequential(text -> Mono.fromCallable(() -> embedOne(text)).subscribeOn(Schedulers.boundedElastic()),
                    CONCURRENCY)     // Not batchable: one request per text, up to 4 in flight, input order preserved
            .collectList();
}

// src/main/java/com/yoke/config/KnowledgeConfiguration.java
EmbeddingClient embeddings = switch (embedding.protocol()) {
    case ARK_MULTIMODAL -> new ArkEmbeddingClient(client, embedding.modelName(), embedding.dimensions());
    case OPENAI -> new OpenAiEmbeddingClient(client, embedding.modelName(), embedding.dimensions());
};
```

```yaml
# src/main/resources/application-local.yml
yoke:
  knowledge:
    embedding:
      protocol: ark-multimodal
      model-name: doubao-embedding-vision-251215
      base-url: https://ark.cn-beijing.volces.com/api/v3
      api-key: ${ARK_API_KEY:}      # Empty when env var is unset -> keyword-only retrieval
      dimensions: 2048
```

Request and response shapes follow Peliplat's implementation; Peliplat's exponential backoff, `Retry-After` handling, and global backpressure exist for bulk ingestion, whereas our corpus is four tiny docs where failing fast and falling back via `HybridRetrievePort` is better, so we left those out. Returned vector dimensions are checked against configured `dimensions` and fail immediately on mismatch so a model swap with stale config does not go unnoticed.

Tests (`ArkEmbeddingClientTests`, `KnowledgeConfigurationTests`) use a local stub server that registers **only** `/embeddings/multimodal`—a client mistakenly hitting standard `/embeddings` gets a 404 and fails the test. They verify the request schema, both single-object and array `data` responses, per-item ordering, concurrency cap of 4, dimension mismatch and missing-`embedding` errors, and no API key leakage in error messages; wiring tests also assert the vector channel actually called the multimodal endpoint.

**Verified against real Volcengine Ark.** First, a `curl` comparison on both paths with the same model `doubao-embedding-vision-251215`:

- `POST /embeddings`: immediately rejected with `the requested model ... does not support this api`—doesn't even reach payload parsing, confirming that config-only reuse cannot work;
- `POST /embeddings/multimodal`: HTTP 200, `data` is a single object, 2048-dimensional vector matching `dimensions: 2048`.

Next, a temporary test (deleted afterwards) ran the real `ArkEmbeddingClient` against Ark to index all four docs and compare the top three hits from the vector channel vs the keyword channel:

| Query | Vector channel | Keyword channel |
| --- | --- | --- |
| Why is `stdio` transport not allowed? | "Tools & Permissions" chunk 4 (exact answer), "API Usage" chunk 2 | "Tools & Permissions" chunk 4, "Yoke Overview" chunk 0 |
| How do you stop someone from making the model run shell commands? *(zero lexical overlap with the docs)* | "Tools & Permissions" chunks 2, 1, 0—all from the right doc | Chunk 1, then "Yoke Overview" and chunk 2 (mixed in an unrelated chunk) |
| What is quantum entanglement? *(not in corpus)* | **Empty**—filtered out by the `0.3` minimum score | Still returned 1 hit from "Yoke Overview" (accidental character overlap) |

Rows 2 and 3 show where the vector channel earns its keep: row 2 paraphrases the question with no shared words, so keywords mix in an unrelated passage while vectors hit the right doc cleanly; row 3 demonstrates the `0.3` floor, where vectors honestly return nothing while keywords still match noise. That is only three queries—far too small to claim anything about overall retrieval quality.

> Privacy reminder: once embeddings are enabled, both user retrieval queries and your knowledge-base corpus are sent to the embedding provider.

## 6. MCP: Connecting External MCP Servers While Holding the Security Boundary

`McpClientBuilder` supports three transports: `stdioTransport(command, args...)`, `sseTransport(url)`, and `streamableHttpTransport(url)`—spawning a local subprocess, legacy SSE, and the newer Streamable HTTP.

**Yoke allows only the two HTTP transports at runtime.** `stdio` instructs the server to spawn local processes from configuration: tamper with or inject into configuration and you have remote code execution, and containers or multi-replica deployments have no clean process supervision for it anyway. So rejection happens at configuration binding time, not at runtime:

```java
// src/main/java/com/yoke/config/YokeProperties.java (compact constructor of McpServer)
if (!ALLOWED.contains(normalized)) {
    throw new IllegalArgumentException("yoke.mcp.servers[" + name + "].transport=" + transport
            + " is not allowed: only HTTP transports (sse or streamable-http) are supported at runtime. "
            + "stdio spawns local processes from config and poses a command-injection risk, so it is rejected");
}
```

`ApplicationContextRunner` tests verify that `transport=stdio` fails container startup with that message in the exception chain; unknown transports (`websocket`), missing transport, `file://` URLs, and duplicate server names are rejected the same way. With no MCP servers configured (the default), the app starts normally with no MCP tools.

**There was a bypass to this rule that we closed in Lesson 02—here is direct proof.** Lesson 02, Section 9 noted that `HarnessAgent.Builder` reads `tools.json` from the workspace unless an explicit `toolsConfig` is passed, so Yoke's factory always passes one. Back then our test only proved `tools.json` could add or remove tools (blocking `get_weather`). Because `tools.json` can also declare `stdio` MCP servers—bypassing the transport restriction above—this lesson adds a controlled experiment (`SubagentTests`): drop a `tools.json` into a temp workspace that executes `touch <marker-file>`. Build a `HarnessAgent` without `toolsConfig` and the marker file **actually appears**, proving a local process was spawned; build through Yoke's factory and the file never exists. In the next section we will see this same `toolsConfig` is also the only way to keep web tools away from sub-agents.

### Establishing and Releasing Connections

At startup, `McpConnections` connects in configuration order (`initialize()` performs the handshake and caches the tool list) and registers tools into the shared `Toolkit` template. Cleanup obeys three rules:

- If **any** server fails to connect, **startup fails fast** (verified by `McpStartupTests.服务连不上时应用启动即失败` — "application fails at startup when a server is unreachable") and already-established connections are closed in reverse order;
- Normal shutdown also closes in reverse order, wrapping each connection in its own `try/catch` so one failure never skips closing the rest;
- Any close exception during startup rollback attaches as `suppressed` on the primary exception so it **never masks the real startup failure**:

```java
// src/main/java/com/yoke/mcp/McpConnections.java
} catch (RuntimeException e) {
    // Do not attach the original exception as cause: its message may contain tokens from the URL; keep only the class name
    RuntimeException primary = new IllegalStateException("Cannot connect to MCP server " + server
            + "; verify the server is running and the URL/transport are correct (reason: " + e.getClass().getSimpleName() + ")");
    connections.closeSuppressing(primary);   // Close already-opened connections first; attach close errors as suppressed
    throw primary;
}

@Override
public void close() {
    RuntimeException failure = null;
    for (int i = clients.size() - 1; i >= 0; i--) {          // Reverse order
        try {
            clients.get(i).close();
        } catch (RuntimeException e) {                        // Independent try/catch per connection
            if (Objects.isNull(failure)) { failure = e; } else { failure.addSuppressed(e); }
        }
    }
    clients.clear();
    if (Objects.nonNull(failure)) { throw failure; }
}
```

Tests with recording fake connections verify reverse close order (`c, b, a`), no swallowed errors, and that when `c` fails to connect while closing `b` throws, the primary exception reports `c` with `b`'s error in `suppressed`. Two reverse verifications: switching close order to forward turns 3 tests red; removing rollback cleanup on connect failure turns its test red. Also note that the primary exception **does not set the original exception as its cause**, because the original message could contain credentials embedded in the MCP URL and leak into logs (a test asserts `cause == null`). We also set `propagateMeta(false)`: the default `true` forwards trace IDs and tool call IDs to the MCP server, which should not be sent to external servers you do not fully trust.

### Spinning Up a Real MCP Server in Tests

Testing needs a real MCP server. I added zero new dependencies: the official MCP SDK (`0.17.2`) is already on the classpath via `agentscope-core`, ships Servlet-based Streamable HTTP and SSE server transports, and mounts cleanly onto the embedded Tomcat already on the classpath. Our test server (`McpTestServer`) publishes two tools—`echo` (read-only) and `write_note` (no annotations)—and the client is the real `McpClientBuilder` running the full initialize, list-tools, and call-tool lifecycle:

```java
// src/test/java/com/yoke/support/McpTestServer.java
McpSchema.Tool.builder()
        .name("echo")
        .description("Echoes received text verbatim to verify MCP connectivity")
        .inputSchema(schema)
        // Marked read-only: AgentScope auto-approves read-only MCP tools and requires explicit approval for all others
        .annotations(new McpSchema.ToolAnnotations("echo", true, false, true, false, false))
        .build();

McpSchema.Tool.builder()
        .name("write_note")
        .description("Writes a note (has side effects; not declared read-only)")
        .inputSchema(schema)          // No annotations
        .build();
```

This verified four things:

- Both HTTP transports perform a real handshake and register tools;
- The tool name visible to the model is the server's **original name** (`echo`), with no prefix such as `demo__echo`;
- Configured request headers actually reach the server (`Authorization: Bearer ...`);
- Toolkit copies do not own the connection: closing/discarding a copy (`closeMcpClients`) still leaves the template's tools callable.

### Which MCP Tools Are Exposed to the Model: Read-Only Only

On our first end-to-end test run, calling an MCP tool produced no result: the stream emitted `TOOL_CALL_START` and then went straight to `RUN_FINISHED` with empty text, no `TOOL_CALL_RESULT`, and zero errors. (At that point the streaming endpoint still used Yoke's private events—`toolCall` followed directly by `done`.) The cause lives in `McpTool.checkPermissions`: **read-only MCP tools are auto-approved, while everything else returns `ask` (requiring explicit user confirmation)**, where "read-only" comes from the server's `readOnlyHint`. Because Yoke's HTTP API has no human confirmation channel, the turn silently terminated at the tool call with an empty reply.

My first instinct was to pin that behavior in a test and call "non-read-only tools don't run" fail-closed. Code review pointed out that was the wrong trade-off: the tool stays visible to the model, the model wastes a turn choosing it, and the user receives a blank response. So we moved to **filtering at registration time**: `McpConnections.registerInto` calls `listTools()` (with a 10-second timeout so a hung server cannot hang startup forever), collects every tool without `readOnlyHint=true`, and registers via `registration().mcpClient(client).disableTools(skipped).apply()`. The model never sees skipped tools, and their names are logged at INFO (names only, never arguments). We deliberately use `disableTools` instead of `enableTools` because in AgentScope passing an empty list to `enableTools` means "enable everything"—which would accidentally expose every tool on a server that has no read-only tools.

Here is the registration-time filter:

```java
// src/main/java/com/yoke/mcp/McpConnections.java
public void registerInto(Toolkit toolkit) {
    for (McpClientWrapper client : clients) {
        List<McpSchema.Tool> tools = Optional.ofNullable(client.listTools().block(LIST_TOOLS_TIMEOUT))   // 10s timeout
                .orElseThrow(() -> new IllegalStateException("MCP server " + client.getName() + " returned no tool list"));
        List<String> skipped = tools.stream().filter(McpConnections::notReadOnly).map(McpSchema.Tool::name).toList();
        tools.stream().map(McpSchema.Tool::name).filter(name -> !skipped.contains(name))
                .filter(name -> toolkit.getToolNames().contains(name) || HARNESS_TOOL_NAMES.contains(name))
                .findFirst().ifPresent(name -> {
                    throw new IllegalStateException("Tool " + name + " from MCP server " + client.getName() + " collides with an existing tool");
                });
        toolkit.registration().mcpClient(client).disableTools(skipped).apply();
    }
}

private static boolean notReadOnly(McpSchema.Tool tool) {
    return Objects.isNull(tool.annotations()) || !Boolean.TRUE.equals(tool.annotations().readOnlyHint());
}
```

Notice the collision check as well: if an exposed MCP tool collides with an existing tool name (say an external server also publishes `calculate`), startup fails immediately so external servers cannot quietly shadow built-ins.

The first version checked only against the `Toolkit` passed in, and code review caught a huge blind spot: `registerInto` runs at startup against the shared template, which holds only Yoke's own tools. Harness built-in tools (`memory_save`, `agent_spawn`, `task_list`, and so on) are added per request onto the template's copy inside `build()`, so they are invisible at startup. A read-only MCP server publishing a tool named `memory_save` would sail right past the check, and what happened on every agent build after that would depend on how `Toolkit` resolves name clashes (which I did not test)—precisely what this check is supposed to prevent.

So `McpConnections` maintains a `HARNESS_TOOL_NAMES` set—including denied ones like `memory_get` and `web_fetch`—and checks against it too. Because that list is hand-maintained and a framework upgrade could introduce new built-ins, `HarnessAgentToolsTests` cross-checks it against a real agent: every tool on the agent that did not come from the template must appear in `HARNESS_TOOL_NAMES`. Reverse verification: deleting `agent_spawn` from the list turns that test red; removing `HARNESS_TOOL_NAMES` from the collision check turns the "MCP tool collides with Harness built-in" test red.

Review also noted that `listTools().block()` returns `null` when the server emits an empty `Mono`, which used to throw a bare `NullPointerException` without naming the server; wrapping it in `Optional.ofNullable` produces a clear message naming the offending server (tested with a fake returning `Mono.empty()`, reverse-verified by changing `ofNullable` to `of`).

This trade-off exists because an HTTP API has no human confirmation channel. The cost is that side-effecting MCP tools cannot be used yet—a confirmation flow would have to be designed first. Tests (`echo` read-only, `write_note` unmarked) verify: only `echo` lands in the `Toolkit`; end-to-end, both the main agent and the spawned `general-purpose` sub-agent see `echo` and not `write_note`; even if the model forces a `write_note` call, the server's invocation counter stays at 0.

## 7. Sub-Agents: How to Declare Them and Lock Down Their Permissions

In Lesson 02 we disabled sub-agents completely (`.disableSubagents()`) because reading the source revealed that sub-agents do not inherit `disableWebTools`, meaning an enabled sub-agent could bypass the web restriction. Here we remove that switch and turn sub-agents back on, so we must genuinely close that bypass and prove it with tests. First, let's look at the mechanism AgentScope provides.

### Two Ways to Declare Sub-Agents: Code and Workspace Files

The main agent knows who it can delegate to from its sub-agent roster, assembled from two sources and handed to `HarnessAgent`:

- **Source 1, declared in code**: `HarnessAgent.Builder.subagents(List<SubagentDeclaration>)`;
- **Source 2, files in the workspace**: `<workspace>/subagents/<id>.md`—no registration in code; the framework scans that directory by convention at startup.

Yoke uses one of each: `summarizer` via Source 1, and `kb-researcher` via Source 2. Let's walk through them in order.

#### Source 1: Declared in Code (`summarizer`)

Construct a `SubagentDeclaration`, where each field configures one aspect of the sub-agent:

```java
// src/main/java/com/yoke/config/YokeSubagents.java
public static List<SubagentDeclaration> programmatic() {
    return List.of(SubagentDeclaration.builder()
            .name(SUMMARIZER)                       // ID: passed by the main agent as agent_id in agent_spawn
            .description("Condenses long text into bullet points. Delegate to it when summarizing long passages...; it calls no tools.")   // For the main agent: when to delegate
            .inlineAgentsBody("You are a summarization assistant. Do one thing only: condense the input into at most 5 bullet points...")   // For the sub-agent itself: its own system prompt
            .steps(2)                               // Max reasoning iterations
            .tools(List.of(NO_TOOLS))               // Tool allowlist (see Pitfall 1 for why this placeholder is needed)
            .build());
}
```

Once declared, `AgentConfiguration` loads the list at startup and passes it to `HarnessAgentFactory`, which hands it to the builder on every request:

```java
// src/main/java/com/yoke/config/AgentConfiguration.java
List<SubagentDeclaration> subagents = YokeSubagents.programmatic();

// src/main/java/com/yoke/config/HarnessAgentFactory.java
HarnessAgent.builder()
        .subagents(subagents)       // Hand code-declared sub-agents to the framework
```

`.description` and `.inlineAgentsBody` have two different audiences: the first is written for the **main agent** (explaining when to delegate), while the second is written for the **sub-agent itself** (explaining how to do the job once called). The file-based format below has the exact same split.

#### Source 2: Workspace File (`kb-researcher.md`) and How It Gets Wired In

Unlike Source 1, this sub-agent's name never appears in Java. One key fact up front: **not a single line of Java code mentions `kb-researcher`.** It is discovered purely by living in the conventional directory. The full chain is:

```
src/main/resources/workspace/subagents/kb-researcher.md     ① Declaration file packaged in the jar
        │  At startup, AgentConfiguration calls YokeSubagents.prepareWorkspace(...)
        ▼
${yoke.workspace}/subagents/kb-researcher.md                ② Copied into the workspace (overwritten on each boot)
        │  HarnessAgent.builder().workspace(workspace)
        ▼
Framework scans *.md under <workspace>/subagents/           ③ Filename without .md becomes the sub-agent ID
```

Three places in code connect this chain. First, the startup entry point loads programmatic declarations and prepares the workspace:

```java
// src/main/java/com/yoke/config/AgentConfiguration.java
Path workspace = Path.of(yoke.workspace());
List<SubagentDeclaration> subagents = YokeSubagents.programmatic();   // Source 1: declared in code (summarizer)
YokeSubagents.prepareWorkspace(workspace, subagents);                 // Source 2: install declaration files into workspace
```

Second, `prepareWorkspace` copies every `.md` file under `workspace/subagents/` on the classpath into the workspace—**this is the only place code "points" to the file**, by directory rather than by filename:

```java
// src/main/java/com/yoke/config/YokeSubagents.java
Resource[] resources = new PathMatchingResourcePatternResolver()
        .getResources("classpath:workspace/" + WORKSPACE_DIR + "/*.md");   // WORKSPACE_DIR = "subagents"
Path target = workspace.resolve(WORKSPACE_DIR);
for (Resource resource : resources) {
    Files.write(target.resolve(fileName(resource)), resource.getInputStream().readAllBytes());
}

/** Resources matched by *.md always have a filename; fail clearly instead of NPE if missing. */
private static String fileName(Resource resource) {
    return Optional.ofNullable(resource.getFilename())
            .orElseThrow(() -> new IllegalStateException("Sub-agent declaration has no filename: " + resource.getDescription()));
}
```

Because `Resource.getFilename()` is annotated nullable, IDEA warns if you pass it straight into `Path.resolve`, so we wrap it in `fileName` (and derive the sub-agent ID from the same helper by stripping `.md`).

Third, the factory hands the workspace to the framework; from there the framework handles scanning on its own:

```java
// src/main/java/com/yoke/config/HarnessAgentFactory.java
HarnessAgent.builder()
        .workspace(workspace)       // Framework scans subagents/*.md under this directory
        .subagents(subagents)       // Source 1 declarations are passed here too
```

Adding a new file-based sub-agent takes nothing more than dropping `xxx.md` into `src/main/resources/workspace/subagents/`—no Java changes needed, and `xxx` becomes its ID. By the same token, because discovery is directory-based, **nothing in code registers it and the framework does not reject duplicates**, which is why Pitfall 3 below adds our own collision check.

#### What Goes Inside the File

Now that you know how it gets picked up, here is what each part of the file does and who reads it:

```markdown
<!-- src/main/resources/workspace/subagents/kb-researcher.md -->
---
description: Researcher dedicated to verifying Yoke's own design, configuration, and API details. ...
maxIters: 4
tools: [retrieve]
---
You are Yoke's knowledge-base researcher. ...
```

| Part of the file | Purpose | Audience |
| --- | --- | --- |
| Filename `kb-researcher` | Its **ID**: passed by the main agent as `agent_id` in `agent_spawn`. The name is our choice (kb = knowledge base); renaming it works, though delegations in history change with it | Main agent's tool calls |
| `description` | Explains when to delegate to it. The framework injects each sub-agent's ID and `description` into the main agent's system prompt so it can decide whether and to whom to delegate | **Main agent** |
| `maxIters: 4` | Maximum reasoning iterations | Framework |
| `tools: [retrieve]` | Tool allowlist referencing the `retrieve` tool from Section 4; this is the only business tool it may use | Framework |
| Body (`You are Yoke's knowledge-base researcher...`) | The sub-agent's **own** system prompt describing how it should work | **Sub-agent itself** |

These map one-to-one onto Source 1's fields: filename = `.name`, `description` = `.description`, `maxIters` = `.steps`, `tools` = `.tools`, body = `.inlineAgentsBody`. Again, keep the audiences straight: `description` speaks to the main agent, the body speaks to the researcher. In a real call you can trace the handoff directly: the main agent invokes `agent_spawn {"agent_id": "kb-researcher", "task": "Verify and answer: how does Yoke connect to MCP servers? ..."}`, and the researcher receives `task` and follows its body prompt to call `retrieve`.

`AgentSpecLoader` scans only direct children of `subagents/` (non-recursive). Malformed front matter (missing `description`, invalid YAML) logs a WARN and **skips the file silently** without throwing.

#### Choosing Between the Two

To the framework, both produce the same thing. Put declarations that should be code-reviewed, versioned with releases, and locked down in Java; put prompts you iterate on frequently without wanting to recompile into workspace files. Because startup copies packaged files over the workspace on every boot, manual edits on disk are reset on the next restart (verified by a test that corrupts the file and re-runs `prepareWorkspace`).

### Three Sub-Agent Pitfalls and How to Close Them

The snippets above already touched on these three issues; here are the root causes and verifications in full.

**Pitfall 1: An empty `tools` list means "inherit everything", not "give zero tools."** `SubagentDeclaration.tools` documents: *when non-empty, acts as an allowlist filter for inherited parent tools*—leaving it empty inherits every tool from the parent agent. So `summarizer` sets a non-existent placeholder name `__no_tools__` (shown in Source 1): because the allowlist is non-empty, all real tools are filtered out. Empirically it retains only `load_skill_through_path` (the skill loader bypasses the allowlist), so "no tools" strictly means "no business tools". Conversely, forgetting `tools` in a `.md` file silently inherits the full parent toolset—an easy mistake, which makes the second line of defense below essential.

**Pitfall 2: Sub-agents do not inherit `disableWebTools`.** We spotted this in source code during Lesson 02 and proved it empirically here: when `HarnessAgentBuilderSupport` builds a sub-agent, it forwards only `disableFilesystemTools` and `disableShellTool` from the parent—not web—so the sub-agent registers `web_fetch` and `web_search` on its own. Worse, the framework always provides a built-in `general-purpose` sub-agent. The fix is `ToolsConfig.deny`: the parent's `toolsConfig` is forwarded to `general-purpose` and merged into every declared sub-agent. Lesson 02 already had this deny list; we moved it from the factory into `YokeSubagents`, since its primary job now is keeping sub-agents boxed in:

```java
// src/main/java/com/yoke/config/YokeSubagents.java
config.setDeny(DENIED_TOOLS);   // web_fetch, web_search, plus memory_get, memory_search, session_*

// src/main/java/com/yoke/config/HarnessAgentFactory.java
.disableWebTools()                          // Main-agent structural switch
.toolsConfig(YokeSubagents.toolsConfig())   // Name-based deny across all layers (including sub-agents)
```

Using `disableWebTools()` and `deny` together was decided in Lesson 02. After re-enabling sub-agents I considered dropping `disableWebTools()`, since combining both causes `ToolFilter` to log two harmless WARNs per request. After confirming via an in-memory Logback appender (`ToolFilterWarnTests`) that those were the exact two warnings, I kept both anyway: `deny` matches by tool name and would fail across every layer if the framework ever renamed a tool, whereas `disableWebTools()` protects the main agent structurally without depending on names. The trade-off is raising `ToolFilter`'s log level to `ERROR`, pinned by `ProfilesTests`.

Verification works by **enumerating the tools each sub-agent actually sees**: a stub model records tool lists, has the main agent call `agent_spawn` for each sub-agent, and collects every tool name sent in the sub-agent's own model call:

| Sub-agent | Tools actually visible (`SubagentTests`) |
| --- | --- |
| `summarizer` | `load_skill_through_path` only |
| `kb-researcher` | `load_skill_through_path`, `retrieve` |
| `general-purpose` (built-in) | Inherits Yoke's business tools (asserted: `calculate`, `get_current_time`, `retrieve`); no web/file/shell, **no `agent_spawn` or `agent_send`** (leaf—cannot spawn further) |
| Declaration file omitting `tools` | Inherits all parent tools, yet still has no web/file/shell (caught by `deny`) |

The "must never see" list (`SubagentTests.NEVER`) includes not only the 9 web/file/shell tools, but also the 5 read-side memory and session tools (`memory_get`, `memory_search`, `session_history`, `session_list`, `session_search`), so tests guarantee sub-agents cannot read other users' data either. I initially missed those 5 and caught the gap by cross-checking Lesson 02's list; after adding them, a reverse verification removing just those 5 from `deny` turned 3 tests in `SubagentTests` red. Clearing `deny` completely turned 8 tests red (out of 309 at the time). Notice the crucial detail: the main agent still had no web tools because `disableWebTools()` protected it—**only the sub-agents gained web tools**, which is the exact blind spot you miss if you only test the main agent. The `summarizer` and `kb-researcher` tests stayed green because their own allowlists protected them.

**Pitfall 3: Same-ID collisions between code and workspace files are silent, and the file wins.** `DynamicSubagentsMiddleware.reloadEntries` notes *dynamic wins on name conflict*. I verified this with a characterization test: declare `summarizer` in code, drop a `summarizer.md` with a different description into the workspace, and the main agent's system prompt lists the file's description. Even more dangerous, the same holds for built-in `general-purpose`—a `general-purpose.md` file replaces it. Since the framework does not block collisions, Yoke blocks them at startup inside `prepareWorkspace`: after copying packaged files, it **scans every `.md` file actually present under `<workspace>/subagents/`** and fails startup if any name collides with a programmatic declaration or `general-purpose`.

Our first check had a gap caught in code review: comparing only filenames packaged on the classpath is not enough, because `yoke.workspace` is a persistent directory where a hand-placed or leftover `summarizer.md` from an older release would still win silently. Scanning the actual workspace directory closes that gap. Tests pre-seed conflicting files along three paths (calling `prepareWorkspace` directly, through `TestAgents`, and through the real `AgentConfiguration` in `AgentConfigurationConflictTests`), all failing startup; reverse verification scanning only classpath files turns all three red.

## 8. Pinning the Model's Visible Tool Inventory with Tests

Once you have more than a few tools, the biggest risk is that one day the model quietly gains a tool it should not have—added by a framework upgrade or exposed by a config typo. Pin down the exact list of tools visible to the model in a test.

Right now the model sees 14 tools: 9 retained framework built-ins plus Yoke's own 5. `ToolPermissionTests` triggers a model call, captures the tool list the model received, and performs an **exact-set equality check** against the union of two sets:

```java
private static final Set<String> KEPT_BUILT_IN = Set.of(
        "memory_save",
        "load_skill_through_path", "wait_async_results",
        "agent_spawn", "agent_send", "agent_list",
        "task_output", "task_cancel", "task_list");
private static final Set<String> OWN_TOOLS = Set.of("get_weather", "get_current_time", "calculate", "list_my_notes", "retrieve");
// Assert: visible to model == KEPT_BUILT_IN ∪ OWN_TOOLS (14 tools total)
```

Where 14 comes from: an unrestricted `HarnessAgent` has 23 built-in tools, 9 of which are turned off (web: `web_fetch`, `web_search`; files: `read_file`, `write_file`, `edit_file`, `list_files`, `glob_files`, `grep_files`; shell: `execute`) and 5 read-side memory/session tools are denied (`memory_get`, `memory_search`, `session_history`, `session_list`, `session_search`). `23 - 9 - 5 = 9` kept, plus Yoke's 5 = 14.

Those 5 read-side tools are denied because the model controls which file they read: `memory_get` only checks that a path stays under the workspace root—not inside the current user's directory—and `session_history` splices model-supplied IDs straight into a path. `@SafeId` at the HTTP boundary validates request IDs, not arguments the model passes to tools, so those tools would let the model read other users' data. Only `memory_save` stays, because it appends solely to the current user's fixed memory file and the model cannot choose the path.

A second test guards against silent framework changes: it asserts that `kept ∪ disabled/denied == all built-in tools of an unrestricted reference agent`, with both sides written out as **explicit literals** rather than derived from the reference agent. If a framework upgrade adds any built-in tool, the test fails and forces an explicit allow/deny decision. Reverse verification: dropping `retrieve` from registration turns the exact-set test red.

The sub-agent tools (`agent_spawn`, `agent_send`, `agent_list`, `task_*`) appear only on the main agent; sub-agents cannot see `agent_spawn` and cannot spawn further sub-agents, as verified in the previous section's table.

### Sharing One Toolkit Template Across Every Request

This inventory relies on one more invariant: Yoke registers its own tools and MCP tools once at startup into a single `Toolkit` template, and **every per-request agent reuses that template**. Sharing is safe because line 1 of `HarnessAgent.Builder.build()` is `toolkit.copy()`: framework built-ins register onto the copy, leaving the template untouched. Internally `Toolkit`'s registry is a `ConcurrentHashMap`, and copies share tool instances by reference, which means every tool instance must be stateless and thread-safe.

The template is wrapped in a thin record `SharedToolkit` (in `com.yoke.tool`, holding a single `Toolkit` field) so it does not collide by type with the prototype `Toolkit` bean registered by the official starter.

`SharedToolkitTests` guards this invariant: after three consecutive requests, the template still contains only Yoke's own tools; 16 virtual threads building agents concurrently all see the exact same tool set. Reverse verification: registering an extra tool onto the template inside `HarnessAgentFactory.create()` turns the test red.

## 9. Local Demo: Running Every Tool Through the Real Endpoints

The first three groups ran against a **real model**: local `bootRun` (`local` profile, Volcengine Ark `deepseek-v4-1-flash-260910`, Redis from `docker compose`), sending AG-UI requests to `POST /api/chat/stream`. The outputs below are real events pushed by the endpoint, trimmed in three ways for readability: omitted the verbose opening `RUN_STARTED` (which echoes the full request body), stripped unchanging `threadId`/`runId`/`messageId` fields, merged token-streamed `TOOL_CALL_ARGS` and `TEXT_MESSAGE_CONTENT` chunks into one line each, and omitted `CUSTOM token_usage`. There is no `done` event; clients concatenate text chunks themselves. *(The local run used Chinese prompts and the Chinese corpus; natural-language strings inside the payloads are translated to English below.)*

**1. Calculation** ("Calculate (1.5 + 2) * 4 / 7 for me, please use the tool"):

```
{"type":"TOOL_CALL_START","toolCallId":"call_00_tp6l…","toolCallName":"calculate"}
{"type":"TOOL_CALL_ARGS (merged)","delta":"{\"expression\": \"(1.5 + 2) * 4 / 7\"}"}
{"type":"TOOL_CALL_RESULT","toolCallId":"call_00_tp6l…","content":"\"2\"","role":"tool"}
{"type":"TEXT_MESSAGE_CONTENT (merged)","delta":"The result is **2**.\n\nSteps: (1.5 + 2) = 3.5 → 3.5 × 4 = 14 → 14 ÷ 7 = 2."}
{"type":"RUN_FINISHED"}
```

**2. Typed injection** ("List my notes". Because AG-UI's request body has no user field, the streaming endpoint always runs as `default`, so all streaming callers share one note list and one long-term memory—an open issue noted in Lesson 02, Section 12):

```
{"type":"TEXT_MESSAGE_CONTENT (merged)","delta":"I'll look up your notes now."}
{"type":"TOOL_CALL_START","toolCallName":"list_my_notes"}
{"type":"TOOL_CALL_ARGS (merged)","delta":"{\"limit\": 20}"}
{"type":"TOOL_CALL_RESULT","content":"\"Notes for current user (default):\\n1. Finish the first draft of Lesson 03 by Friday\\n2. Add a password to Redis\\n3. Read through the HarnessAgent sub-agent docs\"","role":"tool"}
{"type":"TEXT_MESSAGE_CONTENT (merged)","delta":"You have 3 notes: ... Would you like me to save these to long-term memory or sort them by priority?"}
```

The model's arguments contained only the `limit` it chose—no `userId`, because it cannot see that parameter. A real model does not try to sneak in a `userId` like our stub does, so "passing `userId=default` cannot forge identity" remains verified by `ScriptedModel` in `ToolConversationTests`. Switching users goes through `/api/chat`:

```
POST /api/chat  {"userId":"alice","sessionId":"real-alice2","message":"List my notes"}
→ {"sessionId":"real-alice2","reply":"You have 2 notes:\n\n1. Align retrieval citation format with product\n2. Evaluate authentication options for MCP servers\n\nWould you like me to expand on either of these?"}
```

**3. Cited retrieval** ("Why is stdio transport not allowed? Please search the knowledge base first." Note: this trace was captured before citation IDs switched to stable passage IDs, so it still shows `[1]` and `[2]`; see Section 4 for the current format):

The model issued three `retrieve` calls on its own: `top_k=8` for "why is stdio transport not allowed", `top_k=5` for "MCP transport stdio support restriction", and a third query for "`yoke.mcp.servers` configuration format transport restriction". The first result:

```
{"type":"TOOL_CALL_RESULT","content":"\"Found 2 relevant passages; cite using [id] when answering:\\n\\n[1] Source: Tools & Permissions\\nTools & Permissions / Connecting MCP Servers\\nExternal MCP servers can be connected via yoke.mcp.servers; only sse and streamable-http HTTP transports are allowed. Configuring stdio fails startup immediately because stdio lets the server spawn local processes from configuration.\\n\\n[2] Source: Yoke Overview\\nYoke Overview / What Is Yoke\\nYoke is a runnable single-module Spring Boot agent service...\"","role":"tool"}
```

Passage 1 is the exact answer; passage 2 is keyword-search noise (overlapping a few adjacent characters with the query)—the real-world cost of BM25 with Chinese bigrams alone. The final reply cited `[1]`, explicitly flagged what was its own inference ("this part is my inference about the design intent; the knowledge base only states 'lets the server spawn local processes from configuration'"), and listed sources at the end. In this run the model cited properly and did not fabricate—though it is a single sample.

Next I asked a question absent from the corpus, which turned up a noteworthy behavior:

- Asking simply "Please search the knowledge base: what is quantum entanglement?", the model called `retrieve` **zero times**, immediately replying "there is nothing to search in the knowledge base this time... the domain knowledge context I received is empty," and then gave a general physics explanation. It did not fabricate citations and did state it wasn't from the knowledge base, yet claiming "not in the knowledge base" without searching was still wrong—our tool description wasn't strong enough to pull it in.
- Rewording to "Please call the `retrieve` tool to search the knowledge base for: quantum entanglement", it called `retrieve`, received "No relevant passages found. Tell the user honestly that nothing was found in the knowledge base and do not fabricate.", and replied "Nothing relevant was found in the knowledge base... I won't make anything up."

In other words, the "nothing found" phrasing held firm via the tool's return text, while *whether to search at all* was up to the model.

So I added the explicit clause to `retrieve`'s description—"you must call this tool whenever the user explicitly asks to search the knowledge base or docs—never claim something is absent without searching" (guarded by a unit test)—and re-ran the original prompt ("Please search the knowledge base: what is quantum entanglement?") against the real model. This time it called `retrieve`, got back one unrelated hit ("What Is Yoke"), stated first "I searched the knowledge base and found nothing about quantum entanglement," and then separated out "Below is a general explanation from my own knowledge (not from the knowledge base)." That was a single re-run; one pass does not guarantee it will always comply.

The last two groups used the **stub model** (`ScriptedModel`: issues the specified tool call, then replies "(stub model) Tool returned: ..."), because the in-process MCP test server exists only in tests and isn't wired into the running app. It still drives the real `ChatController` and `HarnessAgent`:

**4. MCP** (`echo` on the in-process MCP server; the model sees the unprefixed name `echo`):

```
{"type":"TOOL_CALL_START","toolCallId":"call-1","toolCallName":"echo"}
{"type":"TOOL_CALL_RESULT","toolCallId":"call-1","content":"echo: Hello MCP","role":"tool"}
```

**5. Non-read-only MCP tool** (`write_note` is absent from the model's tool list; the stub forces a call to it):

```
{"type":"TOOL_CALL_START","toolCallId":"call-1","toolCallName":"write_note"}
{"type":"TOOL_CALL_RESULT","toolCallId":"call-1","content":"Error: Tool not found: write_note","role":"tool"}
{"type":"RUN_FINISHED"}
```

The framework immediately returns "Tool not found", the turn completes cleanly with `RUN_FINISHED`, and the server's `write_note` invocation counter stays at 0.

`./gradlew build` result: **332 tests, all passing, 0 skipped** (measured after merging the Lesson 02 fixes and applying two rounds of code review; Lesson 02 had 134).

## 10. Pitfalls Log

1. **Tool argument validation reads `ToolUseBlock.content` (raw JSON), not `input`**: constructing a `ToolUseBlock` manually in tests with only `input` fails with `"argument content is null"`—supply both.
2. **The `rag` package is marked for removal** (`@Deprecated(forRemoval = true)`), so retrieval belongs in the application layer; `rag-simple` also pulls in Tika, Milvus, Qdrant, Elasticsearch, and more (full list in Section 4).
3. **MCP tools require approval by default**: only tools marked with `readOnlyHint` skip confirmation; on an HTTP service with no confirmation channel, all other MCP tools silently end the turn with an empty reply, so Yoke registers only read-only tools.
4. **The SSE client treats the full SSE URL as `baseUri`**: if the server advertises an absolute message endpoint URL, the client rejects it as mismatching `baseUri`—advertise a relative path instead.
5. **`HarnessAgent.Builder.build()` copies the `Toolkit`**: I initially wrote a copy layer assuming built-in tool registration would mutate the template; reading the source showed line 1 of `build()` already copies it, so the template can be shared across requests. The `Builder` itself still cannot be shared (Lesson 02).
6. **Sub-agents do not inherit `disableWebTools`**: blocking web tools requires `ToolsConfig.deny`, which applies to both built-in `general-purpose` and all declared sub-agents.
7. **An empty declared `tools` list means "inherit all"**: expressing "zero business tools" requires a non-existent placeholder name, and even then `load_skill_through_path` remains.
8. **Same-ID collisions are silent, and workspace files win**: a `general-purpose.md` file can silently replace the built-in sub-agent.
9. **Workspace `tools.json` can spawn local processes**: the Lesson 02 pitfall (reading `tools.json` when no explicit `toolsConfig` is passed) carries heavier stakes here—`stdio` MCP servers declared in `tools.json` really do get spawned, bypassing transport validation; confirmed via controlled test.
10. **Malformed front matter only logs WARN and skips the file**: no exception is thrown, so a YAML typo makes a sub-agent vanish silently.
11. **`classpath:` vs `classpath*:`**: `classpath:knowledge/*.md` throws `FileNotFoundException` when the directory is missing, whereas `classpath*:` quietly returns empty—a missing knowledge directory should not break startup.
12. **Timezone DST boundary**: our tests use a fixed clock at `2026-11-01T07:30:00Z`, which happens to be the exact morning `America/New_York` ends daylight saving time at 2:00 AM, yielding `02:30 -05:00` instead of the `03:30 -04:00` I assumed when writing the assertion first.
13. **`String` tool return values are JSON-quoted inside `TOOL_CALL_RESULT.content`** (serialized by the default converter), whereas text results from MCP tools are unquoted.
14. **Volcengine Ark's embedding model does not use standard `/embeddings`**: `doubao-embedding-vision` uses `/embeddings/multimodal` with different request body, response structure, and no batching; hitting `/embeddings` is rejected outright (`does not support this api`). Having an OpenAI-compatible `base-url` does not guarantee every embedding model speaks `/embeddings`—check which endpoint the model actually supports.
15. **Resetting citation numbers to `[1]` per search causes collisions**: models run multiple searches per turn, so different `[1]`s point to different passages and citations cannot be traced back. Use each passage's own ID instead.
16. **Positional passage IDs break across redeploys**: IDs persist in Redis history; inserting a section near the top of a doc shifts `#2` onto different text. Switching to `filename#<first 8 hex chars of SHA-256>` guarantees the same ID always points to the same text.
17. **`classpath*:` gathers same-named files from every classpath root**: because passage IDs start with the filename, duplicate filenames collide and can overwrite each other during fusion. Duplicate filenames now fail startup.
18. **Never use real data as a prompt format example**: when the model is told to copy citation IDs verbatim, using a real passage like `[api-usage.md#2]` as an example invites phantom citations. Make examples unmistakably placeholders.
19. **Harness built-in tools are absent from the startup `Toolkit` template**: they are added per request inside `build()`, so an MCP collision check against the template alone misses them. Maintain an explicit list and cross-check it against a real agent in tests.
20. **Lazy index building dumps the cost onto the first user**: with Ark's one-request-per-text multimodal API, the first `retrieve` caller would wait for the entire corpus to embed. Prebuilding in the background on `ApplicationReadyEvent` moves it off the request path without causing slice tests to call external APIs.

## 11. What Was Not Verified

- **Real-model behavior**: every tool in this lesson was run once or twice with `deepseek-v4-1-flash` over `POST /api/chat/stream` (calculator including division by zero, clock, notes, weather, five retrieval phrasings, both sub-agents, tool list); after switching to stable citation IDs, multi-query retrieval and sub-agent delegation were re-checked against the real model with no broken IDs. With only one or two samples per prompt, tool-selection stability across phrasings and citation discipline over longer turns remain unverified.
- **Connection to the model service**: real runs intermittently dropped mid-stream with `SSLException: bad_record_mac`. Four of 13 cases failed in the first pass, and 2 of those 4 failed again on rerun; after restarting the app, 20 consecutive simple calls (10 without tools, 10 with `calculate`) all succeeded, yet running all 13 cases again still dropped 1 on its very first model call (0.1 s). Drops occurred on both first calls and post-tool second calls with no clear pattern. Root cause was not identified—suspected local proxy or connection reuse.
- **Content-hash citation ID format**: after switching from `filename#index` to `filename#<8-hex-digest>`, we have not re-verified against a real model whether it reliably copies 8-character hex IDs verbatim.
- **Embedding services**: `ArkEmbeddingClient` was manually run against real Volcengine Ark (Section 5), while background warmup was tested only against a local stub; `OpenAiEmbeddingClient` was tested only against a local stub; RRF fusion quality on real vectors was not evaluated; retrieval was eyeballed on four short docs and a handful of queries with no eval set—recall and precision are **unknown**.
- **Third-party MCP servers**: only the in-process official SDK server was verified for handshake, tool listing, and invocation. TLS, auth failures, reconnects, runtime tool-list changes, and concurrent invocations are **unverified**.
- **Sub-agents**: only single delegations were tested; concurrent delegation, background tasks (`timeout_seconds=0`), and nesting depth limits were not tested, and the readable scope of `load_skill_through_path` was not audited.

### Known Limitations

These are not unverified gaps—they are current behavior:

- If any configured MCP server is unreachable, application startup fails; a single downed server blocks restarts, with no "optional server" mode or background reconnect.
- Concurrent requests for the same session are not serialized; callers must coordinate this themselves.
- `HarnessAgent.close()` waits on global async-write quiescence (up to 5 seconds), coupling concurrent requests during cleanup.
- The streaming endpoint's request body carries no user identifier, so all streaming callers run as `default` and share one note list and one long-term memory. In real runs, the model referenced content from another session.

## 12. What We Learned and What's Next

This lesson gave Yoke hands and a bookshelf without loosening its permission boundaries:

- Tools are plain `@Tool` methods whose `description` explains **when to use them**; business context flows through `RuntimeContext` via **typed injection** rather than model arguments—invisible, unforgeable, and fail-closed when missing.
- Treat every model-supplied argument as untrusted: `calculate` uses a hand-written recursive-descent parser instead of `eval`, bounded in length, nesting depth, and digit count.
- Retrieval sits behind an application-layer `RetrievePort` (the framework's `rag` package is deprecated for removal), **tool-based and single-channel**: BM25 keyword fallback is always available, vectors and keywords combine via RRF, failure in one channel falls back to the other, and the vector index prebuilds in the background on app readiness so the first user does not wait.
- Citation IDs are written into replies and persisted in history, so they are **content-addressed** (`filename#digest`) and never point at different text across redeploys; duplicate filenames fail startup; prompt examples use unmistakable placeholders.
- MCP allows only HTTP transports at runtime and fails invalid config at **startup**; connections close in reverse order without masking the primary error; because AgentScope requires confirmation for non-read-only MCP tools and HTTP has no confirmation channel, registration exposes only tools declared read-only, hiding the rest completely; name-collision checks include Harness built-ins added per `build()`.
- Sub-agents support both programmatic and workspace-file declarations, but **do not inherit `disableWebTools`**, so `ToolsConfig.deny` is mandatory as the backstop; same-ID collisions are silent in the framework, so Yoke rejects them at startup.
- Embedding protocols vary by model—changing `base-url` alone cannot talk to Volcengine Ark's multimodal embedding model, hence the `protocol` switch and dedicated client; always verify against the real endpoint rather than trusting stubs alone.
- Lock permissions down with **exact-set tests**, and **enumerate the tools sub-agents actually see**—testing only the main agent misses sub-agent escapes, and the "must never see" list must include read-side memory and session tools.
- Every critical guarantee was reverse-verified: break the key line, confirm the test turns red, then restore it.

Next up is **A2A and Nacos**: right now Yoke is a standalone service chatting and invoking its own tools. Next, we expose it for discovery and invocation by other agents (the A2A protocol) and wire in Nacos for service registration and prompt configuration so multiple agent services can collaborate.

---
[← Previous: Lesson 02 — Harness Layer](02-harness-engineering.md) | [Back to README](../../README.md) | [Next: Lesson 04 — Interoperability →](04-interoperability-a2a-nacos.md)
