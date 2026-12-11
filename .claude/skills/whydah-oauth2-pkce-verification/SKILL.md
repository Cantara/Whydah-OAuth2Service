---
name: whydah-oauth2-pkce-verification
description: Covers the PKCE (RFC 7636) code_challenge/code_verifier flow in Whydah-OAuth2Service — the CodeChallengeMethod enum (S256/PLAIN/NONE), where code_challenge is captured at /authorize and stored on UserAuthorizationSession, and exactly where TokenService.createAccessToken verifies code_verifier during the authorization_code exchange. Use this when adding/debugging a code_challenge_method, diagnosing a "Transform algorithm not supported" (8008) or "Invalid code verifier" (8009) error, or wiring a new client/test through the PKCE path.
---

# Whydah OAuth2 PKCE Verification

## Where PKCE actually lives

Four files carry the whole flow — there is no separate "PKCE service":

- `src/main/java/net/whydah/service/clients/CodeChallengeMethod.java` — the enum with the transform logic
- `src/main/java/net/whydah/service/authorizations/UserAuthorizationSession.java` — carries `codeChallenge`/`codeChallengeMethod` from `/authorize` through to `/token`
- `src/main/java/net/whydah/service/oauth2proxyserver/TokenService.java` — `createAccessToken(...)` (around line 104-120) does the actual verification
- `src/main/java/net/whydah/service/oauth2proxyserver/OAuth2ProxyAuthorizeResource.java` — `handleCodeFlow(...)` (around line 324-330) is what puts `code_challenge`/`code_challenge_method` into the `UserAuthorizationSession` in the first place

## The enum: `CodeChallengeMethod`

```java
public enum CodeChallengeMethod {
    S256 { ... SHA-256 digest, Base64 URL-safe, no padding ... },
    PLAIN { return codeVerifier; },
    NONE { throw new UnsupportedOperationException(); }
}
```

- `S256.transform(verifier)` = `Base64.getUrlEncoder().withoutPadding().encodeToString(SHA256(verifier.getBytes(US_ASCII)))` — standard RFC 7636 §4.2.
- `PLAIN.transform(verifier)` is the identity function — challenge *is* the verifier.
- `NONE.transform(...)` always throws `UnsupportedOperationException`. `NONE` is never meant to be `.transform()`'d — it's a sentinel the caller branches on (see below), not a real challenge method. Don't "fix" it by making it return something; that would change the no-PKCE semantics.

## Verification point: `TokenService.createAccessToken`

This is the only place `code_verifier` is checked, and it only runs for `grant_type=authorization_code` **and** only when the stored session actually has a non-empty `codeChallenge`:

```java
if (uauth.getCodeChallenge() != null && uauth.getCodeChallenge().length() > 0) {
    try {
        CodeChallengeMethod codeChallengeMethod = Optional.ofNullable(uauth.getCodeChallengeMethod())
                .map(String::toUpperCase)
                .map(CodeChallengeMethod::valueOf)
                .orElse(CodeChallengeMethod.PLAIN);
        if (codeChallengeMethod == CodeChallengeMethod.NONE) {
            accessToken = buildAccessToken(client_id, code, nonce, uauth);           // PKCE skipped
        } else if (codeChallengeMethod.transform(code_verifier).equals(uauth.getCodeChallenge())) {
            accessToken = buildAccessToken(client_id, code, nonce, uauth);           // verified
        } else {
            throw AppExceptionCode.CODEVERIFIER_INVALID_8009;
        }
    } catch (IllegalArgumentException e) {
        throw AppExceptionCode.CODECHALLENGEMETHOD_NOTSUPPORTED_8008;
    }
} else {
    accessToken = buildAccessToken(client_id, code, nonce, uauth);                   // no challenge stored at all
}
```

Key gotchas, all verified by reading this exact block:

1. **Case handling**: `uauth.getCodeChallengeMethod()` is upper-cased before `CodeChallengeMethod.valueOf(...)`, so `"s256"`, `"S256"`, `"plain"` all work — but anything that doesn't match `S256`/`PLAIN`/`NONE` after upper-casing throws `IllegalArgumentException`, caught and rethrown as **`AppExceptionCode.CODECHALLENGEMETHOD_NOTSUPPORTED_8008`** (HTTP 400). This is the error you get for a typo'd method, not for a bad verifier.
2. **Missing method defaults to `PLAIN`**, not `S256` and not an error — `Optional.ofNullable(...).orElse(CodeChallengeMethod.PLAIN)`. If a client sends `code_challenge` but omits `code_challenge_method`, the server assumes the challenge *is* the verifier.
3. **A mismatched verifier throws `AppExceptionCode.CODEVERIFIER_INVALID_8009`** (HTTP 400, "Invalid code verifier") — distinct from 8008 above. If you're debugging a PKCE failure, the error code tells you whether it's the method name or the verifier value that's wrong.
4. **PKCE is opt-in per authorization request.** If `code_challenge` was never set on the `/authorize` call (so `uauth.getCodeChallenge()` is null/empty on the stored `UserAuthorizationSession`), `code_verifier` on `/token` is silently ignored — there's no error, no check, token issues normally. This is a deliberate backward-compat path for non-PKCE clients, not a bug, but it means a client that *thinks* it's doing PKCE but mistyped `code_challenge` as empty/blank at `/authorize` gets zero enforcement at `/token`.
5. **`code_verifier` plumbing**: at `/token`, `code_verifier` arrives as `code_verifier` on `OAuth2ProxyTokenResource` (all three of `buildTokenGet`, `buildTokenFromFormParameters`, `buildTokenPost` accept it as `@QueryParam`/`@FormParam`) and flows unchanged through `TokenService.buildToken(...)` → `createAccessToken(...)`. There's no fallback/merge logic for `code_verifier` like there is for `code`/`nonce`/`client_id` in `buildTokenFromFormParameters` — if a client sends it as a query param on a form-encoded POST, it will be missed (only `@FormParam code_verifier` is read into the param actually passed to `build(...)`; the `@QueryParam` version `q_code_verifier` is accepted but never merged in, unlike `q_code`/`q_nonce`/etc.). This is a real asymmetry versus the other params in that method — worth checking first if a verifier "isn't being seen" on that endpoint.

## Where `code_challenge`/`code_challenge_method` are captured (the other half)

`OAuth2ProxyAuthorizeResource` takes both as query/form params at `/authorize` and `/authorize/acceptance` (GET and POST), defaulting `code_challenge_method` to `"plain"` (lowercase, fine — it's upper-cased later) via `@DefaultValue("plain")` on the initial `GET`. They're threaded through `OAuthenticationSession` (the pre-login SSO session) and only land on a `UserAuthorizationSession` once the user actually authenticates, in `handleCodeFlow(...)`:

```java
UserAuthorizationSession userAuthorization = new UserAuthorizationSession(code, scopes,
        userToken.getUid().toString(), redirect_uri, userToken.getUserTokenId(), nonce,
        code_challenge, code_challenge_method);
```

Only `handleCodeFlow` (plain `code` response_type) and its siblings `handleCodeIdTokenFlow`/`handleCodeTokenFlow`/`handleCodeIdTokenTokenFlow` construct a `UserAuthorizationSession` carrying the challenge — the pure `token`/`id_token` implicit flows never create one, since there's no code to redeem and thus nothing for PKCE to protect.

## Testing

`src/test/java/net/whydah/service/oauth2proxyserver/OAuth2SecurityTest.java` has a full PKCE round-trip (`testAuthorizationCodeFlowWithPKCE`) and the reference verifier/challenge generators (`generateCodeVerifier` — 64 random bytes, URL-safe base64; `generateCodeChallenge` — SHA-256 + URL-safe base64, matching `CodeChallengeMethod.S256` exactly). Note the whole class is `@Ignore("Test needs client registration before running")` — it won't run in CI as-is; treat it as a worked example / manual-run harness, not a regression gate.

## Quick diagnosis table

| Symptom | Cause | Where to look |
|---|---|---|
| 8008 `Transform algorithm not supported` | `code_challenge_method` isn't `S256`/`PLAIN`/`NONE` (case-insensitive) | `TokenService.createAccessToken`, the `catch (IllegalArgumentException e)` |
| 8009 `Invalid code verifier` | `transform(code_verifier)` doesn't equal the stored `code_challenge` | same block, the `else` branch |
| Verifier silently ignored | `code_challenge` was empty/null on the `/authorize` call that minted the code | `UserAuthorizationSession.getCodeChallenge()` on the matched session |
| Verifier "not received" on POST /token | Sent as query param instead of form param on `buildTokenFromFormParameters` | `OAuth2ProxyTokenResource` — `code_verifier` has no query/form merge, unlike `code`/`nonce` |
