# JWT verification on a maintained library, with key rotation (2026-12-21)

## What changed

- Dependency (approved): `com.nimbusds:nimbus-jose-jwt:10.11.1`, 834,172 bytes, from Maven Central. Its SHA-256
  (`ffd6a3d4652ef4bc0bc3b688d63124e97a5e67f9ddd24a64f236e3c98f64d7c4`) and SHA-1 equal the values Central publishes. Its POM lists
  BouncyCastle and Tink only as optional dependencies; `mvn dependency:tree` shows nothing else pulled in. It is not in Spring Boot's version
  list, so the version is pinned in `pom.xml` and has to be kept current by hand (Dependabot is configured for Maven).
- `JwtVerifier` keeps its public shape (`Caller`, `Failure`, `Result`, `verify`, `ownerOf`), so `AuthInterceptor` and the 27 + 7 tests written for
  the hand-written version were the acceptance suite and pass without change. Inside, two layers:
  - **Policy in front (this project's):** shape, length and base64url alphabet; strict JSON with duplicate keys refused; `crit` refused; the
    header algorithm must equal the configured one (`none`, case variants, algorithm confusion); `exp` required and numeric; `nbf`, `iat`, `iss`,
    `aud`, `sub` rules; RSA keys of at least 2048 bits. The library is more lenient on several of these, which is why they stay.
  - **Cryptography and keys (the library's):** `SignedJWT.parse`, HMAC verification (constant time), RSA verification, and for a key set
    `JWKSourceBuilder` with a cache, a re-read limit, one retry and outage tolerance.
- New: `app.auth.jwt.jwks-url`, `jwks-cache-seconds` (900), `jwks-min-refresh-seconds` (30). RS256 only; not combined with `public-key`;
  https only (http for localhost); no credentials in the URL; refresh limit must be below the cache time. Nothing is read at start-up.
- New failure `KEY_UNAVAILABLE`: the key set cannot be read and none is cached. The interceptor answers 503 + `Retry-After: 5`, not 401
  (a valid caller must not be told to sign in again because the provider is down). A rate-limited re-read of an unknown key id is a 401, not
  an outage, once keys have ever been read.
- `JwksRetriever` replaces the library's default retriever: no redirects, 2 s connect / 3 s read, 64 KB cap enforced while reading,
  status must be 200. (The default has no switch to turn redirects off.)
- Refresh-ahead (background re-read before expiry) is switched off on purpose: no background thread to own; the first token after the cache
  time pays for the re-read.

## Checks

- Unit tests: 22 new in `JwksVerifierTest` (stand-in provider on a loopback port, keys generated in the test): key chosen by `kid`; one
  read for many tokens; nothing read at start; tokens without a usable `kid` refused; `jku`, `x5u` and an embedded `jwk` never followed (the
  attacker's server gets zero requests); unknown key ids cause at most one extra read; rotation overlap and retirement; outage with a warm
  cache; outage with nothing cached (and the provider not hammered: at most 4 reads for 20 tokens); bad status, bad JSON, oversized body,
  redirect, slow provider; weak key in the set; interceptor 503 vs 401; unsafe URLs and bad combinations stop the start.
- Mutations: 17 deliberate breakages, **17 caught**. The first round caught 14; three survived because my tests failed for the wrong reason
  (a non-JSON body made "non-200" and "too large" look covered, and two calls were not enough to reach the re-read limit). The tests were fixed
  and the three were caught on the second round.
- The earlier live attack script `eval/auth-2026-12-20/verify_auth.py` (43 checks against the hand-written verifier) was re-run on the new
  jar: **39 of 39 pass** (`verify_auth_run4_after_jwt_library.txt`). It needed a small change to run at all: the Docker container it used no longer
  exists, so `AUTH_DB_VIA=k3d` makes it use the cluster's Postgres through a port-forward. The other 4 checks are control phases that need an old build
  (`--old-jar`) and were not re-run.
- Live, real jar, tokens signed by `openssl` (independent of the JDK and the library), stand-in provider and "attacker" server on loopback,
  scratch database: `verify_jwt_live.py`, **14 of 14** (`verify_jwt_live.txt`). Two earlier runs are kept: run 1 had 2 failures that were
  bugs in my script (the attacker's key file overwrote key 1's), run 2 hit the app's own per-caller rate limit (429) because the script sent
  more than 10 requests as one subject. Neither was a defect of the verifier.

## What this does not cover

- No real identity provider. Real key sets carry other key types, `x5c` chains, several keys with the same `kid`, odd `use` or `alg`
  members; the library handles the standard ones, but nothing here proves it for Okta, Entra ID, Cognito or Keycloak.
- RS256 and HS256 only. No ES256/EdDSA, no `kid`-less tokens with a key set, no opaque-token introspection.
- No revocation. A key the provider withdraws stays trusted until the cached set expires (15 minutes by default) and, during an outage,
  for up to an hour more.
- With nothing cached and the provider down, each of the first few requests waits up to the read timeout (3 s, tried twice) before refusals
  become immediate; a stand-in answered instantly, so this was measured with 300 ms timeouts in a unit test, not at the production values.
- A key set is fetched by each pod separately; with many pods the provider sees one read per pod per cache time.
- The cluster still runs with authentication off; nothing was redeployed.
