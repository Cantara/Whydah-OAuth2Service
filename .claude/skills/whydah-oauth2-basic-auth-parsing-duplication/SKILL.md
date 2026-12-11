---
name: whydah-oauth2-basic-auth-parsing-duplication
description: Maps every place that touches the `Authorization: Basic <base64(client_id:client_secret)>` header in Whydah-OAuth2Service — the one real parser and its three repeated call sites in OAuth2ProxyTokenResource, plus a shadow re-implementation in a test that calls none of it and asserts nothing, plus a lookalike Bearer-token parser that is unrelated. Use this before changing how client_id/client_secret are extracted from Basic Auth, before adding a new endpoint that should accept client credentials this way, or when a Basic-Auth bug fix seems to "not take effect" everywhere.
---

# Basic-Auth client-credential parsing: where the copies actually are

The parsing logic itself is **not** spread across multiple resource classes today —
it lives in exactly one place. What's duplicated is the *call site* around it (3x in
one class) and a *shadow copy of the algorithm* in a test that never calls the real
code. Both are easy to miss a fix in, for different reasons.

## The one real parser

`src/main/java/net/whydah/service/oauth2proxyserver/OAuth2ProxyTokenResource.java`,
package-private instance methods near the bottom of the file:

- `findCredentials(String basicAuth)` (~L285–294) — the actual logic: checks
  `basicAuth.startsWith("Basic")` (no required space before `.length()` is stripped —
  `.trim()` handles that), base64-decodes, then `credentials.split(":", 2)` (limit 2,
  so a secret containing `:` survives intact; don't "simplify" this to `split(":")`,
  it would break secrets with colons).
- `findClientId(String basicAuth)` (~L265–273) — calls `findCredentials`, takes `[0]`.
- `findClientSecret(String basicAuth)` (~L275–283) — calls `findCredentials`, takes `[1]`.

All three log the raw `basicAuth` value at `info` level on every call, including the
decoded clientId/clientSecret (`log.info("Found clientSecret:" + clientSecret + "
from basicAuth:" + basicAuth)`) — i.e. **credentials go to the application log** at
`INFO`. If you're asked to fix a credential-leaking-to-logs issue, this is the method
to patch, and it's one fix in one place (the methods themselves aren't duplicated).

## What IS duplicated: the 3 call sites

Three HTTP handlers in the *same* class each hand-roll the identical 4-line dance
instead of sharing a helper:

| Handler | Lines | 
|---|---|
| `buildTokenGet` | ~L81–87 |
| `buildTokenFromFormParameters` | ~L154–160 |
| `buildTokenPost` | ~L221–227 |

Each does:
```java
String basicAuth = request.getHeader(ATHORIZATION);
if (basicAuth != null) {
    client_id = findClientId(basicAuth);
    log.info("...clientId:" + client_id);
    client_secret = findClientSecret(basicAuth);
    log.info("...client_secret:" + client_secret);
}
```
Note `ATHORIZATION` (L36) is the misspelled constant name, and its *value* is the
lowercase literal `"authorization"` — works fine (`HttpServletRequest.getHeader` is
case-insensitive per the servlet spec) but means grepping this file for
`"Authorization"` (capital A) will not find the header lookup.

Because the `if (basicAuth != null)` guard and the two `log.info` calls live in the
handler, not inside `findClientId`/`findClientSecret`, any change to *when* parsing
should be attempted or *how* it's logged (e.g. "treat blank header same as null",
"downgrade to debug logging", "don't log the raw header") needs the same edit mirrored
in all three handlers — the helper methods alone don't capture that behavior. The
existing `whydah-oauth2-token-endpoint-grant-dispatch` skill covers the rest of what
differs between these three handlers (param merging, nonce recovery, PKCE); this is
specifically about the Basic-Auth sliver of that duplication.

## What looks like a copy but isn't

`OAuth2ProxyVerifyResource.parseJwt` (`OAuth2ProxyVerifyResource.java` ~L22–30) also
reads an `Authorization` header and does prefix-stripping, but it's parsing a
`Bearer ` JWT for `/verify`, not `Basic` client credentials — different prefix,
different resource, no base64/colon-split involved. Don't assume a Basic-Auth fix
needs to touch this file too; it's unrelated by coincidence of both reading the same
header name.

`CommandGetOAuth2AccessToken.java` (`src/main/java/net/whydah/commands/oauth2/`,
~L68–75) is the **encode** side of the same wire format — it builds
`"Basic " + Base64.getEncoder().encodeToString((CLIENT_ID + ":" + CLIENT_SECRET).getBytes())`
to call an OAuth2 token endpoint as a client. It's not a copy of the decode logic, but
if the wire format ever changes (delimiter, charset, split limit), this is the other
half of the contract that has to agree with `findCredentials`.

## The shadow copy nobody runs against production code

`src/test/java/net/whydah/service/oauth2proxyserver/Base64EncodingAndDecodingTest.java`
does **not** call `findCredentials`/`findClientId`/`findClientSecret` at all. It
re-types the same "strip `Basic`, base64-decode" steps inline (its own lines 17–20)
and has **zero assertions** — `testbase64EncodingAndDecoding()` just runs the steps
and returns. Consequences:

- It will pass even if encoding/decoding is completely broken.
- If you change `findCredentials`'s actual behavior (e.g. require `"Basic "` with a
  trailing space, change the split limit, switch charset), this test won't catch the
  mismatch because it never calls the real method — it has its own private copy of the
  same three lines that will happily keep "passing" even as it drifts from production.

If you're fixing a Basic-Auth parsing bug, treat this test as a prompt to **replace**
its inline re-implementation with a real call to
`new OAuth2ProxyTokenResource().findCredentials(...)` (the method is package-private,
same package as the test) plus actual assertions — not as existing regression
coverage you can rely on.

## Checklist when touching this logic

1. Fix `findCredentials`/`findClientId`/`findClientSecret` in `OAuth2ProxyTokenResource.java` — one place.
2. If the fix changes *when* parsing is attempted or what gets logged around it, check all three call sites (`buildTokenGet`, `buildTokenFromFormParameters`, `buildTokenPost`) — they don't share that wrapper code.
3. If the wire format (prefix, charset, delimiter) changes, check `CommandGetOAuth2AccessToken.dealWithRequestBeforeSend` for the encode-side counterpart.
4. Do not assume `OAuth2ProxyVerifyResource.parseJwt` needs the same fix — it's Bearer, not Basic.
5. Fix or replace `Base64EncodingAndDecodingTest` rather than trusting it — it doesn't exercise the real code path.
