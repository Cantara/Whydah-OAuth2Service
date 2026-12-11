---
name: whydah-oauth2-integration-test-harness
description: Covers the TestServer + rest-assured pattern used to spin up a real embedded Whydah-OAuth2Service (Jetty + Jersey, full HK2 wiring) inside a JUnit test, what each integration test class (ClientIntegrationTest, OpenIDConnectFlowTest, AllOAuth2ResourcesHK2IntegrationTest, HK2WiringIntegrationTest, ApplicationDependencyInjectionIntegrationTest, etc.) actually probes, and the shared-port/global-RestAssured-state hazards that make these tests hang or bleed into each other. Use this when writing a new integration test class, debugging why an existing one hangs or times out, or deciding which existing class to extend instead of duplicating.
---

# Whydah-OAuth2Service Integration Test Harness

## The core pattern: `TestServer`

`src/test/java/net/whydah/demoservice/testsupport/TestServer.java` boots the **real** `net.whydah.service.Main` (real Jetty `Server`, real `JerseyConfig`/HK2 wiring, no mocking) on a background thread:

```java
public void start() throws InterruptedException {
    new Thread(() -> {
        main = new Main();
        main.start();
    }).start();
    do {
        Thread.sleep(10);
    } while (main == null || !main.isStarted());
    RestAssured.port = main.getPort();
    RestAssured.basePath = Main.CONTEXT_PATH;   // "/oauth2"
    url = "http://localhost:" + main.getPort() + Main.CONTEXT_PATH;
}
```

Call it in `@BeforeClass`/`@AfterClass` (most classes: `ClientIntegrationTest`-style pattern doesn't use `TestServer` at all — see below) or per-test `@Before`/`@After` (`HealthResourceTest`). `getUrl()` returns the full base URL including context path; tests built directly on `RestAssured.given()` instead rely on the static `RestAssured.port`/`basePath` that `start()` set as a side effect.

### Gotcha #1 — there is no port isolation, and no timeout if startup fails

`Main.start()` reads `service.port` from `application*.properties` (`src/main/resources/application.properties`, `application_local.properties`, `application_whydah.properties`), and **all three files hardcode `service.port=9898`**. `Main.getPort()`/`connector.setPort(webappPort)` never picks an ephemeral port in the test harness path. Consequences:

- Every `TestServer`-based test class binds the *same* port 9898. They cannot run concurrently in one JVM, and any previous test that didn't call `testServer.stop()` (e.g. an exception before `@After`/`@AfterClass` runs, or a JVM that wasn't killed cleanly) leaves 9898 bound for the next class.
- If `server.start()` throws (e.g. `BindException: Address already in use`) inside `Main.start()`, that exception happens on the background thread spawned by `TestServer.start()` and is **never caught** — it just kills that thread. Back on the test thread, the `do { Thread.sleep(10); } while (main == null || !main.isStarted())` loop has no timeout and no failure path, so it **spins forever**. A hung integration test run is almost always this, not a slow server.
- `ApplicationDependencyInjectionIntegrationTest` has the same trap in a different shape: it declares `private int testPort = 18080` and comments "Use a different port for testing", but then never applies it (`System.setProperty("service.port", ...)` is commented out) — it starts `Main` on the same hardcoded 9898 like everything else. Don't trust that field/comment; `getPort()` after start is the only reliable source, and it will be 9898.

### Gotcha #2 — `RestAssured` base state is global and mixed between two idioms

Two different idioms coexist in this test suite, both legal, but mixing them in one class is a bug waiting to happen:

1. **Implicit via `TestServer.start()`**: sets the static `RestAssured.port`/`RestAssured.basePath`, then tests call `given()...get("/userinfo")` etc. with a relative path (`OAuth2ProxyServerResourceTest`, `HealthResourceTest`, `CommandGetOAuth2AccessTokenTest`).
2. **Explicit `RestAssured.baseURI`**: `OpenIDConnectFlowTest` and `OAuth2SecurityTest` additionally do `RestAssured.baseURI = testServer.getUrl().replaceAll("/$", "")` in `@BeforeClass`, then still call relative paths like `.get("/userinfo")`.

Because `RestAssured.*` fields are static, a test class that only sets `baseURI` without resetting `port`/`basePath` from a previously-run class in the same JVM can pick up stale values. If you add a new test class, set *all three* (`baseURI` or `port`+`basePath`, consistently) in your own `@BeforeClass` rather than assuming a clean slate — surefire runs all classes in one JVM by default here (no `<forkCount>`/parallelism override in `pom.xml`).

## What each class actually probes (don't duplicate ground)

| Class | What it starts | What it actually tests | Runs in CI? |
|---|---|---|---|
| `ClientIntegrationTest` | Nothing local — hits `ConstantValues.MYURI`/`STS_URI`, i.e. a **real remote** `whydahdev.cantara.no` deployment, via `CommandLogonApplication`/`CommandLogonUserByUserCredential` | Full `/authorize` → `/authorize/acceptance` → `/token` → `/userinfo` happy-path and reject-path against live infra, `@FixMethodOrder(NAME_ASCENDING)` with shared static `code`/`access_token`/`refresh_token` state across `test01`..`test07` | No — class is `@Ignore` ("CANNOT LOGON...") |
| `OpenIDConnectFlowTest` | `TestServer` | Full OIDC flow end-to-end, **but** every helper (`requestAuthorizationCode`, `simulateUserAcceptance`, `requestTokens`, `requestUserInfo`) falls back to fabricated `simulated_*`/`test_code_123` values whenever it gets a 401, so a passing run doesn't prove the real flow works unless the app is pre-seeded with a registered client | No — `@Ignore("Test needs client registration before running")` |
| `OAuth2SecurityTest` | `TestServer` | PKCE round-trip (`testAuthorizationCodeFlowWithPKCE`, real `S256` verifier/challenge generation matching `CodeChallengeMethod.S256`) and tampered-token rejection (`testTokenValidationAndSecurity`) — same simulated-fallback-on-401 pattern as above | No — `@Ignore("Test needs client registration before running")`. See `whydah-oauth2-pkce-verification` skill for the PKCE *logic* this exercises; this skill is about the harness, not the PKCE algorithm. |
| `AllOAuth2ResourcesHK2IntegrationTest` | No HTTP server — builds its own `ServiceLocator` via `ServiceLocatorUtilities.createAndPopulateServiceLocator()` + manual `AbstractBinder`, duplicating the bindings from `JerseyConfig` by hand | Every OAuth2 resource (`OAuth2ProxyAuthorizeResource`, `OAuth2ProxyTokenResource`, `Oauth2ProxyLogoutResource`, `OAuth2ProxyVerifyResource`, `OAuth2UserResource`, `OAuth2DiscoveryResource`, `OAuth2DummyResource`) resolves from the locator, has its deps injected, and that resolving them all together doesn't throw (circular-dependency smoke test) | Yes, no `@Ignore` |
| `HK2WiringIntegrationTest` | Same manual-`ServiceLocator` pattern, narrower binder (just `CredentialStore`/`ClientService`/`UserAuthorizationService`/`TokenService`) | The service layer only, not the resources | Yes |
| `ApplicationDependencyInjectionIntegrationTest` | Real `Main` directly (not `TestServer`), per-`@Before`/`@After` (not `@BeforeClass`), polls `isStarted()` with a 30s bounded wait (this one *does* have a timeout, unlike `TestServer`) | Fires real HTTP GETs at `/oauth2/health`, `/oauth2/.well-known/openid-configuration`, `/oauth2/.well-known/jwks.json`, `/oauth2/authorize`, `/oauth2/token`, `/oauth2/userinfo`, `/oauth2/logout`, scanning response bodies for `multiexception`/`unsatisfieddependencyexception`/`"there was no object available"` strings. It deliberately tolerates HTTP 500 on the complex endpoints (treats that as "business logic error, DI still works") and only hard-fails on the simple ones (`/health`, discovery, jwks) returning non-200 | Yes |
| `CommandGetOAuth2AccessTokenTest` / `CommandAuthorizeOAuth2ApplicationTest` | `TestServer`, `@BeforeClass`/`@AfterClass` | Exercise the `net.whydah.commands.oauth2.*` Hystrix command classes against the embedded server, not the resources directly | `@Test` methods both `@Ignore`d individually ("need to work on this"/"needs real data") — class-level scaffolding runs, the one test method each doesn't |
| `OAuth2ProxyServerResourceTest` | `TestServer` | `testOAuth2StubbedServerProtection`: POSTing `/token` with no body returns 400 | Only this one method; the sibling `testOAuth2StubbedServerRunning` is `@Ignore`d |
| `HealthResourceTest` | `TestServer`, per-test `@Before`/`@After` (only class using instance fields + `@Before` instead of `@BeforeClass`) | `GET /health` → 200 | No — `@Ignore` |

**Not this skill's ground** (don't re-derive here): the HK2/DI wiring mechanics themselves and the `JerseyConfig` bindings are a separate concern if a dedicated skill covers them — this skill only covers the *test harness* pattern and what each class's assertions actually check. The PKCE verification algorithm is covered by `whydah-oauth2-pkce-verification`; the OAuth2 error-code catalog, SDK usage, and STS internals are covered by the global `whydah-sts-development`/`whydah-sdk-development`/`whydah-support-services` skills.

## Writing a new `TestServer`-based test

1. Prefer `@BeforeClass`/`@AfterClass` (class-scoped server, one bind/unbind per class) over `HealthResourceTest`'s `@Before`/`@After` style — it's the majority pattern and avoids rebinding port 9898 per test method.
2. Always call `testServer.stop()` unconditionally in `@AfterClass`/`@After`, guarded by a null check (`if (testServer != null)`), exactly as the existing classes do — a skipped stop is what causes the Gotcha #1 hang for whoever runs next.
3. Set `RestAssured` state explicitly in your own `@BeforeClass` rather than relying on whatever `TestServer.start()` left behind; pick one idiom (full `baseURI`, or `port`+`basePath` with relative paths) and use it consistently within the class.
4. If your test needs a pre-registered OAuth2 client (most realistic flow tests do), expect to hit the same "no client registered" 401 wall that made `OpenIDConnectFlowTest`/`OAuth2SecurityTest`/`ClientIntegrationTest` end up `@Ignore`d or riddled with simulated-fallback branches — either register a client in `@BeforeClass` first, or be explicit in the test's Javadoc/name that it's a 401-tolerant smoke test, not a real flow assertion.
5. `AllOAuth2ResourcesHK2IntegrationTest`/`HK2WiringIntegrationTest`'s manual-`ServiceLocator` + `AbstractBinder` pattern is for testing wiring *without* an HTTP server at all — use that instead of `TestServer` if what you're actually checking is "does this bean resolve/inject", not an HTTP response.
