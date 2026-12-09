package foundations.e011_authorization;

import java.util.Map;
import java.util.Set;

/** RBAC and ABAC answering the same question: may this subject perform this action on this document? */
public final class Policies {
    private Policies() {}

    // RBAC: permissions attach to roles, and users are assigned roles.
    public enum Role { VIEWER, EDITOR, ADMIN }

    private static final Map<Role, Set<String>> GRANTS = Map.of(
            Role.VIEWER, Set.of("doc:read"),
            Role.EDITOR, Set.of("doc:read", "doc:write"),
            Role.ADMIN, Set.of("doc:read", "doc:write", "doc:delete"));

    /** Note what is missing: the document. A role grants the permission on every document. */
    public static boolean rbac(Set<Role> roles, String permission) {
        return roles.stream().anyMatch(role -> GRANTS.get(role).contains(permission));
    }

    // ABAC: the decision is a rule over attributes of the subject, resource, action and environment.
    public record Subject(String id, String department, int clearance) {}
    public record Document(String ownerId, String department, int sensitivity) {}

    public static boolean abac(Subject s, String action, Document d, int hourUtc) {
        return switch (action) {
            // Only the owner edits: a per-resource rule RBAC can't express without a role per document.
            case "doc:write" -> s.id().equals(d.ownerId());
            case "doc:read" -> s.department().equals(d.department())
                    && s.clearance() >= d.sensitivity()
                    && hourUtc >= 8 && hourUtc < 18; // environment attribute: business hours
            default -> false; // deny by default: an action nobody wrote a rule for is refused
        };
    }
}
