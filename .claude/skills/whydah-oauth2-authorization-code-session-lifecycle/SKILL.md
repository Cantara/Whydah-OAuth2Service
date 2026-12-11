---
name: whydah-oauth2-authorization-code-session-lifecycle
description: Traces how an OAuth2 authorization code is minted, stored, and redeemed across OAuthenticationSession/SSOUserSessionRepository (pre-login), UserAuthorizationSession/UserAuthorizationsRepository (post-login, keyed by code), and UserAuthorizationService, including the separate ClientRepository "nonce_Map" that silently carries the nonce instead of the session's own nonce field. Use this when a /token exchange returns the wrong (or no) nonce, when adding a new response_type that must mint a code, or when debugging why an authorization code or its related state didn't expire/clean up the way you expected.
---

# Whydah OAuth2 authorization code & session lifecycle

Two unrelated session objects, three Hazelcast maps, and one facade service
(`UserAuthorizationService`) are involved end to end. None of them reference each other
by a shared key — correlation across the handoff is implicit in which classes call which,
in request order, not in the data model.

## The two sessions — don't confuse them

| | `OAuthenticationSession` | `UserAuthorizationSession` |
|---|---|---|
| File | `authorizations/OAuthenticationSession.java` | `authorizations/UserAuthorizationSession.java` |
| Created | at `/authorize` (`OAuth2ProxyAuthorizeResource.getOauth2ProxyServerController`, ~L157), **before** the user is known to be logged in | after login+consent, once per code mint (`OAuth2ProxyAuthorizeResource.handleCodeFlow` and its 3 siblings) |
| Keyed by | its own `id` (`UUID.randomUUID()` set in its constructor) | the authorization `code` itself (`tokenService.buildCode()`, also just `UUID.randomUUID()`) |
| Stored in | `SSOUserSessionRepository` → Hazelcast map `"OAuthenticationSession_Map"` | `UserAuthorizationsRepository` → Hazelcast map `"UserAuthorizationSession_Map"` |
| Read back via | `UserAuthorizationResource.authorizationGui` (`GET /user?oauth_session=...`), after Whydah SSO redirects the user back | `TokenService.createAccessToken` (`grant_type=authorization_code` branch, ~L98-100), at `/token` |
| Removed on read? | **No** — see below | **Yes** — `UserAuthorizationsRepository.getAuthorization` does `userAuthorizations.remove(code)` (one-time-use, correct per RFC 6749 §4.1.2) |

They are not linked by any ID that survives the handoff: `OAuthenticationSession` carries the
original `/authorize` request params (client_id, scope, redirect_uri, state, nonce,
code_challenge...) while the user authenticates against Whydah SSO; once that round-trip
completes, `OAuth2ProxyAuthorizeResource` reads the fields *off* the `OAuthenticationSession`
object it already has in hand and copies them into a brand-new `UserAuthorizationSession`
keyed by a brand-new code. The `OAuthenticationSession` itself is simply abandoned at that
point — nothing deletes it.

### `SSOUserSessionRepository` never actually removes sessions

```java
private static boolean byPassRemoval = true;   // hardcoded, not configurable

public OAuthenticationSession getSession(String sessionId) {
    if (!byPassRemoval) {
        return userSessions.remove(sessionId);
    } else {
        return userSessions.get(sessionId);
    }
}
```

`byPassRemoval` is a `static` field hardcoded `true` — the removal branch is dead code as
shipped. Cleanup instead relies entirely on the constructor's background reaper:

```java
executorService.scheduleWithFixedDelay(this::removeExpiredSessions, 30, 30, TimeUnit.SECONDS);
```

`removeExpiredSessions` deletes anything older than `86400` seconds (24h, hardcoded, `// TODO
make the session timeout configurable`). Practically: an `OAuthenticationSession` can be
fetched repeatedly (e.g. a user double-submitting the SSO redirect, or retrying `GET /user`)
without being consumed, and will sit in the Hazelcast map for up to 24h even after the code
flow it was for has long since completed. `SSOUserSessionRepository` is `@Singleton`, so this
is one background thread per JVM, not per request — but if you ever see it instantiated
outside DI (e.g. in a test with `new SSOUserSessionRepository()`), you've leaked a
scheduled-executor thread that nothing ever shuts down (no `@PreDestroy`/shutdown hook on the
executor anywhere in the class).

## Where the code is minted (four duplicated call sites)

There is no single "create a code" method. `tokenService.buildCode()` (`TokenService.java`
~L230, just `UUID.randomUUID().toString()`) is called, then the same 4-line pattern is
hand-copied into **four** separate private methods on `OAuth2ProxyAuthorizeResource`,
once each for `handleCodeFlow`, `handleCodeIdTokenFlow`, `handleCodeTokenFlow`, and
`handleCodeIdTokenTokenFlow` (lines ~327-332, ~486-491, ~547-552, ~608-613 — all
byte-for-byte identical):

```java
clientService.addCode(code, nonce);
UserAuthorizationSession userAuthorization = new UserAuthorizationSession(code, scopes,
        userToken.getUid().toString(), redirect_uri, userToken.getUserTokenId(), nonce,
        code_challenge, code_challenge_method);
userAuthorization.setClientId(client_id);
authorizationService.addAuthorization(userAuthorization);
```

If you add a fifth `response_type` combination that needs to issue a code, you must
replicate this block yourself — `forwardResponse` (~L277) just dispatches by `response_type`
string to whichever `handleXxxFlow` method, it doesn't centralize minting.

Note the ordering: `clientService.addCode(code, nonce)` runs **before** the
`UserAuthorizationSession` is even constructed. That's the first clue to the nonce quirk
below — the nonce is being written to two different stores from the same call site, by two
different objects.

## The nonce-threaded-through-code quirk

`UserAuthorizationSession` has a real `nonce` field, set via `setNonce(nonce)` inside its own
constructor (`UserAuthorizationSession.java` L21-32), with a public `getNonce()`/`setNonce()`
pair. It looks like the obvious place to recover the nonce when redeeming a code. **It is
never read.** Grepping the whole `src/main` tree for `.getNonce()` on a `UserAuthorizationSession`
instance (variables are named `uauth`/`userAuthorizationSession` at the only two call sites)
returns zero hits. The field is write-only in the main authorization_code redemption path.

Instead, the nonce that actually reaches the issued token travels through a **third**,
completely separate Hazelcast map:

```java
// ClientRepository.java
IMap<String, String> codemap = HazelcastMapHelper.register("nonce_Map");
public void addCode(String code, String nonce) { codemap.put(code, nonce); }
public String getNonce(String code)            { return codemap.get(code); }
```

exposed via `ClientService.addCode`/`ClientService.getNonce` (thin pass-throughs). This is
populated at mint time (the `clientService.addCode(code, nonce)` call shown above, in all four
`handleXxxFlow` methods) and consulted at redemption time in exactly **one** of the three
`/token` entry points — `OAuth2ProxyTokenResource.buildTokenFromFormParameters`
(~L165-171):

```java
if (nonce == null) {
    nonce = q_nonce;
}
if (nonce == null && code != null) {
    nonce = clientService.getNonce(code);
}
```

`buildTokenGet` and plain `buildTokenPost` have no such fallback — if the OAuth2 client omits
`nonce` on the `/token` request to either of those two endpoints, `null` goes straight through
to `TokenService`/`AccessTokenMapper`, even though both the `nonce_Map` *and* the (unused)
`UserAuthorizationSession.nonce` field actually have the original value sitting in them. (The
sibling `whydah-oauth2-token-endpoint-grant-dispatch` skill covers this three-endpoint
asymmetry for the other params — `nonce` is just one more casualty of the same unmerged
parameter lists; it's called out here because it's the one place the authorization-session
object's own field is the red herring.)

**Cleanup asymmetry**: `clientService.getNonce(code)` is a plain `IMap.get`, never a
`remove` — unlike `UserAuthorizationsRepository.getAuthorization`, which does remove the code
session on redemption. So after a successful `authorization_code` exchange, the authorization
code itself is gone from `"UserAuthorizationSession_Map"` (can't be replayed), but its nonce
mapping lives on indefinitely in `"nonce_Map"` under the now-dead code string — nothing ever
evicts it (no TTL, no scheduled reaper like `SSOUserSessionRepository` has for its own map).

## `UserAuthorizationService` is a three-concern facade

`UserAuthorizationService` (constructor-injected with `UserAuthorizationsRepository`,
`SSOUserSessionRepository`, and `CredentialStore`) is where both session lifecycles *and*
Whydah STS/UAS calls (`findUserTokenFromUserTokenId`, `refreshUserTokenFromUserTokenId`,
`saveScopesToWhydahRoles`, ...) live side by side. The lifecycle-relevant surface is small —
`addAuthorization`/`getAuthorization` delegate straight to
`UserAuthorizationsRepository`, `addSSOSession`/`getSSOSession` delegate straight to
`SSOUserSessionRepository` — but if you're tracing a session bug, don't assume everything in
this class is about sessions; most of its ~300 lines are STS token lookups unrelated to the
code/session maps covered here.

## Quick trace, start to finish

1. `GET /authorize` → `OAuth2ProxyAuthorizeResource.getOauth2ProxyServerController` builds an
   `OAuthenticationSession`, stores it via `authorizationService.addSSOSession`, redirects to
   `/user?oauth_session=<id>`.
2. `GET /user` → `UserAuthorizationResource.authorizationGui` fetches it back with
   `userAuthorizationService.getSSOSession(oauth_session)` (never removed — see above), resolves
   a `UserToken`, and either bounces to Whydah SSO login or straight to
   `/authorize/acceptance` (consent suppressed) or the consent page.
3. `/authorize/acceptance` (GET or POST) → `OAuth2ProxyAuthorizeResource.userAcceptance` mints
   `code = tokenService.buildCode()`, calls `forwardResponse` → one of the four
   `handleXxxFlow` methods → `clientService.addCode(code, nonce)` + `new
   UserAuthorizationSession(...)` + `authorizationService.addAuthorization(...)`.
4. `POST /token` with `grant_type=authorization_code` →
   `TokenService.createAccessToken` → `authorizationService.getAuthorization(code)` (removes
   it), optionally checks PKCE, then `buildAccessToken(client_id, code, nonce, uauth)` where
   `nonce` is whatever the `/token` request/`nonce_Map` fallback produced — **not**
   `uauth.getNonce()`.

If you're adding instrumentation or a bugfix anywhere in this flow, steps 3 and 4 are where
the real risk is: step 3 because it's duplicated four times, step 4 because the nonce source
is not the object that looks like it should be the nonce source.
