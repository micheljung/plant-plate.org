# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What This Is

A Ktor 3 (Kotlin/JVM) web server for vegan-gastro.com. The site lets visitors submit a
restaurant's e-mail address and language; the app queues it in SQLite and a background worker
sends that restaurant a templated request to offer a vegan menu. Each address is contacted only
once (unique address, at-most-once sending). Sending is off by default (`SENDING_ENABLED=false`).
Not built yet: the upload endpoint behind `{{Upload-URL}}`, the public directory, bounce
processing. Impressum/privacy pages are placeholders. Operations: `docs/RUNBOOK.md`.

Stack: Ktor 3.5.x, Kotlin 2.4.x, Gradle 9.5.x (wrapper), SQLDelight + SQLite, Angus Mail (SMTP),
micrometer + Prometheus, logback.
Requires JDK 21 (set via `kotlin { jvmToolchain(21) }` in `build.gradle.kts`).

## Commands

```bash
./gradlew build          # compile + test
./gradlew test           # run tests
./gradlew test --tests "com.vegangastro.ApplicationTest"   # run a single test class
./gradlew run            # start the server on http://0.0.0.0:8080 (needs the env vars below)
./gradlew inspectDb --args=data/vegan-gastro.db   # read-only dump: address, status, failure_kind, attempts
docker build -t vegan-gastro .                    # multi-stage image, see docs/RUNBOOK.md
```

Tests live in `src/test/kotlin/`. The test stack is `ktor-server-test-host` +
`kotlin-test-junit` — use `testApplication { }` for endpoint tests. `support/` holds the
shared fixtures (`TestModule`, `TestConfig`, `FakeMailer`, `ScriptedSmtpStub`, `MutableClock`,
`FailingDriver`, `FakeOidcClient`, `FakeOidcProvider` (loopback OIDC provider signing ID tokens with
an in-test key), `CookieJar`); tests call `module(..., startWorker = false)` and drive `processDue()` directly.
There is no lint task; formatting follows `.editorconfig` (2-space indent).

## Architecture

Standard Ktor plugin-module layout under `src/main/kotlin/com/vegangastro/`. `Application.kt`
reads `AppConfig.fromEnv()` (exits 1 listing all problems), starts embedded Netty (5 s grace,
10 s timeout) and `module(config, ...)` wires everything: metrics registry, repository,
`failInterrupted()` at start, `configure*` plugin modules, the worker, and the shutdown hook
(waits up to `SHUTDOWN_WAIT_SECONDS` for an in-flight send, then closes the DB).

- `config/AppConfig.kt` — all environment variables and defaults (table in `docs/RUNBOOK.md`)
- `db/Database.kt` + `src/main/sqldelight/.../Recipient.sq` — SQLite via SQLDelight. Every
  operation is a single statement; the app uses no transactions (dedupe and daily queue cap are
  one `INSERT ... SELECT ... ON CONFLICT DO NOTHING`)
- `outreach/` — `EmailAddress` (normalisation and junk filter), `RecipientRepository`,
  `OutreachWorker` (retry, daily send cap, transport pause, breaker), `template/`
- `mail/` — `Mailer` (`JakartaMailer`, `DisabledMailer`), `SmtpFailureClassifier`
- `admin/` — `OidcClient.kt` (`NimbusOidcClient`: Pocket ID login, PKCE S256, ID-token validation)
  and `AdminAuth.kt` (`/admin/login`, `/admin/callback`, encrypted session cookies, the guard for
  `adminArea { }` routes with CSRF via `adminForm`/`adminPostForm`); no `/admin` route exists
  unless all four `OIDC_*` variables are set
- `plugins/` — `Routing.kt` (static assets at `/static`), `Templating.kt` (kotlinx.html DSL pages:
  `GET /` landing page, `POST /submit`), `Health.kt` (`/health`), `Legal.kt` (`/impressum`,
  `/privacy` placeholders), `Tips.kt` (`/tips/de`, `/tips/en` placeholders, the default
  `{{Website-URL}}` target), `ReadReceipt.kt` (`/o/<token>.gif` pixel), `RateLimiting.kt` (per-IP submit limit, forwarded headers, error
  pages), `Monitoring.kt` (Micrometer + Prometheus at `/metrics-micrometer`)
- `tools/` — `InspectDb.kt` (`inspectDb` task) and `HealthCheck.kt` (Docker `HEALTHCHECK`)

To add a page or endpoint, add a `routing { }` block inside the relevant `configure*`
function (or create a new plugin module and call it from `Application.kt`). HTML is written
in Kotlin via `call.respondHtml { }`, not in separate template files.

Privacy rule: client IPs, full addresses, upload tokens, pixel tokens, OIDC codes, state, nonces,
verifiers, ID tokens, admin subjects and session or CSRF values are never logged or stored in
metrics (`PrivacyLogTest` enforces it); worker logs carry only row id, recipient domain and failure
kind, admin login logs only a fixed reason. Visitors never get a cookie (`VisitorCookieTest`); the
only cookies are the admin login and session cookies, `Path=/admin`. The read receipt (`/o/<pixel_token>.gif`, `ReadReceipt.kt`) is off by default:
only with `READ_RECEIPT_ENABLED=true` does the mail's HTML part carry the pixel and its first load
store `opened_at` (never an IP, user agent or count); with it off, the route still returns the GIF
and records nothing. The `/privacy` page states which mode is active.

## Outreach e-mail template

The outreach e-mail is data in `outreach/template/`: `GermanTemplate` (authoritative) and
`EnglishTemplate` (faithful translation, same paragraph/part structure, checked by
`TemplateParityTest`). `TemplateRenderer.render(template, values)` substitutes the
`{{Placeholder}}` tokens (`{{Website-URL}}`, `{{Verzeichnis-URL}}`, `{{Upload-URL}}`,
`{{Absendername}}`, `{{Initiativenname}}`; names in `Placeholder`) and throws if any `{{` remains;
`FlowContent.preview(template)` shows the raw tokens on the landing page. The copy is name-free
(no `{{Restaurantname}}`). It states that the mail is a one-time,
non-commercial request, so keep any sending logic consistent with that (single send per
address, no follow-ups).
