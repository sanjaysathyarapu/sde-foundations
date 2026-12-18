# 015 · Layered architecture: controller → service → repository

> **One-line summary:** Layered architecture splits a backend by the kind of knowledge each part holds (the protocol, the business rules, the storage) and lets dependencies point in one direction only, so a rule is written once, can be tested without a server or a database, and holds for every caller.
> **Track:** BE · **Prerequisites:** [001 · Request → response lifecycle](../001-request-response-lifecycle/), [008 · Validation and transformation](../008-validation/), [011 · Authorization models](../011-authorization/), [013 · Middleware and the request pipeline](../013-middleware/)

## 1. The problem

An endpoint cancels an order. The first version puts everything in the handler (pseudocode):

```java
Response cancel(Request req) {
    var row = db.query("SELECT * FROM orders WHERE id = ?", req.path("id"));
    if (row == null) return Response.status(404);
    if (row.get("status").equals("SHIPPED")) return Response.status(409);
    db.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", req.path("id"));
    db.update("UPDATE stock SET quantity = quantity + ? WHERE sku = ?", row.get("quantity"), row.get("sku"));
    return Response.status(204);
}
```

It works, and for one endpoint it's arguably fine. Then the system grows:

1. **A second caller appears.** A nightly job must cancel orders that were never paid for. It has no HTTP request, so it can't call the handler. Someone copies the two `UPDATE` statements into the job and forgets the `SHIPPED` check. Shipped orders are now cancelled at night.
2. **The rule changes.** Orders already being packed can't be cancelled either. The rule lives in the handler, the job and an admin endpoint. Two of the three get updated.
3. **The rule can't be tested alone.** Checking "a shipped order can't be cancelled" takes an HTTP request and a database with the right rows in it, so the test is slow and people write few of them.
4. **A column is renamed.** `quantity` becomes `qty`. The search for affected code covers every handler in the codebase.
5. **The second `UPDATE` fails.** The order is cancelled but the stock is never returned. Nothing in the code says that the two writes are one operation.

The common cause: three kinds of knowledge (HTTP, the cancellation rule, the table layout) are mixed in one function, so none of them can be reused, changed or tested without the other two.

## 2. From first principles

### 2.1 Separate what changes for different reasons

Look at what could force a change to that handler:

| Kind of knowledge | Changes when | Layer | Usual class |
|---|---|---|---|
| Paths, status codes, JSON shape | the API contract changes | **Presentation** | controller, handler |
| "Shipped orders can't be cancelled", "cancelling returns stock" | the business changes | **Business** (domain, application) | service |
| Tables, columns, SQL, indexes | the storage changes | **Data access** (persistence) | repository, DAO |

Martin Fowler calls this *presentation–domain–data layering*. The main benefit he names is limiting what you have to think about: while working on a query you can ignore HTTP, and while working on a response format you can ignore SQL. The other two are the ability to substitute one layer's implementation, and seams where tests can attach.

A **layer** is a logical division of code. A **tier** is a physical one: separate processes or machines. Three layers usually run in one process, and splitting them into tiers adds network calls without making the code better separated.

### 2.2 The dependency rule

Splitting the code into three files isn't enough. What makes it layered is a constraint on who may know about whom:

- The controller calls the service. The service never refers to the controller, or to any HTTP type.
- The service calls the repository. The repository never calls the service.
- The controller doesn't skip the service to reach the repository (in **strict** layering). **Relaxed** layering allows it, typically for simple reads (§5).

The rule gives you a direct test for any line of code: *could a caller with no HTTP request use this service method?* If the method takes an `HttpServletRequest` or returns a `ResponseEntity`, the answer is no, and the nightly job is back to copying code.

Cycles are what the rule prevents. If the service also depends on the controller, neither can be understood, tested or replaced without the other, and they're one layer in two files.

### 2.3 What each layer does

**Controller: translate.** It turns a request into a call and an outcome into a response:

- read path, query and body; reject input that's malformed (entries 007 and 008)
- take the authenticated user from the request context (entry 014)
- call **one** service method
- map the result, or the failure, to a status code and a response body

A controller contains no decisions about the business. If it calls three service methods in sequence and branches on the results, that sequence is a business operation and belongs in the service.

**Service: decide.** One public method per use case (`cancel`, `placeOrder`), containing:

- business rules, including those that need stored data ("is this order still cancellable?")
- permission checks on the specific object (entry 011), so they hold for every caller
- coordination of several repositories and external clients
- the transaction boundary (§2.5)

**Repository: store and fetch.** It hides how data is stored behind methods named after what the caller wants: `findOwned(orderId, ownerId)`, not `executeQuery(sql)`. It maps rows to objects and back. It doesn't decide whether something is *allowed*. Fowler's catalog describes the Repository pattern as mediating between the domain and data mapping layers "using a collection-like interface for accessing domain objects".

Validation appears in two of these layers, and that isn't duplication. "`orderId` has the right format" is about the *message* and needs no data, so the controller checks it. "This order can be cancelled now" is about the *state of the business*, so the service checks it. A database constraint is a third line of defense, because it's the only check that concurrent requests can't slip past.

### 2.4 What crosses the boundaries

Layers stay independent only if the data passed between them doesn't carry one layer's details into another.

**Objects.** Three shapes of the same thing often exist: the request/response DTO (the API contract), the domain object (what the rules work with), and the row or persistence entity (the table). Returning the persistence entity directly from the controller ties the public API to the table: renaming a column breaks clients, and a new sensitive column is published automatically (entry 007). The cost of separate types is mapping code. A reasonable minimum is to always separate the API shape from the stored shape, and to add a separate domain type only when the rules need one.

**Errors.** Each layer reports failure in its own vocabulary:

```text
repository:  no row matched           -> Optional.empty()
service:     no such order for you    -> OrderNotFound
controller:  OrderNotFound            -> 404
```

If the service throws an exception with a status code in it, the batch job receives an HTTP status for an operation that involved no HTTP. If the repository lets `SQLException` through, the service has to know which SQL state means "duplicate key". So the repository translates storage errors into something storage-neutral, and the service gives business failures business names.

**Data access that happens late.** An ORM entity with lazily loaded fields can run a query whenever a getter is called, including when the controller serializes it. The query then runs outside the repository and outside the service's transaction. Loading what the use case needs inside the service, and returning plain data, keeps storage access where it belongs.

### 2.5 Why the transaction belongs to the service

Cancelling an order is two writes: the order's status and the stock quantity. Either both happen or neither does. Which layer can guarantee that?

- **Not the repository.** `orders.changeStatus` and `stock.add` each see one write. If each opens and commits its own transaction, a failure between them leaves the first one committed. That's problem 5 from §1.
- **Not the controller.** It shouldn't know that two writes exist. A transaction around the whole handler would also stay open while JSON is parsed and the response is written, holding a database connection for longer than needed.
- **The service.** The service method *is* the business operation, so its start and end are the natural start and end of the transaction.

One thing to keep out of that transaction: slow calls to other systems. A payment API that takes three seconds inside the transaction holds a database connection and any row locks for three seconds. It can't be rolled back either. Entry 064 covers the transactional outbox, which addresses this.

### 2.6 A rule checked in the service can be stale

The service reads an order, sees `PLACED`, and decides it can be cancelled. Between that read and the write, another request may mark the order as shipped. The rule was checked correctly, on data that's no longer true. Putting both steps in one transaction isn't enough by itself: at PostgreSQL's default level, Read Committed, each statement sees the rows committed before *that statement* began, and the earlier read takes no lock.

The service owns the rule, but only the database can make the check and the write atomic. So the repository offers an operation that does both:

```sql
UPDATE orders SET status = 'CANCELLED' WHERE id = ? AND status = 'PLACED';
```

If another transaction is updating the same row, this statement waits for it, then re-evaluates the `WHERE` clause against the updated row. If the order has been shipped, zero rows match, and the repository reports "not changed". The service decides what that means. Alternatives are locking the row when reading it (`SELECT ... FOR UPDATE`) or a version column (optimistic locking).

The division of labor still holds: the service chooses *which* transition is legal, and the repository guarantees the transition is applied only if its precondition is still true.

### 2.7 Turning the last arrow around

In the simple form, the service depends on the repository, so business rules depend on storage code. You can reverse that with an interface. The *service* declares what it needs ("something that can find an order owned by a user"), and the data-access layer implements it.

At runtime the call still goes from service to storage. At compile time, the storage code depends on the business layer. This is dependency inversion (entry 033). It's what lets a test pass in an in-memory implementation.

Applied to everything outside the business logic (database, HTTP, queues, external APIs), the same idea becomes **hexagonal architecture**, or *ports and adapters*, described by Alistair Cockburn in 2005. The business code defines ports (interfaces), and adapters connect them to the outside. Layered architecture with an interface at the storage boundary gets a large part of the benefit with less structure.

### Self-check

- A service method returns `ResponseEntity<OrderDto>`. Which rule does that break, and who notices first?
- Two repository methods each run in their own transaction. What can go wrong when a service calls both?
- "The order ID must match `ord-<digits>`" and "only unshipped orders can be cancelled" are both checks. Why do they live in different layers?

<details>
<summary>Answers</summary>

- It breaks the dependency rule: the business layer now refers to a type from the presentation layer. The first caller with no HTTP request notices (a scheduled job, a message consumer, another service), because it has to unwrap a status code to learn whether a business operation succeeded.
- The first can commit and the second fail, leaving half of the operation applied. The service has to open one transaction that both calls join.
- The format check is about the message and can be answered from the message alone, so the controller does it before any work starts. The second check needs the stored state of the order and must hold for every caller, including those that don't go through a controller.

</details>

## 3. Diagram

Who depends on whom. Several entry points share one service, and the storage code implements interfaces the service owns:

```mermaid
flowchart TD
    subgraph P["Presentation: knows the protocol"]
        C["OrderController (HTTP)"]
        J["Nightly job"]
        M["Message consumer"]
    end
    subgraph B["Business: knows the rules"]
        S["OrderService.cancel"]
        I["interfaces: Orders, Stock, Transactions"]
    end
    subgraph D["Data access: knows the storage"]
        R["SQL repositories"]
        F["In-memory fake (tests)"]
    end
    C --> S
    J --> S
    M --> S
    S --> I
    R -. implements .-> I
    F -. implements .-> I
    R --> DB[("Database")]
```

One cancellation, with each layer speaking its own vocabulary and the transaction spanning exactly the service's work:

```mermaid
sequenceDiagram
    participant Cl as Client
    participant C as Controller
    participant S as Service
    participant R as Repositories
    participant DB as Database

    Cl->>C: POST /orders/ord-1/cancel
    Note over C: check format, get user
    C->>S: cancel("ord-1", "ada")
    S->>R: begin transaction
    S->>R: findOwned("ord-1", "ada")
    R->>DB: SELECT ... WHERE id = ? AND owner_id = ?
    R-->>S: Order, status PLACED
    Note over S: rule: PLACED can be cancelled
    S->>R: changeStatus(PLACED to CANCELLED)
    R->>DB: UPDATE ... WHERE status = 'PLACED'
    alt one row changed
        R-->>S: true
        S->>R: stock.add("mug", 2)
        S->>R: commit
        S-->>C: returns normally
        C-->>Cl: 204 No Content
    else no row changed (shipped meanwhile)
        R-->>S: false
        S->>R: roll back
        S-->>C: throws NotCancellable
        C-->>Cl: 409 Conflict
    end
```

## 4. Code

The cancel operation from §1, split into layers:

- [`OrderController.java`](../../code/src/main/java/foundations/e015_layered_architecture/OrderController.java): the presentation layer
- [`OrderService.java`](../../code/src/main/java/foundations/e015_layered_architecture/OrderService.java): the business layer, plus the interfaces it needs from storage
- [`LayersTest.java`](../../code/src/test/java/foundations/e015_layered_architecture/LayersTest.java): the tests, with an in-memory data-access layer

The core is the service method:

```java
tx.inTransaction(() -> {
    Order order = orders.findOwned(orderId, userId).orElseThrow(OrderNotFound::new);
    if (order.status() == Status.CANCELLED) return null; // a repeat must not restock twice
    if (order.status() != Status.PLACED
            || !orders.changeStatus(orderId, Status.PLACED, Status.CANCELLED)) {
        throw new NotCancellable();
    }
    stock.add(order.sku(), order.quantity());
    return null;
});
```

- **The controller only translates.** `controllerTranslatesEachOutcomeToAStatusCode` covers its whole job: 204, 400, 401, 404 and 409. Another user's order gives the same 404 as a missing one, because `findOwned` filters by owner (entry 011).
- **The rule holds without HTTP.** `ruleHoldsForACallerThatHasNoHttp` calls the service directly, as the nightly job would, and the shipped order is still refused.
- **The two writes are one operation.** `bothWritesRollBackWhenTheSecondFails` makes `stock.add` throw and checks that the order is still `PLACED`.
- **A repeat is harmless.** `cancellingTwiceRestocksOnce` cancels twice and finds the stock increased once.
- **A stale read is caught.** `orderShippedBetweenReadAndWriteIsNotCancelled` ships the order after the service has read it. The conditional `changeStatus` returns `false`, and the caller gets a 409.

None of these tests starts a server or a database. What they *don't* prove is that real SQL repositories behave like the fake: that the `WHERE` clauses are right and the transaction really rolls back. That needs a few integration tests against a real database (entry 031).

Run the tests:

```bash
cd code
./gradlew test --tests 'foundations.e015_layered_architecture.*'
```

### Self-check

- What breaks if the `if (order.status() == Status.CANCELLED) return null;` line is removed?
- Two requests cancel the same order at the same moment, and both read `PLACED`. What does each client get?
- Why are `Orders` and `Stock` declared in the service's file and not next to the SQL code?

<details>
<summary>Answers</summary>

- A repeated cancel falls through to the next check, isn't `PLACED`, and throws `NotCancellable`. The client gets a 409 for an order that is in exactly the state it asked for. Stock is still safe, because `changeStatus` guards the write.
- One `changeStatus` returns `true` and its client gets 204. The other returns `false`, so its client gets 409 even though the order is cancelled. Stock is returned once. To give both clients 204, the service could re-read the order when `changeStatus` returns `false` and treat `CANCELLED` as success.
- They describe what the business layer needs, so the business layer owns them. Storage code then depends on the service's file and not the other way round, and a different implementation can be swapped in without touching the rules.

</details>

## 5. Trade-offs and failure modes

**When it's worth it.** When there are real business rules, more than one caller, or a need to test rules quickly. For a small internal tool that reads and writes rows with no rules, three layers are mostly forwarding code, and a handler that queries the database is a legitimate choice. Extract a service when a second caller or a nontrivial rule arrives.

**Strict or relaxed.** In strict layering every call passes through the service, which produces methods like `getOrder(id) { return repo.findById(id); }`. Relaxed layering lets a controller read from a repository directly. That saves code, but reads need authorization too, and a skipped service is a skipped check. If you relax the rule, do it for reads only and put the ownership filter into the query itself.

**Costs.**

- **More files per feature.** Adding one field can touch the DTO, the service, the repository and the mapping between them.
- **Indirection.** Following one request means opening several files.
- **Hidden query cost.** A clean method name says nothing about how expensive it is. Calling `findCustomer(id)` in a loop over 100 orders is 101 queries (the N+1 problem). The repository needs methods shaped for the use case, such as fetching all the customers in one query.

**How it goes wrong.**

- **Fat controllers.** Rules creep into handlers because that's where the code already is. The sign: a job or a test has to build a fake HTTP request to run a business operation.
- **Anemic domain, giant services.** Fowler describes the *anemic domain model* as objects with getters and setters and hardly any behavior, while all the logic sits in services. A rule that depends only on an object's own data (`order.isCancellable()`) is easier to find and reuse on the object. The service keeps coordination: loading, saving, transactions.
- **Leaky repositories.** Methods that return query builders, lazily loaded entities or vendor exceptions push storage knowledge back up.
- **Business rules in SQL.** A `WHERE` clause that silently encodes policy ("active customers only") is invisible to someone reading the service. Conditions are fine as guards (§2.6); name the method after them.
- **Layers as the top-level structure of a large codebase.** With packages `controllers`, `services` and `repositories` holding hundreds of classes each, one feature is spread over the whole tree. Fowler advises that once a layer gets too big, the top level should be split into domain-oriented modules (`orders`, `billing`) that are layered *inside*. He also warns against organizing teams by layer.
- **Rules that nobody enforces.** The dependency rule erodes one import at a time. An architecture test makes it a build failure. In Java, ArchUnit has a `layeredArchitecture()` rule for this.

## 6. In the real world

**Callwise.** [Callwise](https://github.com/sanjaysathyarapu/callwise) is a Next.js application without formal controller, service and repository classes, which makes it a good place to see which parts of the idea matter:

- **A data-access module for reads.** [`src/lib/data/index.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/data/index.ts) collects the read queries. `getOwnedAssistant(id)` puts the ownership filter into the query, so a page can't load an assistant without it. It isn't a pure repository: it also calls Next.js's `redirect()` and `notFound()`, so it only makes sense inside a page request.
- **A clean boundary for one write.** [`src/lib/rag/ingest.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/rag/ingest.ts) takes plain data and stores a document with its chunks as one all-or-nothing batch. It knows nothing about HTTP and has its own test. The route that calls it, [`documents/route.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/assistants/%5Bid%5D/documents/route.ts), translates failures into 400, 422, 500 and 502.
- **Rules at the entry point.** The server actions in [`src/lib/actions/assistants.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/actions/assistants.ts) combine all three layers: session check, input validation, the limit of 10 assistants per user, and the query. With one caller, that's compact and readable. If a public API also created assistants, the limit would have to move into a shared function or be copied.
- **Two entry points, one operation.** The [chat route](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/chat/route.ts) and the [phone webhook](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/twilio/voice/route.ts) both answer a question from an assistant's documents. They share retrieval and prompt building (`retrieveContext`, `filterRelevant`, `buildSystemPrompt`), but each has its own code for creating the conversation, loading the history and saving messages. The versions differ in places: the chat route keeps 11 earlier messages and the phone route 6. Some of that may be intended for a spoken channel, and some of the code is a candidate for a shared service.
- **What tests look like without a storage seam.** The route tests use [`src/test/db-fake.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/test/db-fake.ts), which imitates the query builder and returns queued results in the order the route awaits them. It works, but such a test depends on the order of the queries, so reordering them can break it without any change in behavior. A fake repository has no such dependency.

**A typical Spring Boot service.** The layers are visible in the annotations:

- `@RestController` handles HTTP, and a `@RestControllerAdvice` maps business exceptions to status codes in one place.
- `@Service` marks the business layer. `@Transactional` goes on its methods, which puts the boundary where §2.5 says it belongs. Two details cause bugs. In the default proxy mode, only calls that come in through the proxy are intercepted, so a method calling another `@Transactional` method on `this` doesn't start a transaction. And by default, only `RuntimeException` and `Error` trigger a rollback; a checked exception doesn't.
- `@Repository` marks data access and enables translation of persistence exceptions into Spring's own hierarchy, so services don't depend on Hibernate or JDBC exceptions.
- Spring Boot enables `spring.jpa.open-in-view` by default, which keeps the JPA `EntityManager` open for the whole web request. Lazy loading then works in the controller, which is convenient, and it also allows the late queries described in §2.4. Many teams set it to `false`.
- `@WebMvcTest` tests controllers with a mocked service, and `@DataJpaTest` tests repositories against a database. Services need only plain unit tests.

**Elsewhere.** The same split appears in network protocols: TCP doesn't know whether it carries HTTP, and HTTP doesn't depend on how IP routes packets. Each layer uses the one below through a defined interface.

## 7. Interview Q&A

**Q:** What goes in the controller, the service and the repository?
**A:** The controller translates between HTTP and a method call: it parses and checks the format of the input, calls one service method, and maps the outcome to a status code and body. The service holds the business rules, object-level permission checks, coordination between repositories, and the transaction boundary. The repository hides storage: queries, and the mapping between rows and objects. Dependencies point one way, from controller to service to repository. A quick check is whether a scheduled job with no HTTP request could call the service method as it is.

**Q:** Why put the transaction boundary in the service layer?
**A:** A transaction should cover one business operation, and the service method is where that operation is defined. A repository sees only its own write, so if every repository method commits by itself, a failure between two of them leaves partial data. The controller is too wide: it would hold a connection during parsing and response writing, and it shouldn't know how many writes there are. I'd also keep slow external calls out of the transaction, because they hold connections and locks and can't be rolled back.

**Q:** Where should validation live?
**A:** In more than one place, because there are different kinds. Format checks, such as required fields, types and lengths, need only the message and belong at the edge, in the controller. Business rules that depend on stored state, like "a shipped order can't be cancelled", belong in the service so that every caller gets them. Invariants that concurrent requests could break, like uniqueness, also need a database constraint or a conditional update, because a check followed by a write can be based on a stale read.

**Q:** Why not return JPA entities directly from the controller?
**A:** It couples the public API to the table. Renaming a column becomes a breaking API change, and a new sensitive field is exposed as soon as it's added. Serializing an entity can also trigger lazy loading, which runs queries after the service has finished, often one per item. A response DTO is an explicit list of what leaves the service. The cost is mapping code, which is usually worth it for any API with outside clients.

**Q:** When is layered architecture the wrong choice, and what would you use instead?
**A:** For a small service with almost no rules, the layers only forward calls, so I'd start with handlers and extract a service when a second caller or a real rule appears. For a large codebase, I wouldn't use the layers as the top-level packages: I'd split by domain first and layer inside each module. If the business logic is complex and has many integrations, I'd go to ports and adapters, where the domain defines interfaces and the database, HTTP and queues all depend on it.

## 8. References

- Martin Fowler, *Presentation Domain Data Layering*. https://martinfowler.com/bliki/PresentationDomainDataLayering.html
- Martin Fowler, *Patterns of Enterprise Application Architecture* (Addison-Wesley, 2002), catalog entries *Service Layer* (Randy Stafford) and *Repository* (Edward Hieatt and Rob Mee). https://martinfowler.com/eaaCatalog/serviceLayer.html and https://martinfowler.com/eaaCatalog/repository.html
- Martin Fowler, *Anemic Domain Model*. https://martinfowler.com/bliki/AnemicDomainModel.html
- Alistair Cockburn, *Hexagonal architecture* (2005). https://alistair.cockburn.us/hexagonal-architecture/
- PostgreSQL documentation, *Transaction Isolation* (Read Committed and concurrent updates). https://www.postgresql.org/docs/current/transaction-iso.html
- Spring Framework reference, *Using @Transactional* (proxy mode, self-invocation, rollback rules). https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/annotations.html
- Spring Framework reference, *General ORM Integration Considerations* (exception translation with `@Repository`). https://docs.spring.io/spring-framework/reference/data-access/orm/general.html
- Spring Boot API, `JpaBaseConfiguration.JpaWebConfiguration` (`spring.jpa.open-in-view`). https://docs.spring.io/spring-boot/api/java/org/springframework/boot/jpa/autoconfigure/JpaBaseConfiguration.JpaWebConfiguration.html
- Baeldung, *Introduction to ArchUnit* (`layeredArchitecture()`). https://www.baeldung.com/java-archunit-intro
