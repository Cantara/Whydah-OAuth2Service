---
name: whydah-oauth2-oidc-discovery-document
description: Explains OAuth2DiscoveryResource's hand-built /.well-known/openid-configuration JSON — every field is a literal, independently typed string/array with nothing shared with the resources it describes, and several fields already advertise capabilities that don't actually exist (or omit ones that do). Use this when adding a new scope, grant type, response type, signing algorithm, or endpoint anywhere in Whydah-OAuth2Service, or when a relying party's OIDC conformance check disagrees with what the service actually does.
---

# OAuth2DiscoveryResource: discovery document truthfulness

`src/main/java/net/whydah/service/oauth2proxyserver/OAuth2DiscoveryResource.java`,
`getConfig()` (~L30-64), builds `/.well-known/openid-configuration` as one
`JsonObjectBuilder` chain of literal strings and `Arrays.asList(new String[]{...})`
arrays. Nothing here is generated from, or references, the actual resource classes,
enums, or scope constants it describes — so every field can silently drift from
reality, and several already have.

## No shared source of truth — it's all retyped

Each endpoint URL is a hand-typed path suffix, not a reference to the resource's own
`@Path` constant:

| Discovery field (L33-37) | Literal value | Actual constant (verified correct today) |
|---|---|---|
| `authorization_endpoint` | `"/authorize"` | `OAuth2ProxyAuthorizeResource.OAUTH2AUTHORIZE_PATH` |
| `token_endpoint` | `"/token"` | `OAuth2ProxyTokenResource.OAUTH2TOKENSERVER_PATH` |
| `userinfo_endpoint` | `"/userinfo"` | `OAuth2UserResource.OAUTH2USERINFO_PATH` |
| `end_session_endpoint` | `"/logout"` | `Oauth2ProxyLogoutResource.OAUTH2LOGOUT_PATH` |
| `jwks_uri` | `"/.well-known/jwks.json"` | this class's own `@Path("/jwks.json")` on `getJWKS()` (L67) |

All five currently match. They have no mechanism keeping them that way — rename any
of those `@Path` constants and this file will serve a 404 to every relying party
until someone remembers to grep for it here too.

## Scopes advertised that aren't actually honored

`scopes_supported` (L38-40) lists `openid, profile, email, address, phone,
offline_access`. Cross-referencing `AccessTokenMapper` (`src/main/java/net/whydah/util/AccessTokenMapper.java`
L39-43) and `TokenService.buildUserInfo` (L267-296):

- **`address`** — `SCOPE_ADDRESS` exists (L42) with its own comment: `//we lack
  this field in UserToken`. Repo-wide grep for `SCOPE_ADDRESS` and for the literal
  `"address"` turns up exactly two hits in the whole project: that constant
  definition and this discovery file. It is never added to a userinfo response or
  an ID token claim anywhere. Advertising it is aspirational, not descriptive.
- **`offline_access`** — repo-wide grep for `offline_access` has exactly **one**
  hit in the entire codebase: this discovery literal (L39). Nothing gates
  `refresh_token` issuance on it — `TokenService.createAccessToken`'s
  `refresh_token` branch (~L125) works regardless of what scope the original
  grant had. A client that reads this field and expects refresh tokens to be
  scope-gated will be wrong in both directions (gets one without the scope,
  can't opt out of one with it).
- **`profile`** — `SCOPE_PROFILE` (L40) also carries a "lack of support" comment.
  In practice `given_name`/`family_name`/`first_name`/`last_name` are added to
  the userinfo response unconditionally (`buildUserInfo` L279-283, no scope
  check at all) — unlike `email`/`phone`, which *are* properly gated on
  `scope.contains(...)` immediately below (L288-296). So `profile` isn't false
  advertising for whether the claims exist, but it's meaningless as an
  access-control signal: those claims come back whether or not the token's scope
  includes `profile`.

If you're asked to actually implement `address` or make `offline_access`
scope-gating real, `AccessTokenMapper`'s comments are the two lines that have been
pointing at the gap the whole time.

## `token_endpoint_auth_methods_supported` vs. what `/token` actually parses

L53-55 claims `client_secret_basic, client_secret_post`. `client_secret_basic` is
real — every `/token` handler reads `Authorization: Basic` via
`findClientId`/`findClientSecret` (`OAuth2ProxyTokenResource` L265-283).
`client_secret_post` means the client puts `client_secret` in the
`application/x-www-form-urlencoded` body — that's
`buildTokenFromFormParameters` (L125-202), the one handler with
`@Consumes("application/x-www-form-urlencoded")`. Its `@FormParam` list (L139-147)
is `grant_type, code, nonce, redirect_uri, refresh_token, username, password,
code_verifier, client_id` — **there is no `@FormParam("client_secret")`**. A
`client_secret` sent in the form body on that endpoint is not read at all; only a
same-named *query* parameter (`q_client_secret`, L136) is captured, and it isn't
even merged into the call to `build(...)` (this exact gap is documented in the
`whydah-oauth2-token-endpoint-grant-dispatch` skill as a merge bug — here it
matters because it means the `client_secret_post` method this file claims to
support isn't implemented on the one endpoint shaped to support it). Re-verify this
field against `buildTokenFromFormParameters`'s `@FormParam`s before trusting it,
every time that method changes.

## Standard discovery fields that are missing given what's implemented

- **`code_challenge_methods_supported`** — not present anywhere in this file.
  PKCE (`S256`/`PLAIN`, see `whydah-oauth2-pkce-verification` skill) is fully
  implemented in `TokenService.createAccessToken` and `CodeChallengeMethod`. A
  strict OIDC/PKCE-aware client that only enables PKCE when the server
  advertises this field will skip it even though the server supports it.
- **`introspection_endpoint`** — `OAuth2ProxyVerifyResource` (`@Path("/verify")`,
  `OAUTH2TOKENVERIFY_PATH`) implements a bearer-token check (`GET /verify` with
  `Authorization: Bearer <jwt>`, 200/401) that is functionally a minimal
  introspection endpoint, but it is never mentioned in this discovery document.

## Checklist: updating this file in lockstep

Nothing below is enforced by a type system or a test — `getConfig()` is one
builder chain, so add the matching line here whenever you:

1. **Add/remove a scope** — update `scopes_supported` (L38-40) *and* check
   whether the claim is actually added anywhere (`AccessTokenMapper` /
   `TokenService.buildUserInfo`/`buildAccessToken`). A scope that exists only in
   this array is exactly the `address`/`offline_access` trap above.
2. **Add/remove a grant type** — update `grant_types_supported` (L44-46); see
   `whydah-oauth2-token-endpoint-grant-dispatch` for the three other places
   (`TokenService.createAccessToken`, and all three `OAuth2ProxyTokenResource`
   methods) a new grant type also has to be wired into.
3. **Add/remove a `response_type`** on `/authorize` — update
   `response_types_supported` (L41-43); cross-check against the
   `handleCode*Flow` methods in `OAuth2ProxyAuthorizeResource`.
4. **Change a client authentication method** — update
   `token_endpoint_auth_methods_supported`/`_signing_alg_values_supported`
   (L53-58), and actually trace it through all three `/token` handlers, not just
   one — see the `client_secret_post` gap above for what happens when you don't.
5. **Add/rename an endpoint path** — there is no constant reuse here; manually
   retype the new path into the relevant `*_endpoint`/`*_uri` field (see the
   table above), and consider whether it also needs a new field entirely
   (`introspection_endpoint`, `code_challenge_methods_supported`, etc. — this
   file currently omits both despite the underlying features existing).
6. **Change signing algorithm** — `id_token_signing_alg_values_supported`
   (L50-52) and `token_endpoint_auth_signing_alg_values_supported` (L56-58) both
   list only `RS256` today, which matches reality (see
   `whydah-oauth2-jwt-dual-signing-modes`: the HS256 path in `JwtUtils` is dead
   code). If that ever changes, this is the one place a relying party learns
   about it.
