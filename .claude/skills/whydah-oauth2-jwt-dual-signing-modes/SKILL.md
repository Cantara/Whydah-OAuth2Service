---
name: whydah-oauth2-jwt-dual-signing-modes
description: Explains the two parallel JWT signing paths in JwtUtils (HS256 with the shared ConstantValues.KEYSECRET vs RS256 with RSAKeyFactory's key pair) and which one is actually wired up. Use this when adding or changing any code that issues or verifies a JWT in Whydah-OAuth2Service and you have to decide which JwtUtils method to call, or when reviewing a PR that calls JwtUtils.generateJwtToken/getClaims instead of the RSA-named variants.
---

# JWT dual signing modes in `JwtUtils`

`src/main/java/net/whydah/util/JwtUtils.java` has two unrelated signing paths living
side by side. Only one of them is actually live. Picking the other one by habit
(shorter method name, no "RSA" in it) produces a token the rest of the system can't
verify.

## The two paths

| | HS256 (shared secret) | RS256 (key pair) |
|---|---|---|
| Sign | `generateJwtToken(jti, subject, issuer, audience, claims, expiration)` (line 28) and `generateJwtToken(claims, expiration)` (line 42) — `.signWith(SignatureAlgorithm.HS256, ConstantValues.KEYSECRET)` | `generateRSAJwtToken(claims, expiration)` (line 52) — `.signWith(SignatureAlgorithm.RS256, RSAKeyFactory.getKeyPair().getPrivate())`, also sets `kid` header to `RSAKeyFactory.getKId()` |
| Verify | `getClaims(String token)` (line 98) — `Jwts.parser().setSigningKey(ConstantValues.KEYSECRET)` | `parseRSAJwtToken(...)` / `validateRSAJwtToken(...)` — resolve the key per-request via `keyResolver` → `RSAKeyFactory.findPublicKey(keyId)` from the token's `kid` header |

## RS256 is the one actually wired up

Every real call site in the codebase uses the RSA-named methods:

- `AccessTokenMapper.java:245,288,308` → `JwtUtils.generateRSAJwtToken(...)`
- `Oauth2ProxyLogoutResource.java:167` → `JwtUtils.parseRSAJwtToken(id_token_hint)`
- `OAuth2UserResource.java:35` → `JwtUtils.parseRSAJwtToken(request)`
- `OAuth2ProxyVerifyResource.java:35` → `JwtUtils.validateRSAJwtToken(jwt)`

This matches the OIDC discovery document the service publishes itself
(`OAuth2DiscoveryResource.java`, `/.well-known/openid-configuration`):
`id_token_signing_alg_values_supported` and `token_endpoint_auth_signing_alg_values_supported`
both list **only** `"RS256"`. The public keys are served at `/.well-known/jwks.json`
via `RSAKeyFactory.getRsaKeys()`. Any external relying party validates against that
JWKS endpoint — it has no way to validate an HS256 token, because it has no access to
`ConstantValues.KEYSECRET`.

## The HS256 path is dead code, and that's the trap

Grep the whole repo (`grep -rn "generateJwtToken\|JwtUtils.getClaims" --include=*.java .`)
and the only hits are the method definitions themselves — nothing in `src/main` or
`src/test` calls `generateJwtToken(...)` or `getClaims(...)`. It compiles, it looks
exactly as legitimate as the RSA path, and its name is actually *shorter and more
generic* than `generateRSAJwtToken` — the natural trap is a future change that calls
`JwtUtils.generateJwtToken(...)` for a "new" token type because it reads as the
default/simple option.

If that happens:
- The resulting token is HS256, but `parseRSAJwtToken`/`validateRSAJwtToken` (what every
  real verifier in this service calls) will reject it outright — the signing-key
  resolver only knows how to look up RSA public keys by `kid`, and an HS256 token has
  no usable `kid`.
- An external relying party following this service's own `/.well-known/openid-configuration`
  will reject it too, since only RS256 is advertised as supported.
- The matching verifier, `getClaims(String)`, is just as dead as the signer — nothing
  calls it, so a bug introduced there (e.g. the secret rotating) would not surface
  until someone goes looking for it specifically.

## The shared secret itself is a soft default

`ConstantValues.KEYSECRET` is loaded from `oauth2.module.keysecret`. In
`src/main/resources/application.properties` that key is set to the literal value
`keyPassword`. If the HS256 path were ever wired into a real flow without that
default being overridden per-environment, every environment running with the
checked-in default would share the same signing secret. (`oauth2.module.rsa_keyid`,
by contrast, is a real key id used to look up a per-environment key pair via
`RSAKeyFactory`/`RSAKeyHelper`.)

## Rule of thumb

- New JWT issuance or verification code in this repo → use the `*RSAJwtToken*`
  methods. Treat `generateJwtToken(...)` and `getClaims(...)` as legacy/unused;
  don't add new callers to them without first checking whether the consumer really
  can't do RS256 + JWKS.
- If you're reviewing a diff and see a bare `JwtUtils.generateJwtToken(` or
  `JwtUtils.getClaims(` call appear, that's worth flagging — it's reintroducing a path
  with no verifier wired to the rest of the service.
- This skill is about which *algorithm* gets chosen and why that choice matters here;
  it is not about the RS256 key rotation/storage mechanics in `RSAKeyFactory`/
  `RSAKeyHelper` or about how the token endpoint dispatches between grant types —
  those are separate concerns.
