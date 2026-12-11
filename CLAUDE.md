# Whydah-OAuth2Service

## ⚠️ Staleness warning
Local checkouts under `/src/cantara` can drift from origin by weeks. Before trusting
this file, `knowledge.yaml`, or `pom.xml` as current, verify:
```bash
gh repo view Cantara/Whydah-OAuth2Service --json defaultBranchRef
git diff origin/master -- knowledge.yaml pom.xml
```
and diff `knowledge.yaml`'s `version:` against `pom.xml`'s `<version>` — they drift
independently. Caught live on 2026-12-11: `knowledge.yaml` said `2.31.23-SNAPSHOT`
while `pom.xml` on `master` was already `2.31.27-SNAPSHOT`.

## Purpose
OAuth2 and OpenID Connect provider-proxy for Whydah. Provides OAuth2/OIDC-compatible APIs and tokens by proxying to Whydah SecurityTokenService, enabling simplified integration with standard OAuth2 applications and frameworks.

## Tech Stack
- Language: Java 21
- Framework: Jersey 3.x, Jetty 12.x
- Build: Maven
- Key dependencies: Whydah-Admin-SDK, Hystrix, Jersey, Jetty

## Architecture
Standalone microservice that translates between OAuth2/OIDC protocols and Whydah's native token system. Maps OAuth2 client_id to Whydah applicationID, authorization_codes to applicationtokenids, and issues OAuth2 access_tokens backed by Whydah sessions.

**Grant types actually supported** (per `OAuth2DiscoveryResource`'s
`grant_types_supported`): `authorization_code`, `refresh_token`, `client_credentials`,
`password`. The README's quick-build examples only exercise `client_credentials` and
`authorization_code` — don't assume the other two are untested just because they're
undocumented there.

**JWT signing has two modes** (`JwtUtils`) — easy to get backwards:
- **HS256**, shared secret via `ConstantValues.KEYSECRET`
- **RS256**, key pair via `RSAKeyFactory` / `HazelcastMapHelper` (distributed map, synced to disk)

See `.claude/skills/whydah-oauth2-jwt-dual-signing-modes/` for which one is actually live
and which `JwtUtils` method call wires up which.

## Key Entry Points
- `/authorize` - OAuth2 authorization endpoint
- `/token` - OAuth2 token endpoint
- `/verify` - Token verification endpoint
- `/health` - Health check (`HealthResource.HEALTH_PATH`)
- Context path: `/oauth2` (`Main.CONTEXT_PATH`)
- Port: **9898** by default (`service.port` in `application*.properties`). The
  Docker config override (`Docker/config_override_templates/application_override.properties_template`)
  sets `service.port=8086` instead — that's where the README's `8086` quick-start
  examples come from; they don't match a plain local `java -jar` run with no
  override, and they also predate the current `/oauth2` context path (the
  README still shows `/Whydah-OAuth2Service/...`).

## Development
```bash
# Build
mvn clean install

# Run (listens on :9898 with no override — see Port note above)
java -jar target/Whydah-OAuth2Service-*.jar

# Verify
curl http://localhost:9898/oauth2/health
```

### Build gotchas (documented inline in `pom.xml` — read before "upgrading")
- **Jersey pinned to 3.1.x**: `<jersey.version>3.1.12</jersey.version>`. Jersey 4.x
  relocates `org.glassfish.jersey.internal.inject.AbstractBinder`, which
  `JerseyConfig.java`'s `ServiceBinder` extends — a 4.x bump fails to compile.
- **maven-shade-plugin slf4j filter**: `org.valuereporter:valuereporter-agent` bundles
  slf4j-api 1.7 unrelocated; its `LoggerFactory` shadows slf4j 2.x, finds no logback
  binding, and all logging silently goes to NOP. The shade config excludes
  `org/slf4j/**` from that one artifact specifically — don't remove it when touching
  the shade/dependency config.

Both of these are the kind of thing that breaks silently months later if "upgraded"
without reading the comment next to them.

## Error handling
New error responses follow the `AppExceptionCode` catalog convention
(`net.whydah.service.errorhandling`) — numbered codes (8000-series OAuth2, 9990-series
MISC), not ad-hoc exceptions. See `.claude/skills/whydah-oauth2-error-code-catalog/`.

## Domain Context
OAuth2/OpenID Connect bridge for Whydah IAM. Enables standard OAuth2 integrations (third-party apps, SPAs, mobile apps) to authenticate through Whydah without custom integration code, using industry-standard OAuth2 flows.

## Skills
Broad-coverage context for this whole service family already exists at
`.claude/skills/whydah-support-services.yaml`. On top of that, `.claude/skills/` has
19 topic-specific skills scoped to this repo (auth-code lifecycle, PKCE, JWKS/RSA key
rotation, RP-initiated logout, grant dispatch, the error catalog, the two build
gotchas above, and more) — check there before re-deriving this context from scratch.
