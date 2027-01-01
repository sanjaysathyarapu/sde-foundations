# 022 · Logging, metrics, tracing: the three pillars of observability

> **One-line summary:** Observability is the ability to answer new questions about a running system from the data it emits; logs record individual events, metrics count and measure events as cheap numeric time series, and traces connect the work done for one request across every service it touches, and the three are useful together only when they share identifiers and conventions.
> **Track:** BE · **Prerequisites:** [001 · Request → response lifecycle](../001-request-response-lifecycle/), [013 · Middleware](../013-middleware/), [014 · Request context](../014-request-context/), [019 · Error handling](../019-error-handling/), [021 · Configuration management](../021-configuration-management/)

## 1. The problem

A checkout request normally takes 200 ms. Since this morning some customers report that it "hangs" and then fails. The service has these artifacts to offer:

```text
2027-01-01 09:12:03 ERROR Payment failed
2027-01-01 09:12:03 ERROR Payment failed
2027-01-01 09:12:04 INFO  Order created
```

Every question an on-call engineer asks runs into a wall:

1. **How many customers are affected?** The log lines are unconnected text. Counting them means grepping files on every instance, and the answer still says nothing about how many requests *didn't* fail.
2. **Since when?** Nobody was measuring latency, so there's no "before" to compare with.
3. **Which request is this?** "Payment failed" has no order ID, no user, no request ID. Two concurrent requests' lines interleave, and there's no way to tell which line belongs to which request.
4. **Where did the time go?** Checkout calls inventory, then payments, which calls a fraud service, which calls the card network. The slow hop could be any of them, and each service has its own logs on its own machines with its own clock.
5. **Is it fixed?** After a deploy, the only evidence is that the complaints stop.

Each question needs a different kind of data. *How many, how often, since when* needs cheap numbers aggregated over time. *What exactly happened in this request* needs a detailed record of individual events. *Where did the time go across services* needs the causal structure of one request. That's the split into logs, metrics and traces.

## 2. From first principles

### 2.1 Monitoring versus observability

**Monitoring** watches for failures you anticipated: a dashboard of CPU, error rate and latency; an alert when the error rate passes 1%. It answers known questions.

**Observability** is a property of the system: how well you can explain behaviour you *didn't* anticipate, from the outside, without shipping new code to find out. "Why are checkouts from one mobile app version slow only for customers of one bank?" was never on a dashboard. You can answer it only if the emitted data carries enough dimensions (app version, bank, endpoint) and enough structure to slice by them.

Both rely on **telemetry**: data the system emits about itself. The three common signal types differ in what they record and therefore in what they cost.

| Signal | Records | Cost grows with | Best for |
|---|---|---|---|
| Log | One event, with arbitrary detail | Number of events × size | What exactly happened here |
| Metric | A number aggregated over a time window | Number of distinct series (§2.3) | How much, how often, trends, alerts |
| Trace | The timed, causal tree of one request's work | Number of requests traced × spans per request | Where the time went, which hop failed |

### 2.2 Logs: events you can query

A log record is an immutable, timestamped event. Three decisions make the difference between a log you can use and a pile of text.

**Structure.** Write records as key/value pairs (usually one JSON object per line), not prose:

```json
{"ts":"2027-01-01T17:12:03.412Z","level":"ERROR","service":"checkout","msg":"payment declined",
 "order_id":"ord_81f2","psp_code":"timeout","duration_ms":30012,
 "trace_id":"4bf92f3577b34da6a3ce929d0e0e4736","span_id":"00f067aa0ba902b7"}
```

A log backend indexes fields, so "all `payment declined` with `psp_code=timeout` in the last hour, grouped by `service`" is a query, not a regular expression. The message stays a constant string (`payment declined`), and the variable parts go in fields; that keeps messages groupable.

**Context on every line.** The request ID or trace ID (entry 014) goes on every record written during a request, attached once by middleware (entry 013) through a context mechanism such as SLF4J's `MDC`, not passed by hand to every call. That single field is what turns a shared log stream back into per-request stories.

**Levels with meaning.** The usual ladder is `TRACE < DEBUG < INFO < WARN < ERROR`. A workable contract:

- `ERROR`: this request or job failed and someone may need to act. Log it **once**, where it's handled (entry 019), not at every layer it passes through; otherwise one failure looks like five.
- `WARN`: something unexpected that was handled (a retry succeeded, a fallback was used).
- `INFO`: significant business or lifecycle events (started, order placed, config loaded).
- `DEBUG`/`TRACE`: developer detail, normally off in production.

Logs also have hard rules inherited from entry 021: **never log secrets** (tokens, passwords, full connection strings, `Authorization` headers) and minimise personal data, because log pipelines are copied widely and retained for a long time. Treat the log stream as data leaving the service.

Where do the bytes go? Twelve-factor's factor XI (*Logs*) says an app should write its event stream, unbuffered, to `stdout`, and let the environment route it. In a container platform, an agent on each node collects `stdout` from every container and ships it to storage. The application doesn't manage files, rotation or destinations.

**Cost** is the weakness. Every record is stored and indexed, so volume scales with traffic. A `DEBUG` line in a hot loop at 5,000 requests per second is 432 million lines a day. Logs are therefore kept for days to weeks, and high-volume success paths are often sampled or summarised into metrics instead.

### 2.3 Metrics: numbers over time

A metric is a numeric measurement identified by a **name** and a set of **labels** (also called attributes or tags), sampled over time:

```text
http_server_requests_total{service="checkout", route="/orders", method="POST", status="500"}  1742
```

Each distinct combination of name and label values is one **time series**. A metrics backend stores, for each series, a sequence of `(timestamp, value)` points, typically one every 10–60 seconds. The cost of a metric doesn't depend on traffic: a counter that is incremented a million times a second is still one number per scrape. That's why metrics are the signal for dashboards and alerts, and why they can be kept for months.

The basic instrument types:

- **Counter**: only goes up (requests served, bytes sent, errors). You never look at its raw value; you ask for its **rate** over a window: "requests per second over the last 5 minutes". A process restart resets it to zero, which query functions detect and correct for.
- **Gauge**: a value that goes up and down, read at a point in time (queue depth, open connections, memory in use).
- **Histogram**: a distribution of observed values, stored as counts per **bucket** plus a total count and sum. This is how latency is measured (§2.4).

**Cardinality** is the number of distinct series, and it's the one number that breaks metrics systems. It's the product of the number of distinct values of each label: 20 routes × 5 methods × 10 status codes × 30 instances = 30,000 series for one metric. Add a `user_id` label with a million users and it's 30 billion. Each series costs memory and storage whether or not it's ever queried. The rule: **labels must have a small, bounded set of values.** Use the route *template* (`/orders/{id}`, entry 006), never the raw path (`/orders/81f2`); status codes, not error messages; tenant tier, not tenant ID. Unbounded identifiers belong in logs and traces, which are priced per event rather than per series.

Two systems do the collection differently:

- **Pull**: the service exposes its current values on an HTTP endpoint (for example `/metrics` in Prometheus's text format), and the metrics server **scrapes** each instance every interval. A failed scrape is itself a signal (the instance is down or overloaded).
- **Push**: the service sends its values to a collector. This suits short-lived jobs that may finish before they're ever scraped, and environments where the server can't reach instances.

### 2.4 Measuring latency: why averages lie

Latency distributions in real services are skewed: most requests are fast, a few are much slower (cache misses, garbage-collection pauses, retries, lock contention). An **average** mixes them into a number nobody experienced. If 90 requests take 50 ms and 10 take 900 ms, the mean is 135 ms, which looks fine, while one user in ten waits almost a second.

**Percentiles** describe the distribution instead: p50 is the median, p99 is the value 99% of requests are at or below. Tail percentiles matter more than they seem, because one user action often fans out into many requests. If a page load makes 50 backend calls, and each has a 1% chance of hitting the p99 tail, then the probability that the page hits at least one is `1 − 0.99^50 ≈ 39.5%`. The "rare" tail is the common experience.

Computing an exact percentile needs every observation, which doesn't scale. A **histogram** keeps a fixed number of buckets instead:

```text
le="0.1"   90     # 90 requests took ≤ 100 ms
le="0.25"  90     # cumulative: still 90 at ≤ 250 ms
le="0.5"   90
le="1.0"   100    # all 100 took ≤ 1 s
le="+Inf"  100
sum 13.5   count 100
```

From this, a quantile is **estimated**: find the bucket containing the target rank, and interpolate linearly inside it, assuming values are spread evenly within the bucket. Here p99 is rank 99, inside the `(0.5, 1.0]` bucket, which holds ranks 91–100, giving `0.5 + 0.5 × 9/10 = 0.95 s`. The true value is 0.9 s. The estimate's error is bounded by the bucket width, so **bucket boundaries should be dense around the values you care about**, such as your latency objective. If your objective is "99% under 300 ms", a bucket boundary at exactly 0.3 lets you count "requests under 300 ms" with no estimation at all.

The crucial property is **aggregation**. Buckets from 30 instances can be **added** to get the fleet's distribution, and the fleet's p99 estimated from the sum. Percentiles themselves can't be combined: the average of 30 instances' p99s is not the fleet's p99 (§4 shows the average of two instances' p99s landing at a latency that no request actually had). Client-side quantile summaries, which compute percentiles inside each process, have exactly this limitation, which is why bucketed histograms are usually preferred for anything that runs on more than one instance.

### 2.5 What to measure: golden signals, RED and USE

Instrumenting everything is not a strategy. Three well-known checklists pick the small set that covers most failures:

- Google's SRE book names the **four golden signals** for a user-facing system: **latency** (split into successful and failed requests, since fast errors make averages look good), **traffic**, **errors** and **saturation** (how full the most constrained resource is).
- The **RED** method, for every service endpoint: **R**ate, **E**rrors, **D**uration. It's the golden signals without saturation, and it's what one HTTP middleware (entry 013) can record for every route with one counter and one histogram.
- The **USE** method (Brendan Gregg), for every *resource* (CPU, memory, disk, connection pool, thread pool): **U**tilisation, **S**aturation (work waiting: queue length, pool wait time) and **E**rrors.

RED describes what users experience; USE explains why. A rising p99 on `POST /orders` (RED) that lines up with connection-pool wait time (USE) points at the database pool before anyone opens a log.

**Alert on symptoms, not causes.** Page a human when users are affected (error rate or latency objective breached), not when CPU is at 80%, which may be perfectly fine. Causes go on dashboards to explain the alert. An alert that fires without user impact teaches people to ignore alerts.

### 2.6 Traces: one request across many services

A **trace** is the record of all the work done for one request. It's a tree of **spans**. A span is one timed operation (an incoming HTTP request, an outgoing call, a database query) and carries:

- a **trace ID** shared by every span in the trace (16 bytes in W3C Trace Context);
- its own **span ID** (8 bytes) and its **parent span ID** (absent for the root);
- a name, a start time and a duration;
- attributes (`http.route`, `db.system`, `order_id`: high-cardinality values are fine here), a status, and timestamped events (such as an exception).

A tracing backend receives spans from every service independently and reassembles the tree by trace ID and parent links. Drawn on a time axis, the tree shows immediately that checkout's 30 s are 29.8 s inside `POST payments/charge`, inside `fraud.score`, waiting on one connect timeout.

**Context propagation** is what makes the tree possible. When service A calls B, A sends the current trace ID and its own span ID in a request header; B creates its span with the same trace ID and A's span as the parent. The standard header is W3C Trace Context's `traceparent`:

```text
traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01
             │  │                                │                └ flags (bit 0: sampled)
             │  │                                └ parent-id: the caller's span (16 hex)
             │  └ trace-id (32 hex)
             └ version
```

All-zero trace or parent IDs are invalid. A receiver that gets a malformed header should ignore it and start a new trace, **not** reject the request: tracing must never be able to break traffic. Propagation has the same traps as request context in entry 014: work handed to another thread, queue or async callback loses the context unless it's explicitly carried over. Message queues need it too, usually as a message header, and there the "parent" relationship may become a *link* between traces instead, because one consumer batch may serve many producers.

**Sampling** controls cost. Recording every span of every request at high traffic is expensive, so systems keep a fraction:

- **Head sampling** decides at the root ("keep 10% of traces") and propagates the decision in the `sampled` flag, so every service keeps or drops the same traces and no trace is half-recorded. It's cheap, but it decides before knowing whether the request will be interesting, so it keeps 10% of errors, not all of them.
- **Tail sampling** buffers all spans of a trace in a collector and decides after the trace completes: keep every trace with an error or above 1 s, plus a small sample of normal ones. It keeps the useful traces at the cost of buffering infrastructure.

Google's Dapper paper (2010) described this design (trace trees, spans, propagation through shared libraries, aggressive sampling), and Zipkin, Jaeger and OpenTelemetry descend from it.

### 2.7 Correlation: the signals together

Each signal alone answers part of §1. The power is in moving between them, which needs **shared identifiers and names**:

1. An **alert** fires on a metric: checkout p99 above 1 s for 5 minutes.
2. The **dashboard** narrows it: only `POST /orders`, all instances, started 09:05, payment-client latency rose at the same time.
3. An **exemplar** (a trace ID attached to a histogram bucket sample, supported by OpenMetrics and OpenTelemetry) or a trace search for slow `POST /orders` opens one slow **trace**: the time is in the fraud service's connect timeout.
4. The trace ID filters the **logs** of every service to that request: the fraud client logs `connect timed out, host=fraud-v2.internal`, a hostname changed by this morning's configuration deploy.

Steps 3 and 4 only work if logs carry `trace_id` and spans carry the same service names and route templates as metric labels. That shared vocabulary is what **OpenTelemetry** standardises: one vendor-neutral API and SDK per language for all three signals, **semantic conventions** for attribute names (`http.request.method`, `http.route`, `http.response.status_code`), the OTLP wire protocol, and a **Collector** that receives, processes (batching, sampling, removing sensitive attributes) and exports telemetry to whichever backends you use. Instrumenting once against the standard API means changing backends is a Collector configuration change, not a code change.

### Self-check

- A team adds `customer_id` as a label on its request-latency histogram so it can investigate complaints from specific customers. What goes wrong, and where should `customer_id` go instead?
- Each of 20 instances reports its own p99, and the dashboard shows their average. Why is that number wrong, and what should be aggregated instead?
- Service B receives `traceparent: 00-0000…0000-00f067aa0ba902b7-01` (an all-zero trace ID). What should it do with the request and with the trace?

<details>
<summary>Answers</summary>

- Every distinct customer multiplies the number of series, times every bucket, route and status; memory and storage grow with the customer count and the metrics backend degrades or drops data. Per-customer detail is high-cardinality and belongs in log fields and span attributes, which are priced per event; a trace or log search then finds that customer's slow requests.
- Percentiles don't average: the mean of per-instance p99s depends on how traffic is spread and can be a latency no request had. Export histogram buckets from each instance, add them across instances, and estimate p99 from the summed buckets.
- Serve the request normally. The header is invalid, so ignore it and start a new trace with fresh IDs (and its own sampling decision). Rejecting traffic because of a tracing header would make observability a source of outages.

</details>

## 3. Diagram

One request's trace across three services. Each arrow to the right carries `traceparent`; each service reports its spans to the collector on its own, and the backend joins them by trace ID:

```mermaid
sequenceDiagram
    participant C as Client
    participant K as checkout
    participant P as payments
    participant F as fraud
    participant O as OTel Collector
    C->>K: POST /orders (no traceparent)
    Note over K: new trace T, root span S1, sampled
    K->>P: POST /charge, traceparent 00-T-S2-01
    Note over P: span S3, parent S2
    P->>F: POST /score, traceparent 00-T-S4-01
    Note over F: span S5, parent S4 (connect timeout)
    F-->>P: 504 after 29.8 s
    P-->>K: 502
    K-->>C: 502
    K--)O: spans S1, S2 (trace T)
    P--)O: spans S3, S4 (trace T)
    F--)O: span S5 (trace T)
```

The telemetry pipeline, with the identifiers that link the three signals:

```mermaid
flowchart LR
    subgraph SVC["service process"]
        MW["HTTP middleware"] --> LOG["structured log lines (trace_id, span_id)"]
        MW --> MET["counter + latency histogram (route, method, status)"]
        MW --> SPAN["spans (trace_id, attributes)"]
    end
    LOG -->|stdout| COL["collector"]
    MET -->|scrape or OTLP| COL
    SPAN -->|OTLP| COL
    COL --> LB[("log store")]
    COL --> MB[("metrics store")]
    COL --> TB[("trace store")]
    MB -. "exemplar: trace_id" .-> TB
    TB -. "trace_id" .-> LB
```

## 4. Code

Two small building blocks, without a telemetry library, so the mechanics are visible.

[`TraceContext.java`](../../code/src/main/java/foundations/e022_observability/TraceContext.java) parses and produces the W3C `traceparent` header (§2.6):

```java
TraceContext server = TraceContext.serverSpan(request.header("traceparent"), sampleNewTraces);
TraceContext call = server.child();                    // span around the outgoing call
outgoing.header("traceparent", call.traceparent());    // the callee's parent is `call`
log.info(server.logFields() + " msg=\"order placed\""); // trace_id=… span_id=…
```

- **A malformed header starts a new trace; it never fails the request.** The regular expression accepts only version `00` with lowercase hex, and the all-zero IDs the spec forbids are rejected explicitly.
- **The caller's sampling decision wins.** `sampleNewTraces` is used only when this service is the root; otherwise the `sampled` bit is inherited, which is head sampling.
- **`child()` keeps the trace ID and points at the current span**, which is the whole parent-child mechanism.

[`LatencyHistogram.java`](../../code/src/main/java/foundations/e022_observability/LatencyHistogram.java) is a fixed-bucket histogram with the quantile estimate of §2.4:

- **`observe` costs the same at any traffic level**: it increments one bucket and a count and a sum. Memory is fixed by the number of buckets.
- **`merge` adds bucket counts**, and refuses histograms with different bounds, because buckets with different edges can't be added meaningfully.
- **`quantile` interpolates inside the bucket that holds the target rank.** Observations above the last bound land in the implicit `+Inf` bucket; for those the method can only say "at least the highest bound".

[`ObservabilityTest.java`](../../code/src/test/java/foundations/e022_observability/ObservabilityTest.java) checks trace continuation and child spans, that bad headers start a fresh trace, that the mean hides the tail (135 ms mean, 0.95 s estimated p99), that merged buckets give a fleet p99 of 0.99 s while averaging two instances' p99s gives 0.547 s, and the `+Inf` behaviour.

### Self-check

- In `mergingBucketsGivesTheFleetPercentileAveragingPercentilesDoesNot`, the true p99 is 0.9 s but the merged estimate is 0.99 s. Where does the error come from, and how would you reduce it?
- What breaks if `serverSpan` used `sampleNewTraces` even when a valid header is present?
- Why does `merge` throw when the bounds differ, instead of merging the buckets that match?

<details>
<summary>Answers</summary>

- All 100 slow observations sit in the `(0.5, 1.0]` bucket, and the estimate assumes they're spread evenly across it, so rank 198 of 200 is placed near the top of the bucket. The error is bounded by the bucket width; adding boundaries between 0.5 and 1.0 (for example 0.75 and 0.9) narrows it.
- Services would make independent decisions, so a trace would be recorded in some services and missing in others: a tree with holes, where the slow span is as likely as not to be absent. Inheriting the flag keeps whole traces or nothing.
- A bucket is defined by its edges. Adding a count for `≤ 0.3 s` into a bucket that means `≤ 0.25 s` would misstate the distribution silently. Bucket layouts must be identical across instances, which is why they're chosen once in shared instrumentation code.

</details>

## 5. Trade-offs and failure modes

**Logs versus metrics for the same fact.** "Request served" can be a log line per request or a counter. The counter costs the same at any traffic and is what alerts should use; the log line carries detail (which order, which user) and costs per request. Use both, deliberately: metrics for every request's rate, errors and duration, logs for failures and significant events, traces sampled.

**Head versus tail sampling.** Head sampling is simple and stateless, and misses most rare failures at low rates. Tail sampling keeps errors and slow traces, but needs a collector tier that holds every span of in-flight traces in memory and sees all of a trace's spans in one place. Many teams start with head sampling plus "always record errors as logs with the trace ID", and add tail sampling when the trace volume justifies it.

**Automatic versus manual instrumentation.** Agents and library integrations (HTTP servers, clients, JDBC) produce RED metrics and spans for free, with standard names. They don't know your domain: "payment declined by fraud rules" or "cart size" need a few manual spans, attributes and counters. Automatic for breadth, manual for meaning.

**Telemetry has overhead.** Each span and log line costs CPU and allocation in the request path and network bandwidth afterwards. Export asynchronously in batches, and make sure a slow or unreachable backend causes dropped telemetry, not blocked requests: buffers should be bounded and drop when full.

**How it fails in production:**

- **Cardinality explosion**: a label with user IDs, raw URLs or error messages; the metrics backend runs out of memory or starts dropping series, often in the middle of the incident that caused the new values.
- **Logs without context**: no request or trace ID, so lines from concurrent requests can't be separated.
- **Duplicate error logging**: the same exception logged at every layer, inflating error counts and hiding the real origin.
- **Secrets and personal data in logs**: request bodies or headers logged at `DEBUG`, then `DEBUG` enabled in production during an incident.
- **Broken propagation**: an async hop, a thread pool or a message queue drops the context, so traces end at the boundary and the slow part is invisible.
- **Averages on dashboards**: a healthy mean while the p99 is ten times worse.
- **Alert fatigue**: alerts on causes (CPU, disk at 70%) that fire without user impact, so the one that matters is ignored.
- **Clock skew**: spans from different hosts have timestamps from different clocks; a child may appear to start before its parent. Tracing UIs compensate partly; durations measured within one process are reliable, absolute cross-host ordering is not.

## 6. In the real world

- **Java and Spring Boot.** SLF4J is the logging API, with Logback or Log4j 2 underneath; `MDC` holds per-request fields that the encoder adds to every line. Micrometer is the metrics facade Spring Boot Actuator uses: it times HTTP requests per route template, method, status and outcome and can expose them in Prometheus format. Since Spring Boot 3, Micrometer Tracing (with an OpenTelemetry or Brave bridge) creates spans, propagates W3C `traceparent` by default and puts trace and span IDs into the logging MDC. The OpenTelemetry Java agent is the alternative: attached at JVM startup, it instruments common libraries without code changes.
- **Prometheus and Grafana** implement pull-based metrics (§2.3) with the cumulative-bucket histograms of §2.4; PromQL's `histogram_quantile` performs the linear interpolation shown in §4 on summed buckets.
- **[Callwise](https://github.com/sanjaysathyarapu/callwise)** (at commit `58bfbbe`) shows the early stage of this path:
  - **Logs name the failure point, but have no structure and no correlation ID.** The chat route logs [`chat: retrieval failed`](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/app/api/chat/route.ts#L91-L96) and `chat: model call failed`, and the document route logs extraction, embedding and saving failures the same way. The constant, prefixed messages are groupable (§2.2), and the client gets a generic message instead of the error (entry 019). What's missing is a request or trace ID and fields such as the assistant ID, so two concurrent failures can't be told apart.
  - **Black-box checks stand in for metrics.** A [scheduled workflow](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/.github/workflows/uptime.yml) probes `/demo` and `/api/health` every 15 minutes, retries before declaring failure, and keeps one open issue per outage. That's symptom-based alerting (§2.5) from outside the system: it notices that users would be affected, but it can't say how many requests failed or how slow they were between probes. RED metrics on `/api/chat` would be the next step.
  - **The health endpoint reports pass/fail, never error details**, because it's public ([`route.ts`](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/app/api/health/route.ts#L16-L19)), the same rule as keeping secrets out of telemetry. Health checks get their own entry (027).
- **Well-known systems.** Google's Dapper introduced production-scale sampled tracing; Zipkin (from Twitter) and Jaeger (from Uber) are open-source tracers from that lineage; OpenTelemetry, a CNCF project formed by merging OpenTracing and OpenCensus, is now the common instrumentation standard most vendors accept.

## 7. Interview Q&A

**Q:** What are the three pillars of observability, and when would you use each?
**A:** Logs are detailed records of individual events; use them to see exactly what happened in one request, especially for failures. Metrics are numeric time series aggregated over intervals; they're cheap regardless of traffic, so they drive dashboards, trends and alerts. Traces record the causal, timed tree of work for one request across services; use them to find which hop is slow or failing. They're most useful linked: an alert on a metric leads to an exemplar trace, whose trace ID filters the logs of every service involved.

**Q:** Why shouldn't you alert on average latency?
**A:** Latency distributions are skewed, so the mean blends many fast requests with a few slow ones into a number nobody experienced; a growing tail can hide behind a stable average. Percentiles such as p95 and p99 describe what the slowest users see, and tails matter more when one user action fans out into many backend calls. Measure latency with histograms, aggregate buckets across instances, and alert on an objective such as "99% of requests under 300 ms".

**Q:** What is metric cardinality and why does it matter?
**A:** Cardinality is the number of distinct time series, the product of the distinct values of every label on a metric. Each series costs memory and storage in the metrics backend whether or not it's queried, so an unbounded label like user ID or raw URL path can multiply series into the millions and take the system down. Labels should have small bounded value sets, such as route templates, methods and status codes. High-cardinality identifiers belong in logs and span attributes, which are priced per event.

**Q:** How does distributed tracing connect spans from different services?
**A:** Each span has a trace ID shared by the whole request, its own span ID and its parent's span ID. When a service makes a call, it sends the trace ID and its current span ID in a header, standardised as W3C Trace Context's `traceparent`, and the callee creates its span as a child. Each service exports its spans independently, and the backend reassembles the tree by trace ID. Context must also be carried across threads, async callbacks and message queues, or the trace breaks there.

**Q:** Head sampling or tail sampling?
**A:** Head sampling decides at the root and propagates the decision, so it's cheap, stateless and keeps traces complete, but it can't favour interesting requests because it decides before they happen. Tail sampling buffers spans until a trace completes and then keeps errors, slow traces and a small share of normal ones, which is far more useful for debugging but needs a collector tier that holds every in-flight trace. A common path is head sampling at a modest rate plus error logs carrying trace IDs, then tail sampling once volume justifies it.

## 8. References

- W3C Recommendation: [Trace Context](https://www.w3.org/TR/trace-context/) (the `traceparent` and `tracestate` headers).
- OpenTelemetry documentation: [Signals](https://opentelemetry.io/docs/concepts/signals/), [Sampling](https://opentelemetry.io/docs/concepts/sampling/), [Semantic conventions](https://opentelemetry.io/docs/specs/semconv/).
- Beyer, Jones, Petoff and Murphy (eds.), *Site Reliability Engineering*, O'Reilly, 2016: chapter 6, [Monitoring Distributed Systems](https://sre.google/sre-book/monitoring-distributed-systems/) (the four golden signals, symptoms versus causes).
- Sigelman et al., *Dapper, a Large-Scale Distributed Systems Tracing Infrastructure*, Google Technical Report, 2010.
- Prometheus documentation: [Metric types](https://prometheus.io/docs/concepts/metric_types/), [Histograms and summaries](https://prometheus.io/docs/practices/histograms/), [Instrumentation](https://prometheus.io/docs/practices/instrumentation/) (label cardinality).
- Brendan Gregg, [The USE Method](https://www.brendangregg.com/usemethod.html).
- The Twelve-Factor App: [XI. Logs](https://12factor.net/logs).
- SLF4J manual: [Mapped Diagnostic Context](https://www.slf4j.org/manual.html#mdc). Spring Boot reference: [Observability](https://docs.spring.io/spring-boot/reference/actuator/observability.html).
