package foundations.e016_idempotent_jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import foundations.e016_idempotent_jobs.DailyJob.World;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class DailyJobTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 19);

    private static World world() {
        World w = new World();
        w.planned.addAll(List.of("016-idempotent-jobs", "017-rest-api-design"));
        return w;
    }

    /** A summary of every observable effect, so two worlds can be compared in one assertion. */
    private static String snapshot(World w) {
        return w.planned + " " + w.openPrBranches + " " + w.mergedOn + " " + w.log + " prs=" + w.prsOpened + " merges=" + w.merges;
    }

    @Test
    void rerunAfterSuccessIsANoOp() {
        World w = world();
        DailyJob.run(w, DAY, true);
        String once = snapshot(w);
        DailyJob.run(w, DAY, true);   // scheduler retry, manual "run now", duplicate firing
        DailyJob.run(w, DAY, true);
        assertEquals(once, snapshot(w));
        assertEquals(1, w.merges);
    }

    @Test
    void withoutTheDateKeyARerunMergesTheNextTopic() {
        // The bug this entry is about: each run is "correct" for its topic, but the day gets two merges.
        World w = world();
        DailyJob.run(w, DAY, false);
        DailyJob.run(w, DAY, false);
        assertEquals(2, w.merges);
        assertEquals(List.of(), w.planned);
    }

    @Test
    void crashAtEveryPointThenRerunEqualsOneCleanRun() {
        World clean = world();
        DailyJob.run(clean, DAY, true);
        // A clean run has three side effects (open PR, merge, log). Kill the run before each one in turn.
        for (int k = 0; k < 3; k++) {
            World w = world();
            w.crashAfter = k;
            assertThrows(IllegalStateException.class, () -> DailyJob.run(w, DAY, true));
            w.crashAfter = Integer.MAX_VALUE;
            DailyJob.run(w, DAY, true);   // the retry completes whatever the crashed run left undone
            assertEquals(snapshot(clean), snapshot(w), "crash before effect " + k);
        }
    }

    @Test
    void theNextDayIsANewKeyAndDoesNewWork() {
        World w = world();
        DailyJob.run(w, DAY, true);
        DailyJob.run(w, DAY.plusDays(1), true);
        assertEquals(2, w.merges);
        assertEquals("017-rest-api-design", w.mergedOn.get(DAY.plusDays(1)));
    }
}
