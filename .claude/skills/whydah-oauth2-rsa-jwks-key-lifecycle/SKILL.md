---
name: whydah-oauth2-rsa-jwks-key-lifecycle
description: Explains how RSAKeyFactory/RSAKeyHelper store RSA key pairs in a Hazelcast-distributed IMap, sync them to local disk on a scheduled job, and resolve a token's "kid" back to a public key for /.well-known/jwks.json. Use this when debugging why jwks.json is missing/extra keys, why token verification fails with an unknown kid, why key files appear/disappear on disk across nodes, or when changing anything in RSAKeyFactory, RSAKeyHelper, HazelcastMapHelper, or the oauth2.module.rsa_keyid setting.
---

# RSA key pair lifecycle: Hazelcast map, disk sync, and JWKS

Two classes own this: `src/main/java/net/whydah/util/RSAKeyFactory.java` (in-memory
map + scheduler + lookups) and `src/main/java/net/whydah/util/RSAKeyHelper.java`
(disk I/O: load/save/generate key pairs). `HazelcastMapHelper.java` provides the
distributed map itself.

## The map: one key ID can mean many key pairs across the cluster

`RSAKeyFactory.KEY_PAIRS` is `IMap<String, KeyPair>` registered as
`HazelcastMapHelper.register("RSAKey_Map")`. The *active signing* key ID is a single
configured value, `ConstantValues.RSA_KEY_ID` (property `oauth2.module.rsa_keyid`,
set to `d9dd37c68d558eee9866cda9bb39ef86` in all three bundled
`application*.properties`). But the map can — and in practice does — hold more than
one key pair at a time: every node's static initializer calls
`RSAKeyHelper.initialzieLocalKeysToMap` first, which walks the node's **own working
directory** for existing `*.key`/`*.pub` pairs and `put`s each one into the shared
map under its own ID, *then* ensures the configured `rsa_keyid` exists (generating a
fresh 2048-bit pair via `RSAKeyHelper.makeNewKey()` if not). So:

- `RSAKeyFactory.getKeyPair()` / `getKId()` → always the one configured signing key
  (used by `JwtUtils.generateRSAJwtToken` to sign new tokens and set the `kid` header).
- `RSAKeyFactory.findPublicKey(keyId)` → looks up *any* key ID in the map (used by
  `JwtUtils`'s `SigningKeyResolverAdapter` to verify a token by the `kid` in its
  header). **This will NPE if `keyId` isn't in the map** — `KEY_PAIRS.get(keyId)`
  returns `null`, and `.getPublic()` on that is an unguarded NPE. A token with an
  unrecognized/typo'd `kid`, or one signed by a key a node never saw, fails this way
  rather than with a clean "unknown key" error — check `JwtUtils.parseRSAJwtToken`'s
  catch-all (it logs and returns `null`, so the NPE itself is swallowed there, but it
  will surface directly if `findPublicKey` is called from elsewhere).
- `RSAKeyFactory.getRsaKeys()` → maps **every** entry in the map to a `JWK`
  (`RS256`, `use=sig`) and feeds `/.well-known/jwks.json`
  (`OAuth2DiscoveryResource.getJWKS`). So jwks.json always publishes the full set of
  key pairs any node has ever put in the map — old/rotated keys included — not just
  the currently-configured signing key. This is what lets already-issued tokens
  signed under a retired `kid` keep verifying after rotation.

## There is no key retirement

`RSAKeyHelper.deleteKeyFile(String keyId)` exists but **nothing in the codebase calls
it** (verified by grep across `src/main` and `src/test`). Nothing ever calls
`KEY_PAIRS.remove(...)` either. Once a key pair lands in the Hazelcast map it stays
there — and therefore keeps being published in jwks.json — forever, across restarts,
unless someone removes it by hand (e.g. via a Hazelcast management tool, or deleting
the `.key`/`.pub` files on every node *and* clearing the map entry before any node's
sync job re-derives it). If you need actual key rotation/retirement, there's no
existing mechanism to extend — you'd be adding one.

## The legacy compat branch is effectively dead with default config

`initialzieLocalKeysToMap` has a special case: if it finds a local `oauth.key`/
`oauth.pub` pair (the pre-`kid` naming scheme), it migrates it to key ID
`d9dd37c68d558eee9866cda9bb39ef86`, saves it under that name, and deletes the old
`oauth.key`/`oauth.pub` files — but only if that ID isn't already in the map
(otherwise it just deletes the old files). Since the shipped `rsa_keyid` default
*is* `d9dd37c68d558eee9866cda9bb39ef86`, on any standard deployment this branch
either performs the one-time migration or is a no-op cleanup — it's not a live,
general-purpose "named key" feature.

## Disk sync job: every node writes every key it knows about, every 10s

`RSAKeyFactory`'s static block starts a single-thread `ScheduledExecutorService`
(`key_sync_scheduler`) running every 10s (5s initial delay):

```java
key_sync_scheduler.scheduleWithFixedDelay(() -> {
    for (String key : new ArrayList<>(KEY_PAIRS.keySet())) {
        RSAKeyHelper.saveKeyIfNotExist(key, KEY_PAIRS.get(key));
    }
}, 5, 10, TimeUnit.SECONDS);
```

`saveKeyIfNotExist` only writes `<keyId>.key`/`<keyId>.pub` if **either** file is
missing locally — it does not detect or repair a corrupted/truncated file, and it
never compares content against what's in the map. Net effect: any key pair *any*
node has ever put into the shared Hazelcast map gets replicated to every other
node's local disk within ~10s, as plain DER bytes (`kp.getPrivate().getEncoded()` /
`kp.getPublic().getEncoded()` written raw via `FileOutputStream`, no PEM headers —
the commented-out `-----BEGIN RSA PRIVATE KEY-----` lines in `RSAKeyHelper.saveKey`
are dead, not actually written). This is the mechanism that gives every node in the
cluster a full local copy of every historical signing key, so any node can verify
any `kid` without a network round-trip — only the initial propagation (via Hazelcast)
needs the cluster to be up.

Exceptions in the sync loop are caught per-key and only `ex.printStackTrace()`'d
(not logged through `log`), so a persistent write failure (e.g. read-only disk) is
easy to miss in centralized log aggregation — check stdout/stderr, not the slf4j
sink, if keys mysteriously aren't landing on disk.

## Where keys live on disk, and a scanning gotcha

`RSAKeyHelper.currentDir` is set once, statically, to the process's working directory
(`Path.of("").toAbsolutePath()`) — not a configurable path. `initialzieLocalKeysToMap`
finds candidate key files via `FileUtil.findFiles(Path.of(currentDir), "key")` /
`"pub"`, which recursively walks the **entire working directory tree**
(`Files.walk`) and does a plain lowercase **string suffix match** — `"key"` / `"pub"`
— not an extension match. A file like `monkey.txt` or any path ending in those four
or three letters would be picked up and (if a matching base name exists on both
lists) fed into `getKey(...)` as if it were a DER-encoded key pair, and
`publickeyfiles.retainAll(privatekeyfiles)` only pairs up files with the exact same
base name on both lists — mismatched or stray files just get silently skipped in the
per-key try/catch (logged via `log.error`, not fatal). Keep the working directory
free of unrelated files ending in `key`/`pub` in those four/three letters.

## Each process's `HazelcastMapHelper.register(...)` call starts its own Hazelcast node

`HazelcastMapHelper.register(name, listener)` always calls
`Hazelcast.newHazelcastInstance(hazelcastConfig)` (falling back to
`Hazelcast.newHazelcastInstance()` with defaults if that throws) — it does **not**
reuse or look up an existing instance. `RSAKeyFactory` only calls this once per JVM
(for `"RSAKey_Map"`), so in practice each service process becomes exactly one
Hazelcast cluster member, but if any future code adds a second `register(...)` call
it will spin up a *second* full Hazelcast instance in the same JVM, not share the
first one's cluster membership. The actual map name on the wire is
`<tag>_RSAKey_Map`, where `<tag>` comes from the AWS join config's `tag-value`
(`hazelcastConfig.getNetworkConfig().getJoin().getAwsConfig()`, swallowed to `""` if
anything about that lookup throws) — nodes with different tags, or different
`-Dhazelcast.config` files, silently end up on different maps/clusters and never see
each other's keys. The bundled `src/main/resources/hazelcast.xml` ships with
multicast/tcp-ip/AWS discovery all `enabled="false"` (a template with placeholder
AWS credentials) — real multi-node sync depends on an external `-Dhazelcast.config`
pointing at a real join configuration; this file as checked in is not it.
