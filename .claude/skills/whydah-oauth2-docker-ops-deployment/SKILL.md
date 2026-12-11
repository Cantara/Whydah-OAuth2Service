---
name: whydah-oauth2-docker-ops-deployment
description: Covers the Docker/ directory in Whydah-OAuth2Service — the Dockerfile, supervisord.conf, crontab/CRON, logrotate configs, config_override_templates, and the start/stop/update shell scripts (fetched from Cantara/devops, not vendored here) that supervisord and cron actually invoke inside the container. Use this when touching anything under Docker/, debugging why the containerized service won't start or won't pick up config, or deciding whether this Docker setup is still the live deployment path (it has been untouched since 2017 while the app itself now targets Java 21).
---

# Whydah-OAuth2Service Docker ops

`Docker/` is a self-contained, old-style Cantara container build: an Alpine base image,
supervisord as PID 1, a cron job that self-updates the jar, and logrotate for the two
log sources. None of this overlaps with the SDK/STS/frontend skills — it's purely "how
does the process inside the container get started, updated, and kept from filling the disk."

## First check before touching anything here: is this still live?

`Docker/` has not been modified since **2017-08-14** (`git log -- Docker/`). `pom.xml`
was updated **2026-11-30** and targets Java 21 (`maven.compiler.release=21`), but
`Docker/Dockerfile` line 1 is:

```
FROM cantara/alpine-zulu-jdk8
```

— a JDK 8 base image, with JDK-8-specific JCE policy tooling elsewhere in the repo
(`scripts/install-zulu-8-jce.sh`) and a `.travis.yml` that also still builds against
`zulu-8`. No `.github/workflows/*` builds or pushes this Dockerfile (the only workflow,
`sign-kcp.yml`, signs `knowledge.yaml`), and the top-level `README.md` never mentions
Docker. Treat this directory as a legacy artifact that predates the Java 21 migration
until you've confirmed with whoever owns deployment that it's still how the service is
actually run in any environment — a straight `docker build` against current `master`
is very likely to produce a container whose JDK 8 can't run (or was never tested
against) a Java-21-targeted jar.

## The start/stop/update scripts are NOT in this repo

The Dockerfile does not COPY a start script — it downloads one at build time:

```
RUN wget https://raw.githubusercontent.com/Cantara/devops/master/pull_deploy/linux/build/Docker/application_scripts/start-service.sh -P $HOME
RUN wget .../stop-service.sh -P $HOME
RUN wget .../update-service.sh -P $HOME
```

So `start-service.sh`, `stop-service.sh`, and `update-service.sh` live in the
**Cantara/devops** repo, not here — to see what they actually do you have to go look
there, not in this repo's `Docker/` or `scripts/` directories.

Don't confuse these with the unrelated, separate manual-deploy scripts in this repo's
top-level `scripts/` directory (`start-service.sh`, `kill-service.sh`,
`download_and_restart_if_new.sh`) — those are a different, non-Docker EC2 deployment
path. Notably `scripts/kill-service.sh` in *this* repo is an **empty file** (0 bytes),
so if you're ever tracing "how does this service get killed" and land on that file
instead of the Docker-side `stop-service.sh`, you're in the wrong mechanism entirely.

## How the container actually starts and restarts the app

`Docker/supervisord.conf` runs supervisord as the container's foreground process
(`nodaemon=true`) and defines exactly one program:

```ini
[program:microservice-baseline]
command=/home/Whydah-OAuth2Service/start-service.sh
user=Whydah-OAuth2Service
directory=/home/Whydah-OAuth2Service
autorestart = true
```

The program name (`microservice-baseline`) doesn't match `$APP`
(`Whydah-OAuth2Service`) — that's just inherited boilerplate from whatever template
this was copied from, not a bug to "fix" without checking other services that share
the same template.

## The self-update cron job

`Docker/crontab` (installed into `/etc/cron.d/Whydah-OAuth2Service` by the Dockerfile,
and run as the `Whydah-OAuth2Service` user):

```
* *  *   *   *     /home/Whydah-OAuth2Service/update-service.sh >> /var/log/cron.log 2>&1 && /home/Whydah-OAuth2Service/stop-service.sh >> /var/log/cron.log 2>&1
```

Runs every minute. `Docker/CRON` (a plain-text note, not a config file) documents the
intent: `update-service.sh` only actually changes anything if a newer SNAPSHOT is
available upstream — in a release/production deploy it's a no-op every run. The
restart loop is implicit: this job only **stops** the service; it relies on
supervisord's `autorestart = true` to bring it back up with whatever
`start-service.sh` now resolves to. There is no explicit "start" step in the cron job
itself — if supervisord's autorestart were ever disabled, this cron job would just
kill the service and never bring it back.

## Config overrides: template values are not placeholders

`Docker/config_override_templates/service_override.properties_template` sets
`version=0.3-SNAPSHOT` and points `JAVA_PARAMS` at
`-Dlogback.configurationFile=./config_override/logback_override.xml` — note the
filename is `logback_override.xml`, while the template actually shipped alongside it
is named `logback-default.xml` (hyphen, "default" not "override"). If you copy the
template directory as-is into a running container's mounted `config_override/`
volume, the logback config **will not be picked up** under the name Java is told to
load — you must rename it (or re-point `JAVA_PARAMS`) to match.

`application_override.properties_template` is more dangerous to copy verbatim: it
contains what look like real-shaped secrets checked into source —
`applicationsecret=9ju592A4t8dzz8mz7a5QQJ7Px`, `oauth2.module.keysecret=myKeyPassword`,
and a long repeated-`1` `oauth2.module.padding` value — with only a one-line comment
("Change these in production") as a guard. Never deploy this file unmodified past a
dev/test environment; grep for these specific values if you're ever auditing whether a
dev template leaked into a real config mount.

The three volumes declared in the Dockerfile are `$HOME/config_override`, `$HOME/db`,
and `$HOME/logs` — `$HOME/db` is created (`mkdir $HOME/db`) but nothing in `Docker/`
ever writes to it; this service is a stateless OAuth2/OIDC proxy over Whydah STS, so
the `db` volume is boilerplate inherited from the shared container template, not a
sign this service has local persistent storage.

## Logrotate: one real typo to know about

`Docker/logrotate_config/logrotate.d/cron` uses the correct directive `rotate 4`.
`Docker/logrotate_config/logrotate.d/supervisord` uses `logrotate 4` instead of
`rotate 4` — not a valid logrotate directive, so as shipped the supervisord log
rotation stanza silently rotates using logrotate's default rotate count rather than 4.
If supervisor logs are filling disk in a running container, this is why the configured
"4" isn't being honored — fix it to `rotate 4` to match the cron stanza, don't assume
the config is already doing what it says.

## Testing changes locally

`Docker/test-docker.sh` is the actual build+run loop used to sanity-check changes
here: `sudo docker build`, create a data-volume container, run the app container with
`--volumes-from`, then `wget http://localhost:8086/Whydah-OAuth2Service/health`.
`Docker/README.md` notes it can be run as `./test-docker.sh local` to `mvn package`
and use the freshly built jar instead of whatever `update-service.sh` would otherwise
pull from Nexus — but as of this writing `test-docker.sh`'s body doesn't branch on an
argument at all (no `$1`/`local` handling in the script), so check the script's
current content before relying on that documented behavior; it may be aspirational or
may have regressed.
