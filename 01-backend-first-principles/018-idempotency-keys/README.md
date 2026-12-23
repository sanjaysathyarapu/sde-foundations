# 018 · Idempotency keys for unsafe operations

> **One-line summary:** An idempotency key is a unique value the client generates once per *intent* and sends with every attempt of a non-idempotent request, so the server can run the operation once, store its outcome under that key, and answer every retry with the stored outcome instead of running it again.
> **Track:** BE · **Prerequisites:** [003 · HTTP methods and semantics](../003-http-methods/) (safe and idempotent), [004 · HTTP status codes](../004-http-status-codes/), [016 · Idempotent jobs](../../04-agent-engineering/016-idempotent-jobs/) (at-least-once plus idempotent effects)

## 1. The problem

A checkout page sends one request:

```http
POST /payments HTTP/1.1
Content-Type: application/json

{"order_id": 41, "amount": 1000, "currency": "usd"}
```

The server charges the card, writes the payment row and starts sending `201 Created`. On the way back, the mobile connection drops. The client sees a timeout.

What should it do?

- **Not retry.** If the request never arrived, the customer isn't charged and the order is stuck. The customer clicks "Pay" again anyway.
- **Retry.** If the request was applied and only the response was lost, the customer is charged twice.

The client can't tell those two cases apart. Entry 016 (§2.2) showed why: from the outside, "failed before the effect" and "failed after the effect, before the reply" both look like silence. Entry 003 showed what HTTP says about it: a client SHOULD NOT automatically retry a non-idempotent request unless it has some way to know the retry is safe (RFC 9110 §9.2.2). `POST` isn't idempotent, so by default the retry is unsafe.

The same failure has other triggers that have nothing to do with flaky networks:

1. **A double click.** Two identical requests leave the browser 80 ms apart.
2. **A load balancer or client library that retries on timeout.** The first request is still running on server A when the copy arrives at server B.
3. **A queue consumer that crashes after calling the API** and receives the same message again.

This entry is about the "some way to know": a key that makes a non-idempotent operation safe to retry.

## 2. From first principles

### 2.1 Why the server can't solve it alone

The obvious server-side fix is to detect duplicates by content: if a payment for order 41 of 1000 cents arrived a second ago, drop the new one.

That fails because **identical requests aren't necessarily the same intent.** A customer can buy two coffees of the same price a minute apart. A transfer job can legitimately send two equal transfers. Any time window or content rule either lets real duplicates through or drops real requests.

Only the client knows whether a request is a *retry of something it already tried* or *a new thing it wants*. So the client has to say so, with a value attached to the intent:

```http
POST /payments HTTP/1.1
Idempotency-Key: 4c0d2a7e-8f8b-4a8e-9a65-1f6a3c2d9b10
Content-Type: application/json

{"order_id": 41, "amount": 1000, "currency": "usd"}
```

The server's contract becomes:

> **The first request with a given key is executed and its outcome is stored under the key. Every later request with the same key gets the stored outcome, and the operation isn't executed again.**

With that contract, retrying is always safe. If the first attempt never arrived, the retry is the first request and runs. If it was applied, the retry gets the original `201` and the same payment ID. In both cases the customer is charged exactly once, which is the "effectively once" combination from entry 016: at-least-once delivery from the client, and deduplication on the server.

Entry 016 *derived* its key from the job's intent (the date). Here the client *generates* it, because the intent ("this checkout, this time") exists only on the client.

### 2.2 Generating the key

Two rules decide whether keys work at all.

**Generate it once per intent, before the first attempt, and keep it across retries.** The key has to be created when the user clicks "Pay", stored with the pending operation (component state, a local database row, the job's record), and reused by every retry. A key generated inside the HTTP call, once per attempt, gives every retry a fresh key, so the server sees new intents and the protection is gone. This is the most common mistake, and it passes every test that doesn't simulate a lost response.

**Make it unique.** Two different intents must never share a key, or the second is answered with the first's response and silently never happens. A random version 4 UUID (RFC 9562) has 122 random bits, which makes accidental collisions negligible. Stripe's documentation suggests V4 UUIDs "or another random string with enough entropy to avoid collisions", limits keys to 255 characters, and says not to use sensitive data such as email addresses as keys.

A key can also be derived instead of random, when the intent already has a stable identity: `invoice-2026-12-841` for "pay invoice 841". That's entry 016's rule again: derive it from the intent, never from something that changes between attempts, such as a timestamp of the attempt.

### 2.3 The key is scoped

The server stores keys per caller: the stored identity is `(account_id, key)`, not `key` alone.

- **Correctness.** Two tenants that happen to choose the same derived key (`invoice-1`) must not block each other.
- **Security.** A replayed response contains data: a payment ID, perhaps card details. If keys were global, a client that sends someone else's key would receive their response. The scope comes from the authenticated request (entry 009), never from the request body.

### 2.4 The record has states

A naive implementation stores the response after the operation finishes:

```text
1. look up key → not found
2. run the operation
3. store (key → response)
```

Case 2 from §1 breaks it. The retry arrives while the first request is at step 2. It looks up the key, finds nothing, and runs the operation a second time. That's the check-then-act race from entry 016 (§2.5 c).

The fix is to **claim the key atomically before running anything**, so the record has a state from the start:

| State | Meaning | A request with this key gets |
|---|---|---|
| (absent) | Never seen | The claim; it executes |
| `in_progress` | Another request is executing it now | `409 Conflict`, and the client retries later |
| `completed` | Finished, outcome stored | The stored status and body |

The claim must be a single atomic operation that only one of two concurrent callers can win. In PostgreSQL, that's an insert against a unique constraint:

```sql
INSERT INTO idempotency_keys (account_id, key, fingerprint, state, created_at)
VALUES ($1, $2, $3, 'in_progress', now())
ON CONFLICT (account_id, key) DO NOTHING
RETURNING key;
```

If a row comes back, this request owns the key and executes. If no row comes back, another request got there first, so the server reads the existing row and answers from its state. When two inserts race, the unique index makes the second one wait until the first transaction commits or rolls back, and only then decides; it can't succeed for both.

Why `409` for `in_progress`: RFC 9110 §15.5.10 defines `409 Conflict` as a request that couldn't be completed because of a conflict with the current state of the target resource, and says it's used where the user might be able to resolve the conflict and resubmit. Here the conflict resolves itself, so a `Retry-After` header saying when to try again is useful. Waiting on the server until the first request finishes is an alternative, but it holds a connection open for the whole duration and can pile up waiting requests when the first one hangs.

### 2.5 The fingerprint: same key, different request

The key says "this is the same intent". A client bug can break that promise: a reused key variable, or a retry that rebuilt the body with a different amount.

```text
POST /payments  Idempotency-Key: K   {"amount": 1000}   → 201, payment 7
POST /payments  Idempotency-Key: K   {"amount": 9900}   → ?
```

Replaying payment 7 would tell the client that a 9900 charge succeeded when it never ran. So the server stores a **fingerprint** of the first request with the key, typically a hash such as SHA-256 over the method, the path and a canonical form of the body, and compares it on every reuse. A mismatch is an error, not a replay. Stripe's documentation says its idempotency layer "compares incoming parameters to those of the original request and errors if they're not the same".

A reasonable status for the mismatch is `422 Unprocessable Content` (RFC 9110 §15.5.21): the request is syntactically fine, but the server can't process its instructions. Some APIs use `400` or `409`; whichever you pick, make it distinct from the `in_progress` answer, because the client must handle them differently. `in_progress` means "wait and retry the same request". A mismatch means "your code has a bug; retrying won't help".

"Canonical" matters. If the fingerprint is a hash of the raw bytes, a retry whose JSON fields come out in a different order, or with different whitespace, is rejected as a mismatch. Hash the parsed, validated request instead, with a fixed field order.

### 2.6 Which outcomes to store

Not every outcome should be locked in under the key. The rule follows from what the key promises:

> **Store an outcome when the operation may have taken effect. Release the key when you know it didn't.**

| Outcome | Did anything change? | What to do with the key |
|---|---|---|
| Success (`201`) | Yes | Store it, replay it |
| Validation failure (`400`, `422`) before any write | No | Release it, so a corrected request with the same key can run |
| Business rejection after checks, e.g. card declined (`402`) | The rejection itself is the outcome | Store it, so a retry doesn't attempt a second authorization |
| Crash or unexpected error midway (`500`) | Unknown | Store it, or recover (§2.7). Never release it blindly |

The unknown case is the one that matters. If the server releases the key after a `500`, the retry runs the operation again, and if the first attempt did charge the card before failing, that's the double charge the key exists to prevent.

Stripe makes the same distinction. For its v1 API, the documentation says it saves "the status code and body of the first request made with a given idempotency key after endpoint execution begins", that retries return the saved response "including `500` errors", and that if parameters fail validation or the request conflicts with another one executing concurrently, no result is saved and "You can retry these requests". For its v2 API it describes a different approach: retries of failed or partially failed work are carried to completion where possible.

### 2.7 The key and the effect must commit together

The record and the business write have to agree. If the server inserts the payment row, then crashes before marking the key `completed`, the key is stuck `in_progress`, or worse, a cleanup job deletes it and the retry charges again.

**When the effect is in the same database**, put both in one transaction:

```text
BEGIN
  claim key (INSERT … ON CONFLICT DO NOTHING)   ← if not won: ROLLBACK, answer from the existing row
  INSERT INTO payments …
  UPDATE idempotency_keys SET state = 'completed', status = 201, body = … WHERE …
COMMIT
```

Either everything commits, or nothing does and the key is free again. This is the only arrangement in which "release on unknown failure" is safe, because a rollback guarantees there was no effect.

The claim inside the transaction has a cost: a concurrent retry blocks on the unique index until the first transaction ends (§2.4), so it waits rather than getting `409`. Implementations that want a fast `409` commit the claim in its own short transaction first, then do the work, and accept that a crash leaves a stale `in_progress` row that needs the recovery below.

**When the effect is external**, such as a call to a payment provider, no local transaction covers it. Two techniques combine:

- **Pass a key downstream.** If the provider accepts idempotency keys, send one derived from yours (`payments:<account>:<key>`). A retry of your endpoint then becomes a retry of the provider call with the same key, and the provider deduplicates it.
- **Record progress in steps.** Store which step the request reached (`claimed`, `provider_charged`, `completed`) and what each step returned. A retry that finds `provider_charged` doesn't call the provider again; it resumes from the next step. A stale `in_progress` row older than a timeout is picked up this way too, instead of blocking forever.

### 2.8 Keys expire

The server can't store every key forever. It keeps them for a **retention window**, then deletes them; Stripe's documentation says it removes v1 keys "after they're at least 24 hours old", and that a key reused after removal is treated as a new request.

Two consequences:

- **The client's retry horizon must be shorter than the window.** A client that retries for up to 30 minutes is covered by a 24-hour window. An offline-first app that queues a payment for three days and then retries isn't, and needs a different guarantee, such as a client-chosen resource ID (§5).
- **Deletion is a batch job on `created_at`.** Index that column, and never delete `in_progress` rows by age alone, for the reason in §2.7.

### Self-check

- A client library generates a new UUID inside its `send()` method and retries `send()` up to three times. What does the key protect against?
- Why does the server answer a key mismatch differently from a key that's still `in_progress`?
- An endpoint validates input, writes to its own database in one transaction, and returns `500` when the commit fails. Is it safe to release the key in that case?

<details>
<summary>Answers</summary>

- Nothing. Each attempt has a new key, so the server treats every retry as a new intent. The key must be created once, before the first attempt, and passed into `send()`.
- They need opposite client behavior. `in_progress` means the same request is running, so waiting and retrying is correct. A mismatch means the client sent a different request under an old key, which is a bug; retrying the same request fails the same way.
- Yes, if the claim was inside the same transaction and the database reports that it rolled back: nothing committed, so there was no effect. If the commit outcome itself is unknown (the connection dropped during `COMMIT`), it isn't safe; the server must check whether the row exists before deciding.

</details>

## 3. Diagram

A lost response, a retry that overlaps the first attempt, and a later retry:

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Server
    participant D as Database

    C->>S: POST /payments, Idempotency-Key K
    S->>D: claim K (insert, state in_progress)
    D-->>S: claimed
    Note over C: timeout, the response is lost
    C->>S: retry, same key K, same body
    S->>D: claim K
    D-->>S: already exists, in_progress
    S-->>C: 409 Conflict, Retry-After 1
    S->>D: insert payment and mark K completed, one transaction
    C->>S: retry, same key K, same body
    S->>D: claim K
    D-->>S: exists, completed with 201 and body
    S-->>C: 201 Created, the stored response
```

The record's lifecycle:

```mermaid
stateDiagram-v2
    [*] --> InProgress: first request claims the key
    InProgress --> Completed: success or rejection is stored
    InProgress --> [*]: no effect, key released
    InProgress --> Recovering: stale after a timeout
    Recovering --> Completed: resumed from the last recorded step
    Completed --> [*]: retention window ends
```

## 4. Code

[`IdempotencyStore.java`](../../code/src/main/java/foundations/e018_idempotency_keys/IdempotencyStore.java) implements §2.3 to §2.6 in memory. `ConcurrentHashMap.putIfAbsent` plays the role of `INSERT … ON CONFLICT DO NOTHING`: exactly one caller's claim is stored.

```java
Entry existing = entries.putIfAbsent(id, claim); // atomic: exactly one caller wins the claim
if (existing != null) {
    if (!existing.fingerprint().equals(fingerprint)) return new Response(422, …);
    if (existing.response() == null) return new Response(409, …);
    return existing.response(); // replay the first outcome
}
```

The order of the checks matters: the fingerprint is compared first, so a mismatched request gets `422` even while the original is still running.

An in-memory map has no transaction around the operation, so it shows the protocol, not the atomicity of §2.7. In a service, the map is a table with a unique constraint, and the claim, the effect and the completion share a transaction where they can.

[`IdempotencyStoreTest.java`](../../code/src/test/java/foundations/e018_idempotency_keys/IdempotencyStoreTest.java) covers a replayed retry, two keys with identical bodies, a mismatched reuse, per-account scope, a retry during a slow first request, a no-effect rejection that releases the key, and an unknown failure that doesn't.

### Self-check

- What happens if `entries.putIfAbsent` is replaced by `get` followed by `put`?
- Why does the `NoEffect` branch call `entries.remove(id, claim)` and not `entries.remove(id)`?
- The test `anUnknownFailureIsRecordedSoItIsNotRunTwice` charges and then throws. What would a retry do if the generic `catch` released the key?

<details>
<summary>Answers</summary>

- Two concurrent requests can both see no entry and both run the operation. The test `aRetryWhileTheFirstRequestRunsGets409` would then sometimes charge twice, depending on thread timing, which is how this bug looks in production too: rare and timing-dependent.
- The two-argument form removes the entry only if it's still this request's claim. Here nothing else can replace a claim, but the conditional form keeps the release correct if a later change adds, say, expiry that reclaims stale entries.
- It would run the operation again and charge a second time: the double charge the key exists to prevent.

</details>

## 5. Trade-offs and failure modes

**What it costs.** One extra write per unsafe request (two with the completion update), a table that grows with traffic until the retention job deletes from it, and stored response bodies, which may contain personal data and fall under the same retention and access rules as the data itself.

**When you don't need it.** If the client can choose the resource's identity, the operation can be idempotent by design: `PUT /payments/4c0d2a7e-…` with the full body creates the payment the first time and replaces it with the same state afterwards (entry 003). A client-chosen ID with a unique constraint gives the same protection with no separate table, and it never expires. It fits creation; it fits less well for actions like "transfer" or "send", which aren't the state of a resource.

**How it fails in production:**

- **A new key per attempt** (§2.2). Everything looks fine until a lost response, then the customer is charged twice.
- **The key is stored outside the transaction of the effect.** A crash between the two leaves either a completed payment with a reusable key or a stuck key with no payment.
- **Global keys.** One tenant's derived key collides with another's, or a guessed key returns another tenant's response.
- **A fingerprint over raw bytes.** A client upgrade changes the JSON field order, and every retry after the upgrade is rejected as a mismatch.
- **Releasing the key on `500`.** The retry runs again after a partial effect.
- **Retention shorter than the retry horizon.** A queued retry arrives after the key is deleted and executes as a new request.
- **Stale `in_progress` rows with no recovery.** The process crashed after claiming; every retry gets `409` until someone deletes the row by hand.
- **Keys on safe methods.** A `GET` is already idempotent; storing its response under a key only serves stale data. Stripe's documentation says keys on its `GET` and `DELETE` requests have no effect.

## 6. In the real world

- **Stripe** is the reference implementation most APIs copy: the `Idempotency-Key` header on `POST` requests, keys up to 255 characters, a parameter comparison on reuse, saved responses including `500`, nothing saved for validation failures or concurrent conflicts, and v1 keys removed after at least 24 hours.
- **The IETF HTTPAPI working group** is standardizing the header as *The Idempotency-Key HTTP Header Field* (`draft-ietf-httpapi-idempotency-key-header`). It's still an Internet-Draft, not an RFC; revision -09 is dated November 2026. Its outline covers the topics of this entry (syntax, uniqueness, validity and expiry, fingerprint, client and resource responsibilities, error handling). Check the current revision before relying on details such as its recommended status codes.
- **[Callwise](https://github.com/sanjaysathyarapu/callwise)** uses the client-chosen-ID form of §5 for conversations. The chat widget creates `conversationId` once per widget with [`crypto.randomUUID()`](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/components/ChatWidget.tsx#L39), and the [chat route](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/app/api/chat/route.ts#L69-L80) inserts it with `onConflictDoNothing()`, then reads the row back and rejects the request with `400` if the stored conversation belongs to a different assistant. That last check does the job of a fingerprint and a scope at once: a reused ID can't attach messages to another assistant's conversation. The individual messages aren't keyed, so a resent question is stored and answered twice; entry 016 noted the same for the phone webhook.
- **Callwise's document upload** shows the gap a key closes. [`ingestDocument`](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/lib/rag/ingest.ts) writes the document and its chunks atomically with `db.batch`, so a failure never leaves half a document. But the document ID is generated on the server, so if the response to a successful upload is lost and the user uploads again, the assistant holds two copies, and both count toward its document limit. A client-generated document ID, or an idempotency key on the upload request, would make the retry a no-op.
- **A typical Spring Boot service** implements keys as a filter or `HandlerInterceptor` in front of the unsafe controllers (entry 013), backed by a table like §2.4's with a unique constraint on `(account_id, key)`, and a scheduled job that deletes expired rows.

## 7. Interview Q&A

**Q:** What is an idempotency key and why is it needed?
**A:** It's a unique value the client attaches to a non-idempotent request such as a `POST`, so the request can be retried safely. The server runs the first request with a key, stores the outcome under it, and returns the stored outcome for every later request with the same key. It's needed because after a timeout the client can't know whether the server applied the request, and retrying a `POST` without protection can apply it twice. The server can't deduplicate by content, because two identical requests can be two real intents.

**Q:** How do you implement it so that two concurrent retries can't both execute?
**A:** Claim the key atomically before doing anything, for example with `INSERT … ON CONFLICT DO NOTHING` on a unique constraint over the account and key. Only the request whose insert succeeds runs the operation; the other finds the existing row and answers from its state: `409` with `Retry-After` while it's in progress, the stored response once it's completed. Where possible, the claim, the business write and the completion go in one transaction, so a crash leaves either everything or nothing.

**Q:** What happens if the same key arrives with a different body?
**A:** The server rejects it instead of replaying. It stores a fingerprint of the first request, a hash of the method, path and canonical body, and compares it on reuse. Replaying would tell the client that a different request succeeded when it never ran. I'd return a status distinct from the in-progress case, such as `422`, because it signals a client bug and retrying won't fix it.

**Q:** Should a failed request's outcome be stored under its key?
**A:** It depends on whether the failure could have had an effect. A validation error before any write changed nothing, so the key should be released and a corrected request can reuse it. An unexpected error partway through is an unknown outcome, so the server must store it or resume from recorded progress, but not release the key, or the retry may repeat a partial effect. Stripe, for example, replays stored `500` responses but doesn't store validation failures.

**Q:** How long should keys be kept?
**A:** Longer than any client will keep retrying. Stripe's v1 API keeps them at least 24 hours. After deletion, a retry is treated as a new request, so a client that may retry after days, like an offline queue, needs a different guarantee, such as a client-chosen resource ID with a unique constraint, which never expires.

## 8. References

- [RFC 9110](https://www.rfc-editor.org/rfc/rfc9110.html): *HTTP Semantics*, §9.2.2 (idempotent methods and automatic retries), §15.5.10 (`409 Conflict`), §15.5.21 (`422 Unprocessable Content`).
- IETF HTTPAPI working group, [*The Idempotency-Key HTTP Header Field*](https://datatracker.ietf.org/doc/draft-ietf-httpapi-idempotency-key-header/), Internet-Draft `draft-ietf-httpapi-idempotency-key-header` (work in progress).
- Stripe API reference: [Idempotent requests](https://docs.stripe.com/api/idempotent_requests).
- [RFC 9562](https://www.rfc-editor.org/rfc/rfc9562.html): *Universally Unique IDentifiers (UUIDs)*, §5.4 (version 4).
- PostgreSQL documentation: [INSERT, `ON CONFLICT` clause](https://www.postgresql.org/docs/current/sql-insert.html#SQL-ON-CONFLICT).
