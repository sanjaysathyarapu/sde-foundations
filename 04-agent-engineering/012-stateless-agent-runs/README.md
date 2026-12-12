# 012 · The streak agent as a system: stateless runs and external state

> **One-line summary:** A scheduled LLM agent starts every run with no memory, so it has to be designed like a stateless server: each run reads the current state from external systems of record, decides the next step from that state alone, acts, and writes any state the next run needs back to those systems.
> **Track:** AG · **Prerequisites:** [002 · HTTP fundamentals](../../01-backend-first-principles/002-http-fundamentals/) (statelessness), [003 · HTTP methods](../../01-backend-first-principles/003-http-methods/) (idempotency)

## 1. The problem

This journal is maintained partly by an automated agent. Once a day it picks the next topic from [ROADMAP.md](../../ROADMAP.md), writes the entry on a branch, opens a pull request, and later in the day reads review feedback and merges the PR once CI is green. Each of those runs is a fresh LLM session in a fresh container. When a run ends, the session's context window, the container's disk and any variables the agent "had in mind" are gone.

Now consider what can go wrong if the agent is written the way you'd describe the job to a person:

1. **The afternoon run doesn't know what the morning run did.** "Merge the PR you opened this morning" is meaningless to a session that never saw this morning. Which PR? Was it opened at all, or did the morning run crash before `git push`?
2. **A rerun duplicates work.** Schedulers retry. People press "run now". If a run decides "today I write an entry" without checking whether today's entry already exists, the second run writes it again and opens a second PR for the same topic.
3. **A run trusts a note that's wrong.** Suppose the morning run writes "PR #16 opened" to a log, then the push fails. The afternoon run reads the log, tries to merge #16, and acts on a fiction.
4. **Two runs overlap.** A slow morning run is still pushing when a manual run starts. Both read "no PR yet", both create one.

None of these is specific to LLMs. They are the problems of any process that is restarted, retried or replicated: a stateless web server behind a load balancer (entry 002), a cron job, a Kubernetes controller, a serverless function. An LLM agent adds one twist: its "memory" (the context window) *feels* like state while the run is going, which makes it easy to forget that none of it survives.

This entry treats the journal's own automation as a case study in designing such a system.

## 2. From first principles

### 2.1 A run is a function

Strip a scheduled agent down to what it actually has at the start of a run:

```text
run(instructions, observed_state, clock) → actions
```

- **Instructions:** the prompt the scheduler sends, plus any instruction files the agent reads (this repository's [`CLAUDE.md`](../../CLAUDE.md) is one: it says how an entry must be written). Instructions are versioned files, so they are state too, just state that changes rarely and only by a human.
- **Observed state:** whatever the run reads from the outside world before deciding: files on `main`, open pull requests, CI results, review comments.
- **Clock:** the current time and date. "Today's entry" is only defined relative to it (entry 020 covers time zones and the UTC day boundary).
- **Actions:** commits, pushes, PRs, comments, merges. These are the only way a run can affect the next one.

There is no fourth input called "what I did last time". That is the whole design constraint. A run that needs to know what happened earlier must find it in `observed_state`.

The context window is *working memory*: it holds what the run has read so far so the model can reason over it. It's the equivalent of local variables in a request handler, and it has the same lifetime: one invocation.

### 2.2 Stateless process, stateful system

"Stateless" never means the system has no state. It means the **process** keeps none between invocations, and all durable state lives in **backing services** that outlive any process. The Twelve-Factor App states this for web services (factor VI, *Processes*): processes are stateless and share nothing, and anything that must persist is stored in a stateful backing service such as a database.

The payoff is the same for an agent as for a web server:

| Property | Why statelessness gives it |
|---|---|
| **Restartability** | A crashed or killed run loses nothing that matters; the next run reads the same state and carries on. |
| **Retry safety** | If every decision is derived from observed state, running twice sees the result of the first run and doesn't repeat it (§2.5). |
| **Inspectability** | All the state is in places a human can look at: a PR page, a file diff, a log. Nothing important hides in a process. |
| **Replaceability** | The model, the prompt or the runtime can change between runs. Nothing depends on a particular session surviving. |

The cost is that every run pays to rebuild its picture of the world (API calls, file reads, tokens), and that the external state must be designed carefully enough to answer every question a run needs to ask.

### 2.3 Choosing where state lives: systems of record vs notes

Not all external state is equal. Distinguish:

- **System of record (source of truth):** the place where a fact is *defined*. Whether PR #15 is merged is defined by GitHub. Whether entry 011 exists on `main` is defined by the git repository. Nothing can be more correct than these.
- **Derived state:** anything that *describes* a fact defined elsewhere: a log line saying "merged #15", a status column, a summary the agent wrote for itself. Useful for humans and for quick orientation, but it can be stale or wrong (failure 3 in §1).

The rule that follows: **observe, don't remember.** Before acting, a run reads the systems of record for every fact its decision depends on. Notes it wrote earlier can tell it *where to look*, but not *what is true*.

For this journal the state is laid out like this:

| Question a run must answer | Where the answer lives | Kind |
|---|---|---|
| Which topic is next? | First `planned` row in `ROADMAP.md` on `main` | Record (by convention: the file defines the plan) |
| Was today's entry started? | An open PR whose head branch is `entry/<NNN>-<slug>` | Record (GitHub) |
| Is it ready to merge? | The PR's check runs and reviews | Record (GitHub) |
| Was it merged? | The PR's merged state; the merge commit on `main` | Record (GitHub, git) |
| How should an entry be written? | `CLAUDE.md`, `docs/ENTRY_TEMPLATE.md` | Instructions (versioned) |
| What happened in past runs? | Logs the agent appends | Derived (for humans; never decisive) |

Notice that the ROADMAP `Status` column (`planned` → `in-review` → `done`) is *partly* derived: it summarizes PR state. It also lags. The change to `in-review` is a commit on the entry's branch, so on `main` the row still reads `planned` while the PR is open, and becomes `done` only when the merge lands. A run that looked only at `main` couldn't tell "not started" from "in progress". The PR lookup by branch name (§2.4) is what separates them, which is one more reason to decide from the record. In the decision table below, "ROADMAP row" means the row as it reads on the entry's branch when that branch exists, and on `main` otherwise. Section 2.6 deals with what happens when it disagrees with GitHub.

### 2.4 Deterministic names turn memory into lookup

Failure 1 was "which PR?". The run can't remember a PR number, because the number is assigned by GitHub at creation time and the run that received it is gone.

The fix is to make the identifier **derivable from inputs the next run also has**. The branch name is `entry/012-stateless-agent-runs`, built from the ROADMAP row number and a slug. Any later run that knows the topic can compute the same name and ask GitHub for it. GitHub's list-pull-requests endpoint takes a `head` filter in the form `owner:branch`:

```http
GET /repos/sanjaysathyarapu/sde-foundations/pulls?state=all&head=sanjaysathyarapu:entry/012-stateless-agent-runs
```

An empty result means "not started"; one open PR means "in progress"; a merged one means "done". The PR number is now something the run *finds*, not something it must *remember*.

This is the same move as a natural key in a database, or an idempotency key (entry 018): give the unit of work a name that every participant can compute, and existence checks become a lookup. Callwise does exactly this for phone calls (§6).

### 2.5 Level-triggered decisions and convergence

There are two ways to drive a process from events:

- **Edge-triggered:** react to *changes*. "CI just turned green → merge." If the run that should have seen the change wasn't running at that moment, the change is missed forever.
- **Level-triggered:** react to the *current state*. "CI is green and the PR is open → merge." Whenever a run happens, it sees the condition and acts.

A stateless agent can only be level-triggered, because it isn't running when events happen. That turns out to be a strength. Kubernetes controllers are built the same way: a controller is a control loop that compares the *desired state* with the *current state* and makes changes to move the current state toward the desired one. If a controller restarts or misses a notification, the next pass of the loop sees the same gap and closes it.

Written as a level-triggered decision, a journal run is a small state machine over observed state:

| ROADMAP row | PR on the derived branch | CI | Next action |
|---|---|---|---|
| `planned` | none | — | Write the entry, push, open the PR |
| `in-review` | open | pending | Wait (the next run will look again) |
| `in-review` | open | green | Merge |
| `in-review` | open | red, few failures so far | Push a fix |
| `in-review` | open | red, too many failures | Stop and escalate to a human |
| any | merged | — | Nothing |
| `in-review` | none | — | Escalate: the sources disagree (§2.6) |

Two properties make this safe to run any number of times:

- **Every action moves the state forward**, and the new state selects a different row. Opening the PR changes "none" to "open", so the next run waits instead of opening another. Merging changes "open" to "merged", so the next run does nothing. Repeated runs **converge** to "nothing to do".
- **The terminal row does nothing.** A rerun after success is a no-op. This is idempotency in the sense of entry 003: applying the run twice has the same effect as applying it once. Entry 016 is devoted to it.

Counters work the same way. "Try at most two CI fixes" can't be a variable in the agent, because the agent forgets it. It has to be *counted from observed state*, for example the number of failed check runs on the PR.

### 2.6 When sources disagree

Derived state drifts. A human renames a branch, closes a PR by hand, or edits the ROADMAP. Then the run observes `in-review` in the ROADMAP but finds no PR under the derived branch name.

There are three possible reactions:

1. **Trust the note:** assume a PR exists somewhere and try to merge "it". There's nothing to merge.
2. **Trust the record and repair silently:** no PR exists, so write the entry again and open a new one. If the PR actually exists under a different branch name, this creates the duplicate the design was meant to prevent.
3. **Stop and ask.** Report the disagreement to a human, with both observations.

For actions that are cheap to reverse, automatic repair can be fine. For actions that create public artifacts or merge code, the conservative choice is (3): a contradiction means the run's model of the world is wrong, and acting on a wrong model is how agents do damage. "Escalate" is a legitimate output of the decision function, not a failure of it.

### 2.7 Concurrency: two runs at once

Level-triggered logic assumes the state doesn't change between *observe* and *act*. With two overlapping runs it can: both observe "no PR", both decide "open one" (failure 4). This is the classic check-then-act race.

Stateless systems handle it the way databases do, with **optimistic concurrency**: make the write conditional on the state you observed, and let the system of record reject it if the state moved.

- **`git push`** is conditional by default. It refuses a non-fast-forward update: if someone else pushed to the branch after you fetched, your push is rejected, and you must fetch and decide again. (`--force` removes exactly this protection, which is why an automated agent should never use it.)
- **GitHub's merge endpoint** accepts an optional `sha`: "SHA that pull request head must match to allow merge." If someone pushed a new commit after the run checked CI and reviews, the merge fails with `409 Conflict` instead of merging code nobody checked.

```http
PUT /repos/sanjaysathyarapu/sde-foundations/pulls/16/merge
{"merge_method": "merge", "sha": "<head SHA the run saw green>"}
```

- **Look before create.** Querying for an existing PR by branch name right before creating one narrows the window. It doesn't close it; a conditional write or a lock does.

The other option is to **prevent overlap**: schedule runs far enough apart that one finishes long before the next starts, or take a lock. A schedule gap is cheap and usually enough for a once-a-day job. It isn't a guarantee, so the conditional writes above stay as the safety net.

### 2.8 Instructions are state too, and so is the log

Two more pieces of external state complete the picture:

- **Instruction files.** Because each run reads its instructions fresh, changing the agent's behaviour is a commit to a file, reviewed like code, with history. The flip side: a run's behaviour depends on the instruction file *at the commit it read*. When debugging "why did it do that?", you need to know which version it saw.
- **Run logs.** An append-only log, one line per run, is the cheapest observability an agent can have: what it observed, what it decided, links to what it did. It's for humans and for orientation. Per §2.3, a later run may read it to know where to look, but must verify against the systems of record before acting.

Anthropic's engineering write-up on long-running agents ("Effective harnesses for long-running agents", 2025) describes the same pattern for coding agents that work across many context windows: each new session "begins with no memory of what came before", so the harness keeps a progress file, a structured feature list whose entries the agent may only change by flipping a `passes` field, and descriptive git commits, and each session starts by reading the git log and progress file to get its bearings.

### Self-check

- The afternoon run needs the PR number from the morning run. Why is "write the number to a file" weaker than "derive the branch name and look the PR up"?
- Why must the CI-retry limit be counted from observed state instead of kept in a variable?
- Two runs overlap and both decide to merge the same PR. Which mechanism stops the second from merging unreviewed code, and what does it return?

<details>
<summary>Answers</summary>

- The file is derived state written by a run that might have failed after writing it, or before it. It can name a PR that doesn't exist or miss one that does. The branch name is computed from inputs every run has (the ROADMAP row), and the lookup goes to the system of record, so the answer is current and correct by construction. The file can still be a useful hint for a human.
- The agent has no memory between runs, so a variable would reset to zero every run and the limit would never be reached. Counting failed check runs on the PR gives the same number to every run, however many times it restarts.
- The first merge succeeds and the PR becomes merged; the second run's merge fails because the PR is no longer mergeable. The case that matters more is a new commit pushed between the check and the merge: passing `sha` with the head the run saw green makes GitHub refuse with `409 Conflict` when the head has moved, so unreviewed commits are never merged by a stale decision.

</details>

## 3. Diagram

Two runs of one day. Neither run talks to the other; everything passes through the systems of record.

```mermaid
sequenceDiagram
    participant S as Scheduler
    participant M as Morning run (fresh session)
    participant G as GitHub (repo, PRs, CI)
    participant A as Afternoon run (fresh session)
    S->>M: start
    M->>G: read ROADMAP.md on main
    G-->>M: first planned row is 012
    M->>G: list PRs with head entry/012-...
    G-->>M: none
    M->>G: push branch, open PR (ROADMAP row set to in-review)
    Note over M: session ends, context discarded
    G->>G: CI runs on the PR
    S->>A: start
    A->>G: list PRs with head entry/012-...
    G-->>A: PR open, head abc123
    A->>G: check runs and reviews for abc123
    G-->>A: green, no open comments
    A->>G: merge with sha=abc123
    G-->>A: merged
    Note over A: a rerun now finds the PR merged and does nothing
```

The decision table from §2.5 as a state machine. Every arrow is caused by an action of some run or by CI; every state is observable from GitHub.

```mermaid
stateDiagram-v2
    [*] --> Planned
    Planned --> Open: run opens PR
    Open --> Open: CI pending, run waits
    Open --> Red: CI fails
    Red --> Open: run pushes fix
    Red --> Escalated: too many failures
    Open --> Merged: CI green, run merges
    Merged --> [*]: later runs do nothing
    Escalated --> [*]: human decides
```

## 4. Code

[`Reconciler.java`](../../code/src/main/java/foundations/e012_stateless_runs/Reconciler.java) is the decision table from §2.5 as a pure function. Its test, [`ReconcilerTest.java`](../../code/src/test/java/foundations/e012_stateless_runs/ReconcilerTest.java), adds a small in-memory `World` (the PRs, CI result and ROADMAP status) and calls `run` repeatedly against it.

The whole public surface is one method:

```java
public static Action next(Observed o)
```

and `Observed` is everything a run may know:

```java
public record Observed(RoadmapStatus roadmap, PrState pr, Ci ci, int failedCiRuns) {}
```

- **No fields, no memory.** `Reconciler` has no instance state, so there's nothing a previous run could leave in it. Statelessness is enforced by the type, not by discipline.
- **The test's `run` is observe → decide → act.** `World.run` builds an `Observed` from the world, calls `next`, and applies the action to the world. The world is the only thing that survives between calls, exactly like GitHub between agent runs.
- **Reruns are no-ops.** `rerunningAfterTheFirstRunOpensNoSecondPullRequest` calls `run` three times in a row. The first opens a PR; the next two observe `OPEN` and `PENDING` and return `WAIT`. `prsCreated` stays at 1.
- **Convergence.** `repeatedRunsConvergeAndThenStop` flips CI to green between runs. Nobody tells the next run; it sees green, merges, and the run after that returns `NOTHING`.
- **Disagreement escalates.** `IN_REVIEW` with no PR returns `ESCALATE` rather than opening a new PR (§2.6).
- **Bounded retries from observed counts.** `failedCiRuns` comes from the check history; at three failures the answer is `ESCALATE`.

What the example leaves out: the real calls to git and GitHub, the time-of-day rules that decide *which* run may merge, and conditional writes (§2.7). The `World` is single-threaded, so it can't show the overlap race.

Run the tests:

```bash
cd code
./gradlew test --tests 'foundations.e012_stateless_runs.*'
```

### Self-check

- If `Reconciler` had a field `boolean openedToday` set when it returned `WRITE_ENTRY_AND_OPEN_PR`, which test would still pass in a single JVM, and why would the real agent still double-open?
- What would change if `case MERGED -> Action.NOTHING` were removed and `MERGED` fell through to the `OPEN` branch?
- Why is `IN_REVIEW` + `NONE` mapped to `ESCALATE` rather than `WRITE_ENTRY_AND_OPEN_PR`?

<details>
<summary>Answers</summary>

- `rerunningAfterTheFirstRunOpensNoSecondPullRequest` would pass, but only because the JVM keeps the field alive between calls. The real agent runs each time in a new session and container, so the field would be `false` again on every run. The test would be checking memory the production system doesn't have. Deriving the decision from `World` is what makes the test honest.
- (Java's switch expression can't fall through, so read this as "if `MERGED` were handled like `OPEN`".) A merged PR with green CI would select `MERGE` again, and the run would try to merge a merged PR (GitHub rejects it, but the run would report an error every day). More generally, the terminal state would no longer be a no-op, and repeated runs would never converge to "nothing to do".
- The two sources disagree, so the run's picture is wrong somewhere. Opening a new PR is only right if the old one truly doesn't exist; if it exists under another branch name, that creates a duplicate in a public repository. Escalating costs a human a minute and can't make things worse.

</details>

## 5. Trade-offs and failure modes

**Rebuilding context costs every run.** Each run re-reads files, lists PRs, fetches checks and pays the tokens to put them in the model's context. For a once-a-day agent this is negligible. For an agent that runs every minute, it's the main cost, and the design moves toward caching observed state, which reintroduces staleness. Keep the observed set to what the decision needs.

**The model can still "remember" wrongly.** Within one run, an LLM may assume a fact instead of observing it ("the PR is open" because the instructions mention a PR). The defence is procedural: the instructions say to read each fact from its system of record before acting on it, and the decision is made only after those reads. A decision table like §2.5 in the instructions makes the expected reads explicit.

**Derived state rots.** Status columns, logs and summaries drift from reality whenever a human or another process changes the record without updating them. Treat drift as a signal (§2.6), and keep the number of derived copies small: every copy is one more thing to keep in sync.

**Edge-triggered steps hide in level-triggered systems.** "Reply to each new review comment" sounds level-triggered but needs to know which comments are *new*. Without memory, "new" must also be observable: a reply from the agent in the thread, a reaction, a resolved conversation. Otherwise each run replies again.

**Overlap is rare until it isn't.** Manual reruns, scheduler retries and a slow run crossing the next start time all cause it. Conditional writes (`git push` without `--force`, merge with `sha`) make the second writer fail safely; check-then-act alone does not.

**Instructions drift too.** A run reads its instructions at whatever commit is current. An instruction change takes effect on the next run, mid-workflow if a PR is open. Changes to the state machine itself (new statuses, renamed branches) need to handle work already in flight.

**Escalation must reach someone.** "Stop and ask a human" only works if the human hears about it. An escalation that goes only into a log nobody reads is the same as doing nothing. Route it to a notification, and make it specific enough to act on without opening the logs.

## 6. In the real world

**This journal.** The public half of the agent's state is visible in this repository: [`ROADMAP.md`](../../ROADMAP.md) (the `Status` column is the state machine of §2.5), the `entry/<NNN>-<slug>` branch names (the derived identifiers of §2.4), PRs with their CI checks from [`.github/workflows/ci.yml`](../../.github/workflows/ci.yml), and [`CLAUDE.md`](../../CLAUDE.md), which the agent reads at the start of each run as part of its instructions. Merges use a merge commit, so the PR's own commits stay on `main` and the history shows exactly what each run produced.

**Callwise.** Callwise's request handlers are stateless serverless functions, and both of its conversational channels rebuild the model's context from the database on every request:

- The chat route ([`src/app/api/chat/route.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/chat/route.ts)) loads the most recent messages of the conversation from Postgres (`MAX_HISTORY_MESSAGES = 12`, "earlier turns kept, read from our own database"), appends the new question and sends that to the model. The model's "memory" of the conversation is whatever the database returns, exactly as in §2.1.
- The conversation row is created with `insert … onConflictDoNothing()`, so a retried first request doesn't create a second conversation.
- The phone webhook ([`src/app/api/twilio/voice/route.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/twilio/voice/route.ts)) is called once per spoken turn, each time as a new HTTP request. It derives the conversation ID from Twilio's `CallSid` and the assistant ID with a hash (`conversationIdFor` in [`src/lib/twilio.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/twilio.ts)), so every turn of the same call finds the same conversation without anyone storing a mapping. That is §2.4's deterministic name, in production.

**A typical Spring Boot service.** A `@Scheduled` method in a service with several replicas runs on every replica at once, the overlap of §2.7. Libraries such as ShedLock take a lock row in a shared database so only one replica executes the job. Spring Batch keeps job and step executions in a `JobRepository` backed by database tables, so a restarted job can resume where it failed instead of starting over (for steps that save their position in the execution context): the run is stateless, the repository is the state.

**Well-known systems.**
- **Kubernetes controllers** are the canonical level-triggered reconcilers: watch desired and current state, act to close the gap, repeat. Restarting a controller loses nothing.
- **Terraform** keeps a state file and refreshes it against the real infrastructure before planning, so a plan is computed from observed reality rather than from what the last run believed. Remote state backends add locking to prevent concurrent applies.
- **GitHub Actions** runs each job on a fresh runner. Anything a later job needs must go through artifacts, caches or the repository itself.
- **Long-running coding agents** in Anthropic's write-up keep their state in git commits, a progress file and a structured feature list, and start every session by reading them (§2.8).

## 7. Interview Q&A

**Q:** What does it mean for a service to be stateless, and why do we want it?
**A:** The process keeps no state between requests or runs; anything that must persist lives in a backing service such as a database, queue or object store. That makes any instance interchangeable, so you can restart, scale out or replace instances freely, and a crash loses nothing durable. The system as a whole is still stateful; the state has just moved to a place designed to hold it. The cost is that each request has to re-read what it needs, which is why caches exist, and caches bring staleness back.

**Q:** How would you design a scheduled job, or an agent, so that running it twice is safe?
**A:** Make each run derive its decision from current external state rather than from memory or from the fact that it was triggered. Give each unit of work a deterministic identifier so the run can check whether it already exists, and make the terminal state a no-op. Make writes conditional on the state the run observed, for example a compare-and-swap, a unique constraint, or a merge that requires a specific head SHA, so a concurrent or stale run fails safely instead of acting twice. Then test it by running it twice and asserting nothing was duplicated.

**Q:** What's the difference between level-triggered and edge-triggered processing?
**A:** Edge-triggered code reacts to a change event, so if it misses the event (it was down, the message was lost), the change is never handled. Level-triggered code reacts to the current state whenever it runs, so a later pass catches anything a previous pass missed. Kubernetes controllers are level-triggered for that reason: they periodically reconcile desired and current state. Level-triggered designs need the state to be observable and the actions to be idempotent, since the same condition may be seen many times.

**Q:** An LLM agent has a large context window. Why not just keep state there?
**A:** The context window lives only as long as the session. A new run, a crash, or a context reset discards it, and in a scheduled setup every run is a new session. It's also unverifiable: the model may misremember or summarize lossily, and nobody else can inspect it. Durable state belongs in systems that outlive the session and can be checked: the repository, the issue tracker, a database. The context window is working memory for one run.

**Q:** Your agent's log says "opened PR #16", but GitHub has no PR #16. What went wrong in the design, and what should the agent do?
**A:** The log was treated as a source of truth when it's only derived state: it was probably written before an action that then failed. The agent should base decisions on the system of record, here GitHub queried by the branch name it can derive, and use logs only for orientation and for humans. When the two disagree, a conservative agent reports the inconsistency rather than guessing, especially if the repair would create something public or irreversible.

## 8. References

- *The Twelve-Factor App*, VI. Processes: "Execute the app as one or more stateless processes." https://12factor.net/processes
- Kubernetes documentation, *Controllers*: control loops, desired state and current state. https://kubernetes.io/docs/concepts/architecture/controller/
- GitHub REST API, *Pulls*: list pull requests (`head` filter), merge a pull request (`sha` parameter, `409 Conflict`). https://docs.github.com/en/rest/pulls/pulls
- Git documentation, `git push`: rejection of non-fast-forward updates and `--force`. https://git-scm.com/docs/git-push
- Anthropic Engineering, *Effective harnesses for long-running agents* (November 2025). https://www.anthropic.com/engineering/effective-harnesses-for-long-running-agents
- Spring Batch reference, *Configuring a JobRepository*. https://docs.spring.io/spring-batch/reference/job/configuring-repository.html
- ShedLock (distributed lock for scheduled tasks). https://github.com/lukas-krecan/ShedLock
- Terraform documentation, *State*. https://developer.hashicorp.com/terraform/language/state
