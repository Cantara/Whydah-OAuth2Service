---
name: whydah-oauth2-jwtroles-tag-convention
description: Explains the `jwtroles-<scope>` Application Tag convention that controls which user roles get copied into the JWT as `role_*` claims for a given OAuth scope, including the exact-match/prefix-wildcard matching rule, the scope-casing mismatch between tag definition and the live request, and the single-tag-per-application limit baked into `ClientService`. Use this when adding or debugging a `jwtroles-*` App Tag on a Whydah application, when a `role_*` claim is missing/unexpected in an issued JWT, or when touching `ClientService.buildClient`, `AccessTokenMapper.getWhitelistedRolePatternsForScope`, or `AccessTokenMapper.isRoleInWhitelistForScope`.
---

# `jwtroles-<scope>` App Tag convention

Controls which of a user's Whydah application roles get surfaced as `role_<name>`
claims in the issued JWT, scoped to the OAuth `scope` the client requested. This is
pure App Tag configuration (no dedicated resource/endpoint) read at client-cache-build
time, so a tag change only takes effect the next time `ClientService` rebuilds its
client cache.

Documented at a basic level in `README.md` ("JWT Roles configuration" section,
~line 54). This skill covers what's actually in the code beyond that doc, including
two real traps the README doesn't mention.

## The convention

- Tag name: `jwtroles-<scope>`, e.g. `jwtroles-openid`, `JWTROLES-OPENID` (name match
  is case-insensitive, scope is always folded to lowercase — see below).
- Tag value: `;`-separated list of role-name patterns, e.g. `foo;bar;a*`.
- Each pattern is either an exact match or ends in `*` for a prefix match.

## Where it's read: `ClientService.buildClient`

`src/main/java/net/whydah/service/clients/ClientService.java`, `buildClient(Application)`
(~lines 107-134):

```java
for (Tag tag : ApplicationTagMapper.getTagList(application.getTags())) {
    String tagname = tag.getName().toLowerCase();
    if (tagname.startsWith("jwtroles-")) {
        String scope = tagname.substring("jwtroles-".length());
        String[] roles = tag.getValue().split(";");
        jwtRolesByScope.put(scope, new LinkedHashSet<>(Arrays.asList(roles)));
        break;                      // <-- stops at the FIRST jwtroles-* tag
    }
}
```

**Trap 1 — only one `jwtroles-*` tag per application is ever honored.** The `break`
fires on the first tag whose name starts with `jwtroles-`, in whatever order
`ApplicationTagMapper.getTagList` returns them (tag declaration order on the
`Application`, from splitting the raw comma/space-separated tag string). If an app is
tagged with both `jwtroles-openid` and `jwtroles-admin`, only whichever one appears
first in the tag string is ever loaded into `jwtRolesByScope`; the second is silently
dropped. The convention's own naming (`-<scope>`, implying one tag per scope) suggests
multiple tags per app should work — they don't, today. If you need role claims for more
than one scope on the same app, verify this hasn't been fixed, or be ready to combine
scopes under one tag.

The resulting `jwtRolesByScope` (`Map<String, Set<String>>`, keyed by lowercased scope)
is stored on `Client` (`src/main/java/net/whydah/service/clients/Client.java`,
field + `getJwtRolesByScope()`/`setJwtRolesByScope()`), and only refreshed when
`ClientService.rebuildClients()` reruns.

## Where it's matched: `AccessTokenMapper`

`src/main/java/net/whydah/util/AccessTokenMapper.java`:

- `getWhitelistedRolePatternsForScope(List<String> scopes, Map<String,Set<String>> jwtRolesByScope)`
  (~line 45) unions `jwtRolesByScope.get(scope)` for every scope the client was
  authorized for, lower-casing each pattern it collects — but **not** the `scope`
  key it looks up with.
- `isRoleInWhitelistForScope(Set<String> whitelistPatterns, UserApplicationRoleEntry roleEntry)`
  (~line 61) does the actual matching: lower-cases the role name, then:
  1. exact match against `whitelistPatterns` (set membership), else
  2. for each pattern ending in `*`, `roleName.startsWith(prefix)` where `prefix` is
     the pattern minus its trailing `*`.

  There is no "contains" or infix wildcard — only a trailing-`*` prefix match, and the
  `*` can only appear at the end of the pattern (an `a*b` pattern is treated as a
  literal, not a glob, since only `endsWith("*")` is checked).
- `getClaimsForUserRoles` (~line 84) puts each surviving role into the claim map as
  `"role_" + roleEntry.getRoleName()` — the *claim key* keeps the role's original
  casing even though the *matching* was case-insensitive.

**Trap 2 — scope casing mismatch between tag and request.** `ClientService` always
lowercases the scope half of the tag name before storing it as a map key. But the
*requested* scope list is built in
`src/main/java/net/whydah/service/authorizations/UserAuthorizationService.java`,
`buildScopes(String scope)` (~line 132), which only does `+`→space replacement and
whitespace-splitting — it does **not** lowercase. `getWhitelistedRolePatternsForScope`
then does `jwtRolesByScope.get(scope)` with that as-received scope string, unchanged.
If an OAuth client requests `scope=OpenID` (or any mixed-case scope) instead of
`openid`, the lookup misses the lowercased map key and **no** roles are added for that
scope — silently, with only a `log.debug` trail. The README's "scope is always treated
as lowercase" claim is only true for how the tag is parsed, not for how the live
request's scope string is looked up.

## A separate, unrelated path that also adds role claims

`AccessTokenMapper.getUserAppRoles` (~line 248) calls `getClaimsForUserRoles` (the
`jwtroles-*` path above) and then runs a **second**, independent pass over
`userToken.getRoleList()`: for any role whose `applicationId` matches the current app,
if the role's own name case-insensitively equals one of the authorized scope strings,
it's added as `role_<name>` too — regardless of any `jwtroles-*` tag or wildcard
pattern. So a role claim can appear either because it matched a `jwtroles-<scope>`
pattern, or simply because the role is literally named the same as a requested scope.
When debugging "why is this role claim present/absent," check both paths before
assuming the tag convention is the only mechanism in play.

## No test coverage today

There is no test file in this repo exercising `getWhitelistedRolePatternsForScope`,
`isRoleInWhitelistForScope`, or `ClientService.buildClient`'s tag-parsing loop
(confirmed by grepping `*Test*.java` for those names/the `jwtroles` string — no hits).
Changes to this logic currently have no regression safety net; treat any edit here as
needing a new unit test, not just a manual check.
