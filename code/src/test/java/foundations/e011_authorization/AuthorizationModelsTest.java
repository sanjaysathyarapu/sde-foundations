package foundations.e011_authorization;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import foundations.e011_authorization.Policies.Document;
import foundations.e011_authorization.Policies.Role;
import foundations.e011_authorization.Policies.Subject;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AuthorizationModelsTest {

    @Test
    void rbacGrantsWhatTheRoleHoldsOnEveryDocument() {
        assertTrue(Policies.rbac(Set.of(Role.EDITOR), "doc:write"));
        assertFalse(Policies.rbac(Set.of(Role.EDITOR), "doc:delete"));
        // Roles combine as a union of their permissions.
        assertTrue(Policies.rbac(Set.of(Role.VIEWER, Role.ADMIN), "doc:delete"));
        assertFalse(Policies.rbac(Set.of(), "doc:read"));
    }

    @Test
    void abacDecidesFromAttributesIncludingTheEnvironment() {
        Subject alice = new Subject("alice", "finance", 2);
        Document report = new Document("bob", "finance", 2);
        assertTrue(Policies.abac(alice, "doc:read", report, 10));
        assertFalse(Policies.abac(alice, "doc:read", report, 22));      // same request, outside business hours
        assertFalse(Policies.abac(alice, "doc:read", new Document("bob", "finance", 3), 10)); // clearance too low
        assertFalse(Policies.abac(alice, "doc:write", report, 10));     // not the owner
        assertTrue(Policies.abac(new Subject("bob", "sales", 0), "doc:write", report, 10));
        assertFalse(Policies.abac(alice, "doc:share", report, 10));     // no rule, so denied
    }

    @Test
    void rebacResolvesImpliedRelationsGroupsAndFolderInheritance() {
        RelationTuples rel = new RelationTuples();
        rel.write("doc:plan", "owner", "user:alice");
        rel.write("group:eng", "member", "user:bob");
        rel.write("folder:q4", "viewer", "group:eng#member");
        rel.write("doc:plan", "parent", "folder:q4");

        assertTrue(rel.check("doc:plan", "editor", "user:alice"));  // owner implies editor
        assertTrue(rel.check("doc:plan", "viewer", "user:alice"));  // ...which implies viewer
        assertTrue(rel.check("doc:plan", "viewer", "user:bob"));    // bob -> group:eng -> folder:q4 -> doc:plan
        assertFalse(rel.check("doc:plan", "editor", "user:bob"));   // viewing doesn't imply editing
        assertFalse(rel.check("doc:plan", "viewer", "user:carol"));
    }

    @Test
    void removingOneTupleRevokesEverythingDerivedFromIt() {
        RelationTuples rel = new RelationTuples();
        rel.write("group:eng", "member", "user:bob");
        rel.write("folder:q4", "viewer", "group:eng#member");
        rel.write("doc:plan", "parent", "folder:q4");
        assertTrue(rel.check("doc:plan", "viewer", "user:bob"));

        rel.delete("group:eng", "member", "user:bob");
        assertFalse(rel.check("doc:plan", "viewer", "user:bob"));
    }

    @Test
    void cyclicGroupsTerminateAndDeny() {
        RelationTuples rel = new RelationTuples();
        rel.write("group:a", "member", "group:b#member");
        rel.write("group:b", "member", "group:a#member");
        // Without the depth bound this would recurse until the stack overflowed.
        assertFalse(rel.check("group:a", "member", "user:mallory"));
    }
}
