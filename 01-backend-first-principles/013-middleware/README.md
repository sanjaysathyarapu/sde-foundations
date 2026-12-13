# 013 · Middleware and the request pipeline

> **One-line summary:** Middleware is code that wraps a request handler to do work every request needs (IDs, logging, error mapping, authentication, rate limiting, limits on input), and a pipeline is an ordered chain of these wrappers in which each layer may pass the request inward, answer it itself, or change what comes back out.
> **Track:** BE · **Prerequisites:** [001 · Request → response lifecycle](../001-request-response-lifecycle/), [005 · HTTP headers and CORS](../005-http-headers-cors/), [006 · Routing](../006-routing/), [009 · Authentication](../009-authentication/)

## 1. The problem

Take an API with forty endpoints. Every one of them needs to:

- reject requests without a valid session (entry 009),
- reject clients that exceed a rate limit,
- refuse bodies larger than some limit before parsing them,
- log one line with method, path, status and duration,
- turn an unexpected exception into a `500` with a generic body instead of a stack trace or a reset connection,
- add security headers and answer CORS preflights (entry 005).

The direct way is to write those steps at the top and bottom of every handler. Three things go wrong:

1. **One handler forgets.** Thirty-nine endpoints check the session and the fortieth, added in a hurry, doesn't. Nothing fails in testing because the tests send a valid session. This is how *Broken Function Level Authorization* (entry 011) usually happens.
2. **The copies drift.** One handler logs duration in milliseconds, another in seconds; one maps a timeout to `504`, another to `500`. Every fix to the shared behavior has to be made forty times.
3. **The order is different in each copy.** One handler parses the body before checking the session, so an anonymous client can make the server parse a 50 MB JSON document. Another logs before the error is mapped, so its log line says `200` for a request that ended in `500`.

These steps are *cross-cutting concerns*: they cut across every endpoint and have nothing to do with what any single endpoint does. Middleware moves each one into a single place and runs it, in one fixed order, around every handler.

## 2. From first principles

### 2.1 A handler is a function; middleware is a function of a function

Strip a web framework down and an endpoint is a function:

```text
handler : Request → Response
```

A cross-cutting step needs to run before the handler, after it, or both, and sometimes instead of it. The general shape that allows all of these is a function that receives the request *and the rest of the chain*:

```text
middleware : (Request, next: Request → Response) → Response
```

Inside, the middleware decides what to do with `next`:

- **Pass through:** call `next(request)` and return its response unchanged (a logger).
- **Enrich the request:** call `next(request')` with an added user, request ID or parsed body.
- **Change the response:** call `next`, then add headers or compress the body before returning it.
- **Observe around:** record a start time, call `next`, record the end time; or wrap `next` in `try/catch`.
- **Short-circuit:** don't call `next` at all and return a response of its own: `401`, `429`, `413`, or a cached `200`.

Equivalently, a middleware turns one handler into another (`Handler → Handler`): give it `next`, and it returns a new handler that does its extra work around `next`. Seen that way, a pipeline is function composition:

```text
app = requestId( errors( auth( rateLimit( router ) ) ) )
```

This is the decorator pattern applied to request handling, and it's where the word came from in web servers: in Python's WSGI specification (PEP 3333), a *middleware* component plays the server's role toward the application below it and the application's role toward the server above it, so it can be stacked without either side knowing.

### 2.2 The onion: why order is a design decision

Composition has a direction. In `a(b(c(handler)))`:

- On the way **in**, `a` runs first, then `b`, then `c`, then the handler.
- On the way **out**, the response returns through `c`, then `b`, then `a`.

So the first layer registered is the outermost: it sees the raw request first and the final response last. That gives two rules for placing a layer:

- **A layer can only observe what's inside it.** A logger that should record the final status, including `401`s from auth and `500`s from mapped exceptions, must be *outside* auth and the error mapper.
- **A layer only protects what's inside it.** Rate limiting placed after body parsing doesn't protect the parser. Authentication placed after the router doesn't protect routes the router handles itself (static files, health checks, `OPTIONS`).

And for short-circuits: when a layer returns without calling `next`, everything inside it is skipped, and everything outside it still runs on the way out. A `401` from auth is still logged by the logger outside it, and still gets the request ID added by the layer outside that.

Most frameworks express this onion directly (Express's `next()`, Koa's `await next()`, a servlet `Filter` calling `chain.doFilter`, a Go `func(http.Handler) http.Handler`, ASP.NET Core's `app.Use`). Some also offer a **hook** style: separate before and after callbacks instead of one wrapping function (Spring MVC's `HandlerInterceptor` with `preHandle`/`postHandle`/`afterCompletion`, Fastify's lifecycle hooks). Hooks are easier to write but weaker: an after hook doesn't wrap the call, so it can't catch an exception thrown inside or measure time precisely around it unless the framework passes that information along.

### 2.3 A typical order, and the reason for each position

There is no single correct order, but most production pipelines converge on something like this, outermost first:

| # | Layer | Why here |
|---|---|---|
| 1 | Request ID | Everything after it, including error responses and log lines, can carry the ID. (Entry 014 covers correlation in depth.) |
| 2 | Access log and timing | Outside everything that can change the status, so it records what the client actually got and how long the whole pipeline took. |
| 3 | Error mapping | Catches exceptions from every inner layer and the handler and turns them into a well-formed response, so the layers outside it always receive a response. |
| 4 | Security headers, CORS | Applied to every response, including errors. CORS must answer preflights *before* auth, because a preflight carries no credentials (entry 005). |
| 5 | Body size limit, timeouts | Cheap rejection before any expensive work. |
| 6 | Per-IP rate limit | Before authentication, so credential-stuffing and floods are rejected without a session lookup or password hash. |
| 7 | Authentication | Establishes *who*. Attaches the user to the request for inner layers. |
| 8 | Per-user rate limit, coarse authorization | Needs the user from layer 7. Function-level checks such as "admin routes need the admin role" can go here. |
| 9 | Router → validation → handler | Object-level authorization stays here or in the data layer, because only the handler knows *which* object is being touched (entry 011). |

Two layers in this table are commonly swapped by mistake, and the code in §4 tests one of them: if error mapping is outside the request-ID layer, an exception unwinds *through* the request-ID layer before anything turns it into a response, so the `500` goes out without an ID — exactly the response someone will want to look up.

### 2.4 Passing data inward: request context

Middleware often computes something the handler needs: the authenticated user, the request ID, the parsed body, a deadline. There are three common ways to hand it on:

- **Fields on the request object.** Express sets `req.user`; Koa uses `ctx.state`. Simple, but untyped, and nothing stops two middlewares writing the same field.
- **Typed request attributes or a context value.** Servlet `request.setAttribute`, Go's `r.WithContext(context.WithValue(...))`, which returns a *new* request so outer layers don't see the change.
- **Ambient, per-request storage.** A thread-local in a thread-per-request Java server, `AsyncLocalStorage` in Node.js. Handlers deep in the call stack can read it without it being passed through every function, at the cost of hidden coupling and the need to clear it when the thread is reused.

Entry 014 is about this context. The point for now: data flows inward through the request and outward through the response, and a layer can only use what an outer layer has already attached.

### 2.5 Errors, async and committed responses

Three mechanics decide whether a pipeline behaves as drawn.

**Exceptions unwind outward.** An exception thrown in the handler passes through every layer between it and the nearest `try/catch`. Layers that do work *after* `next` returns (adding a header, logging the status) are skipped unless they use `finally`. That's why the error mapper sits near the outside: once it has converted the exception, every layer outside it sees an ordinary response.

**Async layers must wait for `next`.** In Node.js, `next()` may return before the inner work finishes. A Koa middleware that calls `next()` without `await` measures nothing and catches nothing. Express 4 doesn't catch a rejected promise from an `async` handler, so the error never reaches the error middleware unless you pass it to `next(err)` yourself; Express 5 forwards rejected promises automatically. In Express, error-handling middleware is the kind with four parameters `(err, req, res, next)` and is registered *after* the routes.

**A response can be committed before the pipeline unwinds.** Once the status line and headers have been written to the socket, no layer can change them. This happens when a handler streams (server-sent events, a streamed LLM reply, a large download) or when a framework writes the body inside the call to `next`. Spring's documentation notes that `postHandle` is of little use for `@ResponseBody` and `ResponseEntity` methods for this reason: the response has already been written and committed. Consequences: an outer layer can't add headers after the fact (set them before calling `next`); a timing layer around a streamed response measures time to the first byte, not the whole stream; and an error in the middle of a stream can't become a `500` — the client sees a truncated body.

### 2.6 Where the pipeline lives

The pipeline isn't one list in one process. A request to a typical deployed service passes through several stages that each act as middleware, and each can short-circuit:

- **Edge or CDN:** TLS termination, caching, bot and DDoS filtering, redirects.
- **Load balancer or API gateway:** routing to a service, global rate limits, API-key or JWT checks, request size limits.
- **The server or container:** the servlet filter chain, Express or Koa middleware, ASP.NET Core middleware.
- **The framework's dispatcher:** interceptors, guards, model binding and validation, exception handlers.
- **The handler and the data layer.**

Putting a concern in an outer stage protects everything inside it and is cheaper per request. But an outer stage knows less (a gateway doesn't know which database row a request touches), and every stage that matches paths has to agree with the others on what a path means (entry 006's normalization mismatch). Treat a check in an outer stage as a first line, not the only one, for anything security-relevant.

### Self-check

- A logger is registered after the authentication middleware. What does it log for a request that auth rejects with `401`?
- Why must CORS preflight handling run before authentication?
- A timing middleware wraps a handler that streams a 30-second response. Roughly what does it report, and why?

<details>
<summary>Answers</summary>

- Nothing. The logger is inside auth, and auth short-circuits without calling `next`, so the logger never runs for that request. Rejected requests, often the ones you most want to see, are missing from the log. Move the logger outside auth.
- The browser sends the preflight `OPTIONS` request without cookies or `Authorization` headers. If auth runs first, it rejects the preflight with `401`, the browser treats the CORS check as failed, and the real request is never sent.
- It reports the time until the handler returned, which for a streaming handler is about the time to the first byte. The rest of the body is written after the pipeline has unwound. To measure the full duration, hook the stream's completion or measure at a layer that sees the socket close.

</details>

## 3. Diagram

A request that passes through four layers, and one that auth rejects:

```mermaid
sequenceDiagram
    participant C as Client
    participant R as requestId
    participant E as errors
    participant A as requireAuth
    participant H as Handler

    C->>R: GET /orders (with token)
    R->>E: request + x-request-id
    E->>A: request
    A->>H: request
    H-->>A: 200
    A-->>E: 200
    E-->>R: 200
    R-->>C: 200 + x-request-id

    C->>R: GET /orders (no token)
    R->>E: request + x-request-id
    E->>A: request
    Note over A: short-circuit: next is never called
    A-->>E: 401
    E-->>R: 401
    R-->>C: 401 + x-request-id
```

Where the stages of §2.6 sit, each able to answer without going further:

```mermaid
flowchart LR
    client([Client]) --> edge["Edge / CDN: TLS, cache, bot filter"]
    edge --> gw["Gateway / LB: route, global rate limit"]
    gw --> mw["App middleware: id, log, errors, CORS, auth"]
    mw --> disp["Dispatcher: route, validate, interceptors"]
    disp --> handler["Handler + data layer: object-level checks"]
    edge -. "cached response" .-> client
    gw -. "429" .-> client
    mw -. "401 / 413" .-> client
```

## 4. Code

[`Pipeline.java`](../../code/src/main/java/foundations/e013_middleware/Pipeline.java) is a complete pipeline in about 60 lines, with no framework. Its test is [`PipelineTest.java`](../../code/src/test/java/foundations/e013_middleware/PipelineTest.java).

The two types are the signatures from §2.1:

```java
@FunctionalInterface public interface Handler { Response handle(Request req); }
@FunctionalInterface public interface Middleware { Response handle(Request req, Handler next); }
```

and `compose` builds the onion by wrapping from the last middleware to the first, so `chain.get(0)` ends up outermost:

```java
Handler h = endpoint;
for (int i = chain.size() - 1; i >= 0; i--) {
    Middleware m = chain.get(i);
    Handler next = h;
    h = req -> m.handle(req, next);
}
```

- **`errors()`** wraps `next` in `try/catch` and returns a `500` with a fixed body. It deliberately doesn't echo the exception message, which can contain SQL, file paths or secrets; `errorLayerMapsExceptionsWithoutLeakingTheMessage` checks that.
- **`requestId()`** enriches the request on the way in and the response on the way out. A caller-supplied ID is reused only if it matches a strict pattern. The header is untrusted input that will end up in log lines, so `malformedCallerIdIsReplaced` sends one with a newline (log injection) and expects a fresh UUID.
- **`requireAuth()`** short-circuits. `shortCircuitStopsInnerLayersAndTheEndpoint` shows the inner trace layer never runs, while the outer one still sees the `401` on its way out.
- **`orderDecidesWhetherA500CarriesTheRequestId`** composes the same two layers in both orders around a handler that throws. With `requestId` outside `errors`, the `500` carries the ID. Swapped, the exception unwinds through `requestId` before anything catches it, and the `500` has no ID.
- **`Request.with` returns a new request.** Like Go's `WithContext`, an inner layer's additions are invisible to outer layers, which keeps the data flow one-directional.

What the example leaves out: asynchronous handlers, streaming (so it can't show a committed response), route-scoped middleware, and real authentication. It's synchronous so the order of calls is visible in a plain list.

Run the tests:

```bash
cd code
./gradlew test --tests 'foundations.e013_middleware.*'
```

### Self-check

- In `compose`, what happens if the lambda captures `h` instead of the per-iteration copy `next`?
- `errors()` catches `RuntimeException`. What does a handler that throws `StackOverflowError` produce, and is that a reasonable choice?
- Why does `requestId()` add the header to the response *after* `next.handle` returns rather than before calling it?

<details>
<summary>Answers</summary>

- It doesn't compile: Java lambdas may only capture effectively final variables, and `h` is reassigned in the loop. That rule is protecting you here. In a language that allows it (JavaScript with `let h` outside the loop), every layer would call the *final* value of `h`, which is the outermost handler, so the first request would recurse until the stack overflowed.
- `StackOverflowError` is an `Error`, not a `RuntimeException`, so it passes through `errors()` uncaught and the server's own last-resort handling applies. That's defensible: `Error`s signal that the JVM itself is in trouble, and recovering from them inside one request can hide a broken process. Many frameworks catch `Throwable` at the very outermost layer only to log it and return a `500`.
- Because the response doesn't exist until `next` returns. In this immutable model the layer adds the header to the response it receives. In a mutable model (servlets), adding headers *before* calling `next` is often the safer choice, because a handler that commits the response first makes later header writes silently ineffective (§2.5).

</details>

## 5. Trade-offs and failure modes

**When to use middleware.** For behavior that applies to every request, or to a large, path-defined group of them, and that doesn't depend on what the handler does: IDs, logging, metrics, error mapping, CORS, security headers, size limits, authentication, coarse rate limits.

**When not to.** For anything that depends on the specific resource. Object-level authorization ("may this user read invoice 1007?") needs the invoice, which only the handler or data layer loads. Putting it in middleware means either parsing IDs out of paths (fragile) or loading the object twice. Business rules don't belong in middleware either: they become invisible to someone reading the handler.

**Costs.**

- **Hidden control flow.** A handler looks like it runs on every request, but five layers may have rejected, rewritten or retried it first. Debugging needs a way to see the effective pipeline for a route.
- **Per-request overhead.** Every layer runs on every request it matches. A middleware that does a database query (session lookup, rate-limit counter) adds a round trip to every request, including health checks, unless it's scoped.
- **Implicit contracts.** Inner layers depend on outer ones having set `req.user` or the request ID. Reordering or removing a layer breaks them at runtime, not at compile time.

**How it fails in production.**

- **Wrong order.** The logger inside auth that never logs rejected requests; the size limit after the body parser; the error mapper inside the request-ID layer. These pass functional tests because the happy path works.
- **Scope gaps.** Middleware applied by path pattern misses a new route: `/api/v2/...` added without updating the matcher, or a trailing-slash or encoding variant the matcher and router treat differently (entry 006). Authentication applied only to some paths should be the exception; deny by default and list the public paths explicitly.
- **Bypass.** If one layer is the only check, any way around it is total. In 2025 Next.js disclosed CVE-2025-29927: an internal header, `x-middleware-subrequest`, that the framework used to avoid running middleware twice could be sent by an external client to make the server skip middleware entirely, including authentication checks placed there. The lesson generalizes: a security check in an outer layer should be repeated, or at least backed, close to the data.
- **Forgetting `next` or calling it twice.** A middleware that neither calls `next` nor responds leaves the request hanging until a timeout. One that calls `next` twice runs the handler twice; with a non-idempotent handler, that's a double write (entry 003).
- **Swallowed or leaked errors.** An error mapper that logs nothing hides failures; one that returns `e.getMessage()` leaks internals.
- **Context leaks.** Thread-local context not cleared after the request is visible to the next request that reuses the thread, including a different user's identity.

## 6. In the real world

**Callwise.** Callwise runs on Next.js 16, which renamed the `middleware.ts` convention to `proxy.ts`. Its pipeline shows both the strengths and the limits of a single framework-level layer:

- [`src/proxy.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/proxy.ts) is the only app-level middleware. It wraps Auth.js's `auth()` and short-circuits signed-out visitors with a redirect to `/login?callbackUrl=…`, the "short-circuit" case from §2.1.
- Its `config.matcher` scopes it to `/dashboard`, `/assistants`, `/conversations` and `/settings`. Public routes (`/a/[slug]`, `/embed/[slug]`, `/api/chat`, the Twilio webhook) are deliberately outside it. That's path-scoped middleware, and it carries the scope-gap risk from §5: a new private page outside those four prefixes would not be protected by the proxy.
- The proxy isn't the only check. The project's own rule is to authorize with `requireUser()` / `getCurrentUser()` from the data layer, and object-level checks such as `getOwnedAssistant` run there (entry 011). That's the defense-in-depth answer to the bypass failure in §5: if the proxy were skipped, the data layer would still refuse.
- Cross-cutting steps on public API routes are called inline rather than composed. The chat route ([`src/app/api/chat/route.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/chat/route.ts)) starts with per-IP rate limits from [`src/lib/rate-limit.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/rate-limit.ts), then validates the body, then applies a per-assistant limit — the same order as layers 6 and 9 in §2.3, written as the first lines of the handler. `tooManyRequests` is the short-circuit response (`429` with `Retry-After`).
- The chat reply is streamed, so it's subject to §2.5's committed-response rules: once the stream has started, a failure can't become a `500`.

**A typical Spring Boot service.** The pipeline has two tiers:

- **Servlet filters** (`jakarta.servlet.Filter`) run around the whole dispatch. A filter calls `chain.doFilter(request, response)` to pass inward and simply returns to short-circuit. Spring's `OncePerRequestFilter` guards against a filter running again on internal forward and error dispatches. Filters registered as beans are ordered with `@Order` or `FilterRegistrationBean.setOrder`.
- **Spring Security is itself a filter chain.** One servlet filter (`DelegatingFilterProxy` → `FilterChainProxy`) selects the first `SecurityFilterChain` whose matcher fits the request and runs its ordered list of security filters: CORS, CSRF, authentication, exception translation, authorization. Its ordering is fixed by Spring so that, for example, CORS runs before authentication.
- **Inside the `DispatcherServlet`**, `HandlerInterceptor`s give the hook style: `preHandle` can return `false` to short-circuit, `postHandle` runs after the handler (but, as §2.5 says, too late to change an `@ResponseBody` response; Spring suggests `ResponseBodyAdvice` for that), and `afterCompletion` runs even when the handler threw. `@ControllerAdvice` with `@ExceptionHandler` is the error-mapping layer.

**Elsewhere.** Express and Koa are the onion in its purest form (`app.use` in registration order). Go's convention is `func(http.Handler) http.Handler`, and the standard library ships several, such as `http.TimeoutHandler`, `http.StripPrefix` and `http.MaxBytesHandler`. ASP.NET Core's documentation publishes a recommended middleware order, with exception handling near the top, routing before CORS, and CORS before authentication and authorization, which come before the endpoints. API gateways such as Envoy (HTTP filter chains) and Kong (plugins) apply the same model one process further out.

## 7. Interview Q&A

**Q:** What is middleware, and how is it different from a handler?
**A:** A handler produces the response for one route. Middleware wraps handlers to do work that applies to many routes: it receives the request and a reference to the rest of the chain, and can pass the request on, change it, change the response, or answer itself without calling the rest. Because each middleware wraps the next, the pipeline is function composition: the first registered runs first on the way in and last on the way out. Typical middleware: request IDs, logging, error mapping, CORS, authentication, rate limiting and body size limits.

**Q:** How would you order logging, authentication, error handling and rate limiting, and why?
**A:** Request ID and logging outermost, so every response, including rejections and errors, is logged with an ID and the final status. Error mapping next, so any exception from inner layers becomes a proper response before it reaches the logger. Per-IP rate limiting before authentication, so floods and credential stuffing are rejected cheaply without session lookups or password hashing. Then authentication, then per-user limits and coarse authorization, which need the user. Object-level authorization stays in the handler or data layer, because only there is the specific resource known.

**Q:** Should authorization live in middleware?
**A:** Coarse checks can: "must be logged in" or "admin routes need the admin role" depend only on the user and the path. Object-level checks shouldn't, because they need the resource being accessed, which middleware would have to parse out of the path or load twice. Even for coarse checks, don't make middleware the only line: path matchers can miss routes, and middleware can be bypassed, as CVE-2025-29927 showed in Next.js. Re-check close to the data.

**Q:** A middleware adds a header after calling `next`, but the header never shows up for some endpoints. Why?
**A:** Those endpoints have already committed the response: the status and headers were written to the socket before control returned to the middleware, typically because the handler streams or the framework serialized the body inside `next`. After commit, header writes are ignored or throw. Set such headers before calling `next`, or use a hook the framework runs before the body is written, such as Spring's `ResponseBodyAdvice`.

**Q:** What's the difference between a servlet filter and a Spring `HandlerInterceptor`?
**A:** A filter is part of the servlet container's chain and wraps the entire dispatch, including requests that never reach a Spring controller; it uses the wrapping style with `chain.doFilter`. An interceptor runs inside the `DispatcherServlet`, after the handler has been selected, so it knows which controller method will run, and it uses separate `preHandle`, `postHandle` and `afterCompletion` callbacks. Use filters for transport-level concerns (security, request IDs, CORS) and interceptors for concerns that need the handler.

## 8. References

- PEP 3333, *Python Web Server Gateway Interface v1.0.1*: the definition of middleware as a component that is a server to one side and an application to the other. https://peps.python.org/pep-3333/
- Jakarta Servlet specification, *Filtering* (the `Filter` and `FilterChain` interfaces). https://jakarta.ee/specifications/servlet/
- Spring Security reference, *Architecture*: `DelegatingFilterProxy`, `FilterChainProxy`, `SecurityFilterChain` and filter ordering. https://docs.spring.io/spring-security/reference/servlet/architecture.html
- Spring Framework reference, *Spring Web MVC*: the `HandlerInterceptor` section ("Interception"), including the note on `postHandle` with `@ResponseBody`. https://docs.spring.io/spring-framework/reference/web/webmvc.html
- Express documentation, *Using middleware* and *Error handling*. https://expressjs.com/en/guide/using-middleware.html and https://expressjs.com/en/guide/error-handling.html
- Koa documentation (cascading middleware with `await next()`). https://koajs.com/
- Go standard library, `net/http` package (`Handler`, `TimeoutHandler`, `StripPrefix`, `MaxBytesHandler`). https://pkg.go.dev/net/http
- Microsoft, *ASP.NET Core Middleware* (pipeline, short-circuiting and recommended order). https://learn.microsoft.com/en-us/aspnet/core/fundamentals/middleware/
- Next.js documentation, *Proxy* (the file convention formerly called middleware) and the *Authentication* guide on optimistic checks versus checks in the data layer. https://nextjs.org/docs/app/api-reference/file-conventions/proxy and https://nextjs.org/docs/app/guides/authentication
- NVD, *CVE-2025-29927* (Next.js middleware authorization bypass). https://nvd.nist.gov/vuln/detail/CVE-2025-29927
