# 021 · Configuration management: environments, secrets, 12-factor

> **One-line summary:** Configuration is everything that differs between deployments of the same code (database addresses, credentials, timeouts, feature switches); managing it well means building one artifact, injecting configuration from outside at release time, validating it into a typed object once at startup, and treating the secret subset with stricter rules for storage, exposure and rotation.
> **Track:** BE · **Prerequisites:** [001 · Request → response lifecycle](../001-request-response-lifecycle/), [009 · Authentication](../009-authentication/), [015 · Layered architecture](../015-layered-architecture/), [019 · Error handling](../019-error-handling/)

## 1. The problem

A team's order service starts life like this:

```java
static final String DB_URL  = "jdbc:postgresql://localhost:5432/orders";
static final String PSP_KEY = "sk_live_51Hx…";          // payment provider key
static final int    TIMEOUT_MS = 2000;
```

Then it has to run somewhere other than one laptop, and each constant fails differently:

1. **Every environment needs a different build.** Staging needs a different `DB_URL`, so someone edits the constant, builds, and deploys. The artifact that was tested in staging is not the artifact that runs in production; they differ by a hand edit.
2. **The key is now public to everyone with repository access, forever.** Deleting the line in a later commit doesn't help: the value is still in the history, in every clone, in CI caches and in forks. The only real fix is to revoke the key at the provider and issue a new one.
3. **Wrong-environment accidents.** A developer runs the service locally with the production build's constants and writes test orders into the production database. Nothing in the code could tell the difference.
4. **Tuning needs a release.** Production latency rises, and the obvious mitigation, raising the timeout, takes a code change, a review and a full deploy.
5. **Failures surface late.** When the values do move into environment variables, the first version reads them with `System.getenv("TIMEOUT_MS")` wherever they're needed. A typo in the variable's name is discovered at 3 a.m., on the first request that reaches that line, as a `NullPointerException` or a `NumberFormatException`.

Each failure comes from mixing two things that change at different rates and have different owners: the **code**, which changes by commit and review, and the **configuration**, which changes by environment and by operational need.

## 2. From first principles

### 2.1 What counts as configuration

The Twelve-Factor App methodology (factor III, *Config*) gives the working definition: an app's configuration is everything that is likely to **vary between deploys** (developer machines, staging, production, each customer's installation). That draws a sharp line:

| Configuration (varies per deploy) | Not configuration (same in every deploy) |
|---|---|
| Database and cache addresses | Route table, which handler serves `/orders` |
| Credentials: API keys, database passwords, signing keys | Dependency wiring: which class implements `OrderRepository` |
| Hostnames of other services | Business rules: "an order needs at least one item" |
| Timeouts, pool sizes, rate limits | Error-to-status mappings (entry 019) |
| Which optional integrations are switched on | Library versions |

The right-hand column belongs in code and goes through review. Moving it into a configuration file doesn't make the system more flexible; it makes behaviour depend on a file that tests may not see.

The same document proposes a useful test: could the codebase be published as open source right now without exposing any credential? If not, configuration is still in the code.

There's also a third category that is easy to confuse with configuration: **runtime data that operators change while the system runs**, such as feature-flag percentages or a per-tenant plan limit. Those live in a database or a flag service, change without a deploy, and need their own audit trail. Configuration in this entry's sense is fixed for the lifetime of a process.

### 2.2 Build once, configure per environment

Twelve-factor's factor V (*Build, release, run*) splits delivery into three stages:

- **Build** turns a commit into an executable artifact: a JAR, a container image. It contains no environment-specific values.
- **Release** combines one build with one environment's configuration. A release is immutable and identifiable ("release 142 = image `sha256:ab…` + production config v37"), so it can be rolled back as a unit.
- **Run** starts processes from a release.

The consequence is **artifact promotion**: the image that passed staging is byte-for-byte the image that runs in production; only the injected configuration differs. Any difference in behaviour between the two environments is then, by construction, a difference in configuration, which narrows the search when something works in one and not the other.

A build that needs real secrets breaks this model: the secret is baked into the artifact (and its cache layers), and every environment has to be built separately. A good test is to build with every secret variable empty. If the build fails, some code is reading configuration at build time that it should read at run time.

### 2.3 Where values come from

Configuration reaches a process through a few channels, usually layered so a more specific source overrides a more general one:

```text
defaults in code  <  config file in the artifact  <  environment-specific file  <  environment variables  <  command-line flags
(lowest precedence)                                                                                       (highest precedence)
```

**Environment variables** are the channel twelve-factor recommends. Every language and every platform (systemd, Docker, Kubernetes, Heroku-style PaaS, CI runners) can set them; they're per-process; they don't live in the repository. Their limits are real, though:

- They're **flat strings**. Types, lists and nesting are encoded by convention (`PORT=8080`, `ALLOWED_ORIGINS=a.com,b.com`), and parsing is the application's job.
- They're **inherited**. Every child process (a shell-out to `git`, an image converter) receives the full environment, secrets included, unless the parent removes them.
- They're **readable on the host** by the same user and by root (on Linux through `/proc/<pid>/environ`), and they tend to appear in crash dumps, "print the environment" debug endpoints and support bundles.

**Mounted files** are the usual alternative for secrets: an orchestrator writes each secret to a file in a memory-backed volume, and the application reads the file. They aren't inherited by child processes, can carry structured content (a certificate chain), and can be updated in place without restarting the container.

**A configuration or secrets service** (HashiCorp Vault, AWS Secrets Manager, Google Secret Manager, Azure Key Vault) is called at startup or on demand. It adds access control per secret, an audit log of every read, and managed rotation, at the cost of a network dependency during startup.

Whatever the channels, precedence must be **explicit and documented**. "Why is the timeout 30 seconds when the file says 5?" should be answerable by reading one page, not by debugging the loader.

### 2.4 Load once, validate, type

Reading `System.getenv` at the point of use spreads three decisions across the codebase: which keys exist, what type each one is, and what happens when one is missing. Collect them in one place instead:

1. **Read every key at startup**, into one typed object (`AppConfig`). The rest of the code receives that object (or the part it needs) through its constructor, never the raw environment. This is the same dependency-direction rule as entry 015: inner layers don't know where values came from.
2. **Parse into real types.** A timeout is a `Duration`, a URL is a `URI`, a port is an `int` in `1..65535`. Parsing at startup turns a malformed value into a startup failure instead of a request failure.
3. **Fail fast and fail completely.** If anything is wrong, refuse to start and list **every** problem, not only the first. A deploy that fails on `DATABASE_URL`, gets fixed, and then fails on `API_KEY` costs two rollout cycles. The orchestrator keeps the previous release running while the new one refuses to become healthy, which is the safe outcome.
4. **Decide defaults deliberately.** A default is right when one value is correct in every environment (`PORT=8080` inside a container, a 5-second timeout). Values that *identify an environment* (database URLs, other services' hostnames, credentials) should have **no default**. A default database URL is how a developer's laptop, missing one variable, quietly connects to whatever the default points at.
5. **Treat empty as missing.** `API_KEY=` almost always means a template line someone didn't fill in, not a deliberately empty key.

### 2.5 Secrets are configuration with extra rules

A secret is a configuration value whose disclosure lets someone act as the system: database passwords, API keys, token-signing keys, webhook verification tokens, and connection strings that embed a password. Everything in §2.4 applies, plus:

**Never in version control.** Commit a template instead (`.env.example` with placeholders) and ignore the real files (`.env*` in `.gitignore`). Because history is permanent and copied, a committed secret must be treated as leaked: revoke and rotate it, then clean the history if you want to, not the other way round. Repository hosts run secret scanning that detects many providers' key formats on push; it's a backstop, not a process.

**Minimal exposure.** Each process gets only the secrets it uses. The values are never logged, never echoed in error messages (including "invalid value: `<value>`", because a secret pasted into the wrong variable then lands in the log), and never returned by health or debug endpoints. In code, a wrapper type whose `toString()` prints a mask removes the most common leak path: logging an object that happens to contain a secret.

**Rotation is a normal operation, not an emergency procedure.** Keys leak, people leave, and providers expire credentials. A secret you can't rotate without an outage will be rotated during one. Rotation without downtime needs an **overlap window** in which both the old and the new value are accepted:

```text
1. issue new key           (provider accepts old + new)
2. deploy consumers with the new key
3. verify traffic uses the new key
4. revoke the old key
```

For keys the service *verifies* rather than *presents*, such as a JWT signing key, the overlap is built into the verifier: it accepts a small set of keys, and each token names the key that signed it (the JWS `kid` header, RFC 7515 §4.1.4). New tokens are signed with the new key while tokens signed with the old one stay valid until they expire. A verifier that accepts exactly one key turns every rotation into "everyone is signed out".

**Prefer credentials that don't need storing.** On cloud platforms, a workload can often prove its identity to the provider (workload identity, OIDC federation from CI) and receive short-lived credentials, so there is no long-lived key to store, leak or rotate. Secret managers can similarly issue **dynamic** database credentials that expire after hours.

### 2.6 Environments: same code, different values

A typical chain is local development → CI → staging → production, sometimes with per-branch preview deployments. Twelve-factor's factor X (*Dev/prod parity*) asks that they stay as similar as possible: same backing services (Postgres locally, not an in-memory substitute), same artifact, short time between writing code and running it in production.

Two rules keep environments from drifting apart:

- **Differences are values, not branches.** `if (env.equals("production")) { … }` in code means production runs a path that no other environment exercises. Replace it with a specific, named setting (`EMAIL_DELIVERY=smtp` versus `log`) that staging can also set to the production value.
- **Prefer independent settings to named bundles.** Twelve-factor makes the same point: grouping settings into named environments (`dev`, `staging`, `prod`) multiplies as deployments are added (`staging-eu`, `prod-customer-x`), whereas each independent variable is set per deployment and scales without new names. Profiles are fine for grouping *defaults*; the values that differ should still be individually overridable.

### 2.7 Changing configuration

A configuration change alters production behaviour just as a code change does, so it deserves the same controls: who changed what, when, reviewed by whom, and how to roll it back. Two delivery models:

- **Restart to apply.** The process reads configuration once; a change means a new release and a rolling restart. Simple, consistent (no process runs with half-applied settings), and rollouts can be gradual. Most platforms work this way: a changed variable takes effect only on new deployments.
- **Reload in place.** The process watches a file or a config service and applies changes live. Faster, but every component must handle a value changing mid-flight (a pool resized while connections are borrowed), and a bad value reaches every instance at once unless the rollout is staged.

Restart-to-apply is the better default. Values that genuinely need to change without a deploy are usually runtime data (§2.1) and belong in a flag service with its own gradual rollout.

### Self-check

- A team bakes `application-prod.properties`, including the database password, into the production image, and a second image with `application-staging.properties` for staging. Name two problems.
- Why should a missing `DATABASE_URL` stop startup instead of falling back to `localhost`?
- Your service verifies JWTs with one HMAC secret. What happens to signed-in users when you rotate it, and what change avoids that?

<details>
<summary>Answers</summary>

- The production password is now in an artifact, its layers and every registry it's pushed to, readable by anyone who can pull the image. And staging no longer tests the production artifact: the two images differ, so "it worked in staging" says less. Inject the values at release time instead and promote one image.
- A fallback that identifies an environment can be right on one machine and dangerously wrong on another. Failing fast makes the omission visible at deploy time, while the previous release is still serving; a fallback makes it visible later, as data written to the wrong place or a mysterious connection error.
- Every existing token fails verification, so everyone is signed out at once. Accept a set of keys, identify the signing key in each token (`kid`), sign new tokens with the new key, and remove the old key only after the longest-lived token signed with it has expired.

</details>

## 3. Diagram

Build once, then promote the same artifact, combined with each environment's configuration:

```mermaid
flowchart LR
    C["commit abc123"] --> B["build: image sha256:ab..."]
    B --> RS["release: image + staging config"]
    B --> RP["release: image + production config"]
    SC[("staging config and secrets")] --> RS
    PC[("production config and secrets")] --> RP
    RS --> S["staging processes"]
    RP --> P["production processes"]
```

Inside each process, configuration flows through one loader before any request is served:

```mermaid
sequenceDiagram
    participant O as Orchestrator
    participant L as Config loader
    participant A as Application
    O->>L: start process (env vars, mounted secret files)
    L->>L: apply precedence, parse types, validate all keys
    alt any problem
        L-->>O: exit non-zero, list every problem (no values)
        Note over O: previous release keeps serving
    else all valid
        L->>A: typed AppConfig (secrets wrapped)
        A-->>O: readiness probe passes
    end
```

## 4. Code

[`AppConfig.java`](../../code/src/main/java/foundations/e021_configuration/AppConfig.java) is the loader of §2.4, without a framework. It reads a `Map<String, String>` (in production, `System.getenv()`), and returns a typed record or throws one exception listing every problem.

```java
Secret db = read(env, "DATABASE_URL", null, AppConfig::postgresUrl, problems);    // required, no default
Integer port = read(env, "PORT", "8080", Integer::valueOf, problems);            // safe default
Duration timeout = read(env, "HTTP_TIMEOUT", "PT5S", Duration::parse, problems);
Secret key = read(env, "API_KEY", null, Secret::new, problems);
if (port != null && (port < 1 || port > 65535)) problems.add("PORT must be between 1 and 65535");
if (!problems.isEmpty()) throw new ConfigException(problems);
```

Points worth noticing:

- **`read` collects instead of throwing.** Each key's problem is added to a list and parsing continues, so one run reports everything wrong with the environment.
- **Error messages name the key, never the value**, and don't include the parser's own message (`e.getMessage()`), because `URI.create` and `Integer.valueOf` quote their input. If someone pastes an API key into `DATABASE_URL`, the log says "`DATABASE_URL` has an invalid value", not the key.
- **`Secret` overrides `toString()`.** Records generate a `toString()` that prints every component, so logging the whole `AppConfig` would print the API key. Wrapping secrets makes the generated output safe: `AppConfig[databaseUrl=Secret[****], port=8080, …]`. The database URL is a `Secret` too, because it embeds the password.
- **The phone integration keeps only a boolean.** Its token is optional; its presence switches the feature on. Nothing else in this example needs the value, so the config object doesn't carry it.
- **`load` takes a `Map`**, not the process environment directly, so the test passes any environment it likes without mutating global state.

[`AppConfigTest.java`](../../code/src/test/java/foundations/e021_configuration/AppConfigTest.java) checks the defaults, that four different problems come back in one exception, the port range, the integration switch, and that neither the database password nor the API key appears in `toString()` or in an error message.

### Self-check

- What would the first test print in a log if `Secret` were a plain `String`?
- `HTTP_TIMEOUT=5s` is rejected. Is that the right behaviour, and what would you change for operators?
- Why is "blank counts as missing" applied to the defaults too, so that `PORT=` gives `8080` rather than an error?

<details>
<summary>Answers</summary>

- The record's generated `toString()` would include `apiKey=sk-live-abc123` and the full database URL with `hunter2`. Any `log.info("config: {}", config)` at startup would write both to the log pipeline.
- Rejecting it is right: guessing units is how a timeout becomes 5 milliseconds. But ISO-8601 (`PT5S`) is unfriendly; either accept a documented suffix format (Spring Boot, for example, accepts `5s` for `Duration` properties) or name the unit in the key (`HTTP_TIMEOUT_MS=5000`). The point is one unambiguous, documented format.
- Template files and deployment manifests often contain the key with an empty value. For an optional key the empty value expresses "not set", so the default applies; for a required key it's still an error. Treating empty as a real value would make `PORT=` fail to parse, which is surprising for a key that has a default.

</details>

## 5. Trade-offs and failure modes

**Environment variables versus mounted files.** Variables are universal and simple, and fine for non-secret settings and for small deployments' secrets. Files avoid inheritance by child processes, can be rotated without a restart, and are what most orchestrators offer for secrets. A common split: settings in variables, secrets in files or fetched from a secret manager.

**A secret manager versus platform variables.** A manager adds per-secret access policies, audit logs and automated rotation, and is worth it once there are several services or compliance requirements. It also adds a startup dependency: if the manager is unreachable, new instances can't start, so cache carefully and decide what happens on failure. A hosting platform's encrypted environment variables are a reasonable start for a single application.

**Validation at startup versus lazily at use.** Startup validation catches problems at deploy time. Lazy reading lets a process start when an unrelated integration isn't configured, and lets a build run without secrets. A middle path: validate everything required at startup, and give each *optional* integration an explicit "configured or not" switch, checked where it's used.

**Kubernetes Secrets aren't encrypted by default.** Their values are base64-encoded, which is an encoding, not encryption; by default the API server stores them in etcd without encryption unless encryption at rest is configured, and anyone allowed to create pods in a namespace can mount that namespace's Secrets. Treat them as a delivery mechanism with access control, not a vault.

**How it fails in production:**

- **Secrets in the repository**, including in "temporary" test files, notebooks and CI logs that print the environment.
- **Secrets in logs**: a startup line that logs the whole configuration object, an HTTP client logging request headers, an exception message quoting a connection string.
- **Default that identifies an environment**: a missing variable falls back to a shared database or a production hostname.
- **Configuration drift**: staging was changed by hand during an incident and never reverted; it no longer resembles production, and tests there stop predicting anything.
- **Rotation outage**: a key is revoked before every consumer has the new one, or a verifier accepts only one key.
- **Changed but not applied**: a variable is edited on the platform, but running processes still hold the old value until the next deployment, and nobody redeploys.
- **Build-time configuration**: a value read during the build (common in frontend bundlers, which inline environment variables into JavaScript) is fixed in the artifact; changing it at run time does nothing, and a secret inlined that way is shipped to every browser.

## 6. In the real world

- **Spring Boot** implements §2.3 as *externalized configuration*: an ordered list of property sources in which, among others, command-line arguments override operating-system environment variables, which override `application.properties` files, with profile-specific files (`application-prod.properties`) overriding the default file. Its relaxed binding maps environment variables to property names by upper-casing and replacing dots with underscores, so `SPRING_DATASOURCE_URL` sets `spring.datasource.url`. A `@ConfigurationProperties` record annotated with `@Validated` is the framework version of `AppConfig`: typed binding, Bean Validation constraints, and a startup failure listing the violations.
- **Kubernetes** separates `ConfigMap` (non-secret settings) from `Secret`; both can be exposed as environment variables or as files in a volume, and files from a mounted volume are eventually updated in place when the object changes (not for `subPath` mounts), while environment variables are fixed for the container's lifetime.
- **[Callwise](https://github.com/sanjaysathyarapu/callwise)** follows several of these rules:
  - **Secrets stay out of the repository.** The [`.gitignore`](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/.gitignore#L34-L36) excludes `.env*` except `.env.example`, which documents the four variables with placeholder values.
  - **The build needs no secrets.** The [database client](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/lib/db/index.ts#L5-L17) reads `DATABASE_URL` on first use rather than at import time, so `next build` succeeds with the variables empty, and [CI builds](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/.github/workflows/ci.yml#L43-L51) with placeholder values only (§2.2). The cost is the trade-off in §5: a missing or wrong value is found on the first request that needs it, not at startup.
  - **Only booleans leave the process.** [`configStatus`](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/lib/config.ts#L10-L21) reports which integrations are configured, as booleans, because `/api/health` exposes it publicly. It's the TypeScript counterpart of `phoneEnabled` in §4, and it is what makes the late discovery above visible: the health endpoint shows `db`, `openai` and `auth` before a user hits them.
  - **A credential as a feature switch.** The phone line is on only when `TWILIO_AUTH_TOKEN` is set; the [webhook](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/src/app/api/twilio/voice/route.ts#L17-L18) answers `503` without it.
  - **Changes apply on redeploy, and one rotation has no overlap.** The [runbook](https://github.com/sanjaysathyarapu/callwise/blob/58bfbbe80fa13dea4544498c82788db9ab90b1ca/docs/RUNBOOK.md#rotate-secrets) notes that the host applies a changed variable only to new deployments (§2.7), uses the provider's secondary token for an overlapping Twilio rotation, and warns that changing `AUTH_SECRET` signs everyone out, which is the single-key verifier of §2.5.

## 7. Interview Q&A

**Q:** What is the twelve-factor approach to configuration?
**A:** Configuration is everything that varies between deploys, and it is kept strictly separate from code, typically in environment variables. One build artifact is combined with each environment's configuration into an immutable release, so the artifact tested in staging is the one that runs in production. A practical test is whether the codebase could be made public without exposing credentials. Internal settings that are the same everywhere, like routing and wiring, stay in code.

**Q:** How do you handle secrets in a backend service?
**A:** Keep them out of version control and out of build artifacts; inject them at run time from the platform or a secret manager, preferably as files or fetched values rather than inherited environment variables. Give each service only the secrets it needs, wrap them in types that don't print, and never log them or echo them in errors. Plan rotation from the start with an overlap window, and where the platform supports it, replace long-lived keys with short-lived credentials obtained through workload identity.

**Q:** A secret was committed and pushed. What do you do?
**A:** Treat it as compromised: revoke it at the provider and issue a new one, deploy the new value, and check the provider's logs for use of the old one. Rewriting history afterwards limits further spread but doesn't undo copies already made in clones, forks and CI caches, so rotation comes first. Then fix the cause, for example a missing `.gitignore` entry or a test fixture with real credentials, and enable push-time secret scanning.

**Q:** Should a service fail to start when configuration is invalid?
**A:** Yes, for anything it needs to function. Validating and parsing all configuration at startup turns a bad value into a failed deploy, which the orchestrator handles by keeping the previous release running, instead of a runtime error on some later request. It should report every problem at once, naming keys but not values. Optional integrations are the exception: they get an explicit enabled/disabled state so the service can start without them.

**Q:** How do you rotate a token-signing key without logging everyone out?
**A:** Let the verifier accept a small set of keys and have each token identify its signing key, as JWS does with the `kid` header. Add the new key to the verifier everywhere, then switch signing to it; tokens signed with the old key keep verifying. Once the longest token lifetime has passed, remove the old key.

## 8. References

- The Twelve-Factor App: [III. Config](https://12factor.net/config), [V. Build, release, run](https://12factor.net/build-release-run), [X. Dev/prod parity](https://12factor.net/dev-prod-parity).
- [RFC 7515](https://www.rfc-editor.org/rfc/rfc7515.html): *JSON Web Signature (JWS)*, §4.1.4 (the `kid` header parameter).
- Spring Boot reference: [Externalized Configuration](https://docs.spring.io/spring-boot/reference/features/external-config.html) (property source order, relaxed binding, `@ConfigurationProperties` validation).
- Kubernetes documentation: [Secrets](https://kubernetes.io/docs/concepts/configuration/secret/), [ConfigMaps](https://kubernetes.io/docs/concepts/configuration/configmap/).
- OWASP Cheat Sheet Series: [Secrets Management](https://cheatsheetseries.owasp.org/cheatsheets/Secrets_Management_Cheat_Sheet.html).
- GitHub Docs: [Secret scanning](https://docs.github.com/en/code-security/secret-scanning).
- Java SE 21 API: [`System.getenv()`](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/System.html#getenv()), [`Duration.parse`](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/time/Duration.html#parse(java.lang.CharSequence)).
