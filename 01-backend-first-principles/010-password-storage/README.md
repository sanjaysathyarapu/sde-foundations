# 010 · Password storage: hashing, salting, slow hashes

> **One-line summary:** A server should never be able to recover a user's password, only check a guess against it, so it stores the output of a deliberately slow, salted, one-way function (Argon2id, scrypt, bcrypt or PBKDF2) together with the parameters that produced it, which makes every guess against a leaked database expensive.
> **Track:** BE · **Prerequisites:** [008 · Validation and transformation](../008-validation/), [009 · Authentication](../009-authentication/)

## 1. The problem

Entry 009 started after the login: how a request proves it belongs to user 42. This entry is about the login step itself, and specifically about what the server keeps so it can check a password later. Assume the database leaks. It happens through SQL injection, a stolen backup, a misconfigured bucket or an insider, and the design question is what the attacker can do next. Four ways to get it wrong:

1. **Plaintext.** The `users` table has a `password` column holding `hunter2`. The dump is the list of passwords. Because people reuse passwords, it's also a list of working logins for email, banking and every other site those users signed up to. Replaying leaked pairs elsewhere is called *credential stuffing*.
2. **Encryption.** The column holds `AES(key, password)`. The key sits on the same servers, so whoever got the database probably got the key, and then this is case 1. Even if they didn't, anyone with access to the key (operators, a later attacker) can read every password. Encryption is reversible by design, and reversibility is exactly what you don't want.
3. **Fast, unsalted hash.** The column holds `SHA-256(password)`. It can't be reversed directly, but it can be guessed: hash every word in a large wordlist and look for matches. Identical passwords give identical hashes, so the attacker can sort the dump and immediately see that 3,000 users share one value, crack it once, and also look it up in tables computed years before the breach.
4. **Salted, but fast.** The column holds `SHA-256(salt + password)` with a random salt per user. The precomputed tables are now useless, but SHA-256 was designed to be fast, and graphics cards compute it at rates measured in billions per second. Every short or common password still falls quickly.

Bug 1 stores the secret. Bug 2 stores something that turns back into the secret. Bug 3 lets one guess test every account at once. Bug 4 makes each guess cheap. A correct design fixes all four.

## 2. From first principles

### 2.1 Verify, don't recover

A login only needs to answer one question: is the submitted password the same one the user chose? That doesn't require knowing the password. It's enough to store `f(password)` for a function `f` with two properties:

- **Deterministic:** the same input always gives the same output, so `f(guess) == stored` means the guess is right.
- **One-way (preimage resistant):** given the output, there's no shortcut to an input that produces it. The only way in is to guess inputs and compute `f` on each one.

A cryptographic hash function such as SHA-256 has both. So the real threat model isn't "reverse the hash". It's an **offline guessing attack**: the attacker has the stored values on their own hardware, no rate limit, no lockout and no logs, and tries candidate passwords as fast as their hardware allows. Candidates come from leaked-password lists, dictionaries, and rules that mutate them (`Password` → `P@ssw0rd2026!`). Human-chosen passwords are concentrated in a small part of the possible space, so this works well.

Everything that follows makes that attack cost more, along two axes: how much one guess costs, and how many accounts one guess can test.

There are two different attacks, and different defenses for each:

| | Online attack | Offline attack |
|---|---|---|
| Where | Against your login endpoint | Against a stolen copy of your database |
| Limited by | Your rate limits, lockouts, CAPTCHAs, monitoring | Only the attacker's hardware and `f`'s cost |
| Defense | Throttling and MFA (entry 009 §5) | The storage scheme in this entry |

Rate limiting does nothing once the hashes are on someone else's machine. Slow hashing does little for online guessing, which is already slow because it goes through your network. You need both.

### 2.2 Salt: one guess, one account

A **salt** is a random value generated per password at the moment it's set, stored in clear next to the hash, and fed into the hash: `stored = f(salt, password)`.

What it buys:

- **Equal passwords no longer look equal.** Two users with `hunter2` have different salts and therefore different hashes. The dump no longer shows which passwords are popular.
- **Precomputation dies.** A *rainbow table* is a time-memory trade-off (Hellman 1980, refined by Oechslin 2003) that precomputes hash chains so that inverting an unsalted hash becomes a table lookup. A table built for unsalted SHA-256 is useless against `SHA-256(salt + password)`, and building one per possible 128-bit salt is impossible.
- **No batch guessing.** Without salt, the attacker hashes a guess once and compares it against every row. With salt, each guess must be recomputed for each user's salt, so attacking N users costs N times as much.

What it doesn't buy: it doesn't make a single targeted account harder to crack. If the attacker only wants the CEO's password, the salt is right there in the row, and they guess against it as fast as the hash allows. That's why salt alone (bug 4) isn't enough.

Requirements: generate it with a cryptographically secure random number generator (`SecureRandom`), make it unique per password (a new one on every password change, not one per user forever, and never one global value), and make it long enough that collisions don't happen. NIST SP 800-63B requires at least 32 bits; libraries typically use 128 bits (16 bytes), as the code in §4 does. A salt isn't a secret. Hiding it adds nothing that a properly chosen salt doesn't already give.

### 2.3 Slow on purpose: the work factor

The fix for bug 4 is to make `f` expensive, by a tunable amount. The defender computes `f` once per login. The attacker computes it once per guess, and needs millions or billions of guesses. Multiplying the cost of `f` by 100,000 makes a login slower by a fraction of a second and the attack 100,000 times more expensive.

This is called **key stretching**, and the dial is the **work factor** (cost, iteration count). The simplest construction is iteration: apply a keyed hash many times. **PBKDF2** (RFC 8018) does exactly that:

```text
U1 = HMAC(password, salt || 00000001)
U2 = HMAC(password, U1)
...
Uc = HMAC(password, U(c-1))
output block = U1 xor U2 xor ... xor Uc        (c = iteration count)
```

With `c = 600,000`, one guess costs 600,000 HMAC-SHA256 computations instead of one. On the machine that generated this entry, a single PBKDF2-HMAC-SHA256 hash at 600,000 iterations took about 150 ms in the JDK's implementation. Your hardware will differ, which is why the work factor is something you measure and tune, not a constant you copy.

Two properties make a work factor practical:

- **It's stored with the hash.** The stored string records the algorithm and its parameters, for example `pbkdf2_sha256$600000$<salt>$<hash>` or bcrypt's `$2b$10$<22-char salt><31-char hash>`. Verification reads the parameters from the string, so you can raise the cost for new hashes without breaking old ones.
- **It's raised over time.** Hardware gets faster, so a cost that was fine years ago is cheap now. When a user logs in successfully, you briefly have their plaintext password: check whether the stored hash uses an outdated algorithm or cost, and if so, rehash and save. This is called *rehash on login* or *opportunistic upgrade*.

### 2.4 Memory-hard functions

PBKDF2 has a weakness: iterating HMAC needs almost no memory. A GPU or a custom chip (ASIC) can run thousands of PBKDF2 instances in parallel, each needing only a few hundred bytes of state, so the attacker's hardware is far more efficient per guess than your server CPU.

**Memory-hard** functions close that gap by requiring a large block of memory per evaluation, with access patterns that can't be shortcut by recomputing instead of storing. Memory is expensive per parallel unit, so a GPU that could run thousands of PBKDF2 guesses at once can run far fewer of these.

| Algorithm | Year | Cost parameters | Notes |
|---|---|---|---|
| **PBKDF2** (RFC 8018) | 2000 | iterations, underlying HMAC | No memory cost. Approved in FIPS-140 environments, which is often why it's chosen. |
| **bcrypt** (Provos and Mazières) | 1999 | cost = log2 of the number of key-setup rounds | Uses about 4 KB, which is small but already awkward for GPUs. Only the first 72 bytes of the password are used. |
| **scrypt** (Percival, RFC 7914) | 2009 | N (CPU/memory cost), r (block size), p (parallelism) | Memory-hard. |
| **Argon2** (RFC 9106) | 2015 | memory (KiB), iterations, parallelism | Winner of the Password Hashing Competition. **Argon2id** mixes the data-independent Argon2i (resists side channels) and the data-dependent Argon2d (resists GPU trade-offs), and is the variant to use. |

OWASP's Password Storage Cheat Sheet gives current minimum settings; use them as a floor and tune upward on your own hardware:

- **Argon2id:** 19 MiB of memory, 2 iterations, parallelism 1 (or a configuration with more memory and fewer iterations, from the table in the cheat sheet).
- **scrypt:** N = 2^17, r = 8, p = 1.
- **bcrypt:** cost 10 or more, and mind the 72-byte input limit.
- **PBKDF2:** 600,000 iterations with HMAC-SHA256 (210,000 with HMAC-SHA512), when FIPS-140 compliance is required.

**bcrypt's 72-byte limit** deserves a note. The algorithm feeds the password into the Blowfish key schedule, which accepts at most 72 bytes, and most implementations silently ignore the rest. A user whose password is a long passphrase shares the hash of its first 72 bytes with anything else that starts the same way. UTF-8 matters here: 72 bytes can be as few as 18 four-byte characters. The options are to cap passwords at 72 bytes, pre-hash (with care: a raw SHA-256 digest can contain zero bytes that some bcrypt implementations treat as the end of the string, so base64-encode it first), or choose Argon2id.

### 2.5 Pepper: a secret outside the database

A **pepper** is a secret key, the same for all users, stored outside the database (in a secrets manager or a hardware security module). It's mixed in so that a database dump alone isn't enough to start guessing. OWASP describes two ways: hash the password with HMAC under the pepper before the slow hash, or encrypt the final hash with the pepper.

It helps only in the scenario where the attacker gets the database but not the application's secrets (SQL injection is the classic case). The cost is operational: if the pepper is lost, no one can log in, and rotating it needs either every user to log in again or a scheme that keeps old peppers around. It's an extra layer on top of a proper slow hash, never a substitute.

### 2.6 What the password itself should look like

Storage protects passwords after a breach; policy decides how guessable they are in the first place. NIST SP 800-63B (revision 4, 2025) is the reference most teams cite. Its main requirements for passwords:

- **Length is what counts.** At least 15 characters when the password is the only factor, at least 8 when it's part of multi-factor authentication, and allow at least 64.
- **No composition rules.** Don't require "one uppercase, one digit, one symbol". Users satisfy them predictably (`Password1!`), so they add little real unpredictability.
- **No forced periodic changes.** Require a change only when there's evidence of compromise. Scheduled rotation produces `Summer2026` → `Autumn2026`.
- **Check against known-bad lists.** Reject passwords found in breach corpora, dictionary words, and context-specific ones such as the service name. Have I Been Pwned's Pwned Passwords API does this without revealing the password: send the first 5 hex characters of its SHA-1 hash, get back every suffix with that prefix, and compare locally (k-anonymity).
- **Allow paste and password managers.** Long random passwords come from managers.

One constraint pulls the other way: **cap the input length**. A slow hash over a megabyte-long "password" is a denial-of-service vector, and Django shipped a security fix in 2013 for exactly this. A cap in the hundreds of bytes allows every real passphrase. Validate it before hashing, as part of the input validation from entry 008.

### Self-check

- A teammate says "we salt, so rainbow tables don't work, so we're fine with SHA-256". What's still wrong?
- Why can you raise the work factor today without forcing every user to reset their password?
- Your database and your application servers are both compromised. Which of salt, work factor and pepper still help?

<details>
<summary>Answers</summary>

- Salt stops precomputation and batch guessing, but each individual guess still costs one SHA-256, which GPUs compute at billions per second. Common and short passwords fall almost immediately. The hash needs a work factor (bcrypt, scrypt, Argon2id or high-iteration PBKDF2).
- Each stored string records its own algorithm and cost. Verification uses the stored parameters, so old hashes still verify. After a successful login you have the plaintext, so you rehash it at the new cost and save it. Users who never log in keep the old hash; for those you can wrap the old hash inside the new function, or expire them.
- Salt and work factor still help: they're why the attacker still has to guess each account separately and slowly. The pepper doesn't, because it was on the application servers. An attacker on a live server can also capture passwords as users submit them, which no storage scheme prevents.

</details>

## 3. Diagram

Signup, login and the rehash-on-login upgrade:

```mermaid
sequenceDiagram
    participant U as User
    participant S as Server
    participant DB as users table
    Note over U,DB: Signup
    U->>S: POST /signup (email, password)
    Note over S: validate length, check breach list
    Note over S: salt = SecureRandom(16 bytes), h = slowhash(salt, password, cost)
    S->>DB: INSERT email, alg$cost$salt$h
    Note over U,DB: Login
    U->>S: POST /login (email, password)
    S->>DB: SELECT stored hash by email
    DB-->>S: alg$cost$salt$h
    Note over S: recompute slowhash(salt, password, stored cost), compare in constant time
    alt match and stored cost below current
        S->>DB: UPDATE hash = slowhash(new salt, password, current cost)
    end
    S-->>U: session cookie or 401 Invalid email or password
```

What the attacker faces with each storage scheme, once the table leaks:

```mermaid
flowchart TD
    A["Attacker has the users table"] --> B{"What is stored?"}
    B -->|"plaintext or encrypted with a key on the same servers"| C["Passwords read directly"]
    B -->|"fast unsalted hash"| D["Precomputed tables, and one guess tests every row"]
    B -->|"fast salted hash"| E["Guess per user, but billions of guesses per second"]
    B -->|"slow salted hash"| F["Guess per user, each guess costs the full work factor"]
    F --> G["Only weak or breached passwords fall in practice"]
```

## 4. Code

[`PasswordHasher.java`](../../code/src/main/java/foundations/e010_password_storage/PasswordHasher.java) is a PBKDF2-HMAC-SHA256 hasher in about 50 lines, using only the JDK (`SecretKeyFactory`, `SecureRandom`, `MessageDigest`). PBKDF2 is the slow hash Java ships with, which is the only reason it's used here. For new systems, prefer Argon2id or bcrypt from a maintained library such as Spring Security's encoders (§6). Test: [`PasswordHasherTest.java`](../../code/src/test/java/foundations/e010_password_storage/PasswordHasherTest.java).

The stored string carries everything verification needs:

```text
pbkdf2_sha256$600000$oZYQ19IU6Tg84lccpkNJ9g$ocpK4T/iMdo0M3tB98Ep1waXYAer9cXzvFboA1U4u4Y
└─ algorithm ─┘└cost─┘└──── salt (16 B) ────┘└──────────── hash (32 B) ──────────────┘
```

(That's real output for the password `password`; run it again and the salt and hash change.) The same layout is used by Django's PBKDF2 hasher.

The core of `verify`:

```java
int storedIterations = Integer.parseInt(parts[1]);
byte[] salt = Base64.getDecoder().decode(parts[2]);
byte[] expected = Base64.getDecoder().decode(parts[3]);
return MessageDigest.isEqual(expected, derive(password, salt, storedIterations));
```

- **It re-derives with the stored parameters,** not the hasher's current ones. `oldCheaperHashStillVerifiesAndIsFlaggedForRehash` hashes at 500 iterations, verifies with a hasher configured for 2,000, and checks that `needsRehash` reports the old hash as due for an upgrade.
- **A fresh salt on every `hash` call.** `samePasswordGetsDifferentHashesBecauseOfTheSalt` hashes the same password twice and gets two different strings, both of which verify.
- **`MessageDigest.isEqual`** compares in time that doesn't depend on where the arrays differ, as in entry 009. With a salted hash the attacker can't choose the bytes being compared, so the timing leak is far less useful than with a MAC, but there's no reason to leave it in.
- **Passwords are `char[]`, not `String`.** A `String` is immutable and stays in memory until garbage collection; an array can be overwritten. `PBEKeySpec` copies the array it's given, so `derive` wipes the spec's copy with `clearPassword()`, and the caller decides when to wipe its own (`hashingWipesThePasswordCopyButNotTheCallersArray`). This narrows the window in which a heap dump shows the password; it doesn't close it, since the password usually arrived as a `String` in an HTTP request.
- **Unknown formats throw.** `unknownFormatIsRejectedLoudly` passes a bcrypt-style string. Returning `false` would turn a configuration error into "every user's password is wrong". A real system dispatches on the prefix to the right algorithm instead, which is what Spring Security's `DelegatingPasswordEncoder` does.

The tests use 1,000 iterations so the suite stays fast. That's far below the production setting, and the constructor's comment says so.

Run the tests:

```bash
cd code
./gradlew test --tests 'foundations.e010_password_storage.*'
```

### Self-check

- What breaks if `verify` used `this.iterations` instead of the iteration count parsed from the string?
- The class always produces 32 bytes of output. Why not ask PBKDF2 for 64, to be safer?
- `needsRehash` is true for a user. Why can't the server just rehash that user's password in a nightly batch job?

<details>
<summary>Answers</summary>

- Every password stored at an older cost would stop verifying the day you raised the setting, which locks out all existing users. Storing the parameters with the hash is what makes the cost upgradeable.
- PBKDF2 computes its output in blocks the size of the HMAC output (32 bytes for SHA-256), and each block costs a full set of iterations. Asking for 64 bytes doubles the defender's work, but an attacker only needs to compute the first block to test a guess. Output beyond the hash size costs you and not them.
- The server doesn't have the password. It only has the old hash, and the slow hash can't be applied to the plaintext without knowing it. The plaintext is available only during a login. For inactive users, the alternative is to wrap: store `newhash(oldhash)` and verify by computing both layers.

</details>

## 5. Trade-offs and failure modes

**Login latency versus attack cost.** A higher work factor helps against offline attacks and costs CPU (and, for memory-hard functions, RAM) on every login. A common target is a few hundred milliseconds per hash on production hardware. Measure it there, not on a laptop.

**Login becomes a denial-of-service target.** Each login attempt now costs your server real CPU or memory, so a flood of attempts is a cheap way to exhaust it. Rate limiting (per IP and per account) and the input-length cap from §2.6 are part of the design, not extras. Memory-hard settings also bound how many logins one instance can process in parallel.

**Account enumeration through timing.** If the code returns immediately when the email doesn't exist, but runs the slow hash when it does, the response time reveals which emails have accounts, even when both answers say "Invalid email or password". The fix is to run the hash against a fixed dummy hash when the user isn't found, so both paths do the same work.

**Algorithm and parameter migration.** Hashes live as long as the accounts. Plan for several formats coexisting: a prefix per algorithm, dispatch on read, rehash on login, and wrapping or expiry for users who don't come back.

**Truncation and encoding.** bcrypt's 72-byte limit (§2.4) and inconsistent Unicode handling both cause the same failure: two different inputs verify as equal, or the same input typed on different devices doesn't. NIST recommends applying Unicode normalization (NFKC or NFKD) before hashing so that equivalent character sequences produce the same bytes.

**Logs and error paths.** A perfect hash doesn't help if the password is in a request log, an exception message, an analytics event or a crash report. Treat password fields as secrets end to end: exclude them from logging and from serialized error payloads.

**Password reset is part of password storage.** A reset token is a temporary password. Generate it with a secure random number generator, store only a hash of it (a fast hash is fine, because the token has high entropy, like the session IDs in entry 009 §2.2), make it expire quickly and work once, and revoke existing sessions when the password changes.

**Passwords are only one factor.** Even perfectly stored passwords get phished and reused. MFA, and passkeys (WebAuthn) where possible, address what storage can't.

## 6. In the real world

**Callwise.** Callwise uses email and password login with `bcryptjs`.

- [`src/lib/auth/actions.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/auth/actions.ts) hashes at signup with `bcrypt.hash(password, 10)`. Cost 10 is exactly OWASP's bcrypt minimum. The bcrypt string embeds its salt and cost, so the `users.password_hash` column holds everything verification needs, and no separate salt column exists. The same file rate-limits logins per client IP (10 attempts per 10 minutes) and returns "Invalid email or password." for every failure, covering the online-attack side of §2.1.
- The signup schema accepts passwords of 8 to 100 characters (entry 008's validation layer). Up to 100 characters can be more than 72 UTF-8 bytes, and `bcryptjs` 3.x uses only the first 72 (it exposes a `truncates()` helper to detect it). So a long passphrase is silently shortened: §2.4's trade-off, in a real codebase.
- [`src/lib/auth/config.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/auth/config.ts) checks credentials with `bcrypt.compare`. When no user matches the email, `authorize` returns `null` before calling `bcrypt.compare`, so that path skips the slow hash entirely. That's the timing difference from §5; comparing against a dummy hash on that path would remove it.
- [`src/lib/actions/account.ts`](https://github.com/sanjaysathyarapu/callwise/blob/main/src/lib/actions/account.ts) requires the current password before a change, stores a new bcrypt hash, and increments `session_version` in the same update, which signs out every other device (entry 009 §6).

**A typical Spring Boot service.** Spring Security hides all of this behind `PasswordEncoder` (`encode`, `matches`, `upgradeEncoding`). `PasswordEncoderFactories.createDelegatingPasswordEncoder()` returns a `DelegatingPasswordEncoder` that writes hashes with a prefix naming the algorithm, such as `{bcrypt}$2a$10$…`, and uses bcrypt for new hashes. On read, it dispatches on the prefix, so `{pbkdf2}`, `{scrypt}` and `{argon2}` hashes can coexist with legacy ones. `BCryptPasswordEncoder` defaults to strength 10; `Argon2PasswordEncoder` and `SCryptPasswordEncoder` need Bouncy Castle on the classpath. If the `UserDetailsService` also implements `UserDetailsPasswordService`, `DaoAuthenticationProvider` calls it after a successful login whenever `upgradeEncoding` says the stored hash is outdated. That's rehash on login, built in.

**Well-known systems.** Linux stores password hashes in `/etc/shadow` in the same self-describing format (`$id$salt$hash`; `$6$` is SHA-512-crypt, `$y$` is yescrypt on recent Debian, Ubuntu and Fedora). Django stores `algorithm$iterations$salt$hash` and upgrades hashes on login when its default changes. Public breaches illustrate the first section: the 2012 LinkedIn breach exposed unsalted SHA-1 hashes, and the 2013 Adobe breach exposed passwords encrypted with 3DES rather than hashed, alongside plaintext password hints.

## 7. Interview Q&A

**Q:** How should a backend store user passwords?
**A:** As a one-way, salted, deliberately slow hash, never as plaintext or with reversible encryption. Use Argon2id if available, otherwise scrypt or bcrypt, or PBKDF2 when FIPS compliance requires it, with at least OWASP's current parameters tuned to your hardware. Generate a unique random salt per password and store the algorithm, parameters and salt with the hash, so you can verify old hashes and raise the cost later. Compare in constant time, rehash on login when parameters are outdated, and rate-limit the login endpoint, because hashing protects only against offline attacks.

**Q:** Why not just use SHA-256 with a salt?
**A:** The salt prevents precomputed tables and forces the attacker to attack each user separately, but SHA-256 is built to be fast. GPUs compute billions of SHA-256 hashes per second, so each user's common or short password falls quickly. Password hashing needs a tunable work factor that makes each guess expensive, and ideally memory hardness so GPUs and ASICs lose their parallelism advantage. That's what bcrypt, scrypt and Argon2id provide.

**Q:** What's the difference between a salt and a pepper?
**A:** A salt is random per password, stored in clear next to the hash, and exists to make every hash unique, defeating precomputation and batch guessing. A pepper is a single secret key kept outside the database, in a secrets manager or HSM, and mixed in with HMAC or used to encrypt the hash. The pepper only helps when the attacker gets the database but not the application secrets, and it makes rotation harder. Salt is mandatory; a pepper is an optional extra layer.

**Q:** You inherited a database of unsalted MD5 password hashes. How do you migrate without forcing everyone to reset?
**A:** Immediately wrap every existing hash: store `argon2id(md5_hash)` with a format marker, so the weak hashes no longer exist at rest. On login, compute MD5 of the submitted password, then the outer hash, to verify. After a successful login you have the plaintext, so replace the wrapped hash with a direct `argon2id(password)`. Users who never return stay protected by the wrapper, and you can force resets for them later or expire their accounts.

**Q:** What password rules should a signup form enforce?
**A:** Follow NIST SP 800-63B: require a minimum length (15 characters when the password is the only factor, 8 with MFA), allow at least 64 characters, and reject passwords found in breach lists or dictionaries. Don't impose composition rules or periodic forced changes, because they push users toward predictable patterns. Allow paste so password managers work, and set a generous maximum length to prevent hashing very large inputs as a denial-of-service attack. If you use bcrypt, account for its 72-byte limit.

## 8. References

- OWASP, *Password Storage Cheat Sheet*: algorithm choice, parameters, peppering, upgrading legacy hashes. https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html
- OWASP, *Authentication Cheat Sheet*: generic error messages, account enumeration, password length. https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html
- OWASP, *Forgot Password Cheat Sheet*: reset tokens. https://cheatsheetseries.owasp.org/cheatsheets/Forgot_Password_Cheat_Sheet.html
- NIST SP 800-63B-4, *Digital Identity Guidelines: Authentication and Authenticator Management*: password length, composition, rotation, blocklists, salt length. https://pages.nist.gov/800-63-4/sp800-63b.html
- RFC 8018, *PKCS #5: Password-Based Cryptography Specification Version 2.1* (PBKDF2). https://www.rfc-editor.org/rfc/rfc8018
- RFC 7914, *The scrypt Password-Based Key Derivation Function*. https://www.rfc-editor.org/rfc/rfc7914
- RFC 9106, *Argon2 Memory-Hard Function for Password Hashing and Proof-of-Work Applications*. https://www.rfc-editor.org/rfc/rfc9106
- N. Provos and D. Mazières, *A Future-Adaptable Password Scheme*, USENIX Annual Technical Conference, 1999 (bcrypt). https://www.usenix.org/legacy/events/usenix99/provos.html
- P. Oechslin, *Making a Faster Cryptanalytic Time-Memory Trade-Off*, CRYPTO 2003 (rainbow tables).
- Password Hashing Competition. https://www.password-hashing.net/
- Have I Been Pwned, *Pwned Passwords* API and k-anonymity range search. https://haveibeenpwned.com/API/v3#PwnedPasswords
- Spring Security reference, *Password Storage*: `DelegatingPasswordEncoder`, encoders, password upgrades. https://docs.spring.io/spring-security/reference/features/authentication/password-storage.html
- `bcryptjs` 3.x source: 72-byte truncation and the `truncates()` helper. https://github.com/dcodeIO/bcrypt.js
- Java SE 21 API: `javax.crypto.SecretKeyFactory`, `javax.crypto.spec.PBEKeySpec`, `java.security.MessageDigest.isEqual`. https://docs.oracle.com/en/java/javase/21/docs/api/java.base/javax/crypto/spec/PBEKeySpec.html
