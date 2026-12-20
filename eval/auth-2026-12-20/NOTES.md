# Caller authentication (2026-12-20)

What was added, what was checked, what went wrong on the way, and what is still not done.

## What it is

`app.auth.mode` is `off` (the default, and what the cluster runs) or `jwt`. In `jwt` mode every `/v1/**` call except
`/v1/admin/**` needs `Authorization: Bearer <token>`. The token is checked by `auth/JwtVerifier`, a small verifier written for
this project using only the JDK and Jackson. `/healthz`, `/readyz` and the page stay open. Admin keeps its own guard
(loopback or `X-Admin-Token`); a bearer token does not open it and the admin token does not need one.

The caller is identified by `owner` = the first 16 bytes of SHA-256(`iss|sub`), as 32 hex characters. The database stores that
hash, never the subject. A conversation is claimed by the first caller who uses it and can then only be used, rated or read by
that caller. The rate limit counts a signed-in caller by owner, not by address.

`POST /v1/admin/owners/erase {"sub": "...", "iss": "..."}` (admin) removes everything stored for one signed-in caller: live
sessions, messages, feedback, conversation records. This closes the "find all of one person's conversations" gap for signed-in
callers. Conversations opened while authentication was off have no owner and still have to be erased by id.

## A defect found on the way (not in the new code): the rate limiter could be walked around

The per-pod limiter was a servlet filter that compared the raw request URI with fixed strings. Spring routes on the *decoded*
path, so other spellings of the same endpoint reached the controller without being counted. Shown on the build before this
change, limit 1 a minute, burst 1, loopback not exempt:

| Request | Statuses of 4 calls |
|---|---|
| `/v1/chat/sync` | 200, 429, 429, 429 |
| `/v1/%63hat/sync` | 200, 200, 200, 200 |
| `/v1/chat;x=1/sync` | 200, 200, 200, 200 |
| `/v1/chat/sync;x=1` | one timeout, then 200, 200, 200 |

(Trailing slash and `//` variants give 404, so they are not a way round.) The same would have applied to an authentication
filter, so both checks are now Spring interceptors (`web/CustomerAccess` registers them on `/v1/**`, minus `/v1/admin/**`),
which are matched exactly as the controllers are, and a path under `/v1` that nobody thought of is protected by default.

**The gateway limit was not affected**: encoded and parameterised paths all got 429 through the ingress.

`verify_auth.py` phase 0 is the control (the old build, 20 simultaneous requests per spelling, burst 10: the plain path got
10 x 200 and 10 x 429, the other three spellings got 20 x 200 and no 429) and phase 1 is the same probe on the new build (every
spelling 10 x 200, 10 x 429). `CustomerAccessTest` pins it in the unit tests, and removing the `/v1/**` pattern in favour of a list
of paths makes that test fail.

## Checks

* Unit tests: 198 pass (was 144). `JwtVerifierTest` 27 (every attack listed below, plus configuration that must stop the start),
  `AuthInterceptorTest` 7, `OwnerBindingTest` 6, `CustomerAccessTest` 4, `RateLimitInterceptorTest` 8, and additions to the
  session, feedback and in-memory store tests.
* Mutation checks (change the code, see a test fail, put it back): stop pinning the algorithm = 4 tests fail; skip the signature
  check = 4 fail; make `exp` optional = 1 test errors (an exception, not a failed assertion; I did not look into where it is thrown); replace the `/v1/**`
  registration by a fixed list of paths = 1 fails.
* `verify_auth.py`, 43 checks against a real application and a real Postgres (scratch database `authtest`), tokens minted by
  Python `hmac` and the `openssl` command line, not by the Java code. Final run `verify_auth_run3.txt`: **43/43**.

What the token checks cover: missing; garbage; wrong scheme; expired; not yet valid; wrong audience; wrong issuer; wrong secret;
missing `exp`; missing `sub`; tampered payload; unsigned tokens in four spellings of `none`, each with an empty and a junk
signature; an `HS512` header; two `Authorization` headers; on the sync endpoint, the SSE endpoint and the feedback endpoint.
Algorithm confusion (an HS256 token signed with the RSA *public key*, as PEM text and as base64 DER, sent to an RS256 server) is
refused. A caller cannot use, rate or resume (after the session expired, through the log row) another caller's conversation.

## Runs, in order, including the ones that did not pass

1. Two attempts never reached a check: the first `psql` call timed out after 60 s (the Docker VM was stalled; the same VM stall
   that ruined the load test), then the application refused to start because I had written `mode: off` unquoted in
   `application.yml` and YAML reads `off` as the boolean `false`. The second one is the fail-closed design working, but it is also
   a trap: the default is now quoted, the error message names the YAML cause, and a test covers it. Their transcripts were not kept.
2. `verify_auth_run1_without_control_phases.txt`: 37/37, before the old-build control phases existed.
3. `verify_auth_run2.txt`: **42/43**. E1 (erase by caller) failed with "timed out" after the call's 60 s limit. The rows were in fact
   gone and the other caller's rows were kept. In the same run six of the 40 simultaneous requests of R1 got
   "Database unavailable: Failed to obtain JDBC Connection" (the 3 s pool timeout, answered as 503, which is the designed
   behaviour), and the VM was running at about 5.4 busy cores. I could not make it happen again: five rounds of the same
   sequence on their own gave an erase time of 10 to 20 ms and no 503s (a throwaway script, not kept). I think it is the VM
   stalling, but I did not prove it. I changed nothing and ran the script again.
4. `verify_auth_run3.txt`: **43/43**.

## Not done, and the limits you should know about

* **This is a minimal verifier written by hand, not a vetted library.** It should be replaced by a maintained one (for example
  Spring Security's resource server, which also reads the identity provider's key set) before real customers rely on it.
  A new dependency is not something I add without being asked.
* No key set (JWKS) fetch, no key rotation: one HS256 secret or one RS256 public key from configuration. `kid`, `jku`, `jwk` and
  `x5*` headers are ignored on purpose (they are how a caller picks the key). Rotating means a restart with the new key.
* No revocation: a token is good until `exp`. Keep tokens short-lived.
* No real identity provider was involved; every token in the checks was minted by the script.
* The owner is a hash of `iss|sub`. If `sub` is an email address (some providers do that), the hash can be guessed by anyone who
  can try candidate emails against a database dump. Use an opaque `sub`.
* Requests with a bad or missing token are refused before the rate limiter sees them, so a flood of bad tokens is not counted.
  The gateway limit in front of the cluster still counts them.
* The SSE endpoint answers 200 and then sends an `error` event for a 403, because the stream has already started; a 401 is a
  real 401 because authentication runs before the stream.
* `POST /v1/admin/owners/erase` is two steps, not one transaction. A request from the same caller in the middle can leave a
  new conversation behind; run it again.
* **The cluster still runs `mode: off`.** There is no identity provider there, and turning it on needs a secret in a Secret
  and a front end that can obtain a token (`window.RAG_CHAT_TOKEN_PROVIDER` in the page is the hook). During a rolling update
  an old pod has no authentication code at all, so it would serve anyone: switch auth on only after every pod runs the new image.
  What phase Z does check is that an old pod still works on the upgraded database and does not erase an owner.
* The test secret (`unit-test-secret-...`) and admin token in `verify_auth.py` are throwaway values used on a loopback port against a
  scratch database. They are not credentials for anything.
