---
name: whydah-oauth2-config-property-loading
description: Explains the four-step property-loading hierarchy in net.whydah.util.Configuration (classpath application.properties, classpath application_<env>.properties, a bare ./application_override.properties in the process's working directory, then -Doauth2.configuration), the dead loadProperties2() twin, the secret-masking gaps in logProperties(), and why the three real deployment paths (local dev, the EC2 scripts/ path, and the Docker config_override/ volume) don't line up with that hierarchy the same way. Use this when a property isn't taking the value you expect, when adding a new config key, when deciding where to put a local override file, or when tracing why a Docker-mounted config_override file isn't being picked up.
---

# Configuration.java's property-loading hierarchy

`src/main/java/net/whydah/util/Configuration.java` is a hand-rolled replacement for
Constretto (see the "spring 6 update, jersey update, jetty update, constretto
removal" commits in its git log). It loads properties once, in a static initializer,
in exactly four steps, each able to override the keys from the step before it:

```java
static {
    loadProperties();   // the only method actually called
}
```

1. **`application.properties`** — classpath resource, always loaded first if present
   (`Configuration.java:34`). This is the checked-in default
   (`src/main/resources/application.properties`), pointed at `whydahdev.cantara.no`.
2. **`application_<env>.properties`** — classpath resource, where `<env>` comes from
   `System.getProperty("env", "local")` (`Configuration.java:50`). Run with no `-Denv`
   flag at all and you get `application_local.properties`, which **does exist**
   (`src/main/resources/application_local.properties`) and points everything at
   `localhost`. The only other shipped variant is `application_whydah.properties`
   (`-Denv=whydah`) — its content is byte-for-byte the same as the default
   `application.properties` except `oauth.dummy.applicationname` (`Whydah-SystemTests`
   vs `ACSResource`). There is no `application_prod.properties` or similar in the repo.
3. **`./application_override.properties`** — a *plain file*, read with
   `new File("./application_override.properties")` (`Configuration.java:72`), i.e.
   relative to the JVM's working directory, **not** a classpath resource. This is the
   "local dev override" step: drop a file with this exact name next to wherever you
   run `java -jar ...` from and it silently overlays whatever env file was loaded.
4. **`-Doauth2.configuration=<path>`** — an explicit external file path
   (`Configuration.java:94`), read via plain `FileInputStream`, so it can point
   anywhere on disk, not just the working directory.

Each step's loader is nearly identical boilerplate (load → `properties.setProperty` →
record in `propertySources`/`propertyOverrides`), repeated four times instead of
shared — worth knowing before "helpfully" refactoring one copy and leaving the others
stale.

## There's a dead second copy of the whole method

`loadProperties2()` (`Configuration.java:119-184`) is a near-identical copy of
`loadProperties()`, missing only the local-override step (step 3). It has **zero
callers anywhere in the repo** (`grep -rn loadProperties2 src/` finds only its own
`private static void` declaration) and the static initializer only calls
`loadProperties()`. It's inert, but if someone "fixes a bug" in the hierarchy by
editing `loadProperties2` instead of `loadProperties`, nothing will change at runtime
and they won't know why.

## `logProperties()` is opt-in, and its masking is substring-based

Nothing logs the resolved config automatically — `Main.java:121` calls
`net.whydah.util.Configuration.logProperties()` once, explicitly, during startup.
Masking inside it is a naive substring check (`Configuration.java:197-200`):

```java
if (key.toLowerCase().contains("password") ||
        key.toLowerCase().contains("secret") ||
        key.toLowerCase().contains("key")) {
    value = "********";
}
```

This both over- and under-masks real keys in the shipped property files:

- `oauth2.module.padding` (a long repeated-digit crypto padding value) contains none
  of `password`/`secret`/`key` → **logged in full**, both to SLF4J and to
  `System.out` (the method prints the whole table twice, once via `log.info`, once
  via `System.out.println`).
- `oauth2.module.rsa_keyid` contains `key` → masked as `********`, even though an RSA
  key *id* is just an identifier used to look up a public key (see the JWKS-related
  skill), not a secret.

If you add a new sensitive property, check whether its name happens to contain one of
those three substrings — don't assume "looks sensitive to a human" is what decides
masking here.

## Why a config file that works locally may not work in Docker

This repo has three different places the process actually runs from, and only one of
them matches what `loadProperties()` step 3 looks for:

| Path | How it's started | Working directory | What lands there |
|---|---|---|---|
| Local dev | `java -jar target/Whydah-OAuth2Service-*.jar` (README) | repo root (or wherever you run it) | nothing by default — step 3 only fires if *you* create `./application_override.properties` yourself |
| EC2 manual deploy | `scripts/start-service.sh` → `nohup java -jar Whydah-OAuth2Service.jar &` | the service user's home dir (per `scripts/create-service.sh`) | just the jar; no `-Denv`, no `-Doauth2.configuration`, no override file — this path never touches steps 2–4 at all |
| Docker | `Docker/Dockerfile` copies `Docker/config_override_templates/*` into `$HOME/config_override/` (a declared `VOLUME`); `supervisord.conf` runs `start-service.sh` with `directory=/home/Whydah-OAuth2Service` | `/home/Whydah-OAuth2Service` | the override templates sit in the **`config_override/` subdirectory**, not at the working directory root |

Step 3 is `new File("./application_override.properties")` — a bare filename in the
CWD. Even after an operator strips `_template` off
`Docker/config_override_templates/application_override.properties_template`, the
result lives at `config_override/application_override.properties`, one directory
below where `./application_override.properties` would resolve. So dropping the
renamed template straight into the mounted volume, as `Docker/README.md`'s own
instructions suggest ("Create a configuration file, e.g.
`config_override.properties`"), will **not** be picked up by any of
`loadProperties()`'s four steps unless something else (an `-Doauth2.configuration=
config_override/application_override.properties` JVM arg, or a symlink/copy up a
level) bridges the gap. Nothing checked into this repo's `Docker/` or `scripts/`
sets that JVM arg — the actual `start-service.sh`/`update-service.sh` used in the
container are fetched from `Cantara/devops` at image-build time and aren't vendored
here, so whether *they* bridge this gap can't be confirmed from this repo; treat it
as open, not resolved, until you've read those external scripts.

For local dev, the inverse risk applies: `./application_override.properties` at the
repo root is **not** in `.gitignore` (only `/config_override` is), so a local override
file you create to point at a personal STS instance is one `git add -A` away from
being committed.

## The pom.xml IAM_CONFIG convention is orphaned

`pom.xml`'s `appassembler-maven-plugin` config generates a Windows-only (`jsw`,
`windows-x86-64`) service wrapper with
`-DIAM_CONFIG=config_override/microservice-baseline.PROD.properties` and
`configuration.directory.in.classpath.first=config_override`
(`pom.xml:416,449`). This looks like it should be a fifth override mechanism, but
`Configuration.java` never reads a system property called `IAM_CONFIG` or `IAM_MODE`
— it only reads `env` and `oauth2.configuration` — and nothing in `src/` references
`IAM_CONFIG` either (`grep -rn "IAM_CONFIG\|IAM_MODE" src/` is empty). This is almost
certainly boilerplate inherited from a shared Cantara service template, predating the
Constretto removal, and it has no effect on how this service actually resolves
properties today. Don't treat it as documentation of a real override path.
