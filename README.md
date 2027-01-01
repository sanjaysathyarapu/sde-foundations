# SDE Foundations

A daily journal for refreshing software engineering fundamentals from first principles. The focus is the building blocks themselves, not any one framework or language. Each entry explains one concept: why it exists, how it works, where it breaks, and how it shows up in real systems and interviews.

- **Concepts first.** The notes don't depend on any language. Runnable examples are in Java 21 and live under [`code/`](code/).
- **Visual where it helps.** Flows and architectures are drawn in Mermaid, which renders directly on GitHub.
- **Tied to real work.** Where a concept appears in my project [Callwise](https://github.com/sanjaysathyarapu/callwise), the entry links to it.

## How this journal is built

Entries are drafted with AI assistance (Claude), then reviewed, edited and merged by me through pull requests. Commits drafted by the assistant carry a `Co-authored-by: Claude` trailer. Every entry has to pass CI before it merges.

## Structure

| Folder | Track | Reference structure |
|---|---|---|
| [`01-backend-first-principles/`](01-backend-first-principles/) | How a backend works, from the request lifecycle up | Sriniously, *Backend from First Principles* |
| [`02-design-principles-and-lld/`](02-design-principles-and-lld/) | SOLID, OOP, design patterns, LLD problems | Hello Interview, *Low Level Design* |
| [`03-system-design/`](03-system-design/) | Delivery framework, core concepts, key technologies, patterns, problems | Hello Interview, *System Design* |
| [`04-agent-engineering/`](04-agent-engineering/) | Building and running AI agents as software systems | The journal's own automation, Spring AI |

The ordered topic list and progress live in [ROADMAP.md](ROADMAP.md). The entry format is in [docs/ENTRY_TEMPLATE.md](docs/ENTRY_TEMPLATE.md).

## Entries

<!-- The index below is updated with every entry. Newest first. -->

| # | Date | Entry | Track |
|---|---|---|---|
| 022 | 2027-01-01 | [Logging, metrics, tracing: the three pillars of observability](01-backend-first-principles/022-logging-metrics-tracing/) | BE |
| 021 | 2026-12-31 | [Configuration management: environments, secrets, 12-factor](01-backend-first-principles/021-configuration-management/) | BE |
| 020 | 2026-12-30 | [Scheduling and time: cron, time zones, the UTC day boundary](04-agent-engineering/020-scheduling-and-time/) | AG |
| 019 | 2026-12-24 | [Error handling: error models, propagation, client contracts](01-backend-first-principles/019-error-handling/) | BE |
| 018 | 2026-12-23 | [Idempotency keys for unsafe operations](01-backend-first-principles/018-idempotency-keys/) | BE |
| 017 | 2026-12-21 | [REST API design: resources, naming, pagination](01-backend-first-principles/017-rest-api-design/) | BE |
| 016 | 2026-12-19 | [Idempotent jobs: why a rerun must not double-merge](04-agent-engineering/016-idempotent-jobs/) | AG |
| 015 | 2026-12-15 | [Layered architecture: controller → service → repository](01-backend-first-principles/015-layered-architecture/) | BE |
| 014 | 2026-12-14 | [Request context: correlation IDs, per-request state](01-backend-first-principles/014-request-context/) | BE |
| 013 | 2026-12-13 | [Middleware and the request pipeline](01-backend-first-principles/013-middleware/) | BE |
| 012 | 2026-12-12 | [The streak agent as a system: stateless runs and external state](04-agent-engineering/012-stateless-agent-runs/) | AG |
| 011 | 2026-12-09 | [Authorization models: RBAC, ABAC, ReBAC](01-backend-first-principles/011-authorization/) | BE |
| 010 | 2026-12-07 | [Password storage: hashing, salting, slow hashes](01-backend-first-principles/010-password-storage/) | BE |
| 009 | 2026-12-05 | [Authentication: sessions vs tokens (JWT), cookies, storage](01-backend-first-principles/009-authentication/) | BE |
| 008 | 2026-11-27 | [Validation and transformation: where and why](01-backend-first-principles/008-validation/) | BE |
| 007 | 2026-11-26 | [Serialization and deserialization: JSON, schemas, pitfalls](01-backend-first-principles/007-serialization/) | BE |
| 006 | 2026-11-25 | [Routing: matching paths, params, versioning](01-backend-first-principles/006-routing/) | BE |
| 005 | 2026-11-21 | [HTTP headers and CORS: simple vs preflight requests](01-backend-first-principles/005-http-headers-cors/) | BE |
| 004 | 2026-11-20 | [HTTP status codes: choosing the right one](01-backend-first-principles/004-http-status-codes/) | BE |
| 003 | 2026-11-19 | [HTTP methods and semantics: safe, idempotent, cacheable](01-backend-first-principles/003-http-methods/) | BE |
| 002 | 2026-11-18 | [HTTP fundamentals: messages, statelessness, HTTP/1.1 vs HTTP/2](01-backend-first-principles/002-http-fundamentals/) | BE |
| 001 | 2026-11-18 | [What a backend is: the request → response lifecycle end to end](01-backend-first-principles/001-request-response-lifecycle/) | BE |

## Running the code

```bash
cd code
./gradlew test
```

Requires JDK 21.

## License

Code under [`code/`](code/) is MIT-licensed ([LICENSE](LICENSE)). Written content is licensed under [CC BY 4.0](LICENSE-CONTENT).
