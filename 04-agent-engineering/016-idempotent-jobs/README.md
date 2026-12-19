# 016 · Idempotent jobs: why a rerun must not double-merge

> **One-line summary:** A scheduled job will sometimes run more than once for the same piece of work, so it must be built so that any number of runs has the same effect as one run. That takes three things: a key that names the unit of work, steps that each check their own effect before acting, and a completion record that is the effect itself.
> **Track:** AG · **Prerequisites:** [003 · HTTP methods](../../01-backend-first-principles/003-http-methods/) (idempotent methods), [012 · Stateless agent runs](../012-stateless-agent-runs/) (observe, don't remember; deterministic names)

## 1. The problem

Entry 012 built the journal agent's decision table: find the first `planned` ROADMAP row, look up the PR on its derived branch `entry/<NNN>-<slug>`, and act on what you observe. Opening a PR moves the state from "none" to "open", merging moves it to "merged", and a rerun sees the new state and does nothing. Entry 012 called that idempotent.

It is, but only per topic. Here's a sequence where every decision follows that table and the result is still wrong:

1. The afternoon run merges entry 016 at 21:48 UTC. The merge commit sets row 016 to `done` on `main`.
2. The run crashes while writing its log, or the scheduler fires a retry, or someone presses "run now" to check that it worked.
3. The second run reads `ROADMAP.md`. The first `planned` row is now **017**. It looks up `entry/017-…`, finds no PR, and per the table writes entry 017 and opens a PR.
4. If the same run is also allowed to merge, it merges 017 once CI is green, a few minutes later, with nobody having read it.

No PR was merged twice, and no single step misbehaved. The job was "write and merge **today's** entry", but the table identifies work by **topic**, and the topic is read from a file that the job itself changes. Once the first run succeeds, the second run is looking at a different unit of work.

That failure is the subject of this entry, along with the related crash cases it raises:

- **Crash between two steps.** The PR is open but the merge never happened. The rerun must merge it, not open a second PR.
- **Crash after the effect, before the record.** The merge happened but the log line didn't. The rerun must write the log and stop, not merge again.
- **Steps that are naturally repeatable and steps that aren't.** Setting a status to `done` twice is harmless. Appending a log line twice, posting a comment twice or sending a notification twice is not.

## 2. From first principles

### 2.1 What "idempotent" means for a job

For a function on states, idempotence is `f(f(x)) = f(x)`: applying it again changes nothing more. HTTP gives the request version (RFC 9110 §9.2.2): a method is idempotent if the intended effect on the server of multiple identical requests is the same as the effect of a single one. Entry 003 used that to explain why `PUT` and `DELETE` can be retried and `POST` can't.

For a scheduled job, the definition reads:

> **For any n ≥ 1, running the job n times for the same unit of work has the same effect on the systems of record as running it once.**

Three details in that sentence matter:

- **Effect, not output.** The second run may report "nothing to do" while the first reported "merged". The responses differ; the state of the world doesn't. That is still idempotent.
- **n ≥ 1, not n ≥ 0.** Running zero times is a different outcome (no entry today). Idempotence says nothing about that; scheduling and alerting do.
- **"The same unit of work"** has to be defined. §1 went wrong exactly there. It needs a name, the idempotency key (§2.3).

### 2.2 Why "run exactly once" isn't available

The obvious alternative is to guarantee that the job runs exactly once. In a system that can crash or lose messages, a scheduler can't promise that, and the reason is worth seeing exactly.

The scheduler starts a run and waits for "done". Suppose it never arrives. There are two possibilities it can't tell apart:

1. The run crashed **before** its side effect. Nothing happened; the work still needs doing.
2. The run crashed **after** its side effect, before reporting. The work is done; doing it again duplicates it.

From the outside both look like silence. The scheduler has to pick a policy:

| Policy | On silence | Guarantee | Risk |
|---|---|---|---|
| At-most-once | Don't retry | Never runs twice | Work is sometimes lost (case 1) |
| At-least-once | Retry | Never lost | Work sometimes runs twice (case 2) |

No policy gives both, because the scheduler lacks the one fact it needs. The fact is in the system of record: did the merge happen? So the decision has to move there. The run that retries checks the effect itself.

This gives the standard combination, often called **effectively once**: at-least-once delivery, plus effects that are idempotent, so the extra deliveries do nothing. When a queue or framework advertises "exactly-once processing", it is almost always this combination, with the deduplication done by the framework inside its own boundary. Side effects outside that boundary, such as a call to GitHub, are still your job.

For a daily job that keeps a streak alive, at-most-once is the wrong trade. A missed day can't be redone later, while a duplicate run can be made harmless. So: retry freely, and make retries harmless.

### 2.3 The idempotency key names the unit of work

An idempotency key is a value that identifies one unit of work, so that "has this been done?" becomes a lookup. Entry 012's derived branch name is one: `entry/016-idempotent-jobs` identifies the work "publish entry 016".

The §1 bug is a key at the wrong level. Write down what the job is for:

- "Publish entry 016" is keyed by **topic**. Two runs for 016 should do it once. The branch name handles that.
- "Publish **one entry today**" is keyed by **date**. Two runs on 19 December should do it once, whatever the topic.

The daily job is the second kind. So the first check of a run is "was an entry already merged today?". If so, the run is done before it even reads the ROADMAP. Only when that check says no does the topic key come into play, to find or create the PR for the chosen topic.

The general rule behind the bug:

> **Derive the key from the job's intent, from inputs that the job doesn't change, never from state the job itself mutates.**

"The first planned topic" is read from the very file that a successful run updates, so after success it names different work. The date comes from the clock, which the job can't change. A topic is a fine key for the *inner* step (one PR per topic), because that step's key is fixed once the run has chosen the topic.

Two consequences follow from choosing a key:

- **It sets the dedup scope.** Keyed by day, the job can't legitimately publish two entries in a day. That's intended here. If it ever weren't, the fix would be a different key, such as (date, slot), not a weaker check.
- **It has to be computable by every run.** Today's date needs a time zone. "Today" in Los Angeles and "today" in UTC differ for seven or eight hours of every day, depending on daylight saving time. Entry 020 covers that; here it's enough that the key uses one fixed, explicit zone.

### 2.4 Classifying each step

A job is a sequence of side effects. Each one falls into one of three classes:

| Class | Shape | Repeated, it… | Examples in the journal job |
|---|---|---|---|
| **Naturally idempotent** | Set a value; replace a whole thing | changes nothing | Set ROADMAP row to `done`; `git checkout -B <branch> origin/main`; overwrite a file with the same content |
| **Idempotent by check** | Create if absent | does nothing if the check sees it | Create branch; open PR for that branch; merge if not merged |
| **Not idempotent** | Append, increment, send | happens again | Append a log line; post a review reply; send a notification |

Note that "naturally idempotent" can still fail loudly on repeat even though its effect is unchanged. Setting the ROADMAP row to `done` a second time leaves the file identical, so `git commit` finds nothing to commit and exits with a non-zero status. The effect is idempotent; the *tool* reports an error. A job script that treats every non-zero exit as failure will turn a harmless rerun into an alarm, or worse, into a retry loop. The fix is to check the effect (is the row already `done` on the branch?) rather than to interpret the error.

### 2.5 Making a step idempotent

**(a) Check the effect, not a memory of having acted.** The guard before "open PR" is "is there an open PR for this branch?", asked of GitHub. It isn't "did I open one?", which a new run can't know, and it isn't "does my log say I opened one?", which may be wrong (entry 012, §2.3). The effect is the only thing that is true by definition.

**(b) Turn appends into keyed writes.** A log line written as "append" duplicates on every rerun. Written as "set the line for key 2026-12-19 to …", it converges: the second write finds the same line and does nothing. The same move turns "send a notification" into "send unless a notification for this key was already recorded", at the cost of recording it.

**(c) Let the system of record enforce uniqueness.** A check followed by a create leaves a gap where two concurrent runs both see "absent" (entry 012, §2.7). A uniqueness rule in the system of record closes it, because the second create is rejected instead of succeeding:

- A git branch name is unique within a repository, and a push that isn't a fast-forward is refused.
- GitHub allows one open PR per head branch and base branch; a second create for the same pair fails with a validation error.
- A database unique constraint, with PostgreSQL's `INSERT … ON CONFLICT DO NOTHING`, makes "create if absent" a single atomic statement (§6 shows Callwise using it).

**(d) Make writes conditional on what you observed.** GitHub's merge endpoint takes the head `sha` the run saw green; if the head moved, the merge is refused with `409 Conflict`. That is compare-and-set: "change this only if it is still in the state I checked".

**(e) Treat "already done" as success, but confirm it.** When a create or merge is rejected, the run can't assume why. It re-observes: if the PR now exists, or is now merged, the step's goal is met and the run carries on. If not, it's a real error.

### 2.6 Multi-step jobs and crash points

A job built from idempotent steps isn't automatically idempotent, because a crash can stop it **between** steps. What makes the whole job idempotent is this property:

> **For every point k at which a run can stop, "run until k, crash, run again" leaves the world in the same state as one clean run.**

That holds when two conditions are met:

1. **Every step's guard observes that step's own effect.** Then a rerun skips the steps that completed and performs the ones that didn't. The rerun resumes from the crash point without anyone having recorded the crash point.
2. **The completion record is written at the same moment as the effect, or after it, never before.** If "today is done" is written before the merge and the merge then fails, every later run sees "done" and the work is lost (at-most-once by accident). If it's written long after the merge, a crash in between makes a rerun redo the merge.

The cleanest way to meet condition 2 is for the completion record to **be** the effect. In the journal, "an entry was merged today" is answered by the merge commit on `main` and its date. The merge is a single atomic operation in GitHub, so there is no window in which it's half done. Nothing separate needs writing, and so nothing separate can disagree.

Anything that comes **after** that record, like the log line, must be idempotent on its own, because a rerun will reach it again: the date check says "done", and the run then makes sure the log is written before stopping. That's the third crash case of §1.

The crash points of the journal's daily job:

| Crash before… | State left behind | What a rerun does |
|---|---|---|
| opening the PR | nothing | full run |
| merging | open PR for the topic | finds the PR by branch, merges it |
| writing the log | merge on `main`, no log line | date check says done; writes the log line; stops |
| (after everything) | complete | date check says done; log line present; stops |

### 2.7 What idempotence doesn't promise

- **Not safety under concurrency.** Idempotence is about runs in sequence. Two runs at the same moment can both pass a check. Concurrency needs uniqueness rules and conditional writes (§2.5 c, d), or a lock.
- **Not identical content.** Two LLM runs for the same topic would write different text. Idempotence doesn't require the job to be deterministic. It requires the second run not to produce a second artifact: it finds the first one and stops.
- **Not that the job is cheap to repeat.** "Skip if done" idempotence costs one read. "Replace" idempotence (delete and recreate) does the whole job again each time. Both converge, but they differ in cost and in what a crash in the middle leaves behind (§6, Callwise's seed script).

### Self-check

- A job is keyed by "first planned topic". Describe the exact sequence in which it publishes two entries in one day without any step running twice.
- Why can't a scheduler alone guarantee that a job runs exactly once, and what does the job have to do instead?
- A run marks "today is done" in a file, then merges. Which crash point loses work, and how would you reorder or restructure it?

<details>
<summary>Answers</summary>

- Run 1 merges topic 016, which changes the ROADMAP so the first planned topic is 017. Run 2 (a retry or a manual run) reads the ROADMAP, finds 017 with no PR, opens one and merges it. Each step ran once for its own topic; the key was read from state the job mutates, so after success it named different work.
- When a run goes silent, the scheduler can't tell "crashed before the effect" from "crashed after the effect, before reporting". It has to choose between never retrying (losing work) and retrying (risking duplicates). The job makes retries safe instead: each run checks the effect in the system of record before acting, so the duplicate run finds the work done and does nothing.
- A crash after writing the marker and before the merge loses the work: every later run sees "done" and skips. The completion record should be written at the same time as the effect or after it. Best, use the effect as the record: the merge commit dated today is the answer to "is today done?".

</details>

## 3. Diagram

The crash window from §2.2, and why the decision has to move into the system of record.

```mermaid
sequenceDiagram
    participant S as Scheduler
    participant R1 as Run 1
    participant G as GitHub (system of record)
    participant R2 as Run 2 (retry)
    S->>R1: start (day 2026-12-19)
    R1->>G: merged today?
    G-->>R1: no
    R1->>G: merge PR for entry 016
    G-->>R1: merged
    Note over R1: crash before reporting or logging
    Note over S: no reply. Crashed before or after the merge?
    S->>R2: retry (same day)
    R2->>G: merged today?
    G-->>R2: yes, entry 016
    R2->>R2: write the log line if missing, then stop
    Note over R2: without the date check, R2 would pick 017 and merge it
```

The job as guarded steps. Each step first checks its own effect; the date check comes before everything because it is the job's key.

```mermaid
flowchart TD
    Start([run for today]) --> D{"merge on main dated today?"}
    D -- yes --> L
    D -- no --> T["topic = first planned row"]
    T --> P{"open PR on entry/topic?"}
    P -- no --> O["open PR"] --> M
    P -- yes --> M["merge with sha seen green"]
    M --> L{"log line for today?"}
    L -- no --> W["write log line keyed by date"] --> E([done])
    L -- yes --> E
```

## 4. Code

[`DailyJob.java`](../../code/src/main/java/foundations/e016_idempotent_jobs/DailyJob.java) is the flowchart above against an in-memory `World` (planned topics, open PRs by branch, merges by day, a log keyed by day). Every side effect calls `World.effect()`, which the test uses to kill a run before any chosen effect. [`DailyJobTest.java`](../../code/src/test/java/foundations/e016_idempotent_jobs/DailyJobTest.java) checks the properties from §2.

The two keys, at two levels:

```java
if (dateGuard && w.mergedOn.containsKey(today)) {   // job key: the day
    writeLog(w, today);
    return;
}
String topic = w.planned.get(0);
String branch = "entry/" + topic;                    // step key: the topic
if (!w.openPrBranches.contains(branch)) { ... }      // check the effect, then act
```

- **`withoutTheDateKeyARerunMergesTheNextTopic`** reproduces §1. With `dateGuard=false`, two runs on the same day each do correct work for their topic, and the day gets two merges.
- **`rerunAfterSuccessIsANoOp`** runs the job three times on one day and compares a snapshot of the whole world with the snapshot after the first run.
- **`crashAtEveryPointThenRerunEqualsOneCleanRun`** is §2.6's property as a test. A clean run has three effects. For each k from 0 to 2, it crashes the run before effect k, reruns it, and asserts the world equals a clean run's. This is the test worth copying into real job code: enumerate the crash points instead of reasoning about them one at a time.
- **`theNextDayIsANewKeyAndDoesNewWork`** checks that the guard is a key and not a global "done" flag: the next day merges the next topic.
- **`writeLog`** shows §2.5 (b): the log is a map keyed by date, so the write after a crash-before-log converges, and a second rerun finds the line and makes no effect at all.

What the example leaves out: concurrency (the `World` is single-threaded, so the uniqueness rules of §2.5 c aren't exercised), CI, and the time zone of `today`.

Run the tests:

```bash
cd code
./gradlew test --tests 'foundations.e016_idempotent_jobs.*'
```

### Self-check

- In `run`, move `w.mergedOn.put(today, topic)` above `w.effect()` in the merge block. Which crash point now loses work, and which test fails?
- Replace the keyed `log` map with a `List<String>` and `add`. Which test fails, and with what difference in the snapshot?
- Why does `writeLog` return before calling `w.effect()` when the line already exists, rather than calling it and overwriting the same value?

<details>
<summary>Answers</summary>

- Crash point k=1 (before the merge effect). The map would say "merged today" while the PR is still open and `planned` still contains 016. The rerun's date check returns early, so the merge never happens. `crashAtEveryPointThenRerunEqualsOneCleanRun` fails at k=1: the snapshot still has the open PR and the topic in `planned`. That's the "marker before effect" mistake of §2.6.
- `crashAtEveryPointThenRerunEqualsOneCleanRun` still passes for k=0 and k=1, but `rerunAfterSuccessIsANoOp` fails: every rerun after success appends another "merged 016" line, so the log has three lines instead of one. Appends aren't idempotent; keyed writes are.
- Overwriting with the same value is idempotent in effect, but it's still a write, so it's still a point where a run can fail (here, a simulated crash; in reality a network error or a "nothing to commit" exit code). Checking first means a rerun after full success performs no writes at all, which is cheaper and can't fail halfway. It also matches §2.4: decide from the observed effect, not from how the tool reacts to a repeat.

</details>

## 5. Trade-offs and failure modes

**A key that's too coarse blocks legitimate work.** Keyed by day, the job can never publish two entries in a day, even when a human wants it to. That's the point, but it means an override has to change the key (for example a manual run for a specific topic), not bypass the check.

**A key that's too fine dedupes nothing.** Keying by run ID or by timestamp makes every run unique, so every run does the work. A key must be the same for all runs that are "the same work", which is why it comes from the job's intent.

**The key's inputs must be stable.** A key read from mutable state drifts (§1). A key computed from the clock depends on the zone: a run at 4:30 PM Pacific in winter is already on the next UTC day, so a job that computes "today" in Los Angeles but checks merges by UTC date can either skip a day or do two in one UTC day. Pick one zone for the key and use it everywhere (entry 020).

**Checks cost reads, and reads can be stale.** Each guard is a call to the system of record. Reading from a cache or a replica to save the call reintroduces the problem: the guard sees "absent" because its copy is behind.

**"Replace" idempotence can leave partial state.** Delete-then-recreate converges if it runs to completion. If it crashes in between, the system is temporarily worse than before the first run, until the next run finishes. That's acceptable when a rerun is cheap and the gap is harmless, and not otherwise; wrapping it in a transaction removes the gap where one is available.

**Some effects stay at-least-once on purpose.** A notification that is occasionally sent twice is usually better than one that's occasionally lost, and recording every notification to dedupe it costs storage and a write. Decide per effect, and write the decision down so the next reader doesn't "fix" it.

**Error codes on repeat are noise unless interpreted.** `nothing to commit`, "a pull request already exists", "not mergeable" because it's merged: all mean "already done" in the right context. A job that alarms on them trains people to ignore alarms. Re-observe and decide (§2.5 e).

**Keys need retention.** A dedup table that keeps keys forever grows forever; one that drops them too early lets a late retry through. Keep keys at least as long as a retry can arrive. For the daily job, the git history keeps them permanently at no extra cost.

## 6. In the real world

**This journal.** The public side of the daily job's keys is visible in this repository. The date of each entry appears in the [README index](../../README.md), the merge commit for each entry lands on `main` with its date, and each entry's branch is the deterministic `entry/<NNN>-<slug>`. A run checks whether an entry was already merged on the current day before choosing a topic, then uses the branch name to find or create that topic's PR, and merges with the head SHA it saw green.

**Callwise.** Callwise has all three classes of §2.4 within a few files:

- *Idempotent by uniqueness.* Both the chat route ([`src/app/api/chat/route.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/chat/route.ts)) and the phone webhook ([`src/app/api/twilio/voice/route.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/twilio/voice/route.ts)) create the conversation row with `insert … onConflictDoNothing()`. For phone calls the primary key is derived from the call (`conversationIdFor(callSid, assistantId)` in [`src/lib/twilio.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/twilio.ts)), so the first request of a call creates the row and every later request, retried or not, is a no-op. That's §2.5 (c): the key is computed, and the database enforces it atomically.
- *Not idempotent per delivery.* The same webhook then stores the caller's turn and the reply with a plain `insert` of two message rows. If one turn's request were ever delivered twice, the turn would be stored twice. Giving each turn a key and inserting with `onConflictDoNothing` would make that idempotent too, at the cost of finding a stable per-turn identifier.
- *Deliberately not idempotent.* The rate limiter ([`src/lib/rate-limit.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/rate-limit.ts)) uses `onConflictDoUpdate` to add one to a counter per (key, window). A repeated request *should* count again; that's what a rate limit measures. Idempotence is a property you choose per effect, not a rule for all writes.
- *Idempotent by replacement.* The demo seed script ([`scripts/seed-demo.mjs`](https://github.com/sanjaysathyarapu/callwise/blob/main/scripts/seed-demo.mjs)) keeps the demo assistant, deletes its documents and recreates them. The [runbook](https://github.com/sanjaysathyarapu/callwise/blob/main/docs/RUNBOOK.md) states that it is safe to repeat, and also the trade-off of §5: it doesn't run in a transaction, so a failure midway can leave fewer documents than before, and the fix is to run it again.

**A typical Spring Boot service.** Spring Batch builds the job key into its model. A `JobInstance` is identified by the job name plus its *identifying* job parameters, and the job repository records each instance's executions. Launching a job whose instance has already completed is rejected with a `JobInstanceAlreadyCompleteException`. A daily batch job that passes the business date as an identifying parameter gets the §2.3 date key for free; one that passes the current timestamp gets the §5 "key too fine" bug, since every launch is a new instance.

**Well-known systems.**
- **Job queues.** Sidekiq's best-practices guide tells users to make jobs idempotent and transactional, because a job can be retried after an error and may run more than once.
- **Kafka's idempotent producer** attaches a producer ID and per-partition sequence numbers to each batch, so the broker can drop a batch it has already written when the producer retries after a lost acknowledgement. It is §2.2's at-least-once plus dedup, inside the broker.
- **Payment APIs** take an idempotency key from the client on each unsafe request and return the stored result for a repeated key. That's the request-level version of this entry, and the subject of entry 018.

## 7. Interview Q&A

**Q:** What does it mean for a background job to be idempotent?
**A:** Running it more than once for the same unit of work has the same effect on the system's state as running it once. The responses may differ, for example "done" the first time and "nothing to do" after, but the state doesn't. It matters because schedulers and queues deliver work at least once, so retries and duplicates are normal, not exceptional. The job has to make those extra runs harmless.

**Q:** Why can't we just guarantee exactly-once execution?
**A:** When a run stops responding, the caller can't tell whether it crashed before or after its side effect. Not retrying risks losing the work; retrying risks doing it twice. So real systems choose at-least-once delivery and make the handler idempotent, which together give an effectively-once result. Frameworks that advertise exactly-once do this deduplication inside their own boundary, and anything outside it, like a call to an external API, still needs its own idempotency.

**Q:** How do you choose an idempotency key for a scheduled job?
**A:** From the job's intent, and from inputs the job doesn't change. A daily report is keyed by the business date, an order fulfilment job by the order ID. A key read from state the job mutates, like "the next pending item", names different work after the first success, so a rerun does the next item instead of nothing. The key also sets the dedup scope, so it should be exactly as coarse as "the same work" is in the business sense.

**Q:** Your job does three steps: create a record, call an external API, send an email. How do you make it safe to retry after a crash at any point?
**A:** Give each step a guard that checks that step's own effect in its system of record: does the record exist (enforced with a unique constraint), did the API call happen (pass an idempotency key to the API, or look the result up), was the email for this key already recorded as sent. Write any completion marker together with the effect or after it, never before, or a crash will mark undone work as done. Then test it by injecting a crash before each step in turn, rerunning, and asserting the final state equals a single clean run.

**Q:** Is an idempotent job safe to run concurrently?
**A:** Not by itself. Idempotence covers runs in sequence: the second run sees the first run's effect. Two runs at the same moment can both check, both see "absent", and both act. You close that gap with a uniqueness rule in the system of record, such as a unique constraint or one-open-PR-per-branch, so the second create fails; with conditional writes like compare-and-set; or with a lock that keeps the runs from overlapping.

## 8. References

- RFC 9110, *HTTP Semantics*, §9.2.2 Idempotent Methods. https://www.rfc-editor.org/rfc/rfc9110#section-9.2.2
- GitHub REST API, *Pulls*: list pull requests (`head` filter), create a pull request, merge a pull request (`sha` parameter). https://docs.github.com/en/rest/pulls/pulls
- PostgreSQL documentation, `INSERT` (`ON CONFLICT DO NOTHING` / `DO UPDATE`). https://www.postgresql.org/docs/current/sql-insert.html
- Spring Batch reference, *The Domain Language of Batch* (`Job`, `JobInstance`, `JobParameters`). https://docs.spring.io/spring-batch/reference/domain.html
- Sidekiq wiki, *Best Practices*. https://github.com/sidekiq/sidekiq/wiki/Best-Practices
- Apache Kafka documentation, *Design*: message delivery semantics and the idempotent producer. https://kafka.apache.org/documentation/#semantics
- AWS Builders' Library, *Making retries safe with idempotent APIs*. https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-apis/
