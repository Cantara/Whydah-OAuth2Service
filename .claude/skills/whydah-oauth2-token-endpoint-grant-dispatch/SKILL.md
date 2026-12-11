---
name: whydah-oauth2-token-endpoint-grant-dispatch
description: Explains how OAuth2ProxyTokenResource's three overloaded /token handlers (GET, plain POST, form-urlencoded POST) each collect grant_type/code/client_id/nonce/client_secret/code_verifier differently and where the form-POST path silently drops query-string client_secret and code_verifier. Use this when adding a new OAuth2 grant type to Whydah-OAuth2Service, when a token request behaves differently depending on GET vs POST vs content-type, or when debugging why a client_secret or PKCE code_verifier sent as a query param on the form-POST endpoint is ignored.
---

# OAuth2ProxyTokenResource grant/param dispatch

`src/main/java/net/whydah/service/oauth2proxyserver/OAuth2ProxyTokenResource.java` exposes
`/token` three times, with three separate, hand-written parameter lists that are **not**
kept in sync with each other. Read this before touching any of them.

## The three handlers

| Method | HTTP | Params | Merge logic |
|---|---|---|---|
| `buildTokenGet` (~L65) | `GET` | `@QueryParam` only | none needed — single source |
| `buildTokenPost` (~L204) | `POST` (no `@Consumes`) | `@QueryParam` only | none needed — single source |
| `buildTokenFromFormParameters` (~L125) | `POST` `application/x-www-form-urlencoded` | **both** `@QueryParam` (prefixed `q_*`) and `@FormParam` (unprefixed) | form value wins, falls back to `q_*` if null |

All three ultimately call the same private
`build(client_id, client_secret, grant_type, code, nonce, redirect_uri, refresh_token, username, password, code_verifier)` (~L238), which calls
`TokenService.buildToken(...)` → `createAccessToken(...)` (`TokenService.java` ~L58/77),
which is where `grant_type` actually gets dispatched (`client_credentials` / `password` /
`authorization_code` / `refresh_token`, each via `.equalsIgnoreCase`).

## The merge bug in `buildTokenFromFormParameters` (verified, not inferred)

The method declares `q_client_secret` and `q_code_verifier` as `@QueryParam`s (L136, L137)
but the merge block (L162–L189) never reads either of them:

- **`client_secret`**: there is no `@FormParam("client_secret")` at all in this method, and
  the local `client_secret` variable is only ever assigned inside
  `if (basicAuth != null) { ... client_secret = findClientSecret(basicAuth); }` (L154–L160).
  If a caller POSTs form-urlencoded data with **no** `Authorization: Basic` header but puts
  `client_secret` on the query string, it is silently discarded — `client_secret` stays
  `null`. `buildTokenGet` and `buildTokenPost` don't have this problem; they take
  `client_secret` directly as a `@QueryParam` and only override it from Basic Auth if
  present.
- **`code_verifier`** (PKCE): `q_code_verifier` is captured but never referenced anywhere
  after that — dead parameter. Only the form field `code_verifier` reaches `build(...)`. A
  PKCE client that sends `code_verifier` on the query string of a form-urlencoded POST will
  have it silently ignored, and the subsequent `codeChallengeMethod.transform(code_verifier)`
  check in `TokenService.createAccessToken` (~L112) will fail against a `null` verifier.

Everything else in that merge block (`code`, `nonce`, `grant_type`, `client_id`,
`redirect_uri`, `refresh_token`, `username`, `password`) *is* correctly merged: form value
if present, else the `q_*` query value.

## The nonce auto-recovery asymmetry

Only `buildTokenFromFormParameters` has this fallback (L168–L171):

```java
if (nonce == null && code != null) {
    nonce = clientService.getNonce(code);
}
```

`buildTokenGet` and `buildTokenPost` have no equivalent — a GET or plain-POST caller that
omits `nonce` gets `null` passed straight through to `TokenService`, even though
`ClientService` could have recovered it from the authorization `code`. If you're chasing a
"nonce missing" bug, check which of the three endpoints the client actually hit before
assuming the bug is in `TokenService` or `AccessTokenMapper`.

## Error-branch asymmetry in `build(...)` (~L243–L250)

When `tokenService.buildToken(...)` returns `null`, the response code depends on
`grant_type` being exactly `"refresh_token"` (case-insensitive) → `410 GONE`; every other
grant type (including a brand-new one that legitimately failed) falls into the `else` →
`403 FORBIDDEN`. A new grant type that wants a different failure semantics on "no token"
needs its own branch here, not just in `TokenService`.

## Three places to touch when adding a new `grant_type`

Nothing here is a registry or enum — it's three independent `if`/`else if` ladders plus a
JSON literal. Miss one and the new grant type either 400s, silently no-ops, or works but
isn't advertised:

1. **`TokenService.createAccessToken`** (`TokenService.java` ~L77–L130) — add the actual
   `else if ("your_grant_type".equalsIgnoreCase(grant_type))` branch that builds the
   `accessToken`. This is the only place that does real work; everything upstream just
   plumbs strings through.
2. **`OAuth2DiscoveryResource.getConfig`** (`OAuth2DiscoveryResource.java` ~L44–L46) — the
   `grant_types_supported` JSON array currently lists exactly
   `authorization_code, refresh_token, password, client_credentials`. A grant type that
   works but isn't listed here will fail OIDC-conformant clients that check discovery
   metadata before calling `/token`.
3. **The resource parameter lists**, *if and only if* the new grant needs a request
   parameter that doesn't already exist in the ten the three methods currently share
   (`client_id`, `client_secret`, `grant_type`, `code`, `nonce`, `redirect_uri`,
   `refresh_token`, `username`, `password`, `code_verifier`). You then need the new
   `@QueryParam`/`@FormParam` added to **all three** methods on `OAuth2ProxyTokenResource`
   (not just one — see the merge-bug section above for what happens when a param exists on
   only some of them), threaded through `build(...)`, `TokenService.buildToken(...)`, and
   `createAccessToken(...)`. There's no shared parameter object; every hop is a positional
   argument list, so a new param added to one signature and forgotten on another compiles
   fine and just drops the value.

## Where NOT to look

Grant type *existence* and what each grant type is supposed to do at the product level is
covered by the `whydah-support-services` skill — this skill is only about the fragile
request-parameter plumbing inside `OAuth2ProxyTokenResource`/`TokenService` itself.
