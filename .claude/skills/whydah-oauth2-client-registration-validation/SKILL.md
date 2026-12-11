---
name: whydah-oauth2-client-registration-validation
description: Explains how `net.whydah.service.clients.Client`/`ClientRepository`/`ClientService` map an OAuth2 `client_id` to a Whydah `applicationID` via reversible crypto (not a lookup table), how `isClientValid`/`getClient` decide a client is real (including a live `"CLIENT_ID"` backdoor), and how the authorization-code-to-nonce map works. Use this when a `client_id` isn't resolving to the expected application, when adding/changing client validity checks, when HIDDEN-tagged applications behave unexpectedly as OAuth2 clients, or when tracing where the `nonce` for a `code` comes from at the token endpoint.
---

# Whydah OAuth2 client registration & validation

Covers the client-registry layer itself: `net.whydah.service.clients.Client`,
`ClientRepository`, `ClientService`, and `net.whydah.util.ClientIDUtil`. For how the
token endpoint *consumes* this layer (grant dispatch, param merging), see
`whydah-oauth2-token-endpoint-grant-dispatch` instead — this skill stays below that line.

## `client_id` is not stored — it's derived by reversible crypto

There is no "generate and store a client_id" step. `ClientIDUtil` (src/main/java/net/whydah/util/ClientIDUtil.java)
turns a Whydah `applicationId` (a UUID-shaped string) into an OAuth2 `client_id` and back,
purely algorithmically:

- `getClientID(applicationId)`: XOR each hex nibble of `applicationId` against a fixed
  `padding` string (`xorHex`, L59), then AES/CBC/PKCS5Padding-encrypt the result
  (`encrypt`, L66) with a key derived from `keyPassword` via PBKDF2WithHmacSHA256
  (`generateNewKey`, L158–178, salt `"jkjk"`, IV hardcoded to 16 zero bytes, L29).
- `getApplicationId(clientId)`: reverses it — decrypt then un-XOR (L44–52).

**Both `padding` and `keyPassword` ship as plaintext defaults in every properties file**
(`oauth2.module.padding` / `oauth2.module.keysecret` in `application.properties`,
`application_whydah.properties`, `application_local.properties` — all three currently set
to the same values: an 86-char `1111...1` padding and `keyPassword`). If an environment
doesn't override these, `client_id` is a deterministic, reversible encoding of
`applicationId` that anyone with the source can decrypt — it is an *obfuscated identifier*,
not a secret or an opaque handle. If `Configuration.getString(...)` throws at class-init
time, `ClientIDUtil`'s static block (L26–42) silently falls back to those same hardcoded
values rather than failing startup — so a broken config lookup is invisible at runtime.

`getClientID` also short-circuits to the literal string `"null"` (not Java `null`) when
`applicationId` is `null` or under 3 chars (L56–58) — a bogus clientId derived this way will
still be a non-null `String` downstream.

## `ClientRepository`: two unrelated Hazelcast maps, not a DB

`ClientRepository` (src/main/java/net/whydah/service/clients/ClientRepository.java) wraps
two `IMap`s from `HazelcastMapHelper.register(...)`:

- `clients` → Hazelcast map `"clients_Map"`, keyed by `clientId` → `Client`.
- `codemap` → Hazelcast map `"nonce_Map"`, keyed by authorization `code` → `nonce` string.

`HazelcastMapHelper.register` prefixes the map name with an AWS tag value read from the
Hazelcast config (`tag + "_" + name`, HazelcastMapHelper.java L44–53). Two OAuth2Service
clusters sharing a Hazelcast network but configured with the *same* AWS tag will silently
share `clients_Map`/`nonce_Map` entries; this is the only thing that namespaces them.

`getClientByClientId` (L43–53) does a plain `clients.get(clientId)` — no fallback, no
decrypt-and-refetch. That recovery path lives one layer up, in `ClientService.getClient`.

## `ClientService.isClientValid` has a live test backdoor

`isClientValid(clientId)` (ClientService.java L58–76):

```java
Client client = clientRepository.getClientByClientId(clientId);
if (client != null) {
    isValid = true;
} else if (clientId != null && clientId.equals("CLIENT_ID")) {
    //FIXME remove when test no longer need this
    isValid = true;
}
```

The literal string `"CLIENT_ID"` is treated as *always valid*, with zero registry lookup,
regardless of environment. This isn't hypothetical leftover naming — `net.whydah.commands.oauth2.CommandGetOAuth2AccessToken`
and `CommandAuthorizeOAuth2Application` both declare a field `private String CLIENT_ID = "CLIENT_ID";`
used as the actual request parameter value, so any caller using those command helpers
as-is (or anyone who just sends `client_id=CLIENT_ID`) passes validation in every
environment where this code runs, including production, because the `FIXME` was never
acted on.

Only `isClientValid` has this escape hatch. `getClient(clientId)` (below) does not — it has
no equivalent for `"CLIENT_ID"` and will try to decrypt it as a real applicationId and fail
over to a remote `fetchApplication` call that returns `null`.

## `ClientService.getClient`: cache-miss triggers a synchronous remote fetch, every time

`getClient(clientId)` (L204–225):

1. Local cache hit via `clientRepository.getClientByClientId(clientId)` → return it.
2. On a miss, calls `trottleOk()` (L252–254) — which is `return true;` unconditionally.
   Despite the name, there is **no actual throttling**; every cache miss does a live
   `CommandGetApplication` call against the Whydah admin API (`fetchApplication`, L233–250).
3. Decrypts `applicationId` from `clientId` via `ClientIDUtil.getApplicationId`.
4. If the fetched `Application` has the `"HIDDEN"` tag, it's filtered out and `getClient`
   returns whatever `client` was before (i.e. `null` from step 1) — the application is
   real, decryptable, and exists in Whydah, but `ClientService` will never materialize or
   cache it as an OAuth2 `Client`. Note `ClientIDUtil` itself doesn't know about `HIDDEN` —
   decrypting a HIDDEN app's `clientId` back to its `applicationId` still works fine; it's
   only this validation/caching layer that refuses it.
4b. If `fetchApplication` returns `null` (e.g. admin user not logged in — `fetchApplication`
    logs a warning and returns `null` when `credentialStore.getAdminUserTokenId()` is
    `null`, L240–241), `getClient` returns `null` directly (L220) — the newly-built `client`
    local variable from step 3 is irrelevant on this path.
5. Otherwise builds a `Client` via `buildClient(Application)` and adds it to the repo cache
   (`clientRepository.addClient`) — this is the *only* place a newly-discovered client gets
   persisted outside the periodic full `rebuildClients()` refresh.

`getApplicationByClientId(clientId)` (L227–231) is a thinner sibling: always decrypts and
always calls `fetchApplication` — no repository cache check at all, no HIDDEN filtering.

## Background refresh: `rebuildClients()`, every 90s, HIDDEN-filtered

`startProcessWorker()` (L271–289) schedules `startClientRepoUpdater` → `rebuildClients()`
(L82–105) at a fixed delay: first run after 10s, then every 90s, via a single-thread
`ScheduledExecutorService`. `rebuildClients` pulls the *entire* application list from
Whydah (`credentialStore.getWas().getApplicationList()`), filters out `HIDDEN`-tagged
apps, rebuilds the whole `Client` set, and calls `clientRepository.replaceClients(...)`
(which merges by put, not clear-then-put — stale entries for apps removed from Whydah are
never evicted from the Hazelcast map by this path). `isRunning` and `scheduledThreadPool`
are `static`, so multiple `ClientService` instances in the same JVM share one scheduler
and only the first one's `startProcessWorker()` call actually schedules anything.

## `buildClient`: two silent single-value truncations per application

`buildClient(Application)` (L107–134) builds the cached `Client` from a Whydah
`Application` and has two truncating loops worth knowing about:

- **Redirect URL** (`findRedirectUrl`, L153–185): starts from `application.getApplicationUrl()`,
  then iterates **all** `ApplicationACL` entries and overwrites `redirectUrl` with the
  `ApplicationACLPath` of *every* ACL whose `getAccessRights()` contains
  `ApplicationACL.OAUTH2_REDIRECT` — no `break`. If an application has more than one ACL
  entry granting `OAUTH2_REDIRECT`, the **last** one in iteration order silently wins; this
  is easy to miss when debugging "why is my redirect_uri wrong" against an app with
  multiple ACL rows. (There's a commented-out `isValidURL` guard, L166–172 — URL validation
  on this path is currently dead code.)
- **JWT roles by scope** (L113–124): loops `application`'s tags looking for any starting
  with `jwtroles-` (case-insensitive prefix match on a lower-cased tag name), splits the
  tag value on `;` into roles for that scope — then **`break`s on the first match** (L122).
  An application tagged with both `jwtroles-openid` and `jwtroles-profile` will only ever
  get one of them (whichever `ApplicationTagMapper.getTagList` returns first) into
  `jwtRolesByScope`; the rest are silently dropped, not merged.

## Nonce-by-code: write-many, read-once, never evicted

`ClientService.addCode`/`getNonce` are pure pass-throughs to `ClientRepository`'s
`codemap`. Four call sites in `OAuth2ProxyAuthorizeResource` (L327, 486, 547, 608) call
`addCode(code, nonce)` when minting an authorization code. Exactly one consumer reads it
back: `OAuth2ProxyTokenResource` L169, as a fallback only when the token request didn't
already carry a `nonce` — `if (nonce == null && code != null) { nonce = clientService.getNonce(code); }`
(this is the same fallback documented as asymmetric across GET/POST/form-POST handlers in
`whydah-oauth2-token-endpoint-grant-dispatch`).

Nothing in this codebase ever removes an entry from `codemap` after it's read, and nothing
expires it — `ClientRepository` has no TTL config on the `"nonce_Map"` Hazelcast map and no
delete-after-read call. Every authorization code ever issued leaves a `code → nonce` entry
in the cluster-wide map indefinitely (bounded only by whatever Hazelcast eviction/TTL policy,
if any, is configured at the `hazelcast.config` XML level — not in this repo's Java code).

## Practical checklist when `client_id` doesn't resolve

1. Is it literally `"CLIENT_ID"`? → always valid per `isClientValid`, but `getClient` will
   try to decrypt it and fail/return `null`. Different methods disagree on this clientId.
2. Does `ClientIDUtil.getApplicationId(clientId)` round-trip against a real applicationId
   using the *same* `oauth2.module.padding`/`oauth2.module.keysecret` the clientId was
   minted with? A mismatch between environments (e.g. clientId minted under
   `application_whydah.properties` config, validated under a different override) breaks
   silently — decrypt just produces garbage, no exception surfaces to the caller.
3. Is the underlying Whydah `Application` tagged `HIDDEN`? → `getClient`/`rebuildClients`
   will both refuse to surface it as an OAuth2 client, even though it exists and decrypts
   fine.
4. Is `credentialStore.getAdminUserTokenId()` populated? → `fetchApplication` silently
   returns `null` (just a `log.warn`) if the service's own admin session isn't logged in,
   which makes every cache-miss `getClient` call look like "client doesn't exist."
