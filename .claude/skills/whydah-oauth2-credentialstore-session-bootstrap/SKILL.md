---
name: whydah-oauth2-credentialstore-session-bootstrap
description: Covers how Whydah-OAuth2Service's CredentialStore (src/main/java/net/whydah/service/CredentialStore.java) wires itself to STS/UAS at startup via WhydahApplicationSession2.getInstance(), where the required config keys come from, how admin-user tokens are acquired separately from the application token, and what hasWhydahConnection() actually does and doesn't verify. Use this when debugging a CredentialStore startup failure, a "User admin is not logged in" log line, a /health response with hasApplicationToken=false, or when changing applicationid/applicationsecret/adminuserid/adminusersecret in this proxy's config.
---

# CredentialStore session bootstrap (Whydah-OAuth2Service)

`CredentialStore` (`src/main/java/net/whydah/service/CredentialStore.java`) is this proxy's
only connection point to the backend Whydah STS/UAS. It is HK2-bound as a singleton in
`JerseyConfig.ServiceBinder` (`src/main/java/net/whydah/config/JerseyConfig.java:58`) and
injected into `HealthResource`, `ClientService`, `UserAuthorizationService` and
`OAuth2ProxyTokenResource`.

## Config keys it reads (all via `net.whydah.util.Configuration.getString`)

| Key | Used for | Default (`application.properties`) |
|---|---|---|
| `securitytokenservice` | STS base URL passed as `stsUri` | `https://whydahdev.cantara.no/tokenservice/` |
| `useradminservice` | UAS base URL passed as `uasUri` | `https://whydahdev.cantara.no/useradminservice/` |
| `applicationid` | this proxy's own app identity | `402222` (note: the file also has a commented-out UUID-style id, `b88b57ca-7bbf-4771-8ff5-893dbcd0c55f` — if pointing at an environment that expects the UUID form, a numeric id here will authenticate against the wrong/non-existent application and fail silently, see below) |
| `applicationname` | logged alongside applicationid at startup | `Whydah-OAuth2Service-2` |
| `applicationsecret` | app-level shared secret | plaintext in the committed dev file |
| `adminuserid` / `adminusersecret` | the UAS admin user this proxy logs on as for admin-level calls | `useradmin` / `useradmin42` |

`Configuration` layers these in order (see `src/main/java/net/whydah/util/Configuration.java`):
`application.properties` → `application_<env>.properties` (`-Denv=...`, default `local`) →
`./application_override.properties` (relative to CWD) → `-Doauth2.configuration=<path>`.
A CredentialStore misconfiguration is almost always traceable to one of these four files
winning over the one you think is active — check `Configuration.getPropertySources()` /
`getPropertyOverrides()` (exposed, but nothing currently logs them automatically; call
`Configuration.logProperties()` or add a temporary caller if you need to see which file won).

## Two separate logons, two separate failure modes

`CredentialStore` constructs **one** application-level session and, on demand, mints
**admin-user** tokens. These are not the same thing and are not equally well guarded.

**1. Application session** — `was = WhydahApplicationSession2.getInstance(stsUri, uasUri,
myApplicationCredential)`. This returns a JVM-wide singleton (confirmed by decompiling
`net.whydah.sso.session.DefaultWhydahApplicationSessionSingleton` in
`Whydah-Java-SDK-3.1.13.jar`, pulled in transitively through `Whydah-Admin-SDK`
`${whydah-admin-sdk-version}` = `3.1.12` in `pom.xml`): a Bill Pugh holder class whose static
initializer runs exactly once per JVM, reading whatever `(sts, uas, appCred)` was last stashed
in an `AtomicReference` *at that moment*. `CredentialStore`'s own `was` field is `static` too,
and it's HK2-singleton-bound on top of that — three independent layers all assuming "only one
instance, ever." In normal production use that's fine. It stops being fine the moment anything
in-process constructs a second `CredentialStore` with different credentials (e.g. a test harness
that builds one `CredentialStore` per test case with different `Configuration` overrides, or two
Jersey `ServiceLocator`s in the same JVM as in
`HK2WiringIntegrationTest.java` / `AllOAuth2ResourcesHK2IntegrationTest.java`): the second
`getInstance()` call updates the `AtomicReference` but the underlying session was already built
from the *first* caller's config, and silently keeps using it. No exception, no log line calling
this out — you just get a working-looking `was` that's actually still talking to the first
environment it ever saw in that JVM.

The actual network logon for this session is **not** synchronous in the constructor — building
it just spins up two `ScheduledExecutorService`s (one for token renewal, one for app-link
updates). So `new CredentialStore()` never throws because STS is unreachable; it just means the
first scheduled logon hasn't completed yet, which matters for point 3 below.

**2. Admin user token** — `getAdminUserTokenId()` (`CredentialStore.java:103-118`) calls
`WhydahUtil2.logOnUser(was, adminUserCredential)` **fresh, synchronously, on every single call**.
There is no caching here (unlike the app session) and, unlike `hasWhydahConnection()`, **no
try/catch** around the network call — only the "did I get back a usable XML string" check is
guarded. A transient STS/UAS blip during this call throws straight out of
`getAdminUserTokenId()` into whatever business method called it. Real call sites:
`ClientService.fetchApplication()` (`ClientService.java:239`) and `UserAuthorizationService`
(`:174`, `:285`, `:308`) — both of Whydah's admin-API reads (get application, get/list users)
go through this path. `ClientService` guards the `null`-but-no-exception case with
`log.warn("User admin is not logged in.")` — **grep logs for that exact string** to confirm the
admin user logon is the thing failing (bad `adminuserid`/`adminusersecret`, or UAS reachable but
rejecting that user), as opposed to the application-level session being down.

## What `hasWhydahConnection()` / `/health` actually proves — and doesn't

`hasWhydahConnection()` is just `getWas().checkActiveSession()` wrapped in try/catch-to-`false`.
`checkActiveSession()` → `hasActiveSession()` on the SDK session checks only that
`applicationTokenRef` (an `AtomicReference<ApplicationToken>`) is non-null, its token id is
well-formed, and it hasn't expired — i.e. it proves the **application-level** logon succeeded
and is current. `HealthResource.getHealthTextJson()` (`src/main/java/net/whydah/service/health/HealthResource.java`)
builds `/health`'s `hasApplicationToken`, `hasValidApplicationToken`, `hasApplicationsMetadata`,
`DEFCON`, `STS`, `UAS` fields entirely from `credentialStore`/`was` — **it never calls
`getAdminUserTokenId()`**. So a green `/health` page with `hasValidApplicationToken: true`
only tells you the app-to-STS leg is fine; it says nothing about whether `adminuserid` /
`adminusersecret` are still valid against UAS. If `ClientService` or
`UserAuthorizationService` calls are failing (403s, nulls, the "User admin is not logged in"
warning) while `/health` looks healthy, look at the admin-user credential, not at
`securitytokenservice`/`useradminservice` reachability.

**3. Startup-timing false negative**: because the application session's first logon runs on a
background scheduler rather than in the constructor, calling `hasWhydahConnection()` or hitting
`/health` immediately after process start can legitimately show `false`/`UNAVAILABLE` for the
first logon cycle even when config is entirely correct — it is not yet a config problem until it
stays false past that window.

## Quick triage order

1. `/health` shows app token false/UNAVAILABLE persistently → check `securitytokenservice` /
   `useradminservice` reachability and `applicationid`/`applicationsecret` (and whether this JVM
   ever built a `WhydahApplicationSession2` earlier with *different* config — singleton lock-in
   above).
2. `/health` is green but admin-API-backed calls (`ClientService`, `UserAuthorizationService`)
   fail or log `"User admin is not logged in."` → check `adminuserid`/`adminusersecret`
   specifically; `getAdminUserTokenId()` is not exercised by `/health` at all.
3. Either of the above only right after deploy → wait for the first scheduled renew cycle before
   treating it as a real failure.
