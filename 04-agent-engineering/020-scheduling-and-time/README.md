# 020 · Scheduling and time: cron, time zones, the UTC day boundary

> **One-line summary:** A scheduled job has to answer "when do I run?" and "which day is this work for?", and those answers depend on a time zone, so a correct job names its zones explicitly, keys its work by a calendar date in one chosen zone, and checks deadlines against the zone of the system that judges them.
> **Track:** AG · **Prerequisites:** [012 · Stateless agent runs](../012-stateless-agent-runs/) (the clock as an input), [016 · Idempotent jobs](../016-idempotent-jobs/) (the date as the idempotency key)

## 1. The problem

Entry 016 made the daily job idempotent by keying it on "today". It left one question open: *today where?*

Take a job that must merge one entry per day, where "per day" is judged by a system that counts by UTC date, and whose owner lives in Los Angeles. Here are four ways it fails, none of which shows up in a test run on a weekday morning:

1. **The work lands on the wrong day.** The job merges at 4:30 PM Pacific on December 30. In UTC that is 00:30 on December 31. The owner's "Wednesday" entry is counted for Thursday, Wednesday gets nothing, and Thursday's own entry is then the second one on that UTC day.
2. **The schedule moves by an hour twice a year.** The job is set to `45 17 * * *` on a scheduler that runs in UTC, which is 9:45 AM Pacific in winter. On the second Sunday of March the zone switches to daylight time and the same cron fires at 10:45 AM local. Nothing changed in the config; the offset between the two zones did.
3. **A run disappears or doubles.** A job scheduled at 2:30 AM local on a machine whose clock follows Pacific time meets a day with no 2:30 (spring forward) and a day with two (fall back). Whether it runs zero, one or two times depends on the scheduler's implementation, not on the cron line.
4. **"Every 24 hours" isn't "every day".** A job that sleeps 24 hours between runs, or computes "tomorrow" as `now + 86400 s`, drifts one hour off its local schedule at each DST transition, because those local days are 23 and 25 hours long.

All four come from treating "a time" as one thing. It's three.

## 2. From first principles

### 2.1 Three kinds of time value

- **An instant** is a point on the global timeline, independent of any place: "1,798,677,000 seconds after the Unix epoch". UTC is the usual way to write one. Java: `Instant`. Logs, database event timestamps and "when did this happen" belong here.
- **A local date-time** is what a wall clock and a calendar show: "2026-12-30 09:45". It names no point on the timeline until you add a zone, because 09:45 happens at a different instant in every zone. Java: `LocalDate`, `LocalTime`, `LocalDateTime`. Schedules written by humans ("every weekday at 9:45") and business dates ("the entry for December 30") belong here.
- **A time zone** is a *rule* that maps between the two. It is not a fixed offset: `America/Los_Angeles` is UTC−8 in winter (PST) and UTC−7 in summer (PDT), and the rule for when it switches is set by law and has changed before. Java: `ZoneId` for a rule, `ZoneOffset` for one fixed offset.

The conversions have different shapes:

| From → to | Result | Why |
|---|---|---|
| instant + zone → local | always exactly one | the zone rule gives one offset at every instant |
| local + zone → instant | usually one; sometimes **none** or **two** | at a DST transition the local clock skips or repeats an hour |
| instant → "which day?" | depends on the zone | one instant falls on different dates in different zones |

The last row is the root of problem 1. "Which day is it?" is not a property of an instant. It is a property of an instant *and* a zone.

### 2.2 Time zones, offsets and the tz database

Zone rules are published as the IANA time zone database (also called tzdata or the Olson database). Its zone names have the form `Area/Location`: `America/Los_Angeles`, `Europe/Berlin`, `Asia/Kolkata`. Each name carries the zone's full history of offsets and DST rules, so converting a date from 2006 uses the rules in force in 2006.

Three consequences:

- **Store zone names, not abbreviations or offsets.** "PST" is ambiguous (it also abbreviates Philippine Standard Time) and says nothing about summer. `-08:00` is correct for one instant and wrong six months later. A schedule needs the rule, so it needs the name.
- **The rules are data that changes.** Governments change DST rules, sometimes at short notice, and tzdata ships several releases a year. A JVM uses the tz data bundled with the JDK, so an old runtime computes old rules. A future local time stored as an instant ("the meeting is at 1,8xx,xxx,xxx") silently moves if the rule changes before then; stored as local time plus zone name, it stays at the time people agreed on.
- **UTC itself has no DST.** It is the one zone where every day is 24 hours (setting leap seconds aside, which `java.time` and most schedulers do). That's why it's the default for storage and for machines, and why it is a poor choice for schedules humans reason about.

### 2.3 Daylight saving time: gaps and overlaps

In the US, DST starts at 2:00 AM local time on the second Sunday of March and ends at 2:00 AM on the first Sunday of November. For `America/Los_Angeles` in 2026:

- **Gap (spring forward), 2026-03-08.** At 02:00 PST the clock jumps to 03:00 PDT. Local times from 02:00 to 02:59 don't exist that day. The local day is 23 hours long.
- **Overlap (fall back), 2026-11-01.** At 02:00 PDT the clock goes back to 01:00 PST. Local times from 01:00 to 01:59 happen twice, first at offset −07:00, then at −08:00. The local day is 25 hours long.

Converting a local time to an instant in those windows needs a policy, and every library and scheduler has to pick one. `java.time` documents its policy on `ZonedDateTime.of` and `LocalDateTime.atZone`:

- in a **gap**, the local time is moved forward by the length of the gap (02:30 becomes 03:30 PDT);
- in an **overlap**, the earlier offset is used (01:30 means 01:30 PDT, the first occurrence), and `withLaterOffsetAtOverlap()` selects the other.

A scheduler built on that policy runs a 02:30 job once on spring-forward day, at 03:30, and a 01:30 job once on fall-back day, in the first occurrence. Other schedulers have other policies (§5), which is the point: the cron line alone doesn't define the behaviour.

The easiest defence costs nothing: **don't schedule daily jobs between 01:00 and 03:00 local time** in zones that observe DST. US transitions happen at 02:00 local; other countries use other times (the EU switches at 01:00 UTC), so check the zone you use.

### 2.4 Cron: what the expression means and what it leaves out

A classic crontab line has five fields:

```text
┌ minute (0–59)
│  ┌ hour (0–23)
│  │  ┌ day of month (1–31)
│  │  │ ┌ month (1–12)
│  │  │ │ ┌ day of week (0–6, Sunday = 0)
45 9  * * 1-5   command      # 09:45 every Monday to Friday
```

Each field is a set of allowed values (`*`, lists `1,3`, ranges `1-5`, steps `*/15`). A run happens at every minute whose fields are all in their sets. One rule surprises people: when **both** day-of-month and day-of-week are restricted, a day matches if **either** one matches. `0 9 1 * 1` runs on the 1st of the month *and* on every Monday, not only on Mondays that are the 1st.

What a cron expression doesn't say:

- **Which zone.** The expression is local wall-clock time in whatever zone the scheduler evaluates it in: the system zone for classic cron (cronie also accepts a `CRON_TZ=` line), UTC by default for GitHub Actions `schedule`, the `zone` attribute for Spring's `@Scheduled`, the `.spec.timeZone` field for a Kubernetes `CronJob` (without it, the zone of the controller manager). The same line means different instants in each.
- **What happens at a DST transition.** That's the scheduler's policy (§2.3).
- **What happens to a missed run.** If the machine is off, the process is restarted or the scheduler is overloaded at that minute, classic cron doesn't run the job later. Some schedulers have a catch-up option (anacron for daily jobs, `Persistent=true` on a systemd timer, `startingDeadlineSeconds` on a Kubernetes `CronJob`); hosted schedulers like GitHub Actions document that scheduled runs can be delayed, or dropped, under load.
- **Whether runs may overlap.** If a run takes longer than the interval, the next one starts anyway, unless a lock or a concurrency setting prevents it (entry 012, §2.7).

So a cron expression is a *trigger*, not a guarantee. A job that must happen once per day can't rely on "the trigger fires once per day". It has to work out, on each run, which day it is serving and whether that day's work is done (entry 016). Time zones decide what "which day" means.

### 2.5 Two calendars: the schedule's and the judge's

Most daily jobs involve two calendars, and bugs live where they disagree.

- **The schedule's calendar** decides when runs happen and which business date a run serves. It should be the zone of the people the job serves: "the entry for the owner's Wednesday".
- **The judge's calendar** is the zone of whatever system decides whether the day's work counted: a contribution graph, a billing cycle, an SLA report, a partner's daily file cut-off. You don't choose it; you look it up.

For Los Angeles and a judge that counts by UTC, the two calendars agree on the date only from local midnight until the UTC day ends:

| | Local day D in LA | UTC day ends |
|---|---|---|
| Winter (PST, UTC−8) | 00:00–24:00 local | 16:00 local on D |
| Summer (PDT, UTC−7) | 00:00–24:00 local | 17:00 local on D |

From 16:00 (or 17:00) to midnight local, it's still day D in Los Angeles but already day D+1 for the judge. Work done in that window is counted for the wrong day (§1, problem 1). Zones east of UTC have the mirror image: the early-morning hours belong to the previous UTC day.

The rule that follows: **work that the judge must count for local day D has to finish inside the window where both calendars say D**, and with a margin before the window closes, because a scheduler can start late and CI can be slow. The deadline itself moves by an hour with DST, so it has to be computed from the zone rule, never written as a constant like "before 16:00".

### 2.6 Putting it together: a checklist for a daily job

1. **Name every zone.** In the schedule (`CRON_TZ`, `zone`, `timeZone`), in code (`ZoneId.of("America/Los_Angeles")`, never `ZoneId.systemDefault()`), and in the docs.
2. **Store instants in UTC; keep schedules and business dates as local values plus a zone name.**
3. **Key the work by a local date** in the schedule's zone, computed from the current instant at the start of the run (entry 016's key). Never derive it by adding 24 hours to yesterday's run.
4. **Check deadlines in the judge's zone**, computed from its rule, with a margin.
5. **Keep daily runs out of the DST transition hours**, and test the transition dates explicitly.
6. **Expect missed and late triggers**: schedule more than one attempt before the deadline, and make each attempt idempotent so the extra ones do nothing.

### Self-check

- A job runs at 16:30 Pacific on 2026-12-30 and records "done for 2026-12-30" in a system that buckets by UTC date. Which day does the system credit, and what time is the latest safe completion that day?
- Why is `-08:00` the wrong thing to store for "this job runs at 9:45 in Los Angeles", while `America/Los_Angeles` is right?
- A cron line `0 9 13 * 5` is meant to run "on Friday the 13th". When does it actually run?

<details>
<summary>Answers</summary>

- 16:30 PST is 00:30 UTC on 2026-12-31, so the system credits December 31. The UTC day ends at 16:00 PST in winter, so the work must finish before 16:00 local, minus whatever margin covers delays.
- An offset is correct only for the instants where the zone uses it. From March to November Los Angeles is at `-07:00`, so a stored `-08:00` makes the job run at 10:45 local all summer. The zone name carries the rule, including when the offset changes, and future rule changes arrive with tzdata updates.
- When both day-of-month and day-of-week are restricted, cron matches either. It runs at 09:00 on every 13th of the month and on every Friday. "Friday the 13th" needs a daily trigger plus a check in the job, or a scheduler with richer syntax.

</details>

## 3. Diagram

One instant, two calendars. The same merge falls on different days depending on who is asking.

```mermaid
flowchart LR
    I(["instant 2026-12-31T00:30:00Z"])
    I -->|"zone UTC"| U["2026-12-31 00:30"]
    I -->|"zone America/Los_Angeles, offset -08:00"| L["2026-12-30 16:30"]
    U --> UJ["judge's day: Dec 31"]
    L --> LS["schedule's day: Dec 30"]
    UJ --> X{"same date?"}
    LS --> X
    X -->|"no"| W["counted for the wrong day"]
```

A daily run that applies §2.6. The trigger only starts the run; the checks decide what it does.

```mermaid
flowchart TD
    T(["trigger fires: cron in America/Los_Angeles, possibly late"]) --> N["now = current instant"]
    N --> K["key = local date of now in the schedule's zone"]
    K --> D{"work for key already done?"}
    D -- yes --> S([stop: rerun is a no-op])
    D -- no --> A{"local date == UTC date, and now + margin before UTC midnight?"}
    A -- yes --> R["do the work, record it under key"] --> E([done])
    A -- no --> F["don't act: report missed window for key"] --> E
```

## 4. Code

[`DailySchedule.java`](../../code/src/main/java/foundations/e020_scheduling_time/DailySchedule.java) is a set of small functions on `java.time` values, one per rule in §2. [`DailyScheduleTest.java`](../../code/src/test/java/foundations/e020_scheduling_time/DailyScheduleTest.java) pins each rule to a real date in 2026, including both DST transitions.

The core of the next-run calculation steps in *calendar days* and lets the zone rule produce the instant:

```java
LocalDate d = dayIn(after, zone);
while (true) {
    ZonedDateTime candidate = ZonedDateTime.of(d, time, zone);   // gap -> shift forward, overlap -> earlier offset
    if (candidate.toInstant().isAfter(after)) return candidate;
    d = d.plusDays(1);                                           // not after.plus(Duration.ofHours(24))
}
```

- **`oneInstantIsTwoDifferentDays`**: `2026-12-31T00:30Z` is December 30 in Los Angeles and December 31 in UTC (§2.1, §1 problem 1).
- **`theUtcDayEndsAt4pmInWinterAnd5pmInSummer`**: `utcDayEndIn` computes the deadline from the rule instead of hard-coding it (§2.5).
- **`aCronFixedInUtcDriftsAnHourInLocalTime`**: 17:45 UTC is 09:45 in December and 10:45 in July (§1 problem 2).
- **`aRunInsideTheSpringForwardGapMovesForward`**: a 02:30 run on 2026-03-08 resolves to 03:30 PDT, once.
- **`aRunInsideTheFallBackOverlapHappensOnce`**: a 01:30 run on 2026-11-01 resolves to the PDT occurrence, and the next run is on November 2, not at 01:30 PST an hour later.
- **`aLocalDayIsNotAlways24Hours`**: consecutive 09:45 runs are 23 hours apart across spring forward and 25 hours apart across fall back.
- **`workCountsOnlyInsideTheWindowWhereBothCalendarsAgree`**: with a 30-minute margin, 15:00 PST counts, 15:45 doesn't (inside the margin), 16:30 doesn't (already the next UTC day), and 16:15 PDT in July does, because the summer window closes at 17:00.

What it leaves out: parsing cron expressions, persistence of the "done" record (entry 016 covers that), and a clock abstraction. In production code, take a `java.time.Clock` as a dependency instead of calling `Instant.now()` inside the job, so tests can pin "now" to a transition date.

Run the tests:

```bash
cd code
./gradlew test --tests 'foundations.e020_scheduling_time.*'
```

### Self-check

- Suppose the job computed each next run as `previousRun.plus(Duration.ofHours(24))` instead of calling `nextRun`. Starting from 09:45 PST on 2026-03-07, where does the next run land, and which test shows why?
- `countsForLocalToday` first checks `local.equals(utc)`. Give an instant in Los Angeles where the margin check alone would say "counts" but the date check says no.
- Why does the overlap test call `nextRun` a second time, rather than only checking the offset of the first result?

<details>
<summary>Answers</summary>

- At 10:45 PDT on March 8, an hour late, and it stays an hour late until November. `aLocalDayIsNotAlways24Hours` shows why: the two 09:45 runs are only 23 hours apart that weekend. Durations are measured on the timeline; "the same local time tomorrow" is a calendar operation and has to be done on local dates, then converted with the zone rule.
- 16:30 PST on 2026-12-30 is 00:30 UTC on December 31, which is 23.5 hours before the end of *that* UTC day, so the margin check passes. But the judge credits December 31, not the local December 30. Without the date check the function would report success for the wrong day.
- The first result proves which occurrence of 01:30 was chosen. The second call proves the job doesn't also fire at the other occurrence an hour later. "Runs at most once per local day" is a property of the sequence of runs, so the test has to look at two of them.

</details>

## 5. Trade-offs and failure modes

**Schedule in UTC, or in local time?** A UTC schedule never meets a gap or an overlap and is the same on every machine, which is why hosted schedulers default to it. Its cost is that the job's local time moves by an hour twice a year: fine for "every 15 minutes", wrong for "before the team's 10:00 stand-up". A local schedule keeps the human-facing time fixed and makes you handle transitions. Choose by who the time matters to, and write that reason next to the schedule.

**Scheduler DST policies differ.** `java.time`-based schedulers shift a gap time forward and pick the earlier occurrence in an overlap (§2.3). Vixie cron and its descendants document special handling for jobs at fixed times when the clock changes by less than about three hours: jobs in a skipped interval run soon after the change, and jobs in a repeated interval don't run again. A simpler scheduler that just compares each minute's wall-clock time with the expression would never run a gap job and would run an overlap job twice. Read your scheduler's documentation, or keep daily jobs outside 01:00–03:00 local and the question doesn't arise.

**The system default zone is configuration you don't control.** `ZoneId.systemDefault()`, `new Date().toString()` and `LocalDate.now()` without an argument all read the host's zone. Containers usually run in UTC, laptops in the developer's zone, so the same code computes different "todays" in tests and in production. Pass the zone, or a `Clock` with a zone, explicitly.

**Deadlines need margins, and margins cost time.** A scheduler that may start a run late, CI that takes a variable number of minutes, and retries after a failure all eat into the window before the judge's day ends. A larger margin is safer but leaves less of the day for review. Size it from observed delays, and schedule a later attempt before the deadline so one missed trigger doesn't cost the day.

**Midnight-adjacent work is fragile in every zone.** For a team west of UTC, the end of the UTC day falls in the afternoon; for one east of UTC, the start of the UTC day falls in the morning. Whichever side you are on, there are hours when "today" means two different dates to two systems. Put scheduled work in the middle of the window where both agree.

**Stale tz data is a silent bug.** When a country changes its DST rules, servers with an old tzdata compute the old offsets until they are updated. For Java that means updating the JDK, or applying the tz updater tool to it. Jobs that serve users in many zones should have this on their patch list.

**Clock steps break duration measurements.** The wall clock (`System.currentTimeMillis()`, `Instant.now()`) can be stepped by NTP or by an operator. Use it to ask "what time is it?", and a monotonic clock (`System.nanoTime()`) to ask "how long did this take?" or "has the timeout passed?".

## 6. In the real world

**This journal.** The daily job behind this repository has exactly the two calendars of §2.5. Its schedule and its notion of "today" are in `America/Los_Angeles`, the owner's zone. The contribution graph that judges whether a day had a contribution is described in GitHub's documentation as using UTC timestamps. So the job aims to merge in the early afternoon Pacific, well inside the window that closes at 16:00 PST or 17:00 PDT, and the date in the [README index](../../README.md) is the local date of the entry. Entry 016's date key is this entry's "key = local date of now".

**Callwise.** Callwise shows several of these choices side by side:

- *A UTC schedule where local time doesn't matter.* The uptime workflow ([`.github/workflows/uptime.yml`](https://github.com/sanjaysathyarapu/callwise/blob/main/.github/workflows/uptime.yml)) runs on `cron: "*/15 * * * *"`. An interval job has no local time to preserve, so UTC is the right zone. The workflow's comment records the trigger caveats of §2.4 (GitHub may delay scheduled runs and pauses them after 60 days without repository activity), and a `concurrency` group keeps two checks from overlapping.
- *Daily buckets by UTC date.* The dashboard's "last 14 days" chart comes from `getDailyActivity` in [`src/lib/data/index.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/data/index.ts), which starts the range at UTC midnight (`setUTCHours(0, 0, 0, 0)`) and labels each day with `toISOString().slice(0, 10)`. For a business on the US West Coast, a conversation at 5 PM local is charted on the next day. Bucketing by the business's own zone would need that zone stored per account and used in both the SQL grouping and the labels. The `created_at` columns are `timestamp` without time zone, so the stored values carry no offset; their meaning depends on the database session's zone being UTC.
- *Display in the viewer's zone.* [`src/components/LocalTime.tsx`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/components/LocalTime.tsx) formats instants in the browser's zone and renders nothing on the server, so the server's zone (usually UTC) and the viewer's zone never produce two different strings for the same element.
- *Zone-free windows.* The rate limiter ([`src/lib/rate-limit.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/rate-limit.ts)) computes its window as `Math.floor(now / windowMs) * windowMs` on epoch milliseconds. Fixed windows on the instant timeline need no zone at all, and that's the right choice for a limit that isn't tied to anyone's calendar.

**A typical Spring Boot service.** `@Scheduled(cron = "0 45 9 * * MON-FRI", zone = "America/Los_Angeles")` runs at 09:45 Los Angeles time on weekdays. Spring's cron format has six fields, with seconds first, unlike classic cron's five. Without `zone`, the expression is evaluated in the server's default zone, which is the §5 trap. With several replicas, every replica fires; ShedLock or a database-backed scheduler such as Quartz in clustered mode makes one of them win (entry 012).

**Well-known systems.**
- **Kubernetes `CronJob`** gained the `.spec.timeZone` field, which takes an IANA zone name; without it, schedules are interpreted in the kube-controller-manager's zone. `concurrencyPolicy` and `startingDeadlineSeconds` cover overlap and late starts.
- **systemd timers** accept a zone in `OnCalendar=` expressions, and `Persistent=true` runs a missed activation at the next boot.
- **GitHub Actions `schedule`** uses POSIX cron syntax, evaluated in UTC by default, and the documentation warns that runs can be delayed during periods of high load, especially at the start of each hour. Scheduling at an off-minute like `:17` instead of `:00` keeps a job out of that peak.

## 7. Interview Q&A

**Q:** What's the difference between an instant, a local date-time and a time zone?
**A:** An instant is a point on the global timeline, usually written in UTC, and is what you store for "when did this happen". A local date-time is what a wall clock shows, like "09:45 on December 30", and doesn't identify an instant until you add a zone. A time zone is a rule mapping between them; it isn't a fixed offset, because DST and legal changes move the offset over time. Instant to local is always one value; local to instant can be zero or two values at DST transitions, so that conversion needs a policy.

**Q:** How would you schedule a job that must run at 9 AM for users in many time zones?
**A:** Store each user's IANA zone name, not an offset. Compute each user's next run as "the next 09:00 local date-time in their zone", converted to an instant, and enqueue it on a scheduler that works in UTC instants. Recompute the next run after each one from the local date, not by adding 24 hours, so DST transitions don't shift it. Decide and test a policy for times that fall in a gap or overlap, and keep the tz data on the servers current.

**Q:** What can go wrong with cron jobs around daylight saving time?
**A:** If the scheduler evaluates the expression in a zone with DST, a job in the skipped hour may not run and a job in the repeated hour may run twice; some implementations compensate and others don't. If the scheduler is in UTC, nothing is skipped, but the job's local time moves by an hour twice a year. Durations computed as "now plus 24 hours" also drift by an hour. The usual defences are to schedule outside 01:00–03:00 local, name the zone explicitly, and make the job idempotent per local date so a duplicate firing is harmless.

**Q:** Why should you store timestamps in UTC but not always schedules?
**A:** Event timestamps are instants, and UTC is an unambiguous, DST-free way to write them that sorts and compares correctly. A schedule is an intention about local time, such as "every weekday at 9:45 in Los Angeles". Converting it to UTC once freezes the current offset, so it is wrong for half the year, and it can't follow a future change in the zone's rules. Store the local time and the zone name, and convert to an instant only when computing the next run.

**Q:** A daily job must count for the user's day, but the system that counts it uses UTC days. How do you design it?
**A:** Key the work by the local date in the user's zone, computed at the start of each run. Compute the instant when the UTC day ends from the zone rules, which moves with DST, and require the work to finish before it with a margin for scheduler and CI delays. Schedule more than one attempt inside that window and make each idempotent, so a late or missed trigger is recovered and an extra one does nothing. If the deadline is missed, report it rather than doing the work late and having it counted for the next day.

## 8. References

- IANA, *Time Zone Database*. https://www.iana.org/time-zones
- Java SE 21 API, `java.time.ZonedDateTime` (resolution of local date-times in gaps and overlaps). https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/time/ZonedDateTime.html
- The Open Group Base Specifications, `crontab` (field syntax; day-of-month and day-of-week matching). https://pubs.opengroup.org/onlinepubs/9799919799/utilities/crontab.html
- Linux man pages, `cron(8)` (cronie; daylight saving time and `CRON_TZ`). https://man7.org/linux/man-pages/man8/cron.8.html
- GitHub Docs, *Events that trigger workflows*: `schedule`. https://docs.github.com/en/actions/writing-workflows/choosing-when-your-workflow-runs/events-that-trigger-workflows#schedule
- GitHub Docs, *Viewing contributions on your profile*. https://docs.github.com/en/account-and-profile/setting-up-and-managing-your-github-profile/managing-contribution-settings-on-your-profile/viewing-contributions-on-your-profile
- Kubernetes documentation, *CronJob* (time zones, concurrency policy, deadlines). https://kubernetes.io/docs/concepts/workloads/controllers/cron-jobs/
- Spring Framework reference, *Task Execution and Scheduling* (`@Scheduled`, cron expressions, `zone`). https://docs.spring.io/spring-framework/reference/integration/scheduling.html
- systemd, `systemd.timer(5)` and `systemd.time(7)`. https://www.freedesktop.org/software/systemd/man/latest/systemd.timer.html
