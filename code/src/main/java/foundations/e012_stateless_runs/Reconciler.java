package foundations.e012_stateless_runs;

/**
 * One run of a scheduled agent, written as a pure function: observed external state in, next action out.
 * The class has no fields, so there is nothing a previous run could have left behind in it.
 */
public final class Reconciler {
    private Reconciler() {}

    public enum RoadmapStatus { PLANNED, IN_REVIEW, DONE }
    public enum PrState { NONE, OPEN, MERGED }
    public enum Ci { PENDING, GREEN, RED }

    /**
     * Everything a run is allowed to know, read fresh from the systems of record at the start of the run:
     * the roadmap row from the main branch, the pull request found by its branch name, its check runs.
     * {@code failedCiRuns} is counted from the check history, not remembered from an earlier run.
     */
    public record Observed(RoadmapStatus roadmap, PrState pr, Ci ci, int failedCiRuns) {}

    public enum Action { WRITE_ENTRY_AND_OPEN_PR, WAIT, PUSH_FIX, MERGE, ESCALATE, NOTHING }

    static final int MAX_FIX_ATTEMPTS = 2;

    public static Action next(Observed o) {
        return switch (o.pr()) {
            // Already merged: a rerun must observe that and do nothing, not open a second PR.
            case MERGED -> Action.NOTHING;
            case NONE -> switch (o.roadmap()) {
                case PLANNED -> Action.WRITE_ENTRY_AND_OPEN_PR;
                // The roadmap claims a PR exists, but none is found under the expected branch name.
                // The two sources of truth disagree; guessing which one is right could duplicate work.
                case IN_REVIEW -> Action.ESCALATE;
                case DONE -> Action.NOTHING;
            };
            case OPEN -> switch (o.ci()) {
                case PENDING -> Action.WAIT;
                case GREEN -> Action.MERGE;
                // Bounded retries: an agent that "fixes" forever burns time and money without converging.
                case RED -> o.failedCiRuns() <= MAX_FIX_ATTEMPTS ? Action.PUSH_FIX : Action.ESCALATE;
            };
        };
    }
}
