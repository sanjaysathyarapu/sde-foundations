package foundations.e011_authorization;

import java.util.HashSet;
import java.util.Set;

/**
 * ReBAC in the style of Google Zanzibar: access is a stored fact "object#relation@subject",
 * and a check walks the graph those facts form. A subject is a user ("user:alice") or a
 * userset ("group:eng#member", meaning every member of group:eng).
 */
public final class RelationTuples {
    private static final int MAX_DEPTH = 10; // bounds the walk so cycles or deep nesting can't hang a check

    private record Tuple(String object, String relation, String subject) {}

    private final Set<Tuple> tuples = new HashSet<>();

    public void write(String object, String relation, String subject) { tuples.add(new Tuple(object, relation, subject)); }

    /** Revocation is deleting a fact; the next check sees it. */
    public void delete(String object, String relation, String subject) { tuples.remove(new Tuple(object, relation, subject)); }

    public boolean check(String object, String relation, String user) { return check(object, relation, user, 0); }

    private boolean check(String object, String relation, String user, int depth) {
        if (depth > MAX_DEPTH) return false; // a real system reports an error here, so "no" and "gave up" differ
        for (Tuple t : tuples) {
            if (!t.object().equals(object) || !t.relation().equals(relation)) continue;
            if (t.subject().equals(user)) return true; // direct grant
            int hash = t.subject().indexOf('#');       // userset: recurse into the group's members
            if (hash > 0 && check(t.subject().substring(0, hash), t.subject().substring(hash + 1), user, depth + 1)) return true;
        }
        // Rewrite rules, which a real system reads from a schema: owner implies editor, editor implies
        // viewer, and a document inherits editors and viewers from its parent folder.
        return switch (relation) {
            case "viewer" -> check(object, "editor", user, depth + 1) || viaParent(object, "viewer", user, depth);
            case "editor" -> check(object, "owner", user, depth + 1) || viaParent(object, "editor", user, depth);
            default -> false;
        };
    }

    private boolean viaParent(String object, String relation, String user, int depth) {
        for (Tuple t : tuples) {
            if (t.object().equals(object) && t.relation().equals("parent") && check(t.subject(), relation, user, depth + 1)) return true;
        }
        return false;
    }
}
