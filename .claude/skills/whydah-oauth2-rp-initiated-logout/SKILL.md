---
name: whydah-oauth2-rp-initiated-logout
description: Explains Oauth2ProxyLogoutResource's single /logout endpoint, which dispatches on the presence of client_id into a legacy-OAuth2 path and an OIDC RP-Initiated Logout 1.0 path (id_token_hint, post_logout_redirect_uri), and the confirmation dialog whose enabling flag is hardcoded off in source. Use this when adding or debugging a client's logout flow, when state or post_logout_redirect_uri gets silently dropped during logout, when the logout confirmation page never appears, or when deciding whether a new client should use client_id/logout_uri or id_token_hint/post_logout_redirect_uri.
---

# Oauth2ProxyLogoutResource — RP-Initiated Logout

`src/main/java/net/whydah/service/oauth2proxyserver/Oauth2ProxyLogoutResource.java`,
mounted at `/logout` (`OAUTH2LOGOUT_PATH`). One `@GET` and one `@POST` handler take the
same parameter set and both dispatch the same way:

```java
if (client_id != null) {
    return processOauth2Logout(client_id, logout_uri, userTokenId, request, response);
} else {
    return processOpenIDConnectLogout(id_token_hint, post_logout_redirect_uri, state, userTokenId, request, response);
}
```

`userTokenId` always starts from `CookieManager.getUserTokenIdFromCookie(request)` —
there is no `usertoken_id` request parameter on `/logout` itself (only on `/logout/confirm`,
see below).

## Two incompatible call shapes, same endpoint

- **Legacy OAuth2** (`client_id` present): `processOauth2Logout` (~L128). Redirect target is
  `logout_uri` verbatim if given, else resolved via `clientService.getClient(client_id)`
  → `getRedirectUrl()` then `getApplicationUrl()`. **Unguarded**: `ClientService.getClient`
  (`ClientService.java` ~L204) can return `null` when the client isn't in the repository and
  the fallback `fetchApplication` lookup also misses — this path does not null-check before
  calling `client.getRedirectUrl()`, unlike the OIDC path below which wraps the equivalent
  lookup in try/catch. A bad/unknown `client_id` with no `logout_uri` throws, not a clean
  error response.
- **OIDC RP-Initiated Logout 1.0** (`client_id` absent): `processOpenIDConnectLogout`
  (~L155), using `id_token_hint` / `post_logout_redirect_uri` / `state` per spec.

Don't assume `client_id` is just "another optional param" on the OIDC path — its mere
presence (any non-null value) is what routes the request away from RP-Initiated Logout
entirely, even if `id_token_hint` is also set.

## `post_logout_redirect_uri` is only honored if `id_token_hint` is *also present* — and not yet validated

```java
if (post_logout_redirect_uri != null) {
    if (id_token_hint != null) {
        redirectUri = post_logout_redirect_uri;
    }
}
```

This assignment happens **before** `id_token_hint` is parsed or validated — it only checks
that the parameter is non-null. A client that sends `post_logout_redirect_uri` without any
`id_token_hint` gets it silently dropped (falls through to the client-lookup-by-audience
branch below, which also needs `id_token_hint`, so the request ends up redirect-less). A
client that sends a garbage/expired `id_token_hint` alongside a valid
`post_logout_redirect_uri` still gets `redirectUri` set to that value — there is no check
that the redirect URI is actually registered to the token's audience in that case, because
the registered-client lookup only overrides `redirectUri` when it's still `null`.

## `id_token_hint` parsing failure is silent

```java
Claims claims = JwtUtils.parseRSAJwtToken(id_token_hint);
if (claims != null) { ... }
```

`JwtUtils.parseRSAJwtToken(String)` (`JwtUtils.java` ~L75) catches every exception
internally, logs an error, and returns `null` — it never throws out to the resource. An
expired, malformed, or wrong-key-signed `id_token_hint` is therefore indistinguishable here
from "nothing useful in the hint": `claims` is just `null`, `userTokenId`/`username` stay at
whatever the cookie gave, and the client-audience-based redirect-URI lookup is skipped. If
you're debugging "logout doesn't pick up the right client's redirect URL," check the logs
for `JwtUtils`'s own error line, not this resource — this resource logs nothing on that
path.

## Confirmation dialog: gated by a flag that's hardcoded off

`processOpenIDConnectLogout` only renders `LogoutConfirmation.ftl` when *both* a
`redirectUri` was resolved **and** `ConstantValues.LOGOUT_CONFIRM_ENABLED` is `true`. That
field (`ConstantValues.java` L27) is:

```java
public static boolean LOGOUT_CONFIRM_ENABLED = false;
```

— a bare hardcoded default with **no** corresponding `Configuration.getBoolean(...)`
assignment in the class's static initializer (unlike `CONSENT_SCOPES_ENABLED` and
`TEST_DUMMY_TOKEN_ENABLED` right next to it, which *are* wired to config keys). Repo-wide
grep turns up exactly two references to `LOGOUT_CONFIRM_ENABLED`: the declaration and the
`if` in this resource. In practice the confirmation dialog is dead in any build that hasn't
hand-edited this field and recompiled — don't go looking for a `logout_confirm_enabled`
property in `whydah.properties`/`Configuration`; it doesn't exist. If a client needs the
confirmation UX, this is the line to flip (and ideally wire to config while you're there).

## When the dialog *is* reachable: `state` never survives the round trip

`LogoutConfirmation.ftl` (`src/main/resources/templates/LogoutConfirmation.ftl`) renders the
hidden `state` field conditionally:

```ftl
<#if nonce??>
<input type="hidden" id="state" name="state" value="${state}">
</#if>
```

but the model built in `processOpenIDConnectLogout` (~L205) only ever puts `logoURL`,
`usertoken_id`, `redirect_uri`, `state`, and `username` into the FreeMarker model — **never**
`nonce`. `nonce??` is therefore always false, the `state` input is never emitted, and
`Oauth2ProxyLogoutResource.confirmLogout` (`/logout/confirm`, ~L50) always reads
`formParams.getFirst("state")` as `null` regardless of what `state` the original `/logout`
request carried. Any caller relying on `state` surviving a confirmed logout is silently
broken today. Fix is either the template condition (`<#if state??>`) or adding `nonce` to the
model — check which one the caller actually expects before changing it.

## `confirmLogout` trusts the form, not the cookie, for *which* token to release

`confirmLogout` (~L53) reads `usertoken_id` straight from the posted form field (the hidden
input `LogoutConfirmation.ftl` set from the original `userTokenId`) and calls
`authorizationService.releaseUserToken(usertoken_id)` with that value directly — it does not
re-derive the token id from the request cookie the way the `/logout` entry points do. It
also does `accepted.trim()` on `formParams.getFirst("accepted")` with no null check
(~L62) — a confirm POST missing the `accepted` field throws an NPE (500) instead of a clean
4xx.

## Where NOT to look

Token issuance, STS calls, and discovery metadata are covered by `whydah-sts-development`
and the token-endpoint skills in this repo — this skill is only about the `/logout` and
`/logout/confirm` resource and its template, not about how the user token itself is minted
or validated elsewhere in the system.
