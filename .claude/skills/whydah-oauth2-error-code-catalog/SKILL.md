---
name: whydah-oauth2-error-code-catalog
description: Explains the numbered AppException catalog in net.whydah.service.errorhandling (AppExceptionCode's 8000-series OAuth2 codes and 9990-series MISC codes, the AppException/ErrorMessage/AppExceptionMapper pipeline, and ExceptionConfig's security-level filtering keyed on code 9999). Use this when adding a new error case to Whydah-OAuth2Service and deciding whether it needs a new numbered code, what HTTP status/number range to pick, or why catch(Exception e) isn't catching an AppException.
---

# Whydah-OAuth2Service error code catalog

Covers `net.whydah.service.errorhandling`: `AppException`, `AppExceptionCode`,
`AppExceptionMapper`, `ErrorMessage`, `ExceptionConfig`. This is the cross-cutting
error-response convention used by every resource/service in the app — distinct from
any single endpoint's business logic.

## The pieces

- **`AppException`** (`AppException.java`) extends `Throwable`, **not** `Exception`.
  It carries `status` (a JAX-RS `Status`), `code` (int), `error`, `error_description`,
  `error_uri`.
- **`AppExceptionCode`** (`AppExceptionCode.java`) is a flat class of
  `public static final AppException` **singleton instances**, one per error case.
- **`AppExceptionMapper`** (`@Provider`, implements `ExceptionMapper<AppException>`)
  turns a thrown `AppException` into a JSON `Response` via `new ErrorMessage(ex)`.
- **`ErrorMessage`** is the actual JSON body (`status`, `code`, `error`, `error_uri`,
  `error_description`), built by copying fields out of the `AppException`.
- **`ExceptionConfig.handleSecurity(ErrorMessage)`** strips `error_description` before
  the response goes out, depending on the `errorlevel` config value (0/1/2 →
  `ErrorLevel.SHOW_ALL` / `SHOW_ALL_BUT_NO_STACKTRACE` / `SHOW_NO_DEVELOPER_MESSAGE_AND_EXCEPTION_STACKTRACE`,
  default is level 2 — always stripped).

## Gotcha #1: `AppException extends Throwable`, so `catch (Exception e)` never catches it

Because it's a `Throwable` sibling of `Exception`, not a subclass:

- Methods that throw it must declare `throws AppException` explicitly (it's checked,
  but javac won't infer it from `Exception`). See `TokenService.buildAccessToken(...)`,
  which declares `throws AppException`, and the client-credentials variant which has to
  declare `throws AppException, Exception` as two unrelated checked types.
- A bare `catch (Exception e) { ... }` will **not** catch an `AppException` — it falls
  through to `catch (Throwable ...)` or an outer handler, or (worse) past both and gets
  logged as unexpected. `OAuth2ProxyAuthorizeResource` gets this right by always pairing
  `catch (AppException e)` with a separate `catch (Exception e)` right after it (see
  `handleTokenFlow`/`handleIdTokenFlow`/`handleIdTokenTokenFlow`, ~line 383, 426, 472,
  533, 594, 658) — copy that pattern, don't collapse it into one `catch (Exception e)`.

## Gotcha #2: the codes are shared mutable singletons, not fresh instances

`throw AppExceptionCode.CLIENT_NOTFOUND_8002;` throws the *same object* every time —
there's no `new AppException(...)` at the throw site (grep confirms zero `throw new
AppException` call sites; every throw in `TokenService.java`,
`OAuth2ProxyTokenResource.java`, `UserAuthorizationResource.java` references a
`AppExceptionCode.XXX` constant directly).

`AppException` exposes fluent setters (`setErrorDescription(String)`,
`setErrorDescription(String, Object... args)`, `setErrorDescriptionParams(Object...)`,
`setStatus`, `setCode`, `setError`, `setErrorUri`) that mutate `this` and return it.
**Never call one of these on an `AppExceptionCode.XXX` constant** to add per-request
detail — that mutates a `static final` field shared across every concurrent request in
the JVM, racing other requests reading/throwing the same constant. None of the three
call sites do this today (checked — no `AppExceptionCode.X.setXxx(` anywhere), so keep
it that way. If you need a per-request message, build a `new AppException(status, code,
message, developerMessage, link)` instead of reusing/mutating a constant, or add the
detail some other way (e.g. log it, or put it in `error_uri`/a new field) without
touching the shared instance.

## The numbering convention

- **8000–8009**: OAuth2/OIDC-flow-specific errors, one per failure mode, roughly in the
  order they were added (`AUTHORIZATIONCODE_NOTFOUND_8000` through
  `CODEVERIFIER_INVALID_8009`). Each is `<CONDITION>_<NNNN>` naming itself after the enum
  field, not a generic category.
- **9990–9998**: the `MISC_*` bucket — generic JAX-RS exception categories
  (`MISC_BadRequestException_9997`, `MISC_NotAuthorizedException_9992`,
  `MISC_NOTFOUND_9990`, etc.) for cases that aren't OAuth2-flow-specific.
- **9999 is not in `AppExceptionCode` at all.** It's hardcoded directly in
  `GenericExceptionMapper.toResponse()` (`errorMessage.setCode(9999)`) as the catch-all
  for *any* uncaught `Throwable` that isn't an `AppException`. `ExceptionConfig`'s level-1
  filter (`SHOW_ALL_BUT_NO_STACKTRACE`) specifically checks `error.getCode()== 9999` to
  strip the description/stacktrace for unexpected errors while leaving level-0/2 behavior
  to the general rule. **Never assign 9999 to a new `AppExceptionCode` entry** — it would
  silently collide with that security-level special case and either get its description
  stripped unexpectedly (if it should show), or stop being stripped (if
  `GenericExceptionMapper` ever changes) depending on direction of the collision.

## Adding a new error code

1. Pick the right range: 8000s (next free number, currently 8010+) for a new
   OAuth2/OIDC-flow failure mode tied to a specific endpoint/step; 9990s (next free number
   below 9999, currently 9989 going down, or re-check current lowest used) for a new
   generic/misc category. Never use 9999.
2. Add one `public static final AppException <NAME>_<NNNN> = new AppException(Status.XXX,
   NNNN, "<user-facing message>", "<developer message>", "<link, usually empty string>");`
   line to `AppExceptionCode.java`, following the existing `<CONDITION>_<NNNN>` naming.
3. Pick the HTTP `Status` to match how the three existing groups use them:
   - `Status.BAD_REQUEST` — malformed/missing/invalid input (most of the 8000s, plus
     `MISC_MISSING_PARAMS_9998`, `MISC_BadRequestException_9997`).
   - `Status.FORBIDDEN` — `USERTOKEN_INVALID_8001`, `MISC_FORBIDDEN_9993`.
   - `Status.UNAUTHORIZED` — `MISC_NotAuthorizedException_9992`.
   - `Status.NOT_FOUND` — `MISC_NOTFOUND_9990` (note: 8000-series "not found" cases like
     `CLIENT_NOTFOUND_8002`/`SESSION_NOTFOUND_8003` actually use `BAD_REQUEST`, not
     `NOT_FOUND` — that's the existing, if slightly inconsistent, convention; match the
     8000-series peers if adding another OAuth2-flow "not found", don't "fix" it to
     `NOT_FOUND` unilaterally).
   - `Status.INTERNAL_SERVER_ERROR` — unexpected/operational failures
     (`MISC_OperationFailedException_9996`, `MISC_ConflictException_9995`,
     `MISC_RuntimeException_9994`).
4. `throw` the constant directly (`throw AppExceptionCode.YOUR_NEW_CODE;`) and add
   `throws AppException` to the method signature — don't wrap it in a generic `Exception`.
5. No central registry/enum/test enforces uniqueness of the numeric suffix — it's just
   convention via the field name. Before picking a number, grep
   `AppExceptionCode.java` for the current max in your chosen range to avoid a collision.
