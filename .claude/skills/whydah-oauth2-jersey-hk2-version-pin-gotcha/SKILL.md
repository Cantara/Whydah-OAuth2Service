---
name: whydah-oauth2-jersey-hk2-version-pin-gotcha
description: Explains why pom.xml pins jersey.version to the 3.1.x (jakarta) line and blocks major-version bumps via renovate.json, because Jersey 4.x relocates org.glassfish.jersey.internal.inject.AbstractBinder which JerseyConfig.java's ServiceBinder extends, and clarifies what the HK2*IntegrationTest classes actually verify versus what they don't. Use this when a Renovate/dependency-bump PR touches org.glassfish.jersey.* to a 4.x version, when `mvn compile` fails with "cannot find symbol AbstractBinder" in JerseyConfig.java, or when deciding whether the HK2 wiring tests are a safety net for a Jersey upgrade.
---

# Jersey version pin and the HK2 wiring tests

## The pin

`pom.xml` (~line 21): `<jersey.version>3.1.12</jersey.version>`, with a comment directly
above it (~lines 17-20):

```
<!-- Stay on the Jersey 3.1.x (jakarta) line: 4.0.x relocated
     org.glassfish.jersey.internal.inject.AbstractBinder, which
     JerseyConfig.java uses, so a 4.x bump fails to compile. Last release
     (2.31.25) shipped 3.1.11; 4 is a rewrite, not an auto-bump. -->
```

`renovate.json` backs this with an actual rule, not just a comment:

```json
"packageRules": [
  {
    "description": "Stay on the Jersey 3.1.x line. ...",
    "matchPackagePatterns": ["^org\\.glassfish\\.jersey"],
    "matchUpdateTypes": ["major"],
    "enabled": false
  }
]
```

So Renovate will still propose 3.1.x minor/patch bumps, but majors are disabled at the
bot level, not just discouraged by comment.

## Why: `JerseyConfig.java`

`src/main/java/net/whydah/config/JerseyConfig.java` imports
`org.glassfish.jersey.internal.inject.AbstractBinder` (line 3) and its inner
`ServiceBinder` class extends it (line 54) to wire HK2 bindings for
`CredentialStore`, `ClientService`, `UserAuthorizationService`, `TokenService`,
`ClientRepository`, `SSOUserSessionRepository`, and `UserAuthorizationsRepository`,
all as singletons, plus the 9 JAX-RS resources registered on the `ResourceConfig`.

Jersey 4.x relocates that exact class. The import no longer resolves, so the module
fails at **compile** time, not at test or runtime.

## This already happened, twice

- `274b40d` (2026-07-18) bumped `jersey.version` 3.1.11 → 3.1.12 — fine, same line.
- `38ee812` / PR #789 (2026-07-20) bumped it 3.1.11 → 4.0.2 via Renovate.
- `0785d80` (2026-07-25) reverted it: Jenkins builds #1506-1508 all failed with
  `cannot find symbol AbstractBinder`. The revert commit message is explicit:
  > "jersey.version was bumped 3.1.11 -> 4.0.2 (#789). Jersey 4.x relocated
  > org.glassfish.jersey.internal.inject.AbstractBinder, which JerseyConfig.java
  > extends, so the module stopped compiling... Revert to 3.1.12 ... and stop
  > Renovate proposing Jersey majors."

That same commit added the `renovate.json` rule above, specifically so Renovate
stops re-proposing the break. If you ever see a PR bump `jersey.version` into 4.x,
this is not a new discovery — it's the same trap, and the fix is the same revert,
not a migration under time pressure.

## What the HK2 wiring tests do and don't cover

`src/test/java/net/whydah/service/oauth2proxyserver/` has three tests:
- `HK2WiringIntegrationTest`
- `AllOAuth2ResourcesHK2IntegrationTest`
- `OAuth2ResourceDependencyInjectionFailureTest`

Each builds its own `ServiceLocator` via
`ServiceLocatorUtilities.createAndPopulateServiceLocator()`, re-declares a binder that
mirrors `JerseyConfig.ServiceBinder`'s bindings by hand, and then asserts that
`serviceLocator.getService(X.class)` returns non-null for the services/resources and
their transitive dependencies (e.g. `TokenService` depending on
`UserAuthorizationService` + `ClientService`).

**Important nuance:** these tests import `org.glassfish.hk2.utilities.binding.AbstractBinder`
(the plain HK2 binder), not `org.glassfish.jersey.internal.inject.AbstractBinder` (the
Jersey-specific one `JerseyConfig` extends). That means:
- A Jersey 4.x bump breaks the **main** module at compile time
  (`JerseyConfig.java`'s import), before these tests ever run — Maven won't reach the
  test phase at all. The tests do not "catch" the version-bump compile break; the
  compiler does, immediately and loudly.
- What these tests *do* catch is a **different, narrower class of regression**: someone
  editing `JerseyConfig.ServiceBinder`'s bindings (adding a service, removing a binding,
  introducing a constructor dependency the binder doesn't satisfy) without also fixing
  the test binders, or a genuine HK2 circular-dependency/unsatisfied-dependency problem
  in the service graph itself. Because the test binder duplicates `JerseyConfig`'s
  bindings by hand instead of loading the real `JerseyConfig`, it can also drift out of
  sync with it silently — it tests "a DI graph shaped like `JerseyConfig`'s", not
  literally `JerseyConfig` itself.

So: the version pin is the real guardrail against the Jersey 4.x break. The HK2 tests
are a separate, useful guardrail against DI wiring regressions in the service graph,
but reviewing them passing is not evidence that a Jersey major-version bump is safe.
