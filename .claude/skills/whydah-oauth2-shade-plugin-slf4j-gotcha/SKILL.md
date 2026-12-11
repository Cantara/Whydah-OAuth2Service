---
name: whydah-oauth2-shade-plugin-slf4j-gotcha
description: Explains the maven-shade-plugin filter in Whydah-OAuth2Service's pom.xml that strips bundled slf4j-api 1.7 classes out of org.valuereporter:valuereporter-agent before shading, so logging doesn't silently fall through to NOP. Use when editing the maven-shade-plugin config, bumping valuereporter-agent or slf4j versions, or debugging why log output from the built fat jar (target/*.jar run via appassembler) goes missing even though logback.xml and logback-classic are present.
---

# Whydah-OAuth2Service: shade-plugin slf4j filter for valuereporter-agent

## The trap

`pom.xml` depends on both:

- `org.valuereporter:valuereporter-agent:1.10.23` (line ~96-99, no `<exclusions>`)
- `org.slf4j:slf4j-api:${slf4j.version}` where `slf4j.version` = `2.0.19` (line 23, used at lines 215-232 for `slf4j-api`, `jcl-over-slf4j`, `jul-to-slf4j`, `log4j-over-slf4j`)
- `ch.qos.logback:logback-classic` (line 235-236)

`valuereporter-agent` physically bundles an **slf4j-api 1.7.x** class set inside its own jar — unrelocated (same `org/slf4j/...` package names as the real slf4j-api). This isn't a transitive Maven dependency you can see in `dependency:tree` exclusions; the classes are baked into the artifact itself.

When `maven-shade-plugin` (3.6.2, configured at `pom.xml` lines 325-390) builds the über-jar for `net.whydah.service.Main`, it merges class files from every jar on the classpath into one. Whichever `org/slf4j/*.class` lands last in the merge wins. If valuereporter-agent's bundled 1.7 `LoggerFactory`/`ILoggerFactory` classes overwrite the real 2.x ones, the result is an slf4j 1.7 binding-discovery path that doesn't know how to find the logback-classic 2.x binding on the classpath. It finds **no binding**, falls back to the no-op logger, and the app runs fine but **every log line silently vanishes** — no exception, no startup warning, just empty log files.

This is a different failure shape from the Jersey version pin documented right above it in the same file (`jersey.version` comment, line 17-20): that one is a **compile-time failure** (4.x relocates a class `JerseyConfig.java` needs). This one is a **silent runtime behavior change** — the build and tests all pass, only production logging output disappears.

## The fix already in place

`pom.xml` lines 357-365, inside the `shade` execution's `<filters>`:

```xml
<!-- valuereporter-agent bundles slf4j-api 1.7 unrelocated; its LoggerFactory
     shadows slf4j 2.x, finds no logback binding, and all logging goes to NOP -->
<filter>
    <artifact>org.valuereporter:valuereporter-agent</artifact>
    <excludes>
        <exclude>org/slf4j/**</exclude>
        <exclude>META-INF/maven/org.slf4j/**</exclude>
    </excludes>
</filter>
```

This is a per-artifact shade filter: it tells the shade plugin to drop `org/slf4j/**` **only when that class comes from the `valuereporter-agent` jar specifically**, not from the real `slf4j-api` artifact. The real slf4j-api 2.0.19 classes (pulled in as their own dependency, lines 213-218) still get merged in normally and win by default — there's no competing copy left to lose to.

It sits alongside the generic `*:*` signature-file filter (lines 330-338, repeated at 348-356) that strips `META-INF/*.SF|.DSA|.RSA` from every artifact — that one's unrelated noise from signed jars, don't confuse the two filters when reading this block.

## When touching this

- **Bumping `valuereporter-agent`'s version**: check whether the new version still bundles slf4j-api classes (unzip the jar, look for `org/slf4j/`). If a newer release stops bundling it or relocates its own logging, this filter becomes dead weight — safe to leave, but worth noting in the PR.
- **Bumping `slf4j.version`** (currently `2.0.19`, property at line 23): no action needed on this filter — it excludes by artifact coordinate (`org.valuereporter:valuereporter-agent`), not by slf4j version, so it stays correct regardless of which slf4j line the project is on.
- **Adding a new dependency that also happens to bundle slf4j classes unrelocated**: same symptom (NOP logging), same fix shape — add another `<filter>` block scoped to that artifact's coordinates, don't widen this one's `<artifact>` to `*:*` or you'll also strip the real slf4j-api.
- **Debugging "logs are empty" on a built jar**: don't assume it's a logback.xml problem (`src/main/resources/logback.xml` is fine — it configures `STDOUT`, `FILE`, and an `auditAppender`). Check first whether this filter is still present and whether its `<artifact>` coordinate still matches — a dependency-management refactor (e.g. moving the version into a BOM, or a copy-paste pom cleanup) can silently drop this `<filter>` block since nothing else in the build references it and nothing fails at build or test time.
