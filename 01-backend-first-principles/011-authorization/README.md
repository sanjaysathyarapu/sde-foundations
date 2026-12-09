# 011 · Authorization models: RBAC, ABAC, ReBAC

> **One-line summary:** Authorization decides whether an authenticated subject may perform an action on a specific resource, and the three common models differ in what the decision is computed from: the subject's roles (RBAC), rules over attributes of the subject, resource and environment (ABAC), or a path through a graph of stored relationships (ReBAC).
> **Track:** BE · **Prerequisites:** [004 · HTTP status codes](../004-http-status-codes/), [009 · Authentication](../009-authentication/)

## 1. The problem

Entry 009 ended with a request that reliably carries "this is user 42". That answers *who*. It says nothing about *what user 42 may do*. Consider an invoicing API after authentication works:

```http
GET /invoices/1007
Cookie: session=…   (user 42)
```

The handler loads invoice 1007 and returns it. Invoice 1007 belongs to a different company. User 42 changed the number in the URL and read another customer's data. Nothing was forged, no session was stolen, and every request was authenticated. The server simply never asked whether user 42 is allowed to see *that* invoice.

This bug has names. OWASP calls it an *insecure direct object reference* (IDOR), and its API Security Top 10 (2023) ranks it first as **Broken Object Level Authorization** (BOLA). Its sibling, **Broken Function Level Authorization**, is the same mistake one level up: an ordinary user calls `DELETE /admin/users/7` because the endpoint checks that someone is logged in, not that they're an administrator. In the OWASP Top 10 for web applications (2021), *Broken Access Control* is category A01, the most common.

Three failures make up most of it:

1. **No check.** The handler trusts that the client only asks for what the UI showed it.
2. **A check at the wrong granularity.** "Is logged in" or "is an editor" is checked, but not "is an editor *of this document*".
3. **A check that can't express the rule.** The product needs "managers see their reports' expenses" or "anyone in a shared folder sees its files", and the authorization code only knows a list of global roles, so the rule gets hand-written into each handler, and one handler forgets.

An authorization model is a way to state these rules once, evaluate them the same way everywhere, and reason about them. This entry builds the three common ones from the same question.

## 2. From first principles

### 2.1 The question every model answers

Every authorization decision is a function:

```text
decide(subject, action, resource, context) → allow | deny
```

- **Subject:** who is asking. A user, a service, or an API key, already authenticated.
- **Action:** what they want to do: `read`, `write`, `delete`, `approve`.
- **Resource:** the specific thing: invoice 1007, not "invoices".
- **Context:** facts about the request rather than the parties: time, client IP, whether MFA was used.

Two structural rules apply whichever model computes `decide`:

- **Deny by default.** If no rule grants access, the answer is deny. A missing rule must fail closed; otherwise every new endpoint or action starts out open.
- **Enforce on the server, on every request, at the object.** Hiding a button is UX, not security. The check must run where the data is read or changed, with the actual resource identifier from the request.

The standard architecture names the parts (from XACML, and reused in NIST SP 800-162):

| Part | Role |
|---|---|
| **PEP**, policy enforcement point | The code in the request path that asks the question and enforces the answer: a filter, a guard, a line at the top of a handler |
| **PDP**, policy decision point | Evaluates the policy and returns allow or deny |
| **PIP**, policy information point | Supplies data the PDP needs: roles, attributes, relationships |
| **PAP**, policy administration point | Where policies are written and managed |

In a small application all four are the same process, often the same function. Keeping them conceptually separate still matters: the PEP should never contain policy logic of its own, or the rules drift apart across handlers.

The models below differ in **what the PDP computes from**.

### 2.2 RBAC: permissions attach to roles

Role-based access control (Ferraiolo and Kuhn 1992; Sandhu et al. 1996; standardized as ANSI INCITS 359) introduces one level of indirection:

```text
user ──assigned──▶ role ──granted──▶ permission (action on a resource type)
```

A permission is something like `invoice:read`. Users don't hold permissions directly; they hold roles, and roles hold permissions. The decision is: does any of the subject's roles grant this permission?

The NIST model defines four levels:

- **Core RBAC:** users, roles, permissions, the two assignments, and *sessions* (a user may activate only some of their roles in a session).
- **Hierarchical RBAC:** roles inherit from roles. `admin` includes everything `editor` has, which includes everything `viewer` has.
- **Static separation of duty:** some roles can't be assigned to the same user, for example `payment-creator` and `payment-approver`.
- **Dynamic separation of duty:** a user may hold both, but can't activate both in one session.

Why it's popular: roles match how organizations describe jobs, the number of roles is much smaller than the number of users, and auditing is easy ("who can delete invoices?" is a join across two tables).

Its limit is in the data structure: **the resource isn't an input**. `invoice:read` grants reading *every* invoice. Plain RBAC can't say "only the invoices of your own company" or "only documents you own". There are two ways out:

- **Scope the role assignment.** Assign `(user, role, scope)`, for example `(alice, editor, project:apollo)`. Now the check is "does the subject have a role that grants this permission *on a scope containing this resource*". This is what Kubernetes `RoleBinding`s (namespace scope), GitHub repository roles and every multi-tenant SaaS with "workspace admin" do. Note that a scoped role assignment is already a relationship between a user and a resource, which is the idea ReBAC generalizes.
- **Mint more roles.** `editor-project-apollo`, `editor-project-gemini`, … This is **role explosion**: the role count grows with the number of resources, and the indirection that made RBAC manageable is gone.

### 2.3 ABAC: rules over attributes

Attribute-based access control (NIST SP 800-162, 2014) drops the fixed structure and makes the decision a boolean rule over attributes:

```text
allow read if
    subject.department == resource.department
    and subject.clearance >= resource.sensitivity
    and context.time within business hours
```

Attributes come from four places: the **subject** (department, clearance, employment type, the tenant they belong to), the **resource** (owner, tenant, classification, status), the **action**, and the **environment** (time, location, device posture, whether MFA was used). Roles fit in as just another subject attribute, so ABAC can express everything RBAC can.

What it buys: rules that depend on the resource and context, without one role per resource. "Owners may edit their own documents" is `subject.id == resource.ownerId`, one rule for every document.

What it costs:

- **Harder to audit.** "Who can read invoice 1007?" has no direct answer. You'd have to evaluate the rule for every subject. RBAC answers that question with a lookup.
- **Attributes must be fresh and trusted.** A rule is only as correct as its inputs. If `department` comes from a token minted an hour ago, someone who moved departments keeps the old access until it expires (the same staleness as entry 009's JWT claims).
- **Rule interaction.** With many rules, you need a defined way to combine them. XACML defines *combining algorithms* such as deny-overrides and permit-overrides, and AWS IAM uses "an explicit deny always wins, otherwise allow only if some statement allows".

Policy engines such as Open Policy Agent (Rego), Cedar and XACML implementations exist so that rules live as data outside the application code, can be tested on their own, and are evaluated the same way by every service.

### 2.4 ReBAC: access is a path in a graph

Relationship-based access control stores facts about how subjects and objects relate, and derives access by following those facts. The most influential design is Google's **Zanzibar** (Pang et al., USENIX ATC 2019), the system behind sharing in Drive, Calendar, Photos, YouTube and Cloud. The paper reports trillions of ACL entries, millions of checks per second, 95th-percentile latency under 10 ms and more than 99.999% availability over three years.

A fact is a **relation tuple**:

```text
object#relation@subject

doc:plan#owner@user:alice          alice owns doc:plan
group:eng#member@user:bob          bob is a member of group:eng
folder:q4#viewer@group:eng#member  every member of group:eng views folder:q4
doc:plan#parent@folder:q4          doc:plan is inside folder:q4
```

The third line shows a **userset** as the subject: not one user but "everyone with relation `member` on `group:eng`". That's how groups nest without special cases.

Tuples alone only answer direct questions. A **schema** (Zanzibar calls it a namespace configuration) adds rewrite rules that say how relations derive from each other:

```text
definition doc {
    relation parent: folder
    relation owner:  user
    relation editor: user | group#member
    relation viewer: user | group#member
    permission edit = owner + editor + parent->edit    // "->" follows a relation to another object
    permission view = edit + viewer + parent->view
}
```

(This is close to SpiceDB's schema language; OpenFGA's DSL and Zanzibar's own configuration express the same three operations: direct tuples, one relation implying another on the same object, and following a relation to a different object.)

A **check** is a graph search. "Can bob view doc:plan?" expands to: is there a direct `viewer` tuple for bob? Does bob `edit` it? Does bob `view` the parent folder? `folder:q4#viewer` includes `group:eng#member`, and `group:eng#member@user:bob` exists, so yes. Section 3 draws this path.

What it buys:

- **Rules that follow the product's own structure.** Sharing, nesting, ownership, teams and organizations are relationships. ReBAC stores them as relationships, so "share this folder with the eng group" is one tuple write and every file inside follows.
- **Reverse questions are answerable.** "Who can view doc:plan?" (Zanzibar's `Expand`) and "which docs can bob view?" are graph traversals in the other direction. That's what a "shared with me" page or an access review needs.
- **Revocation is a delete.** Remove bob from the group and every access derived through it disappears on the next check.

What it costs:

- **A check is a traversal, not a lookup.** Deep nesting or wide groups make checks slow, so real systems bound the recursion depth, cache aggressively and precompute parts of the graph. A cycle (group A contains B contains A) must terminate.
- **The tuples are a second copy of your data.** "doc:plan is in folder:q4" also lives in your application database. Every move, share and delete must update both, and drift is an authorization bug.
- **Consistency.** Zanzibar's paper names the *new enemy problem*: Alice removes Bob from a document's ACL, then adds new content. If the check for Bob's next read is served from a replica that hasn't seen the removal, Bob reads the new content. Zanzibar solves it with consistency tokens ("zookies") that the application stores with the content and passes to later checks, so a check is evaluated at a snapshot at least as new as the content's last change.
- **Attribute-style rules fit awkwardly.** "Only during business hours" isn't a relationship. Some ReBAC systems add conditions (SpiceDB caveats, OpenFGA conditions) for this.

### 2.5 Side by side

| | RBAC | ABAC | ReBAC |
|---|---|---|---|
| Decision computed from | Subject's roles | Rules over subject, resource, action and environment attributes | Paths through stored relationship tuples |
| Resource-specific rules | Only via scoped role assignments | Natively (`resource.owner == subject.id`) | Natively (relations on the object) |
| "Who can access X?" | Easy: join roles to users | Hard: evaluate the rule for every subject | Answerable by graph expansion |
| "What can user U access?" | Easy for type-level permissions | Hard | Answerable by reverse traversal |
| Typical failure | Role explosion, over-broad roles | Stale or untrusted attributes, rule sprawl | Tuple drift from source data, slow deep checks |
| Typical home | Admin consoles, internal tools, Kubernetes | Cloud IAM conditions, regulated data access | Sharing and collaboration products, multi-tenant SaaS |

Real systems combine them. A common shape is ReBAC or scoped RBAC for *who relates to what*, plus a few ABAC conditions for context (MFA required for deletes, tenant must be on a paid plan).

### Self-check

- Why can't plain RBAC express "users may edit invoices of their own company", and what are the two ways to fix it?
- An ABAC rule reads `subject.department` from a JWT claim. What goes wrong when someone changes departments?
- In ReBAC, why does storing `doc#parent@folder` make "share the folder" cheaper than in RBAC?

<details>
<summary>Answers</summary>

- RBAC's decision takes only the subject's roles and a permission on a resource *type*; the specific invoice isn't an input, so a role grants all invoices or none. The fixes: scope role assignments to a resource or tenant (`(user, role, company:7)`) and check that the invoice falls inside the scope, or move to rules over attributes (`subject.company == invoice.company`). Minting one role per company is the third way and leads to role explosion.
- The claim is a snapshot from when the token was issued. Until it expires, the old department still grants access and the new one doesn't. Either look the attribute up fresh in the PIP on each decision, keep tokens short-lived, or revoke tokens when security-relevant attributes change (Callwise's `session_version` from entry 009 is one way).
- In ReBAC the folder's viewers are one tuple, and every document's `view` permission is defined to include `parent->view`, so sharing a folder with 10,000 files is one write and nothing per file. In RBAC you'd need a role or an assignment per file, or a scope hierarchy that the role check knows how to walk, which is ReBAC under another name.

</details>

## 3. Diagram

Where the check sits in a request, and what each model reads to decide:

```mermaid
sequenceDiagram
    participant C as Client
    participant PEP as Handler (PEP)
    participant PDP as Policy decision (PDP)
    participant PIP as Roles, attributes, tuples (PIP)
    participant DB as Data
    C->>PEP: DELETE /invoices/1007 (authenticated as user 42)
    PEP->>PDP: decide(user 42, delete, invoice 1007, context)
    PDP->>PIP: RBAC: roles of user 42
    PDP->>PIP: ABAC: attributes of user 42 and invoice 1007
    PDP->>PIP: ReBAC: tuples on a path from invoice 1007 to user 42
    PIP-->>PDP: facts
    alt allow
        PDP-->>PEP: allow
        PEP->>DB: delete invoice 1007
        PEP-->>C: 204 No Content
    else deny (including no rule matched)
        PDP-->>PEP: deny
        PEP-->>C: 403 Forbidden, or 404 to hide that it exists
    end
```

The ReBAC check from §2.4 as a graph. Bob can view `doc:plan` because a path exists; Alice can because ownership implies editing implies viewing:

```mermaid
flowchart LR
    bob["user:bob"] -->|"member"| eng["group:eng"]
    eng -->|"viewer (all members)"| q4["folder:q4"]
    q4 -->|"parent of"| plan["doc:plan"]
    alice["user:alice"] -->|"owner"| plan
    plan -.->|"owner implies edit, edit implies view"| perm["view doc:plan"]
    q4 -.->|"folder viewers can view children"| perm
```

## 4. Code

Two small classes evaluate the same kind of question three ways, using only the JDK:

- [`Policies.java`](../../code/src/main/java/foundations/e011_authorization/Policies.java): RBAC (a role-to-permission map) and ABAC (a rule over subject, document and time).
- [`RelationTuples.java`](../../code/src/main/java/foundations/e011_authorization/RelationTuples.java): a tiny Zanzibar-style tuple store with a recursive `check`.
- Test: [`AuthorizationModelsTest.java`](../../code/src/test/java/foundations/e011_authorization/AuthorizationModelsTest.java).

The RBAC check's signature is the whole argument of §2.2:

```java
public static boolean rbac(Set<Role> roles, String permission)
```

There's no document parameter, so it can't distinguish one document from another. The ABAC check takes the document and the hour, and its `default -> false` branch is deny-by-default: `doc:share` has no rule, so the test `abacDecidesFromAttributesIncludingTheEnvironment` sees it refused.

The core of the ReBAC check:

```java
for (Tuple t : tuples) {
    if (!t.object().equals(object) || !t.relation().equals(relation)) continue;
    if (t.subject().equals(user)) return true;   // direct grant
    int hash = t.subject().indexOf('#');         // userset: recurse into the group's members
    if (hash > 0 && check(t.subject().substring(0, hash), t.subject().substring(hash + 1), user, depth + 1)) return true;
}
return switch (relation) {
    case "viewer" -> check(object, "editor", user, depth + 1) || viaParent(object, "viewer", user, depth);
    case "editor" -> check(object, "owner", user, depth + 1) || viaParent(object, "editor", user, depth);
    default -> false;
};
```

- **Three kinds of step, as in Zanzibar:** a direct tuple, a userset that recurses into a group, and rewrites (`owner` implies `editor` implies `viewer`, and `viaParent` follows `parent` to the folder). In a real system the rewrites come from the schema, not a `switch`.
- **`MAX_DEPTH` bounds the walk.** `cyclicGroupsTerminateAndDeny` builds two groups that contain each other; without the bound, `check` would recurse until the stack overflowed. Returning `false` keeps the example small. A real system returns an error instead, so that "not allowed" and "couldn't decide" are distinguishable in logs and alerts.
- **Revocation is a delete.** `removingOneTupleRevokesEverythingDerivedFromIt` removes Bob from `group:eng`, and his access to `doc:plan`, which came through the group and the folder, is gone on the next check. Nothing per document had to change.
- **The scan is linear.** Every step loops over all tuples. Real stores index tuples by `(object, relation)` for forward checks and by subject for reverse lookups.

Run the tests:

```bash
cd code
./gradlew test --tests 'foundations.e011_authorization.*'
```

### Self-check

- What would `rbac` need as an extra parameter to express "editor of project Apollo only", and what data structure would back it?
- If `viaParent` were also applied to `owner`, what would change?
- Why must `check` return `false` (or an error), never `true`, when it hits `MAX_DEPTH`?

<details>
<summary>Answers</summary>

- A scope (the resource, or the project that contains it), with role assignments stored as `(user, role, scope)` triples instead of `user → roles`. The check becomes: some assignment for this user has a role granting the permission and a scope that contains the resource. That's a scoped RBAC, and the "contains" part is a relationship walk.
- The owner of a folder would become the owner of every document in it. That may be the product rule, or it may hand out delete rights nobody intended. It's the kind of change a schema review should catch, because one line changes access on every nested object.
- Fail closed. A check that gives up has not found a path, so it has no evidence for access. Returning `true` would let anyone who can create a deep or cyclic group structure grant themselves access.

</details>

## 5. Trade-offs and failure modes

**Checking the type, not the instance.** The most common real bug: the code checks "may this user read invoices?" and then loads the invoice by an ID from the URL. Every handler that takes a resource ID needs a check that uses that ID. Unguessable IDs (UUIDs) make enumeration harder but don't replace the check; IDs leak through logs, referrers and shared links.

**Filter, don't just check.** List endpoints are where object-level checks get lost. `GET /invoices` must return only what the caller may see. Loading everything and filtering in memory is slow and easy to get wrong. Better: put the authorization condition into the query (`WHERE company_id = :callerCompany`), ask the ReBAC system for the IDs the user can see, or use a policy engine's partial evaluation to produce a query filter.

**Check and act in one step.** Checking ownership with one query and then updating with another, by ID only, leaves a window in which the resource can change hands. Putting the condition into the write itself (`UPDATE … WHERE id = :id AND owner_id = :user`) makes the check and the action one atomic statement.

**403 or 404.** RFC 9110 says a server that wants to hide the existence of a forbidden resource may answer 404 instead of 403. For per-tenant data, 404 is usually right: a 403 confirms that invoice 1007 exists, which is itself a leak. For type-level denials ("you're not an admin") 403 is clearer. Entry 004 covers the status codes themselves.

**Stale decisions.** Roles or attributes cached in a token, or decisions cached in the PEP, keep granting access after it was revoked. Decide how long a revocation may take to apply, then make the token lifetime and caches match. For removals that matter (a fired employee, a removed collaborator) the answer is usually "immediately", which means checking against fresh data or revoking sessions.

**Policy in many places.** When every handler writes its own `if (user.role == ADMIN || invoice.ownerId == user.id)`, the rules drift and nobody can say what the policy is. Centralize the decision (one function, one module or one service) and keep the PEPs thin.

**An external PDP is a dependency on every request.** A separate authorization service (OPA as a sidecar, SpiceDB, OpenFGA) adds latency and a new way to fail. It must fail closed, and that means its outage is your outage. Caching, co-location and timeouts become part of the design.

**Admin and support access.** "Support staff can see any account" is a real requirement and a common hole. Model it explicitly (a role or relation, ideally time-limited, with audit logging), rather than as a bypass flag that skips the check.

**Testing authorization.** Functional tests usually log in as a user who *can* do the thing. Authorization bugs are found by testing as a user who *can't*: for every endpoint, a request as another tenant's user should fail. This is cheap to automate and catches most IDOR bugs.

## 6. In the real world

**Callwise.** Callwise is multi-tenant, and its whole authorization model is ownership: every row hangs off an assistant, and every assistant has one `owner_id` ([`schema.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/db/schema.ts)). There are no roles and no organizations. (The `role` enum in the schema is the speaker of a chat message, `user` or `assistant`, and has nothing to do with authorization.)

- [`src/proxy.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/proxy.ts) only checks authentication: logged-out visitors to `/dashboard`, `/assistants` and similar routes are redirected to the login page. That's coarse, route-level protection; it doesn't know which assistant is being requested.
- The object-level check lives in the data layer. `getOwnedAssistant` in [`src/lib/data/index.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/data/index.ts) selects the assistant `WHERE id = :id AND owner_id = :user` and calls `notFound()` when nothing matches. Another tenant's assistant and a non-existent one are indistinguishable: the 404 choice from §5.
- The ownership condition goes into the write itself. The settings and delete actions in [`src/lib/actions/assistants.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/actions/assistants.ts) use `.where(and(eq(assistants.id, id), eq(assistants.ownerId, uid)))` on the `UPDATE` and `DELETE`, so check and act are one statement.
- Deleting a document ([`documents/[docId]/route.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/app/api/assistants/%5Bid%5D/documents/%5BdocId%5D/route.ts)) checks a chain: the user owns the assistant, *and* the document belongs to that assistant (`documents.assistant_id = :id`). Without the second condition, an owner of any assistant could delete any document by ID. That chain, user → assistant → document, is a two-step relationship path written by hand in SQL, the same shape as a ReBAC check.
- The demo assistant can't be deleted, because `deleteAssistantAction` refuses when the target's slug is `northwind-demo`. That's a rule over a resource attribute, a small piece of ABAC.
- If Callwise later added team workspaces, ownership would move from a user to an organization, with memberships carrying a role (`owner`, `admin`, `member`). That's scoped RBAC, and the `getOwnedAssistant` condition would become "the user has a membership in the assistant's organization with a role that grants this action".

**A typical Spring Boot service.** Spring Security covers each model at a different layer. Request-level rules go in `authorizeHttpRequests(a -> a.requestMatchers("/admin/**").hasRole("ADMIN"))`, which is function-level RBAC (`hasRole("ADMIN")` checks for the authority `ROLE_ADMIN`). With `@EnableMethodSecurity`, `@PreAuthorize` takes SpEL expressions that can reference method arguments, such as `@PreAuthorize("#invoice.ownerId == authentication.name")`, which is ABAC at the method boundary, and `@PostAuthorize` can check the returned object. `hasPermission(#id, 'Invoice', 'read')` delegates to a `PermissionEvaluator` you implement, which is the natural place to call a policy engine or a ReBAC service. Spring Security also has an ACL module that stores per-object permission entries in database tables.

**Well-known systems.**
- **Kubernetes RBAC:** `Role` and `ClusterRole` list verbs on resource types; `RoleBinding` assigns them within a namespace, `ClusterRoleBinding` cluster-wide. Permissions are purely additive; there are no deny rules.
- **AWS IAM:** policies are allow and deny statements with optional `Condition` blocks. Default deny, an explicit deny overrides any allow, and conditions on tags (`aws:PrincipalTag/…`, `aws:ResourceTag/…`) are AWS's documented way to do ABAC.
- **GitHub:** repository roles (Read, Triage, Write, Maintain, Admin) assigned to users or teams per repository or inherited from the organization: RBAC scoped to a resource, with teams as groups.
- **Google Drive and other Google products:** Zanzibar, as described in §2.4. Open-source systems based on its paper include SpiceDB, OpenFGA (a CNCF project) and Ory Keto.
- **Policy engines:** Open Policy Agent (a CNCF graduated project) evaluates Rego policies; Cedar, open-sourced by AWS and used by Amazon Verified Permissions, is a policy language designed for RBAC and ABAC rules with automated analysis.

## 7. Interview Q&A

**Q:** What's the difference between authentication and authorization?
**A:** Authentication establishes who the caller is: a session, a token, a password check. Authorization decides what that identity may do: this action on this resource, in this context. They fail differently: an authentication failure is 401 (the server doesn't know who you are), an authorization failure is 403, or 404 when the server shouldn't reveal that the resource exists. Most access-control bugs in practice are authorization bugs on authenticated requests, such as reading another tenant's object by changing an ID.

**Q:** Compare RBAC, ABAC and ReBAC.
**A:** RBAC assigns users to roles and roles to permissions; it's simple and easy to audit, but permissions apply to resource types, so per-resource rules need scoped assignments or lead to role explosion. ABAC evaluates rules over attributes of the subject, resource, action and environment; it's the most expressive and handles context like time or MFA, but "who can access X" is hard to answer and attributes must be fresh. ReBAC stores relationships as tuples and derives access by graph traversal, which fits sharing, nesting and multi-tenant products and supports reverse queries, at the cost of maintaining a second copy of the relationships and making checks fast. Real systems often combine them.

**Q:** How do you prevent IDOR / BOLA in an API?
**A:** Make every handler that takes a resource identifier check access to that specific resource on the server, deny by default, and centralize the decision so no handler writes its own rule. Where possible, put the authorization condition into the query itself, for example `WHERE id = :id AND tenant_id = :caller_tenant`, so the check can't be skipped and is atomic with the read or write. Return 404 for resources outside the caller's tenant so their existence isn't revealed. Test it with requests from a second tenant's user against every endpoint, because ordinary functional tests never try that.

**Q:** How does a Zanzibar-style system handle a user losing access right before new content is added?
**A:** That's the "new enemy" problem: if the check after the content change reads a stale replica that still has the old ACL, the removed user sees the new content. Zanzibar returns a consistency token (a "zookie") when content changes; the application stores it with the content and passes it with later checks, and Zanzibar evaluates those checks at a snapshot at least that recent. So the ACL change that preceded the content change is always visible to checks on that content, without forcing every check to read the latest data.

**Q:** Your roles live in the JWT. A user is demoted from admin. What happens and what do you do?
**A:** The token still says admin until it expires, so the user keeps admin rights for the rest of its lifetime. Options: keep access tokens short-lived so the window is small; look up roles from the database (or a cache with a short TTL) instead of trusting the claim; or revoke sessions on security-relevant changes, for example with a per-user session version that every request checks. For high-impact roles, the usual answer is to check fresh data, because the cost of one lookup is small compared with an admin who can't be removed.

## 8. References

- NIST SP 800-162, *Guide to Attribute Based Access Control (ABAC) Definition and Considerations* (Hu et al., 2014). https://doi.org/10.6028/NIST.SP.800-162
- NIST, *Role Based Access Control* project page: the NIST RBAC model, history and the ANSI INCITS 359 standard. https://csrc.nist.gov/projects/role-based-access-control
- R. Sandhu, E. Coyne, H. Feinstein, C. Youman, *Role-Based Access Control Models*, IEEE Computer 29(2), 1996.
- D. Ferraiolo, R. Kuhn, *Role-Based Access Controls*, 15th National Computer Security Conference, 1992.
- R. Pang et al., *Zanzibar: Google's Consistent, Global Authorization System*, USENIX ATC 2019. https://www.usenix.org/conference/atc19/presentation/pang
- OASIS, *eXtensible Access Control Markup Language (XACML) Version 3.0*: PEP, PDP, PIP, PAP and combining algorithms. https://docs.oasis-open.org/xacml/3.0/xacml-3.0-core-spec-os-en.html
- OWASP, *Authorization Cheat Sheet*. https://cheatsheetseries.owasp.org/cheatsheets/Authorization_Cheat_Sheet.html
- OWASP, *API Security Top 10 (2023)*: API1 Broken Object Level Authorization, API5 Broken Function Level Authorization. https://owasp.org/API-Security/editions/2023/en/0x11-t10/
- OWASP, *Top 10 (2021)*: A01 Broken Access Control. https://owasp.org/Top10/A01_2021-Broken_Access_Control/
- RFC 9110, *HTTP Semantics*, §15.5.4 (403 Forbidden) and §15.5.5 (404 Not Found). https://www.rfc-editor.org/rfc/rfc9110
- Kubernetes documentation, *Using RBAC Authorization*. https://kubernetes.io/docs/reference/access-authn-authz/rbac/
- AWS IAM User Guide, *Policy evaluation logic* and *What is ABAC for AWS?*. https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_evaluation-logic.html
- Spring Security reference, *Authorization*: `authorizeHttpRequests`, method security, `PermissionEvaluator`. https://docs.spring.io/spring-security/reference/servlet/authorization/index.html
- SpiceDB documentation, *Schema language*. https://authzed.com/docs/spicedb/concepts/schema
- OpenFGA documentation, *Concepts*. https://openfga.dev/docs/concepts
- Open Policy Agent documentation. https://www.openpolicyagent.org/docs/latest/
- Cedar policy language. https://www.cedarpolicy.com/
