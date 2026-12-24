# 019 · Error handling: error models, propagation, client contracts

> **One-line summary:** Error handling is three decisions: how the code *represents* a failure (an error model), how the failure *travels* from where it's detected to where it can be answered (propagation), and what the client is *promised* about it on the wire (the contract), which for HTTP APIs is a status code plus a machine-readable body such as RFC 9457 problem details.
> **Track:** BE · **Prerequisites:** [004 · HTTP status codes](../004-http-status-codes/), [008 · Validation](../008-validation/), [013 · Middleware](../013-middleware/), [014 · Request context](../014-request-context/), [015 · Layered architecture](../015-layered-architecture/)

## 1. The problem

A mobile client calls an order API and gets back:

```http
HTTP/1.1 500 Internal Server Error
Content-Type: text/plain

org.postgresql.util.PSQLException: ERROR: duplicate key value violates unique constraint "orders_cart_id_key"
  Detail: Key (cart_id)=(9f1c…) already exists.
  at org.postgresql.core.v3.QueryExecutorImpl.receiveErrorResponse(QueryExecutorImpl.java:2725)
  …
```

Everything about this response is wrong, and each wrong part is a separate mistake:

1. **The status lies.** The cart was already checked out. That's a conflict with the resource's current state, which the client caused and could resolve, so it's a `4xx`. A `500` tells the client "the server is broken", and a well-behaved client may retry it, which conflicts again.
2. **The body leaks.** It names the database, the driver, a table, a constraint, a value and a source line. None of that helps the client; all of it helps someone probing the system.
3. **The body can't be handled.** A client that wants to show "this order was already placed" has to search the text for `duplicate key`. That string changes the day the team switches database or renames the constraint, and the client breaks without any API change being announced.
4. **Nobody can find it later.** The client's bug report says "checkout fails sometimes". The server logs contain thousands of exceptions. Nothing links the report to the log line.

Each of these comes from not deciding something. This entry makes the decisions explicit.

## 2. From first principles

### 2.1 Two kinds of failure

Every failure a backend sees falls into one of two groups, and they need opposite handling.

| | Expected failures | Unexpected failures |
|---|---|---|
| Examples | Validation fails, resource not found, not allowed, state conflict, rate limit, card declined | Null dereference, broken invariant, database down, dependency timeout, out of memory |
| Whose fault | Usually the client's input or the current state | The server's code or its environment |
| Known in advance? | Yes: they're part of the operation's specification | No: if you knew about it, it would be a bug fix |
| Client can act on it? | Yes: fix input, refresh, ask the user | Only retry later, or report it |
| HTTP class | `4xx` (and some deliberate `5xx`, like `503` during maintenance) | `5xx` |
| What to log | Usually nothing, or a counter | Everything, once, with context |

**Expected failures are results.** "Card declined" isn't the system malfunctioning; it's one of the documented outcomes of `POST /payments`, as normal as success. The code must name it, the client must be told precisely, and nobody should be paged.

**Unexpected failures are defects or outages.** The code can't name what it didn't foresee, so it shouldn't try. It should stop the request cleanly, record everything for the engineers, and tell the client only that it failed and how to reference the incident.

Most error-handling bugs are one group treated as the other: a validation failure that surfaces as a `500` with a stack trace, or a database outage swallowed by a `catch` and reported as `404 Not Found`.

### 2.2 Error models: how code represents a failure

Inside the service, a failure has to be *some value*. The common options:

**Exceptions.** The failure unwinds the stack until something catches it. Intermediate layers don't have to mention it, which is the benefit and the risk: the signature `Order find(String id)` says nothing about "not found". Java's checked exceptions put failures in the signature, but they compose badly with lambdas and streams, so most modern Java code uses unchecked exceptions.

**Result values.** The function returns either a value or an error: `Result<Order, FindError>`, Go's `(Order, error)`, Rust's `Result<T, E>`. The failure is in the signature and the caller must look at it. The cost is that every layer has to pass it on explicitly.

**A closed set of domain errors.** Whichever transport you pick, the important design decision is that expected failures form a **closed, named set** per operation. In Java 21 a sealed interface expresses that directly:

```java
sealed interface DomainError permits NotFound, Conflict, Invalid {}
record NotFound(String resource, String id) implements DomainError {}
record Conflict(String reason) implements DomainError {}
record Invalid(Map<String, String> fieldErrors) implements DomainError {}
```

Because the set is closed, a `switch` over it is checked for exhaustiveness: a new kind of error without a mapping fails the build (§4). Because each case is a type with fields, the error carries *data* (which field, which resource) rather than a pre-formatted sentence, and the boundary decides how to render it.

A practical split many Java services use: **domain errors as a sealed type, carried by one unchecked exception**, so service code can `throw` through layers that don't care, and **everything else stays a plain exception**, meaning unexpected.

### 2.3 Propagation: detect low, handle high

A failure is usually *detected* deep in the stack and can only be *answered* at the top. The repository discovers that no row exists; only the HTTP layer knows that the answer is `404` with a JSON body. Between them is the rule from entry 015's layers:

> **Each layer translates the failure into its own vocabulary, or lets it pass untouched. It never exposes the vocabulary of the layer below.**

```text
repository   : no row, or SQLState 23505 (unique violation)
   ↓ translate
service      : DomainError.NotFound("order", "41"), DomainError.Conflict("cart already checked out")
   ↓ pass through
boundary     : 404 / 409 + problem details body
```

Three concrete rules follow.

**Translate where you have the meaning.** The repository knows that SQLState `23505` on `orders_cart_id_key` means "this cart already has an order". The service above it shouldn't parse driver exceptions, and the HTTP layer certainly shouldn't. So the repository (or the service, if the constraint encodes a business rule) catches that one specific case and throws `Conflict`. It doesn't catch *all* SQL exceptions: a connection failure isn't a conflict, and pretending it is hides an outage.

**When you wrap, keep the cause.** `throw new OrderStoreException("save failed", e)` keeps the original exception and its stack trace as the cause chain, so the log line at the top still shows the real origin. `throw new OrderStoreException("save failed")` throws the evidence away.

**Catch only what you can handle.** A `catch` block is justified when it does one of these: translates (above), recovers (retries a transient failure, uses a fallback), or adds context and rethrows. A `catch` that logs and returns `null`, or logs and rethrows, is neither: the first turns an error into a wrong answer, the second makes the same failure appear several times in the logs, once per layer, which makes incidents harder to read.

### 2.4 One boundary handler

All failures converge on a single place just before the response is written: a catch-all in the middleware pipeline (entry 013), or the framework's equivalent, such as Spring's `@RestControllerAdvice`. It's the only code that knows about HTTP status codes and response bodies, and it has three jobs:

1. **Map** each expected domain error to its status and body. This mapping is the API's error contract, so it lives in one place, not scattered across controllers.
2. **Contain** unexpected exceptions: log them once with full detail and the request ID, and return a generic `500` body.
3. **Guarantee a well-formed response.** Whatever was thrown, the client gets a status and a body in the documented format. Frameworks' default error pages (HTML, or a stack trace in development mode) never reach an API client.

Centralizing has a second benefit: every error response passes the same code, so it can carry the same headers (correlation ID from entry 014, `Cache-Control: no-store` if errors shouldn't be cached) and be counted in the same metric.

### 2.5 The client contract: status code first

The status code is the part of the contract every HTTP component understands: browsers, proxies, retry libraries, monitoring. Entry 004 covered choosing it; the error-specific rules are:

- **`4xx` means "the request is the problem; sending it again unchanged won't help"**, with documented exceptions: `408 Request Timeout` and `429 Too Many Requests` (RFC 6585 §4) mean "try again later".
- **`5xx` means "the server is the problem"**. The request may succeed later. Whether it's *safe* to retry depends on the method's idempotency (entry 003) or an idempotency key (entry 018), not on the status.
- **Distinguish the `5xx` that you mean.** `500` is a bug or an unclassified failure (RFC 9110 §15.6.1). `502 Bad Gateway` says an upstream the server depends on returned an invalid response (§15.6.3). `503 Service Unavailable` says the server is temporarily unable to handle the request, for example overloaded or in maintenance (§15.6.4). `504 Gateway Timeout` says an upstream didn't answer in time (§15.6.5). Monitoring that can tell "our bug" from "our dependency is down" saves the first ten minutes of an incident.
- **Say when to retry.** `429` and `503` can carry `Retry-After` (RFC 9110 §10.2.3), in seconds or as a date. Clients that honor it stop hammering a struggling server.

The status code alone is too coarse: `409` could mean "already checked out", "version mismatch" or "email already registered", and a client needs to tell them apart. That's the body's job.

### 2.6 The client contract: problem details (RFC 9457)

RFC 9457, *Problem Details for HTTP APIs* (2023, replacing RFC 7807 from 2016), defines a standard body for HTTP errors with the media type `application/problem+json`:

```http
HTTP/1.1 409 Conflict
Content-Type: application/problem+json

{
  "type": "https://api.example.com/problems/cart-already-checked-out",
  "title": "Cart already checked out",
  "status": 409,
  "detail": "Cart 9f1c… already has order 41.",
  "instance": "/carts/9f1c…/checkout",
  "orderId": 41
}
```

The members, and what each is for:

| Member | Meaning | Who reads it |
|---|---|---|
| `type` | A URI that identifies the **kind** of problem. When absent, it's treated as `about:blank`, meaning "no more than the status code says" | **Code.** Clients branch on this. |
| `title` | A short, human-readable summary of the kind. It shouldn't change between occurrences (except for localization) | Humans, logs |
| `status` | The HTTP status code, repeated. Advisory only: the real status is the one on the response line | Clients that see the body without the response line |
| `detail` | A human-readable explanation of **this** occurrence. It should help the client fix the problem, not debug the server | Humans |
| `instance` | A URI identifying this specific occurrence | Support, logs |

Anything else is an **extension member**, like `orderId` above. Clients must ignore extensions they don't recognize, which is what lets a server add new fields without breaking old clients.

The design rule that makes the contract stable:

> **Clients branch on `type` (and the status), never on `title` or `detail`.**

`type` is an identifier and stays fixed for the life of the API. `title` and `detail` are prose: they get rewritten, translated and made friendlier, and no client should break when they do. That fixes mistake 3 from §1: the client checks `type == ".../cart-already-checked-out"`, which stays true across database migrations.

Practical points:

- **The `type` URI doesn't have to resolve**, but if it does, a page documenting the problem is the natural place to explain what the client should do.
- **Use `about:blank` for problems that need no more than the status**, such as a generic `500` or `404`; the `title` should then be the status's standard reason phrase.
- **Multiple validation errors go in one response.** Reporting the first invalid field, then the next one after the client fixes it, costs one round trip per field. An extension such as `"errors": [{"field": "email", "message": "…"}]` reports them all (entry 008 collected them for exactly this reason).
- **Use the format consistently.** One endpoint returning problem details and another returning `{"error": "…"}` means every client needs two parsers. Consistency matters more than the particular format; RFC 9457 is the default worth picking because tools and frameworks already understand it.

### 2.7 What never goes in an error response

The `detail` of an unexpected failure is where leaks happen. The boundary handler must not copy into the body:

- exception messages or class names (they quote SQL, paths, hostnames, library versions);
- stack traces;
- internal identifiers that aren't part of the API (database IDs of other tenants, shard names);
- distinctions that reveal secrets: "wrong password" versus "no such user" tells an attacker which emails are registered, so login failures should be one indistinguishable answer.

The same rule applies to authorization (entry 011): if a caller isn't allowed to know a resource exists, `404` is the correct answer to "access denied", because `403` would confirm the resource is there.

What the client gets instead is a **reference**: the request ID from entry 014, as a header and an extension member. The client shows it ("Error reference: req-7f3a…"), the user quotes it, and an engineer finds the exact log line. That fixes mistake 4 from §1 without fixing mistake 2 the wrong way.

### 2.8 Logging: once, at the right level

The boundary handler is also where the failure is logged, and only there, to avoid the duplicate stack traces of §2.3.

- **Unexpected failures:** `ERROR`, with the full exception (cause chain included), the request ID, the route and the caller's identity (entry 014's context). This is what someone is paged for.
- **Expected failures:** usually no log line at all, or `DEBUG`. A thousand `404`s from a crawler aren't an incident. Count them in a metric by `type` instead; a sudden rise in `validation` errors after a client release is worth an alert, a single one isn't.

### 2.9 When the status is already sent

A response's status line goes out before its body. For a streamed response (server-sent events, a large download, an LLM answer streamed token by token), the server has typically already sent `200 OK` when a failure occurs halfway. It can no longer change the status.

The options left are in-band: end the stream with an error event the client protocol defines, or close the connection abnormally so the client at least knows the body is incomplete. Either way the client contract must say how a stream reports failure, and the server should do the work most likely to fail (validation, authorization, the first upstream call) *before* sending the first byte, while a proper status is still possible.

### Self-check

- A repository wraps every `SQLException` into `NotFound`. What goes wrong during a database outage?
- Why should a client never branch on `detail`?
- A login endpoint returns `404` "no account with this email" and `401` "wrong password". What's the problem, and what should it return?

<details>
<summary>Answers</summary>

- The outage is reported to clients as `404 Not Found`, an expected failure. Clients conclude the resource is gone (and may delete local copies), no `5xx` alert fires, and nobody is paged. Translation should catch the specific conditions it understands and let everything else propagate as unexpected.
- `detail` is human-readable prose for this occurrence; it gets reworded, localized and parameterized. The contract for code is `type` plus the status; those are identifiers and stay stable.
- The two answers let anyone test which emails have accounts. It should return the same response (typically `401` with the same body) for both cases, and ideally take the same time.

</details>

## 3. Diagram

Where a failure is detected, translated and answered:

```mermaid
flowchart TD
    R["Repository: SQLState 23505 on orders_cart_id_key"] -->|"translate (has the meaning)"| S["Service: throws DomainException(Conflict)"]
    R2["Repository: connection refused"] -->|"no translation, propagates"| B
    S -->|"passes through controller untouched"| B{"Boundary handler"}
    B -->|"DomainError"| E["409 + problem details, type = cart-already-checked-out, no log line, metric += 1"]
    B -->|"anything else"| U["log ERROR once with cause and request ID, then 500 + about:blank + requestId"]
```

A client handling the contract:

```mermaid
sequenceDiagram
    participant C as Client
    participant A as API
    C->>A: POST /carts/9f1c/checkout
    A-->>C: 409, type cart-already-checked-out, orderId 41
    Note over C: branches on type, not on the text, and shows order 41
    C->>A: POST /payments
    A-->>C: 503, Retry-After 30, type about:blank
    Note over C: server-side and temporary, so wait 30 s and retry (POST: only with an idempotency key)
    C->>A: GET /orders/41
    A-->>C: 500, requestId req-7f3a
    Note over C: shows "Error reference req-7f3a" for support
```

## 4. Code

[`ErrorMapper.java`](../../code/src/main/java/foundations/e019_error_handling/ErrorMapper.java) is the boundary handler of §2.4 without a web framework: it turns any `Throwable` into a `Problem` shaped like RFC 9457.

```java
return switch (e.error) {
    case NotFound n -> new Problem(BASE + "not-found", "Resource not found", 404, …);
    case Conflict c -> new Problem(BASE + "conflict", "Request conflicts with current state", 409, …);
    case Invalid i  -> new Problem(BASE + "validation", "Request is invalid", 422, …,
                                   Map.of("errors", i.fieldErrors()));
};
```

Because `DomainError` is sealed, this `switch` has no `default` branch and needs none: the compiler knows the three cases are all of them. Adding a fourth record to the `permits` list without a mapping is a compile error, so a new expected failure can't silently fall through to the `500` path.

Everything that isn't a `DomainException` takes the other path: logged once at `ERROR` with the request ID and the exception, answered with `about:blank`, a fixed `detail`, and only the request ID as an extension.

`DomainException` passes `writableStackTrace = false` to its superclass constructor. An expected failure is a normal outcome, so building a stack trace for it on every `404` is wasted work, and nobody reads it.

[`ErrorMapperTest.java`](../../code/src/test/java/foundations/e019_error_handling/ErrorMapperTest.java) checks each mapping and that an exception whose message quotes a table name and a file path produces a response containing neither.

### Self-check

- Someone adds a `default ->` branch that returns a generic `400`, "to be safe". What does that cost?
- Why does the test check `p.toString()` for the table name rather than only `p.detail()`?
- Validation maps to `422` here. When would `400` be the better choice?

<details>
<summary>Answers</summary>

- The exhaustiveness check. With a `default` branch the `switch` is complete whatever `DomainError` contains, so a new error type added later compiles and silently gets the generic `400` instead of a deliberate mapping. Without it, the build fails until someone decides.
- A leak can happen in any member, including extensions. Checking the whole value catches a later change that, say, adds `"exception": e.getMessage()` as an extension.
- `400` fits when the request can't be parsed at all (malformed JSON, wrong content type). `422 Unprocessable Content` (RFC 9110 §15.5.21) fits when it's well-formed but its content fails the rules. Many APIs use `400` for both; what matters is that the `type` tells the cases apart and the choice is documented.

</details>

## 5. Trade-offs and failure modes

**Exceptions versus result types.** Exceptions keep the happy path short and let intermediate layers ignore failures they don't handle; the cost is that the signature doesn't show them, so a missing mapping is found in testing or production. Result types make every failure visible and force a decision at each layer; the cost is boilerplate, and in Java no language support for propagating them. A sealed error type thrown inside one exception is a middle ground: invisible in signatures, but exhaustively checked at the one place that renders it.

**How fine-grained should `type` be?** Too coarse (`bad-request` for everything) and clients are back to parsing `detail`. Too fine (one type per validation rule) and the contract becomes a large surface to document and keep compatible. A useful test: create a separate type when a client would reasonably do something *different* for it.

**Changing an error is an API change.** Clients depend on statuses and types. Changing a `404` to `410`, or splitting one type into two, can break them, so it goes through the same versioning discipline as response fields (entry 006). Adding a new type to an endpoint is also a change: clients must already handle unknown types, falling back to the status code's class, and the API documentation should say so.

**How it fails in production:**

- **Catch-all translation.** `catch (Exception e) { throw new NotFound(…) }` turns outages into `404`s; dashboards stay green while customers see "not found".
- **Swallowed errors.** `catch (Exception e) { log; return null; }` turns a failure into a `NullPointerException` three layers later, with the original cause gone.
- **Log-and-rethrow in every layer.** One failure produces five stack traces, and the log volume during an incident buries the first useful line.
- **Default error pages in production.** A framework's HTML error page or development stack trace reaches an API client because one path bypassed the handler (a filter that runs before it, a `404` for an unmapped route).
- **`200 OK` with `{"success": false}`.** Every HTTP-aware component (caches, retry policies, monitoring) now thinks the request succeeded.
- **Text-matching clients.** A client matched on `detail`; a copy edit breaks it.
- **Errors after streaming started.** The client receives `200` and a truncated body and treats it as complete because the protocol had no error event (§2.9).

## 6. In the real world

- **Spring Framework 6** supports RFC 9457 directly: `ProblemDetail` is the body type, `ErrorResponse` and `ErrorResponseException` let exceptions carry a status and a problem detail, and `ResponseEntityExceptionHandler`, extended in a `@RestControllerAdvice` class, renders Spring MVC's own exceptions in that format. Spring Boot can turn this on for the built-in exceptions with `spring.mvc.problemdetails.enabled=true`. An application's `@ExceptionHandler` methods for its domain errors play the role of `ErrorMapper` in §4.
- **gRPC** makes the same split with a fixed set of status codes (`NOT_FOUND`, `FAILED_PRECONDITION`, `UNAVAILABLE`, `INTERNAL`, …) plus optional structured error details, so clients decide on a code, not a message.
- **[Callwise](https://github.com/sanjaysathyarapu/callwise)** applies several of these rules. Its routes catch failures of external calls and choose the status by cause: the [chat route](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/app/api/chat/route.ts#L90-L96) returns `502` when retrieval fails, and the [documents route](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/app/api/assistants/%5Bid%5D/documents/route.ts#L98-L113) returns `502` for a failed embedding call and `500` for a failed save. In each case the full error goes to the server log and the client gets a fixed sentence, so nothing internal leaks (§2.7). Rate limits answer `429` with `Retry-After` from one shared helper in `src/lib/rate-limit.ts` (§2.5).
- **Callwise's error body** is `{ "error": "<message>" }`, built by small helpers in each route ([`fail`](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/app/api/assistants/%5Bid%5D/documents/route.ts#L27-L29) in the documents route, `json` in the chat route), and the chat widget [displays that message](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/components/ChatWidget.tsx#L17-L25). That's sufficient while the only client shows the text to a person. It's the `title`/`detail` half of §2.6 without the `type` half: a client that wanted to react to "this assistant already has the maximum number of documents" (for example, by offering to delete one) could only match the English sentence, which today is returned with `400`, the same status as a malformed request. Adding a stable code field per kind of error, or moving to problem details, would give such a client something to branch on without changing what the UI shows.
- **Callwise's chat answer is streamed**, so it meets §2.9. Validation, the rate limits, the assistant lookup and retrieval all run before the stream starts, where they can still choose `400`, `404`, `429` or `502`. A model failure after that point can't change the status; the route's `onError` callback logs it.

## 7. Interview Q&A

**Q:** How do you structure error handling in a backend service?
**A:** I separate expected failures, like validation, not found or conflicts, from unexpected ones, like bugs and outages. Expected failures are a closed set of domain errors that the service layer raises; lower layers translate their own failures, such as a unique-constraint violation, into those errors where they have the meaning, and let everything else propagate. One boundary handler maps domain errors to status codes and a structured body, and for anything else logs the full exception once with the request ID and returns a generic `500`. That keeps HTTP concerns in one place and the error contract consistent across endpoints.

**Q:** What should an error response body contain?
**A:** A stable machine-readable identifier the client can branch on, a human-readable title and detail, and any data the client needs to act, such as the invalid fields. RFC 9457 problem details standardize this with `type`, `title`, `status`, `detail`, `instance` and extension members, under the media type `application/problem+json`. For unexpected errors it should contain a reference like a request ID, and nothing from the exception itself.

**Q:** Why shouldn't you return stack traces or exception messages to clients?
**A:** They expose implementation details, such as table names, file paths, library versions and sometimes data, which help an attacker and don't help the client. They also become an accidental contract: clients start matching on them, and an internal refactor breaks them. The detail belongs in the server log, linked to the response by a request ID that the client can quote.

**Q:** When is it right to catch an exception?
**A:** When the catching code can do something with it: translate it into an error of its own layer, recover from it (a retry, a fallback), or add context and rethrow with the original as the cause. Catching to log and rethrow duplicates log lines, and catching to return `null` or a default hides the failure and moves the crash somewhere harder to diagnose. Unexpected exceptions should usually reach the boundary handler untouched.

**Q:** How do you choose between `4xx` and `5xx`?
**A:** By whose problem it is and whether repeating the same request could succeed. If the request is invalid, unauthorized, refers to something missing or conflicts with the current state, it's `4xx`, and sending it unchanged won't help, except for `429` and `408`, which mean "later". If the server or a dependency failed, it's `5xx`; I use `502`, `503` and `504` for dependency and capacity problems so monitoring can tell them from our own bugs, and add `Retry-After` where I know when to come back.

## 8. References

- [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html): *Problem Details for HTTP APIs* (obsoletes RFC 7807), §3 (the problem details object and its members, extension members).
- [RFC 9110](https://www.rfc-editor.org/rfc/rfc9110.html): *HTTP Semantics*, §10.2.3 (`Retry-After`), §15.5 (client error `4xx`), §15.6 (server error `5xx`).
- [RFC 6585](https://www.rfc-editor.org/rfc/rfc6585.html): *Additional HTTP Status Codes*, §4 (`429 Too Many Requests`).
- Spring Framework reference: [Error Responses](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-rest-exceptions.html) (`ProblemDetail`, `ErrorResponse`, `ResponseEntityExceptionHandler`).
- Java Language Specification, Java SE 21: [§14.11.1.1, exhaustive switch blocks](https://docs.oracle.com/javase/specs/jls/se21/html/jls-14.html#jls-14.11.1.1).
- gRPC documentation: [Status codes](https://grpc.io/docs/guides/status-codes/).
