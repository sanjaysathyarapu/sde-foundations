# 017 · REST API design: resources, naming, pagination

> **One-line summary:** A REST API names the things a system holds (resources) with stable URIs and acts on them through the standard HTTP methods, and every collection it exposes is returned in bounded pages whose position survives concurrent writes.
> **Track:** BE · **Prerequisites:** [003 · HTTP methods and semantics](../003-http-methods/), [004 · HTTP status codes](../004-http-status-codes/), [006 · Routing](../006-routing/), [015 · Layered architecture](../015-layered-architecture/)

## 1. The problem

An order API grows one endpoint at a time:

```text
POST /createOrder
GET  /getOrdersForCustomer?cid=7
POST /order/cancelOrder        {"orderId": 41}
GET  /deleteOrder?id=41
POST /orders_list_v2           {"customer": 7}
```

Each works on its own. Together they cause problems:

1. **Nothing can be predicted.** Knowing four endpoints doesn't help a client guess the fifth. The customer is `cid` in one place and `customer` in another.
2. **Generic software can't help.** Caches, browsers, proxies and retry logic act on the method and the URI. A read sent as `POST` isn't cached by default. A deletion behind `GET` can be triggered by a crawler or a link prefetcher (entry 003).
3. **The list has no limit.** `getOrdersForCustomer` returns every order. In development that's 12 rows. For the largest customer it's 400,000, all read, serialized and held in memory for one request.
4. **The quick fix loses data.** Someone adds `?page=2`. An export job walks the pages while customers place and delete orders, and its output contains some orders twice and misses others. No request failed, so nobody notices.

The first two are about naming, and they're solved by modeling resources. The last two are about collections, and they're solved by pagination designed for data that changes.

## 2. From first principles

### 2.1 A resource is a thing with a name

An RPC-style API exposes *operations*: a list of verbs, each with its own name and rules. REST exposes *resources* and applies the same few operations to all of them.

Fielding's dissertation (§5.2.1.1) defines a resource broadly: any information that can be named can be a resource. It's a conceptual mapping to a set of entities, not the entity itself at one moment. Three consequences:

- **A resource isn't a table row.** `/customers/7/latest-order` is a valid resource. The order it refers to changes, while its meaning stays the same.
- **A client never holds the resource.** It holds a *representation*: JSON or CSV describing the state at one point in time.
- **The API's resources are a design decision.** They can combine several tables or hide them. Copying the database schema into URIs makes every schema change an API change (entry 015 §2.4).

REST calls the shared rules the **uniform interface**, with four constraints (§5.1.5): identification of resources, manipulation of resources through representations, self-descriptive messages, and hypermedia as the engine of application state. Most APIs called "REST" follow the first three and skip the fourth, in which responses contain the links to the possible next steps. Strictly, that makes them resource-oriented HTTP APIs. This entry uses the common, looser meaning.

### 2.2 Two shapes cover most of an API

A **collection** and an **item** in it, combined with the methods from entry 003:

| | `/orders` (collection) | `/orders/41` (item) |
|---|---|---|
| `GET` | List orders, one page at a time. `200` | Read one. `200`, or `404` |
| `POST` | Create an order; the server picks the ID. `201` with `Location: /orders/41` | Rarely used |
| `PUT` | Rarely used (would replace the whole collection) | Replace its full state. `200` or `204` |
| `PATCH` | Rarely used | Change some fields. `200` or `204` |
| `DELETE` | Rarely used, and dangerous | Remove it. `204` |

An empty collection is still a collection: `GET /orders?status=refunded` with no matches is `200` with an empty list, not `404`.

### 2.3 Naming

The rules matter less than applying them everywhere. A common set:

- **Nouns, not verbs.** The method is the verb. `POST /orders`, not `POST /createOrder`.
- **Plural collections.** `/orders` and `/orders/41` share a prefix, so the item's URI is the collection's plus an ID. Google's AIP-122 requires the plural form.
- **One spelling convention.** Paths are case-sensitive, so use lowercase, with hyphens between words: `/shipping-addresses`. Pick one case for JSON fields too, and one name per concept.
- **IDs that never change.** If the URI contains an email address or a title, editing that value breaks every stored link. Use an opaque ID.
- **Path for identity, query for selection.** `/orders/41` says *which* resource. `/orders?status=shipped&sort=-created_at` says *which part* of a collection, and in what order.

**Nesting.** `/customers/7/orders` reads well as "the orders of customer 7". Deeper nesting creates trouble: `/customers/7/orders/41/items/3` requires a client to know three IDs to reach one item, and the server has to check that they belong together. A practical rule is to nest one level for listing and creating within a parent, and to give anything with its own globally unique ID a top-level URI (`/orders/41`).

Nesting doesn't authorize anything. For `/customers/7/orders/41` the server must check that order 41 belongs to customer 7 *and* that the caller may see customer 7 (entry 011).

### 2.4 Operations that aren't create, read, update or delete

"Cancel an order" isn't a deletion, because the order remains, with a history. Three ways to model it:

| Option | Example | Fits when |
|---|---|---|
| Change a field | `PATCH /orders/41` with `{"status": "cancelled"}` | The change is only data. With side effects such as refunds, the server must detect the transition inside a generic update |
| Make the action a resource | `POST /orders/41/refunds` creates refund 9 | The action has its own data, status or history. The client can then read `/refunds/9` |
| Name the action | `POST /orders/41/cancel` | It's a command with rules, and nothing worth reading afterwards |

The second option often shows that a concept was missing from the model: a refund has an amount, a state and a date. The third is less pure but clear, and `POST` promises neither safety nor idempotency, so it's honest. What to avoid is a `GET` that changes state.

Work that takes minutes fits the second option as well: `POST /exports` returns `202 Accepted` with the URI of an export resource, and the client polls that.

### 2.5 Why every collection needs a limit

A response that grows with the data will eventually exceed a timeout, a memory limit or a client's patience. So the server sets a default page size and a maximum, and enforces both.

Do this in the **first version**. Adding pagination later is a breaking change: an existing client that reads one response and believes it has everything will silently work with the first page only. AIP-158 makes the same point. For the same reason, return an object rather than a bare array, so there's room for metadata:

```json
{ "items": [ { "id": 41 }, { "id": 40 } ], "next_cursor": "MTAwNDo0MA" }
```

When a client asks for more than the maximum, either reduce the value silently or reject the request with `400`. AIP-158 and GitHub reduce it. A client then has to rely on the end-of-list signal and never on "I received fewer than I asked for".

### 2.6 Offset pagination, and its two faults

```sql
SELECT id, created_at FROM orders WHERE customer_id = 7
ORDER BY created_at DESC, id DESC LIMIT 20 OFFSET 40;
```

It's simple, and it lets a user jump to page 3. It has two separate faults.

**It drifts.** An offset is a *count of rows to skip*, evaluated against whatever the table holds at that moment. Each page is a separate request that sees newer data:

- a row inserted at the front moves everything down by one, so the last row of page 1 appears again on page 2
- a row deleted from page 1 moves everything up by one, so one row is on neither page

**It gets slower with depth.** The database can't jump to row 100,000. It has to produce the skipped rows and throw them away; the PostgreSQL documentation says that they "still have to be computed inside the server". I ran both styles on PostgreSQL 16, with 200,000 orders for one customer and an index on `(customer_id, created_at DESC, id DESC)`:

| Query for 20 rows starting around position 100,000 | Index entries read | Buffers touched |
|---|---|---|
| `OFFSET 100000` | 100,020 | 499 |
| Keyset condition (§2.7) | 20 | 4 |

The exact buffer counts depend on the data and version. The pattern doesn't: the first grows with depth and the second doesn't.

### 2.7 Keyset (cursor) pagination

Instead of a count, remember **the sort key of the last row sent**, and ask for what comes after it:

```sql
SELECT id, created_at FROM orders
WHERE customer_id = 7 AND (created_at, id) < (:last_created_at, :last_id)
ORDER BY created_at DESC, id DESC LIMIT 21;
```

The position is now a value in the data, not a count. Inserting or deleting rows in front of it changes nothing, and the index can go straight to it. Four details decide whether this is correct:

**The order must be total.** If the sort key can tie, "after this row" is ambiguous. With `created_at` alone and three orders in the same instant, `<` skips the remaining ties and `<=` repeats rows already sent. Adding a unique column (`id`) gives every row exactly one position. Offset pagination needs this too: PostgreSQL warns that without a unique ordering you get an unpredictable subset of the rows.

**Compare the columns as one key.** `(created_at, id) < (a, b)` means "`created_at < a`, or `created_at = a` and `id < b`". Writing `created_at < a AND id < b` is wrong and loses rows. Writing out the `OR` form is correct, but in the same PostgreSQL 16 test it wasn't used as the starting point in the index: the plan read and filtered out 100,001 entries first. The row comparison requires all columns to sort in the same direction.

**Fetch one extra row.** To return 20, select 21. If the 21st exists, there is another page. No `COUNT(*)` is needed, and a last page that happens to be exactly full is recognized as the last.

**Keep the key at full precision.** PostgreSQL timestamps store microseconds, and a JavaScript `Date` stores milliseconds. If the cursor is built from the rounded value, the boundary moves and rows within that millisecond are repeated or skipped. The cursor has to carry exactly the value the database compares.

### 2.8 The cursor is opaque

The server encodes the key into a string, and the client only sends it back. *Opaque* means the client mustn't parse or build it. That leaves the server free to change the sort key or storage without breaking anyone. AIP-158 requires page tokens to be opaque and URL-safe.

Opaque isn't secret. Base64 is an encoding that anyone can reverse. So:

- Treat an incoming cursor as untrusted input. A malformed one is a `400`, not a `500`.
- Never use it for authorization. `customer_id = 7` comes from the checked request, on every page, not from the cursor.
- It only makes sense with the filters and sort it was created for. Either document that these must stay the same, or put a hash of them into the cursor and reject a mismatch.

There are two common places for the next position. One is the body, as above. The other is the `Link` header (RFC 8288), as GitHub does: `Link: <https://api.example.com/orders?cursor=MTAwNDo0MA>; rel="next"`. A full URL is easy to use, because the client follows it without assembling anything.

### 2.9 What a cursor doesn't give you

- **Not a snapshot.** Pages are still read at different times. Rows that exist throughout and keep their sort key are returned exactly once. Rows inserted ahead of the starting point aren't seen.
- **A mutable sort key breaks the guarantee.** Sorted by `updated_at DESC`, a row edited during the walk can jump from a page not yet read to the front, and is missed. For a complete export, sort by something immutable.
- **Late commits.** In PostgreSQL, `now()` is the start time of the transaction. A slow transaction can commit a row with an *older* timestamp than rows already returned. A client that walks forward in time and polls for "everything after my cursor" can miss it. Reading only up to a point slightly in the past reduces the risk.
- **No page numbers.** There's no jump to page 57, and no total without a separate count.

### Self-check

- A client reads `/orders?limit=100`, receives 60 items, and concludes it has reached the end. When is that wrong?
- An API sorts by `created_at DESC`, uses `created_at < cursor`, and an import wrote 500 orders with the same timestamp. What happens with a page size of 100?
- Why is `/customers/7/orders/41` not proof that order 41 belongs to customer 7?

<details>
<summary>Answers</summary>

- When the server's maximum is 60, or when the server filters rows after reading them. The end is signalled only by a missing `next_cursor`.
- The first page returns 100 of them. The next asks for strictly older rows, so the other 400 are never returned. A unique tie-breaker in both the sort and the cursor fixes it.
- The path is text the client typed. It becomes a fact only when the query includes both conditions, such as `WHERE id = 41 AND customer_id = 7`.

</details>

## 3. Diagram

The same insertion, between page 1 and page 2, with both styles:

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Server
    participant W as Another client

    Note over C,S: Offset: position is a count
    C->>S: GET /orders?limit=2&offset=0
    S-->>C: orders 4, 3
    W->>S: POST /orders (creates order 5)
    C->>S: GET /orders?limit=2&offset=2
    Note right of S: list is now 5, 4, 3, 2, 1
    S-->>C: orders 3, 2 (3 is repeated)

    Note over C,S: Cursor: position is a key, same start
    C->>S: GET /orders?limit=2
    S-->>C: orders 4, 3 and next_cursor for key of 3
    W->>S: POST /orders (creates order 5)
    C->>S: GET /orders?limit=2&cursor=(key of 3)
    Note right of S: rows strictly after key of 3
    S-->>C: orders 2, 1 and no next_cursor
```

Choosing a pagination style:

```mermaid
flowchart TD
    a{"Can the collection grow without a fixed bound?"}
    a -- "No (for example, countries)" --> all["Return it whole, in an object"]
    a -- Yes --> b{"Must users jump to a numbered page?"}
    b -- Yes --> c{"Is it small, and is drift acceptable?"}
    c -- Yes --> off["Offset, with a maximum depth"]
    c -- No --> filt["Cursor, plus filters such as a date range"]
    b -- No --> cur["Cursor"]
```

## 4. Code

[`OrderPages.java`](../../code/src/main/java/foundations/e017_rest_api_design/OrderPages.java) implements both styles over an in-memory list that stands in for the table. The core of the cursor version:

```java
List<Order> rows = table.stream()
        .sorted(NEWEST_FIRST)
        .filter(o -> last == null || NEWEST_FIRST.compare(o, last) > 0) // strictly after the last row sent
        .limit(limit + 1) // one extra row answers "is there more?" without a COUNT
        .toList();
if (rows.size() <= limit) return new Page(rows, null);
```

The filter and the sort use the same comparator. That's the invariant to keep in SQL as well: the `WHERE` comparison and the `ORDER BY` must describe the same order.

[`OrderPagesTest.java`](../../code/src/test/java/foundations/e017_rest_api_design/OrderPagesTest.java) shows offset repeating a row after an insertion and skipping one after a deletion, the cursor doing neither, equal timestamps, and bounded and malformed input.

### Self-check

- What breaks if `.thenComparingLong(Order::id)` is removed?
- The row the cursor was built from is deleted before the next request. Why does the next page still work?
- Why does `decode` turn every failure into `InvalidCursor`?

<details>
<summary>Answers</summary>

- Orders with equal timestamps compare as equal, so "strictly after" excludes them all. In the timestamp test, the order that didn't fit on page 1 would never be returned.
- The cursor holds the row's key, not a reference to the row. Comparing against a key doesn't require the row to exist. A design that stores only an ID and looks up the row's sort value has to handle the missing row.
- A cursor comes from the client. The controller maps this one exception to `400`. An uncaught `NumberFormatException` would become a `500` and look like a server fault.

</details>

## 5. Trade-offs and failure modes

| | Offset | Cursor |
|---|---|---|
| Jump to page N | Yes | No |
| Stable under inserts and deletes | No | Yes, if the sort key doesn't change |
| Cost of a deep page | Grows with depth | Constant with a matching index |
| Arbitrary sort columns | Easy | Each sort needs a unique tie-breaker and usually an index |
| Implementation | Trivial | Encoding, validation, key comparison |

Offset is a reasonable choice for a small admin table where people click page numbers. For public APIs, feeds, exports and anything a program walks to the end, use a cursor.

**How it fails in production:**

- **An unlimited list endpoint** works for years, until one customer is large enough to time it out. The largest customer sees it first.
- **Deep offsets as load.** A crawler requesting `?page=50000` makes each request scan a million rows. Cap the depth.
- **Totals on every page.** `COUNT(*)` over a filtered set reads every match, so it can cost more than the page itself. Make it optional, or return an estimate.
- **Filtering after the limit.** If the code fetches 20 rows and then drops some, the page is short, and logic based on "a full page means more" stops early. Filter in the query, or base the signal on the rows read.
- **Resources that mirror tables.** Clients need five requests and the knowledge of a join table to show one screen, and the schema can no longer change.

REST itself isn't always the right choice. For internal calls with many distinct operations, RPC (gRPC) can express intent more directly. Entry 049 compares them.

## 6. In the real world

- **[Callwise](https://github.com/sanjaysathyarapu/callwise)** nests one level where a parent matters: [`DELETE /api/assistants/{id}/documents/{docId}`](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/app/api/assistants/%5Bid%5D/documents/%5BdocId%5D/route.ts) first checks that the caller owns the assistant, then deletes with both IDs in the `WHERE` clause, so a mismatched pair is a `404`.
- **Callwise's conversation list** uses a third style, a *growing limit*: "Show more" requests `limit=50`, then `75`, up to a [maximum of 200](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/lib/conversation-filters.ts). Every click re-reads the list from the top, so there are no gaps or repeats, and it's simple. The cost is that earlier rows are fetched again, and conversations past the newest 200 can be reached only by narrowing the filters. [The query](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/lib/data/index.ts) also drops conversations without messages *after* applying the limit, while the page shows the button only if the list is full. One empty conversation in the window is therefore enough to hide the button too early: the "filtering after the limit" failure from §5.
- **Stripe** paginates with `starting_after`, an object ID, and returns `has_more`. `limit` ranges from 1 to 100, with a default of 10.
- **GitHub** returns `Link` headers with `next`, `prev`, `first` and `last`, and notes that only some of them may be present.
- **Spring Data** offers both: `Pageable` with `Page` or `Slice` for offsets (`Page` runs an additional count query, `Slice` doesn't), and `ScrollPosition.keyset()` with `Window` for keysets.

## 7. Interview Q&A

**Q:** What makes an API RESTful?
**A:** It exposes resources identified by URIs and lets clients act on them through a uniform interface. Clients exchange representations of a resource's state, and each message carries what's needed to interpret it. In HTTP, that means nouns in the path, methods used with their defined semantics, and standard status codes. Strictly, Fielding also requires hypermedia, where responses link to the possible next steps. Most APIs leave that out, so "resource-oriented HTTP API" is the more accurate name for them.

**Q:** How would you model cancelling an order?
**A:** I'd ask whether the action has its own data or lifecycle. If it does, like a refund with an amount and a status, I'd make it a resource: `POST /orders/41/refunds`. If it's a command with rules and nothing to read afterwards, `POST /orders/41/cancel` is clear and doesn't promise idempotency it lacks. I'd use a `PATCH` of the status only if it's plain data, because a generic update would otherwise have to detect the transition to trigger side effects. I wouldn't use `DELETE`, since the order still exists.

**Q:** What's wrong with offset pagination?
**A:** Two independent things. The offset is a count evaluated against the current data, so an insertion or deletion between requests shifts the pages, and rows get repeated or skipped. And the database has to produce and discard all skipped rows, so the cost grows with depth. It's still fine for small tables where users want page numbers. For feeds, exports or public APIs I'd use a cursor.

**Q:** How do you implement cursor pagination correctly?
**A:** I sort by a total order, for example `created_at` and then the unique `id`, with an index in that order. The cursor encodes both values from the last row sent, and the next query uses a row comparison, `(created_at, id) < (?, ?)`. I fetch one row more than the limit to know whether another page exists. The cursor is opaque to clients but still untrusted, so I validate it, return `400` if it's malformed, and apply authorization filters on every request.

**Q:** Why add pagination to an endpoint that returns only a few rows today?
**A:** Because adding it later breaks clients. An existing client treats one response as the complete list, so after the change it silently processes only the first page. Starting with a response object, a maximum limit and a next cursor costs little, and small collections just return no cursor. The exception is a collection that's bounded by nature, such as a list of supported currencies.

## 8. References

- Roy T. Fielding, *Architectural Styles and the Design of Network-based Software Architectures*, 2000: [chapter 5](https://ics.uci.edu/~fielding/pubs/dissertation/rest_arch_style.htm) (§5.1.5 uniform interface, §5.2.1.1 resources).
- [RFC 9110](https://www.rfc-editor.org/rfc/rfc9110.html): *HTTP Semantics*, §9.3 (methods), §15.3 (`201`, `202`, `204`).
- [RFC 8288](https://www.rfc-editor.org/rfc/rfc8288.html): *Web Linking*, the `Link` header field.
- PostgreSQL documentation: [LIMIT and OFFSET](https://www.postgresql.org/docs/current/queries-limit.html) and [row and array comparisons](https://www.postgresql.org/docs/current/functions-comparisons.html).
- Google API Improvement Proposals: [AIP-122, Resource names](https://google.aip.dev/122) and [AIP-158, Pagination](https://google.aip.dev/158).
- Stripe API reference: [Pagination](https://docs.stripe.com/api/pagination).
- GitHub Docs: [Using pagination in the REST API](https://docs.github.com/en/rest/using-the-rest-api/using-pagination-in-the-rest-api).
- Spring Data JPA reference: [Scrolling](https://docs.spring.io/spring-data/jpa/reference/data-commons/repositories/scrolling.html).
