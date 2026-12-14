# 014 · Request context: correlation IDs, per-request state

> **One-line summary:** Request context is the data that belongs to one request for as long as it's being served (who is calling, which request this is, when it must finish), and a correlation ID is the part of it that travels into every log line and every downstream call, so all the work done for one request can be found and joined later.
> **Track:** BE · **Prerequisites:** [001 · Request → response lifecycle](../001-request-response-lifecycle/), [009 · Authentication](../009-authentication/), [013 · Middleware and the request pipeline](../013-middleware/)

## 1. The problem

A customer reports: "Checkout failed at about 14:02 with *something went wrong*." You open the logs for 14:01–14:03 and find this, interleaved with a few thousand other lines:

```text
14:02:07.114 INFO  order created id=9913
14:02:07.120 WARN  payment provider timeout after 3000ms
14:02:07.121 INFO  order created id=9914
14:02:07.130 ERROR inventory reservation failed: conflict
14:02:07.131 INFO  payment captured
```

Which of these lines belong to the customer's request? You can't tell. The server handled hundreds of requests concurrently, on many threads, and each wrote lines as it went. Nothing in a line says which request wrote it. The failure is in the logs, but it can't be connected to the report.

It gets worse across services. The checkout service called payments, which called a fraud check. Each has its own logs, on different machines, with clocks that disagree by a few milliseconds. Matching lines by timestamp is guesswork.

A second, quieter problem sits underneath: data the request needs everywhere. The authenticated user (entry 009) is known in the authentication middleware, but the repository five calls deeper needs the tenant ID to filter rows, the audit logger needs the user ID, and the HTTP client needs the deadline. Passing all of these as parameters through every function in between clutters every signature. Storing them in a global variable breaks the moment two requests run at once.

Both problems have the same shape: some data belongs to *this request*, not to the process and not to one function, and it has to be available everywhere the request's work goes.

## 2. From first principles

### 2.1 Three lifetimes of data in a server

Every value in a server lives for one of three spans:

| Lifetime | Examples | Where it lives |
|---|---|---|
| **Process** | configuration, connection pools, caches | fields, singletons |
| **Request** | user, tenant, request ID, deadline, locale, a per-request cache | *request context* |
| **Call** | the order being validated, a loop counter | parameters, local variables |

Request-scoped data is the awkward middle. It's created at the edge of the request (by middleware, entry 013), read deep inside it, and must disappear when the request ends. Neither of the other two mechanisms fits: process-level storage is shared by all concurrent requests, and call-level storage has to be passed explicitly through every frame.

### 2.2 Identifying a request: request ID, correlation ID, trace ID

These terms overlap, and people use them loosely. Precisely:

- A **request ID** identifies one HTTP request received by one service.
- A **correlation ID** identifies one logical operation across everything it touches: several services, a queue, a background job. Each service that handles part of it logs the same correlation ID.
- A **trace ID** is the correlation ID of distributed tracing. Tracing adds a **span ID** per unit of work and records each span's parent, so the calls form a tree with timings, not just a set of lines that share an ID.

In a single service with no tracing, the request ID *is* the correlation ID, and most teams use one header for both. The de facto header is `X-Request-ID`. It isn't defined by any RFC. Load balancers and platforms add their own: Heroku's router sets `X-Request-ID`, and AWS Application Load Balancers add `X-Amzn-Trace-Id`.

The standard form is W3C **Trace Context**, a W3C Recommendation that defines two headers. `traceparent` carries the ID in a fixed format:

```text
traceparent: 00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01
             │  │                                │                │
             │  trace-id (16 bytes, hex)         parent-id        trace-flags
             version                             (8 bytes, hex)   (01 = sampled)
```

The trace ID stays the same for the whole operation. Each hop replaces the parent ID with the ID of its own span before calling the next service, which is how a tracing backend rebuilds the tree. An all-zero trace ID or parent ID is invalid. `tracestate` carries vendor-specific data alongside. A related W3C specification, **Baggage**, defines a `baggage` header for arbitrary key–value pairs that should travel with the request.

### 2.3 The rules for a correlation ID

1. **Assign it at the edge.** The first component you control (gateway or outermost middleware) checks for an incoming ID. If there is none, or it's invalid, it mints one, usually a random UUID. Entry 013 put the request-ID middleware first in the pipeline for this reason: every later layer, including the error mapper, can then use it.
2. **Treat an incoming ID as untrusted input.** It will be written into logs. A value containing a newline can forge a log line (log injection, CWE-117); a 50 KB value bloats every line. Accept it only if it matches a strict pattern and a length limit; otherwise replace it. Whether to accept one from the public internet at all is a choice: accepting it lets a client quote an ID in a support ticket; replacing it guarantees uniqueness. A common compromise is to keep your own ID and log the client's alongside it.
3. **Put it in every log line.** Not by remembering to add it to each `log.info` call, but by putting it in the logging context once so the log format adds it.
4. **Send it on every outgoing call.** HTTP requests to other services, messages put on a queue, jobs scheduled for later. A job that runs an hour later on a worker should log the same ID as the request that created it.
5. **Return it to the client.** Echo it in a response header, and include it in error bodies. "Something went wrong (reference `9f1c…`)" turns a vague report into a single search.

### 2.4 Where request context is stored

Three mechanisms exist. Entry 013 named them; here's how each behaves.

**Passed explicitly.** Go's `context.Context` is the clearest example: by convention it's the first parameter of every function on the request path. Values are attached with `context.WithValue`, which returns a new context, so data flows only inward. The same object carries the deadline and cancellation: when the client disconnects or the deadline passes, every function holding the context can see it. The Go documentation limits values to request-scoped data that crosses API boundaries, not optional parameters. The cost is the extra parameter everywhere; the benefit is that nothing is hidden and nothing can leak to another request.

**Attached to the request object.** Servlet request attributes, `res.locals` in Express, `ctx.state` in Koa. Fine in code that has the request object; useless in a repository that doesn't.

**Ambient (implicit) storage.** A slot that's set at the start of the request and read anywhere on its execution path without being passed. In a thread-per-request server, that path is a thread, so the slot is a `ThreadLocal`: each thread sees its own value. In Node.js, one thread serves many requests interleaved at every `await`, so a thread-local would be wrong; `AsyncLocalStorage` (in `node:async_hooks`) follows the *asynchronous* call chain instead: `als.run(store, fn)` makes `store` visible to `fn` and to every callback and promise continuation it starts.

Ambient storage is what logging frameworks and security libraries use, because they can't ask every application function to pass a context along. It's also where most request-context bugs come from.

### 2.5 How ambient context fails

A thread-local is correct only while two assumptions hold: the request's work runs on the thread that set the value, and the value is removed before that thread does anything else.

**Leaks across requests.** Server threads are pooled. If a request sets the thread-local and never clears it, the next request on that thread starts with the previous request's user ID, tenant or request ID. With a user ID, that's a data leak between customers, not just a wrong log line. The only reliable pattern is set in a `try` and clear in a `finally`, at a single place (the middleware that owns the request), so an exception can't skip the cleanup.

**Losses across threads.** Work handed to another thread doesn't see the context: an `ExecutorService`, a `CompletableFuture.supplyAsync`, a Spring `@Async` method, a parallel stream. The log lines from that work have no request ID, and code that reads the current user finds none, or, if a pooled thread wasn't cleaned up, finds someone else's. `InheritableThreadLocal` copies values when a thread is *created*, which doesn't help with pools whose threads were created long before the request. The fix is to **capture and restore**: read the context on the submitting thread, wrap the task so it binds that context on the worker thread before running and clears it afterwards. Spring's `TaskDecorator` and Spring Security's `DelegatingSecurityContextExecutor` are this pattern; OpenTelemetry's `Context.wrap` and `Context.taskWrapping` are the same thing for trace context.

**Reactive and callback code.** In reactive pipelines (Project Reactor, RxJava), one request's steps hop between threads at every operator, so thread-locals are wrong by design. Reactor carries its own immutable `Context` with the subscription instead, and bridges to thread-locals only at defined points.

### 2.6 Java's direction: scoped values

`ThreadLocal` has two weaknesses visible above: any code can call `set` at any time, and nothing forces a `remove`. Java's **scoped values** (`ScopedValue`, preview in Java 21 via JEP 446, made final in JDK 25 via JEP 506) bind a value for the extent of one method call:

```java
static final ScopedValue<String> REQUEST_ID = ScopedValue.newInstance();

ScopedValue.where(REQUEST_ID, id).run(() -> handle(request)); // bound only inside run()
```

The value is immutable while bound and is unbound automatically when `run` returns or throws, so the leak in §2.5 can't happen. The binding is visible in the method and everything it calls on that thread. Combined with structured concurrency, subtasks forked inside the scope inherit it. This makes the capture-and-restore discipline a property of the API instead of a rule each team has to remember.

### 2.7 Per-request state beyond identity

Request context also carries:

- **A deadline.** If the client gives up after 10 seconds, a database query started at second 9 with its own 30-second timeout wastes resources. Carry the remaining time and give each downstream call no more than what's left. gRPC propagates deadlines between services this way, in the `grpc-timeout` header.
- **A per-request cache.** "Load the current user" may be called by the layout, the page and three helpers in one request. Memoizing it for the request runs the query once, without the cross-request staleness of a process-wide cache.
- **Authorization facts.** Tenant ID, roles, scopes. The data layer reads the tenant from context to scope every query, which removes the chance of a handler forgetting the filter (entry 011).

What doesn't belong there: business inputs that a function actually depends on. If `calculatePrice` reads the customer's currency from ambient context, its result depends on something its signature hides, and it can't be called correctly from a test or a batch job without faking a request. Keep context for cross-cutting data; pass domain data as parameters.

### Self-check

- A service accepts `X-Request-ID` from clients and writes it into logs unchanged. Name two ways a client can abuse that.
- A thread pool of 200 threads serves requests. A handler sets a thread-local user ID and has no `finally`. When does the bug show up, and what does it look like?
- Why does `InheritableThreadLocal` not fix missing request IDs in tasks submitted to a fixed thread pool?

<details>
<summary>Answers</summary>

- A value with a newline can forge extra log lines (for example, a fake `ERROR` line or a line carrying a different user's ID), which misleads anyone reading the logs or alerting on them. A very long value inflates every log line for that request, which costs storage and can be used to flood the logging pipeline. Two IDs that collide (reused deliberately) also make two requests indistinguishable.
- Every request leaves its user ID behind on its thread, but the bug only shows when a later request on that thread *reads* the value without having set it first: an anonymous endpoint, a code path that sets it only on success, or a handler that threw before setting it. That request then runs as whichever user the thread last served: a cross-customer data leak that appears rarely and seemingly at random, because it depends on which of the 200 threads picks up which request.
- It copies the parent's values once, when the child thread is created. Pool threads are created when the pool starts or first grows, not when a task is submitted, so they hold whatever was set when they were created, often nothing, or a stale value from an unrelated request. Context must be captured at *submit* time and bound when the task runs.

</details>

## 3. Diagram

One correlation ID across two services, a queue and the logs:

```mermaid
sequenceDiagram
    participant C as Client
    participant G as Gateway
    participant O as Orders service
    participant P as Payments service
    participant Q as Queue
    participant W as Email worker

    C->>G: POST /checkout (no ID)
    Note over G: mint id = 9f1c
    G->>O: POST /checkout + x-request-id 9f1c
    Note over O: bind 9f1c to context, log lines carry it
    O->>P: POST /charges + x-request-id 9f1c
    P-->>O: 201 (logged with 9f1c)
    O->>Q: message, header request_id 9f1c
    O-->>G: 201 + x-request-id 9f1c
    G-->>C: 201 + x-request-id 9f1c
    Q->>W: message (minutes later)
    Note over W: bind 9f1c from message, log lines carry it
```

The lifecycle of thread-local context on a pooled thread, and where the two failures from §2.5 enter:

```mermaid
flowchart TD
    start(["Request arrives on pooled thread T"]) --> bind["Middleware: set context (id, user)"]
    bind --> work["Handler, services, repository read context"]
    work --> async{"Work handed to another thread?"}
    async -- "plain submit" --> lost["Worker sees no context or a stale one"]
    async -- "wrapped: capture, then bind on worker" --> ok["Worker logs the same id"]
    async -- no --> done["Response written"]
    ok --> done
    lost --> done
    done --> clear{"Cleared in finally?"}
    clear -- yes --> free(["T is clean for the next request"])
    clear -- no --> leak(["Next request on T starts with this user"])
```

## 4. Code

[`RequestContext.java`](../../code/src/main/java/foundations/e014_request_context/RequestContext.java) is a thread-local request context in about 55 lines. Its test is [`RequestContextTest.java`](../../code/src/test/java/foundations/e014_request_context/RequestContextTest.java).

The core is `runWith`, the only way to bind a context. It's the scoped-value shape from §2.6 built on a `ThreadLocal`:

```java
Context previous = CURRENT.get();
CURRENT.set(ctx);
try {
    return work.get();
} finally {
    if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
}
```

- **Binding and clearing happen in one place.** The `finally` runs whether `work` returns or throws. `contextIsClearedAfterTheRequestEvenWhenItThrows` throws from inside the scope and then checks that the same thread has no context left: the leak from §2.5 can't happen through this API.
- **Restoring, not just clearing.** `nestedScopeRestoresTheOuterContext` binds request B inside request A and checks A is visible again afterwards. Code that unconditionally called `remove()` would leave the rest of A with no context at all.
- **Code deep in the stack needs no parameters.** `deepInTheCallStack` takes nothing, yet `logLine` prefixes its output with `request_id=req-a`. `logLine` stands in for a logging MDC, and `outboundHeaders` shows rule 4 from §2.3: an outgoing call carries the same ID.
- **`propagate` is capture-and-restore.** It reads the context when the task is *wrapped*, on the request thread, and binds it with `runWith` when the task *runs*. `poolThreadDoesNotSeeTheContextUnlessItIsPropagated` submits two tasks to a pool: the plain one logs `request_id=-`, the wrapped one logs `req-a`, and afterwards the pool thread is empty again.
- **`correlationId` validates untrusted input.** `wellFormedCallerIdIsReusedAndUnsafeOnesAreReplaced` sends an ID containing a newline and a forged `request_id=admin`, and one of 65 characters; both are replaced with a fresh UUID.

What the example leaves out: a real logging framework, async I/O, and tracing spans. It's synchronous and single-process so the thread behavior is visible in plain assertions.

Run the tests:

```bash
cd code
./gradlew test --tests 'foundations.e014_request_context.*'
```

### Self-check

- `propagate` reads `CURRENT.get()` outside the returned lambda. What happens if that read is moved inside the lambda?
- Why does `runWith` save and restore `previous` instead of always calling `remove()`?
- `Context` is a record with no setters. What could go wrong if it were a mutable object shared with tasks on other threads?

<details>
<summary>Answers</summary>

- The read would happen when the task runs, on the worker thread, which reads the *worker's* slot. That's empty (or stale), so the wrapper would propagate nothing. Capture must happen on the thread that has the context, at submit time.
- Scopes can nest: a request may run a sub-operation under a different context (an internal call made as a system user, a batch processing items one by one). Always calling `remove()` would leave the remainder of the outer scope with no context. Restoring the previous value makes `runWith` composable, the same guarantee scoped values give.
- Two threads could read and write it at the same time, a data race with no happens-before ordering, so one thread can see a half-updated or old value. Worse, a task that changes the "user" would change it for the request thread too. Immutable context means a task can only see the values that existed when it was captured.

</details>

## 5. Trade-offs and failure modes

**Explicit versus ambient.** Explicit context (Go's style) makes every dependency visible and can't leak, at the cost of a parameter on every function and some friction for libraries. Ambient context keeps signatures clean and lets logging and security libraries work without cooperation, at the cost of hidden inputs and the leak and loss problems in §2.5. Most Java and Node.js services use ambient storage for logging and security context, and explicit parameters for everything the business logic depends on.

**Costs.**

- **Header plumbing.** Every HTTP client, queue producer and job scheduler must forward the ID. One client that doesn't breaks the chain from that point on. Tracing libraries mostly solve this by instrumenting common clients automatically.
- **Log volume.** An ID on every line adds a few dozen bytes per line. That's almost always worth it.
- **Sampling.** Tracing systems usually record only a fraction of traces. The trace ID should still be logged for every request; otherwise unsampled requests are as unsearchable as before.

**How it fails in production.**

- **Context leak between requests.** A thread-local set without `finally` cleanup. Symptoms: log lines with the wrong request ID; in the worst case, a user seeing another user's data. Rare, intermittent, and hard to reproduce, because it depends on which thread picks up which request.
- **Lost context in async work.** Log lines from executors, `@Async` methods, scheduled callbacks or parallel streams with no request ID; a security check that finds no authenticated user in a worker thread and fails, or, worse, uses a default.
- **The chain breaks at a queue.** The HTTP request carries the ID; the message it publishes doesn't. The worker's logs can't be joined to the request that caused them, which is exactly where failures are hardest to diagnose.
- **Trusting the incoming ID.** Log injection, unbounded length, or using a client-supplied ID as a key for anything that matters (rate limits, idempotency). An ID is for finding logs, not for making decisions.
- **Errors without the ID.** The error mapper runs outside the layer that sets the ID, so the `500` response, the one users report, carries no reference (entry 013 tests this ordering).
- **Context abused as a parameter channel.** Business logic reading values from context that it should take as arguments. The code works in requests and fails in tests, batch jobs and message handlers that have no request.

## 6. In the real world

**Callwise.** Callwise shows per-request state clearly, and also shows the logs that correlation IDs would fix:

- **A per-request cache.** [`src/lib/data/index.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/data/index.ts) wraps `getCurrentUser` and `getOwnedAssistant` in React's `cache()`. React invalidates that cache for every server request, so a layout and its page can both call `getCurrentUser()` and the session and database lookup run once per request, without one user's result being reused for another. That's the per-request cache from §2.7.
- **Ambient request data.** `getCurrentUser` calls `auth()` with no arguments, and Next.js's `headers()` and `cookies()` likewise take none. They read the current request from ambient storage set by the framework, so they work anywhere in the server render, and only during a request.
- **Correlation keys from the outside.** The phone line ([`src/lib/twilio.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/twilio.ts)) derives a stable conversation ID from Twilio's `CallSid` with `conversationIdFor`, so every webhook request during one phone call maps to the same conversation. The `CallSid` plays the role of a correlation ID assigned by an upstream system. The web chat widget generates a `conversationId` in the browser and sends it with each message for the same purpose.
- **What's missing.** The error logs in the API routes (for example `console.error("chat: retrieval failed", error)` in [`src/app/api/chat/route.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/chat/route.ts)) carry no request or conversation ID, and the error responses carry no reference. With several assistants handling traffic at once, a log line like that can't be tied to a customer's report. Applying §2.3 would mean minting or reading an ID in one place, putting it in each log line and returning it in the error body.

**A typical Spring Boot service.**

- **Logging context:** SLF4J's MDC (`MDC.put("requestId", id)` and `MDC.clear()` in a servlet filter's `finally`) is a thread-local map, and the log pattern prints it with `%X{requestId}`. With Micrometer Tracing on the classpath, Spring Boot puts `traceId` and `spanId` into the MDC and propagates W3C `traceparent` headers on instrumented clients.
- **Ambient framework context:** `RequestContextHolder` exposes the current request's attributes through a thread-local, and `@RequestScope` beans give one bean instance per HTTP request through a scoped proxy. Spring Security's `SecurityContextHolder` uses a thread-local by default.
- **Crossing threads:** none of these follow work onto another thread by default. A `TaskDecorator` on the `ThreadPoolTaskExecutor` (for the MDC) and `DelegatingSecurityContextExecutor` (for the security context) apply capture-and-restore.

**Elsewhere.** Go passes `context.Context` explicitly and uses it for cancellation as much as for values. Node.js frameworks and logging libraries build per-request logging on `AsyncLocalStorage`. OpenTelemetry defines one context API for all languages: propagators read and write `traceparent`, `tracestate` and `baggage` at process boundaries, and the context is held in the language's ambient mechanism in between.

## 7. Interview Q&A

**Q:** What's a correlation ID, and how would you implement one?
**A:** It's an identifier for one logical operation that's attached to every log line and every downstream call that operation causes, so its work can be found across threads, services and queues. The outermost middleware or gateway reads an incoming ID, validates it, and mints a UUID if it's missing or malformed. It stores the ID in the request context, where the logging framework picks it up for every line, and HTTP clients, message producers and job schedulers copy it into outgoing headers. It's echoed in the response and included in error bodies so users can quote it. With distributed tracing, the W3C `traceparent` trace ID plays this role.

**Q:** What's the difference between a request ID and a trace ID?
**A:** A request ID usually identifies one request received by one service; a trace ID identifies the whole operation across services. Tracing also gives each unit of work a span ID and records its parent span, so the backend can reconstruct a tree of calls with timings rather than just a set of log lines sharing an ID. In a single service without tracing, they're effectively the same thing.

**Q:** How do you make request context available deep in the call stack without passing it everywhere, and what are the risks?
**A:** Use ambient storage: a `ThreadLocal` (or MDC) in a thread-per-request Java server, `AsyncLocalStorage` in Node.js, or a scoped value in modern Java. The risks are leaks and losses. A thread-local not cleared in a `finally` leaks into the next request on that pooled thread, possibly another user's identity. Work moved to another thread doesn't see the context unless it's captured at submit time and restored on the worker. Scoped values remove the leak by unbinding automatically when the scope ends.

**Q:** Your logs from `@Async` methods have no request ID. Why, and how do you fix it?
**A:** The MDC is a thread-local, and `@Async` runs the method on an executor thread that never had the request's values. `InheritableThreadLocal` doesn't help because pool threads are created before the request. Fix it by capture-and-restore: configure a `TaskDecorator` on the executor that copies the MDC map on the calling thread, sets it on the worker before the task runs, and clears it in a `finally`. The same applies to the security context, with `DelegatingSecurityContextExecutor`.

**Q:** Should a service trust an `X-Request-ID` sent by a client?
**A:** Only after validation, and only for finding logs. The value will be written into log lines, so it must be restricted to a safe alphabet and length to prevent log injection and bloat; anything else is replaced. Public clients can also reuse IDs, so it can't be assumed unique. Many services keep their own generated ID as the primary key and log the client's ID next to it. It should never drive decisions such as rate limiting or idempotency.

## 8. References

- W3C Recommendation, *Trace Context* (the `traceparent` and `tracestate` headers). https://www.w3.org/TR/trace-context/
- W3C, *Propagation format for distributed context: Baggage*. https://www.w3.org/TR/baggage/
- OpenTelemetry documentation, *Context propagation*. https://opentelemetry.io/docs/concepts/context-propagation/
- MITRE, *CWE-117: Improper Output Neutralization for Logs*. https://cwe.mitre.org/data/definitions/117.html
- Java SE 21 API, `java.lang.ThreadLocal` and `java.lang.InheritableThreadLocal`. https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/ThreadLocal.html
- JEP 446, *Scoped Values (Preview)*, and JEP 506, *Scoped Values*. https://openjdk.org/jeps/446 and https://openjdk.org/jeps/506
- Go standard library, `context` package. https://pkg.go.dev/context
- Node.js documentation, *Asynchronous context tracking* (`AsyncLocalStorage`). https://nodejs.org/api/async_context.html
- SLF4J, `org.slf4j.MDC` (Mapped Diagnostic Context). https://www.slf4j.org/api/org/slf4j/MDC.html
- Spring Boot reference, *Tracing* (Micrometer Tracing, log correlation). https://docs.spring.io/spring-boot/reference/actuator/tracing.html
- Spring Security reference, *Concurrency Support* (`DelegatingSecurityContextExecutor`). https://docs.spring.io/spring-security/reference/features/integrations/concurrency.html
- React documentation, `cache`. https://react.dev/reference/react/cache
- gRPC documentation, *Deadlines*. https://grpc.io/docs/guides/deadlines/
- Heroku Dev Center, *HTTP Request IDs*. https://devcenter.heroku.com/articles/http-request-id
- AWS documentation, *Request tracing for your Application Load Balancer* (`X-Amzn-Trace-Id`). https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-request-tracing.html
