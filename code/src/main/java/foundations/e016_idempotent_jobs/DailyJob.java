package foundations.e016_idempotent_jobs;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A once-a-day "write one entry, merge it" job, written so that any number of runs on a day equals one run. */
public final class DailyJob {
    private DailyJob() {}

    /** The systems of record. A run may crash at any point; only this object survives. */
    public static final class World {
        public final List<String> planned = new ArrayList<>();             // roadmap topics, in order
        public final Set<String> openPrBranches = new HashSet<>();          // open PRs, keyed by head branch
        public final Map<LocalDate, String> mergedOn = new HashMap<>();     // main's history: day -> topic
        public final Map<LocalDate, String> log = new HashMap<>();          // run log, one line per day
        public int prsOpened, merges;                                       // counters the tests assert on
        public int crashAfter = Integer.MAX_VALUE;                          // test hook: side effects allowed

        /** Every side effect goes through here, so a test can kill the run between any two of them. */
        void effect() {
            if (crashAfter-- <= 0) throw new IllegalStateException("simulated crash");
        }
    }

    /** One run. {@code dateGuard=false} is the buggy version that keys the work on "next topic" only. */
    public static void run(World w, LocalDate today, boolean dateGuard) {
        // The unit of work is "today's entry", so the idempotency key is the date, not the topic.
        // Without this check, a rerun after a successful merge sees the next planned topic and merges it too.
        if (dateGuard && w.mergedOn.containsKey(today)) {
            writeLog(w, today);   // the earlier run may have crashed after merging but before logging
            return;
        }
        if (w.planned.isEmpty()) return;
        String topic = w.planned.get(0);
        String branch = "entry/" + topic;   // deterministic name: a rerun finds the same PR (entry 012, §2.4)

        if (!w.openPrBranches.contains(branch)) {   // check the effect, not "did I already do this?"
            w.effect();
            w.openPrBranches.add(branch);
            w.prsOpened++;
        }
        // In the real system: CI green, merge with sha=<head seen green>. Merging is one atomic effect.
        w.effect();
        w.openPrBranches.remove(branch);
        w.planned.remove(topic);
        w.mergedOn.put(today, topic);
        w.merges++;
        writeLog(w, today);
    }

    /** An append would duplicate on rerun; a write keyed by the date is an upsert and converges. */
    private static void writeLog(World w, LocalDate today) {
        String line = today + " merged " + w.mergedOn.get(today);
        if (line.equals(w.log.get(today))) return;   // already written: no effect, no crash point
        w.effect();
        w.log.put(today, line);
    }
}
