---
name: whydah-oauth2-userinfo-and-verify-endpoints
description: Explains the three different "what does a caller get back after authenticating" patterns in Whydah-OAuth2Service — OAuth2UserResource's scope-filtered OIDC claims, OAuth2ProxyVerifyResource's bare signature check, and OAuth2DummyResource's test-only token-minting shortcut — including the servlet-constraint path-spec gap that leaves /token/dummy behind HTTP Basic Auth. Use this when adding/changing a claim in /userinfo, debugging a 401/403/500 from /userinfo, /verify or /token/dummy, or deciding which of the three patterns a new protected-resource endpoint should follow.
---

# OAuth2UserResource vs OAuth2ProxyVerifyResource vs OAuth2DummyResource

Three resources in `src/main/java/net/whydah/service/oauth2proxyserver/` all sit
"after" token issuance and answer different questions about an already-issued access
token. They are easy to confuse because all three take a JWT and return a `Response`,
but they differ in what they check, what they return, and how they're wired.

| | Path | Checks | Returns on success | HK2 wiring |
|---|---|---|---|---|
| `OAuth2UserResource` | `/userinfo` (`OAUTH2USERINFO_PATH`) | Signature **and** that the backing Whydah user session still exists | Scope-filtered JSON claims | `@Inject TokenService` |
| `OAuth2ProxyVerifyResource` | `/verify` (`OAUTH2TOKENVERIFY_PATH`) | Signature/expiry only | Empty 200 body | No deps; `@Singleton @Immediate` (eagerly created at startup) |
| `OAuth2DummyResource` | `/token/dummy` (`OAUTH2DUMMY_PATH`) | `ConstantValues.TEST_DUMMY_TOKEN_ENABLED` flag | A freshly-minted access token (not a verification at all) | `@Inject TokenService, UserAuthorizationService` |

## `/userinfo` — scope-filtered OIDC claims

`OAuth2UserResource.getUserInfo` calls `JwtUtils.parseRSAJwtToken(HttpServletRequest)`
(the overload in `net/whydah/util/JwtUtils.java` that strips the `Bearer ` prefix
*and* calls `validateRSAJwtToken` *and then* re-parses — two passes over the same
token on every call). A `null` `Claims` (missing header, bad signature, expired) is a
401 with no body.

The actual claims-building is in `TokenService.buildUserInfo(Claims)`
(`TokenService.java` ~L267–314), not in the resource class:

1. Looks up the **live** `UserToken` via `accessTokenClaims.get("usertoken_id", ...)`
   → `authorizationService.findUserTokenFromUserTokenId(...)`. If that session is
   gone (logged out, expired, evicted from the Hazelcast session map on the STS side)
   this returns `null` even though the JWT signature is perfectly valid — so `/verify`
   can say "valid" for a token that `/userinfo` will 401 on. Don't treat `/verify`
   as a substitute for `/userinfo`'s session check.
2. Always includes `uid`, `sub`, `given_name`/`family_name` (+ legacy
   `first_name`/`last_name`), `customer_ref`, `security_level`, `last_seen`, `scope`.
3. **Scope-gated claims**: reads the `scope` claim as a single space-joined string
   (it was written that way at token-issue time — `AccessTokenMapper.buildAccessToken`,
   L286: `claims.put("scope", String.join(" ", userAuthorizedScope));  //used for
   /userinfo ...` — so the two files are coupled by that comment, not by a shared
   constant) and does a plain substring check, not a tokenized scope match:
   ```java
   if (scope.contains(AccessTokenMapper.SCOPE_EMAIL)) { ... add "email" ... }
   if (scope.contains(AccessTokenMapper.SCOPE_PHONE)) { ... add "phone" + legacy "phone_number" ... }
   ```
   `SCOPE_EMAIL`/`SCOPE_PHONE` live in `AccessTokenMapper` (`"email"`/`"phone"`), not
   in this file — if you add a new filtered claim, add the scope constant there, not
   here.
4. **No null-guard on `scope`**: `buildUserInfo` calls `scope.contains(...)` directly;
   if a token was issued without a `scope` claim (e.g. a hand-built token in a test,
   or a future issuance path that forgets to set it), this NPEs. `getUserInfo`
   declares `throws Exception` and nothing in the call chain catches it, so the
   failure mode for a scope-less-but-otherwise-valid token is a Jersey-default 500,
   not a clean 401/400. (Observed by reading the code; no test exercises a
   scope-less claims set to confirm the runtime response — `TokenServiceTest` only
   covers `UserAuthorizationSession` scope handling, not `buildUserInfo`.)
5. **Roles**: iterates `accessTokenClaims.getAudience()` (can be multiple client IDs)
   and for each looks up `clientService.getClient(clientId)`. If `client != null`
   and `client.getApplicationUrl() != null`, it overwrites
   `clientApplicationTokenId`/`clientJwtRolesByScope` — the loop has no early exit, so
   with more than one matching audience entry, **only the last one wins**. The result
   feeds `AccessTokenMapper.getUserAppRoles(...)` and is always added under `"roles"`
   (an empty object if nothing matched), even for tokens that didn't ask for any
   `openid`/role-bearing scope.

## `/verify` — pure signature/expiry check, nothing else

`OAuth2ProxyVerifyResource` does **not** call `JwtUtils.parseRSAJwtToken(request)`.
It has its own private `parseJwt(HttpServletRequest)` (L22–30) that re-implements the
same "`Authorization: Bearer <token>`" prefix-strip that `JwtUtils` already does
internally — a second, independent copy of that one-liner, not a shared helper. It
then calls `JwtUtils.validateRSAJwtToken(jwt)`, which is a boolean-returning,
exception-swallowing check (catches `MalformedJwtException`/`ExpiredJwtException`/
`UnsupportedJwtException`/`IllegalArgumentException`/`Exception` and logs+returns
`false` — never throws). That's the entire check: no session lookup, no claims
returned either way, body is always empty (200 or 401). This is the cheapest of the
three and the right model to copy for a new endpoint that only needs "is this token
still cryptographically valid," not "who is this and what can they see."

It's also the only one of the three with `@Singleton @Immediate` on the class and no
`@Inject` fields at all — HK2 instantiates it once, eagerly, at startup (`@Immediate`
is an HK2/Jersey annotation, not a JAX-RS one) rather than lazily per request like
`OAuth2UserResource`/`OAuth2DummyResource`.

## `/token/dummy` — not a protected-resource consumer, a test-only token minter

`OAuth2DummyResource` is the odd one out: it doesn't verify an incoming token, it
*produces* one, specifically "for integration tests where we want to get a dummy JWT"
(the file's own leading comment, L30). Gated by
`ConstantValues.TEST_DUMMY_TOKEN_ENABLED` (property `token_dummy_enabled`, read via
`Configuration.getBoolean`) — if false, returns `403 FORBIDDEN` before doing anything
else. When enabled, it logs in a **hardcoded** test application and user
(`ConstantValues.TEST_APPID/TEST_APPNAME/TEST_APPSECRET`,
`TEST_USERNAME/TEST_PASSWORD` — properties `oauth.dummy.applicationid` /
`applicationname` / `applicationsecret` / `oauth.dummy.username` / `oauth.dummy.password`)
through the same `CommandLogonApplication`/`CommandLogonUserByUserCredential` STS
commands used by real flows, then mints a real access token via
`TokenService.buildAccessToken(...)` with a fixed scope list
(`openid`, `profile`, `email`, `phone`) regardless of what's configured for the
hardcoded app. There's a dead, fully-commented-out earlier version of
`getADummyAccessToken()` (L63–80) using an older `UserAuthorization`-based signature
that no longer compiles against the current `TokenService` — don't resurrect it as a
reference, the live method below it (L82–101) is the only current one.

### The constraint-mapping gap that still gates it behind Basic Auth

`Main.getSecurityHandler()` puts an `auth_constraint` (HTTP Basic, via
`login.user`/`login.password` — `read`/`baretillesing` in all three bundled
`application*.properties`) on path spec `"/*"` by default, then explicitly carves out
`no_constraint` for a short list of paths — including
`OAuth2ProxyVerifyResource.OAUTH2TOKENVERIFY_PATH` (`/verify`) and
`OAuth2UserResource.OAUTH2USERINFO_PATH` (`/userinfo`) exactly, and
`OAuth2ProxyTokenResource.OAUTH2TOKENSERVER_PATH` (`/token`, **exact**, not `/token/*`).
`OAuth2DummyResource.OAUTH2DUMMY_PATH` is `/token/dummy` — a different, more specific
path that the exact `"/token"` no-constraint mapping does not cover (Jetty/servlet
path-spec matching is exact-match here, not prefix) — and there is no separate
`no_constraint` entry for it anywhere in `addConstraintMapping(...)`. So in addition
to the `token_dummy_enabled` flag, hitting `/token/dummy` from outside also needs the
`"/*"` Basic-Auth credentials; a test that only sets `token_dummy_enabled=true` and
calls the endpoint unauthenticated will get a 401 from the servlet layer before the
resource method ever runs. If you add a new test-only endpoint under a path that
isn't covered by an existing `no_constraint` prefix, check this list — it's easy to
assume sibling-path exemptions are prefix-based when only some of them are (compare
`OAUTH2DISCOVERY_PATH + "/*"` and `OAUTH2AUTHORIZE_PATH + "/*"`, which *are* prefixed,
to the exact-match ones above).

## Checklist for a new protected-resource / introspection-style endpoint

1. Need a signature/expiry-only check with no response body → copy `/verify`'s shape
   (and prefer `JwtUtils.parseRSAJwtToken(request)` over re-deriving the Bearer-prefix
   strip, unlike `/verify` itself).
2. Need to hand data back to the caller, scoped by what they asked for → copy
   `/userinfo`'s shape: validate via `JwtUtils.parseRSAJwtToken(request)`, re-check the
   live session via `UserAuthorizationService`/`TokenService`, gate each optional
   claim behind a `scope.contains(...)` check using a constant from `AccessTokenMapper`
   (and guard against a missing `scope` claim — don't repeat gotcha #4 above).
3. Need a test/dev-only bypass → gate it behind its own `ConstantValues` boolean (own
   property, following `token_dummy_enabled`'s pattern) and remember to add a matching
   `no_constraint` mapping in `Main.getSecurityHandler()` if the endpoint should be
   reachable without the `"/*"` Basic-Auth credentials — it won't inherit one from a
   similarly-named sibling path.

## Not this skill's ground

- Token *issuance* (`/token`, grant-type dispatch, PKCE) — see
  `whydah-oauth2-token-endpoint-grant-dispatch` and `whydah-oauth2-pkce-verification`.
- RSA key storage/rotation and JWKS publishing that `JwtUtils`'s `keyResolver` depends
  on — see `whydah-oauth2-rsa-jwks-key-lifecycle`.
- The `jwtroles-<scope>` App Tag convention that decides *which* roles end up in the
  `"roles"` object `buildUserInfo` attaches — see `whydah-oauth2-jwtroles-tag-convention`.
- Which integration-test classes actually exercise these three endpoints end-to-end
  (most are `@Ignore`d) — see `whydah-oauth2-integration-test-harness`.
