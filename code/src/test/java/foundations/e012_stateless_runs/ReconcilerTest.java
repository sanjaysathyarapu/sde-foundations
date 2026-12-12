package foundations.e012_stateless_runs;

import static org.junit.jupiter.api.Assertions.assertEquals;

import foundations.e012_stateless_runs.Reconciler.Action;
import foundations.e012_stateless_runs.Reconciler.Ci;
import foundations.e012_stateless_runs.Reconciler.Observed;
import foundations.e012_stateless_runs.Reconciler.PrState;
import foundations.e012_stateless_runs.Reconciler.RoadmapStatus;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReconcilerTest {

    /** A stand-in for the external systems: the forge's PRs and CI, plus the roadmap file. Survives between runs. */
    static final class World {
        RoadmapStatus roadmap = RoadmapStatus.PLANNED;
        final Map<String, PrState> prsByBranch = new HashMap<>();
        Ci ci = Ci.PENDING;
        int prsCreated = 0;

        Observed observe(String branch) {
            return new Observed(roadmap, prsByBranch.getOrDefault(branch, PrState.NONE), ci, 0);
        }

        /** Executes one run: observe, decide, act. Nothing is carried from one call to the next except World. */
        Action run(String branch) {
            Action action = Reconciler.next(observe(branch));
            switch (action) {
                case WRITE_ENTRY_AND_OPEN_PR -> {
                    prsByBranch.put(branch, PrState.OPEN);
                    roadmap = RoadmapStatus.IN_REVIEW; // the status change ships in the same PR
                    prsCreated++;
                }
                case MERGE -> {
                    prsByBranch.put(branch, PrState.MERGED);
                    roadmap = RoadmapStatus.DONE;
                }
                default -> { }
            }
            return action;
        }
    }

    private static final String BRANCH = "entry/012-stateless-agent-runs";

    @Test
    void decisionsFollowOnlyFromObservedState() {
        assertEquals(Action.WRITE_ENTRY_AND_OPEN_PR, Reconciler.next(new Observed(RoadmapStatus.PLANNED, PrState.NONE, Ci.PENDING, 0)));
        assertEquals(Action.WAIT, Reconciler.next(new Observed(RoadmapStatus.IN_REVIEW, PrState.OPEN, Ci.PENDING, 0)));
        assertEquals(Action.MERGE, Reconciler.next(new Observed(RoadmapStatus.IN_REVIEW, PrState.OPEN, Ci.GREEN, 0)));
        assertEquals(Action.NOTHING, Reconciler.next(new Observed(RoadmapStatus.DONE, PrState.MERGED, Ci.GREEN, 0)));
    }

    @Test
    void rerunningAfterTheFirstRunOpensNoSecondPullRequest() {
        World world = new World();
        assertEquals(Action.WRITE_ENTRY_AND_OPEN_PR, world.run(BRANCH));
        // A retry, a duplicate schedule firing, or a manual rerun: same input, nothing remembered.
        assertEquals(Action.WAIT, world.run(BRANCH));
        assertEquals(Action.WAIT, world.run(BRANCH));
        assertEquals(1, world.prsCreated);
    }

    @Test
    void repeatedRunsConvergeAndThenStop() {
        World world = new World();
        world.run(BRANCH);
        world.ci = Ci.GREEN; // CI finished between runs; the next run sees it without being told
        assertEquals(Action.MERGE, world.run(BRANCH));
        assertEquals(Action.NOTHING, world.run(BRANCH));
        assertEquals(RoadmapStatus.DONE, world.roadmap);
        assertEquals(1, world.prsCreated);
    }

    @Test
    void disagreementBetweenSourcesEscalatesInsteadOfGuessing() {
        // Roadmap says in-review, but no PR exists under the derived branch name (renamed or closed by hand).
        assertEquals(Action.ESCALATE, Reconciler.next(new Observed(RoadmapStatus.IN_REVIEW, PrState.NONE, Ci.PENDING, 0)));
    }

    @Test
    void ciFixesAreBoundedByObservedFailureCount() {
        assertEquals(Action.PUSH_FIX, Reconciler.next(new Observed(RoadmapStatus.IN_REVIEW, PrState.OPEN, Ci.RED, 1)));
        assertEquals(Action.PUSH_FIX, Reconciler.next(new Observed(RoadmapStatus.IN_REVIEW, PrState.OPEN, Ci.RED, 2)));
        assertEquals(Action.ESCALATE, Reconciler.next(new Observed(RoadmapStatus.IN_REVIEW, PrState.OPEN, Ci.RED, 3)));
    }
}
