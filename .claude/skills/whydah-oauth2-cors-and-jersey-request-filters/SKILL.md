---
name: whydah-oauth2-cors-and-jersey-request-filters
description: Explains CorsFilter.java's response headers (wildcard origin combined with Allow-Credentials:true, which browsers reject for credentialed requests) and, more importantly, that Jetty's ConstraintSecurityHandler in Main.java sits in front of Jersey and can 401 a CORS preflight before CorsFilter.java ever runs, since it is registered only inside JerseyConfig. Use this when a browser-based SPA reports a CORS error calling an OAuth2/OIDC endpoint, when adding a new resource/path and deciding whether it needs a no_constraint mapping in Main.java, or when tempted to change Access-Control-Allow-Origin/Allow-Credentials in CorsFilter.java.
---

# CORS and request filtering in Whydah-OAuth2Service

Two independent layers produce (or block) the CORS behavior an SPA sees, and they run
in a fixed order: Jetty's security handler first, Jersey's filter chain second. Most
"CORS error" reports from SPA integrators are actually the first layer, not the second.

## Layer 1 (runs first): Jetty `ConstraintSecurityHandler` in `Main.java`

`src/main/java/net/whydah/service/Main.java`, `getSecurityHandler()` (~line 128):

```java
Constraint auth_constraint = ...;      // Constraint.__BASIC_AUTH, authenticate(true)
Constraint no_constraint   = new Constraint(Constraint.NONE, Constraint.ANY_ROLE);

addConstraintMapping(handler, "/*", auth_constraint);               // default: locked down
addConstraintMapping(handler, "/images/*", no_constraint);
addConstraintMapping(handler, "/css/*", no_constraint);
addConstraintMapping(handler, HealthResource.HEALTH_PATH, no_constraint);                      // /health
addConstraintMapping(handler, OAuth2DiscoveryResource.OAUTH2DISCOVERY_PATH + "/*", no_constraint); // /.well-known/*
addConstraintMapping(handler, OAuth2ProxyTokenResource.OAUTH2TOKENSERVER_PATH, no_constraint);     // /token
addConstraintMapping(handler, OAuth2ProxyVerifyResource.OAUTH2TOKENVERIFY_PATH, no_constraint);    // /verify
addConstraintMapping(handler, OAuth2ProxyAuthorizeResource.OAUTH2AUTHORIZE_PATH + "/*", no_constraint); // /authorize/*
addConstraintMapping(handler, OAuth2UserResource.OAUTH2USERINFO_PATH, no_constraint);               // /userinfo
addConstraintMapping(handler, UserAuthorizationResource.USER_PATH + "/*", no_constraint);           // /user/*
addConstraintMapping(handler, Oauth2ProxyLogoutResource.OAUTH2LOGOUT_PATH + "/*", no_constraint);    // /logout/*
```

The default mapping is `"/*" → auth_constraint` (HTTP Basic Auth, `BasicAuthenticator`,
checked against a `HashLoginService` seeded from `login.user`/`login.password`
config). Every path above is an explicit **carve-out** back to `no_constraint` — this
is the complete allowlist of paths a browser can hit without a `WWW-Authenticate:
Basic` challenge.

This security handler is wired on `ServletContextHandler`, wrapping the whole Jersey
servlet (`context.setSecurityHandler(securityHandler)`, ~line 88) — it runs **before**
the request reaches the `ServletContainer`/Jersey/`CorsFilter` at all.

### The consequence for CORS

`CorsFilter` (Layer 2 below) is a Jersey `ContainerResponseFilter`, registered only via
`JerseyConfig`. It never runs on a request Jetty's security handler already rejected.
If a browser sends a CORS preflight (`OPTIONS`) to any path **not** in the carve-out
list above, Jetty answers with a bare `401` and no `Access-Control-*` headers — the
browser reports this to the page as a CORS failure, not as a 401, which is why it reads
as "CORS is broken" rather than "auth is required." If you add a new resource that an
SPA needs to call directly (not through `/authorize`, `/token`, `/verify`, `/userinfo`,
`/user/*`, `/logout/*`, `/.well-known/*`, `/health`), it needs its own `no_constraint`
mapping here, or every browser request to it (preflight and real) will 401 before
`CorsFilter` is reached.

None of the resource classes define an explicit `@OPTIONS` method (checked: no
`@OPTIONS` anywhere under `src/main/java/net/whydah/service/oauth2proxyserver/`), so
preflight on the allowlisted paths is served by Jersey's/JAX-RS's automatic default
`OPTIONS` handling, not a hand-written one — don't go looking for one if you're tracing
why `OPTIONS /token` returns something.

## Layer 2 (runs second, only if Layer 1 let it through): `CorsFilter.java`

`src/main/java/net/whydah/service/CorsFilter.java` — a `@Provider`-annotated
`ContainerResponseFilter`, registered explicitly in `JerseyConfig`'s constructor
(`register(net.whydah.service.CorsFilter.class)`, ~line 37). It unconditionally adds,
on every Jersey response, regardless of the request's `Origin`:

```java
Access-Control-Allow-Origin: *
Access-Control-Allow-Credentials: true
Access-Control-Allow-Headers: origin, content-type, accept, authorization
Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS, HEAD
```

It is response-only (`ContainerResponseFilter`, not `ContainerRequestFilter`) — it adds
headers to outgoing responses, it does not short-circuit or inspect incoming requests,
and it does not reflect the request's `Origin` back (it always sends the literal `*`).

### The wildcard-origin + credentials combination is spec-invalid

Per the Fetch/CORS spec, `Access-Control-Allow-Origin: *` cannot be paired with
`Access-Control-Allow-Credentials: true` for a credentialed request — browsers (Chrome,
Firefox, Safari) reject the response client-side when the request was made with
`credentials: 'include'` (cookies or TLS client certs on the request), even though the
server-side headers above are exactly what's sent. This has been true in this file
since it was added (`4a61c83`, 2020-06-26) and survived the 2025 jakarta/Jersey 3.1
migration (`890667f`, 2025-05-05) unchanged — it has never actually been exercised with
`credentials: 'include'`, or this would have been caught.

In practice this doesn't bite because the OAuth2/OIDC flows this service proxies carry
the bearer/access token in the `Authorization` header (allowed by
`Access-Control-Allow-Headers` above), not via cookies — so SPAs normally call these
endpoints with `fetch(url)` default credentials mode (`same-origin`), not `include`.
**If an SPA integration ever switches to `credentials: 'include'`** (e.g. to also send
a session cookie), responses from this service will fail CORS in the browser despite
every header looking present in the network tab, and the fix is to stop sending `*`
and instead reflect the specific request `Origin` back (which requires promoting
`CorsFilter` to also read `ContainerRequestContext`'s `Origin` header, since the
`Access-Control-Allow-Origin` value becomes request-dependent).

## Why this is a separate concern from the HK2/Jersey-version-pin skill

`whydah-oauth2-jersey-hk2-version-pin-gotcha` covers `JerseyConfig`'s `ServiceBinder`
and why a Jersey 4.x bump breaks the **compile**. This skill is about **request-time**
behavior of the two filter/security layers above it — a Jersey major-version bump and
a CORS misconfiguration are different failure classes with different symptoms (build
failure vs. a browser console CORS error) and different fixes.
