# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What This Is

A Ktor 3 (Kotlin/JVM) web server for vegan-gastro.com. The site lets visitors search a
restaurant by name and city (country CH or DE) and confirm one match; the app looks the address up
(OSM tag or the restaurant's own website), never shows it, and queues the confirmed one in SQLite and a background worker
sends that restaurant a templated request to offer a vegan menu. Each address is contacted only
once (unique address, at-most-once sending). Sending is off by default (`SENDING_ENABLED=false`). There is no flag for the lookup: it is
always on, `LOOKUP_GLOBAL_PER_HOUR=0` pauses it.
With Pocket ID OIDC configured, an admin area (`/admin`) discovers restaurants through OSM/Overpass
and an admin reviews the candidates before they are queued. DE/EN tips pages live at `/tips/{de,en}`;
an opt-in first-open pixel exists (`READ_RECEIPT_ENABLED`, off by default).
Not built yet: the upload endpoint behind `{{Upload-URL}}`, the public directory, bounce
processing. Impressum/privacy pages are placeholders. Operations: `docs/RUNBOOK.md`.

Stack: Ktor 3.5.x, Kotlin 2.4.x, Gradle 9.5.x (wrapper), SQLDelight + SQLite, Angus Mail (SMTP),
OkHttp (discovery HTTP), Nimbus oauth2-oidc-sdk (admin login), micrometer + Prometheus, logback.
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
`kotlin-test-junit` — use `testApplication { }` for endpoint tests. The `lookup(...)`/`confirm(...)`
helpers in `support/TestModule.kt` take a `path` (for `?lang=`) and `headers`; tests pass
`safeHttp = null` so they never build a real client. `support/` holds the
shared fixtures (`TestModule`, `TestConfig`, `FakeMailer`, `ScriptedSmtpStub`, `MutableClock`,
`FailingDriver`, `FakePlaceSource`, `FakeScraper`, `FakeOidcClient`, `FakeOidcProvider` (loopback OIDC provider signing ID tokens with
an in-test key), `CookieJar`); tests call `module(..., startWorker = false)` and drive `processDue()` directly.
There is no lint task; formatting follows `.editorconfig` (2-space indent).

## Architecture

Standard Ktor plugin-module layout under `src/main/kotlin/com/vegangastro/`. `Application.kt`
reads `AppConfig.fromEnv()` (exits 1 listing all problems), starts embedded Netty (5 s grace,
10 s timeout) and `module(config, ...)` wires everything: metrics registry, repository,
`failInterrupted()` at start, `configure*` plugin modules, the worker, and the shutdown hook
(cancels the outreach worker and discovery job and waits up to `SHUTDOWN_WAIT_SECONDS` for both, then closes the DB).

- `config/AppConfig.kt` — all environment variables and defaults (table in `docs/RUNBOOK.md`)
- `db/Database.kt` + `src/main/sqldelight/.../Recipient.sq` — SQLite via SQLDelight. Every
  operation is a single statement; the app uses no transactions (dedupe and daily queue cap are
  one `INSERT ... SELECT ... ON CONFLICT DO NOTHING`)
- `outreach/` — `EmailAddress` (normalisation and junk filter), `RecipientRepository`,
  `OutreachWorker` (retry, daily send cap, transport pause, breaker), `template/`
- `mail/` — `Mailer` (`JakartaMailer`, `DisabledMailer`), `SmtpFailureClassifier`
- `discovery/` — `PlaceSource` (`OverpassPlaceSource`), `Scraper` (`WebsiteScraper`), `SafeHttp` +
  `AddressPolicy` (SSRF guard: public addresses only, ports 80/443), `DiscoveryWorker` (one search
  job at a time), `DiscoveryRepository` (`search_job`, `candidate`), `ReviewHeuristic` (looks-safe flag).
  The public name lookup: `NameLookup` (Overpass name search, then OSM tag or scraped own-domain address,
  up to 5 matches), `PendingLookups` (volatile 15 min map of found addresses, one confirm per lookup),
  `GlobalBudget` (hourly Overpass budget, charged only inside the Overpass lock via the `charge`
  callback of `PlaceSource.findByName`; 0 pauses), `NameFold` (accent and `ß` folding).
  `SafeHttp` and `OverpassPlaceSource` are always built for the lookup (`module()` also takes a
  `lookupScraper`, a host-silent `HttpWebsiteScraper`); `DiscoveryWorker`, the admin scraper and
  `/admin` run only when admin is configured
- `admin/` — `OidcClient.kt` (`NimbusOidcClient`: Pocket ID login, PKCE S256, ID-token validation)
  and `AdminAuth.kt` (`adminNav(session, ui)`; `/admin/login`, `/admin/callback`, encrypted session cookies, the guard for
  `adminArea { }` routes with CSRF via `adminForm`/`adminPostForm`); no `/admin` route exists
  unless all four `OIDC_*` variables are set
- `i18n/Lang.kt` — UI language (de, en): `enum class Lang`, `UiLang` (language, whether it was chosen
  explicitly, `t(de, en)`, `href()`, switcher targets) and `call.uiLang()`, which resolves per request
  `?lang=de|en`, else `Accept-Language` (q-values, primary subtag, unsupported skipped), else `en`,
  and adds `Vary: Accept-Language` when the header was consulted
- `plugins/` — `Layout.kt` (`page(title, ui, ...)`: the one shared shell, `<html lang>` from `ui`, a
  Bootstrap nav with the `vegan-gastro.com` brand link and the DE | EN switcher, `main.container` and
  the footer; admin pages pass `navEnd = { adminNav(session, ui) }`), `Routing.kt` (static assets at `/static`), `Templating.kt`
  (kotlinx.html DSL pages: `GET /` landing page with the lookup form and the result pages; no longer holds the shell), `Lookup.kt` (`POST /lookup`, `POST /confirm`; `POST /submit` no longer exists), `Health.kt` (`/health`), `Legal.kt` (`/impressum`,
  `/privacy` placeholders), `Admin.kt` (`/admin` search form, job and candidate review, approve into the queue; with `READ_RECEIPT_ENABLED` the dashboard shows the opened-mail count, an aggregate only), `Tips.kt` (`/tips/en` article, `/tips/de` placeholder, the default
  `{{Website-URL}}` target; fixed language, the switcher links to the other tips page), `ReadReceipt.kt` (`/o/<token>.gif` pixel), `RateLimiting.kt` (per-IP confirm limit, per-IP and per-network lookup limits, forwarded headers, error
  pages), `Monitoring.kt` (Micrometer + Prometheus at `/metrics-micrometer`)
- `src/main/resources/static/` — `css/bootstrap.min.css` (vendored, byte-identical, SHA-384 pinned in
  `StaticAssetsTest`, exempt from `.editorconfig`) and `css/app.css` (green theme set through Bootstrap variables, landing, status and prose styles)
- `tools/` — `InspectDb.kt` (`inspectDb` task) and `HealthCheck.kt` (Docker `HEALTHCHECK`)

To add a page or endpoint, add a `routing { }` block inside the relevant `configure*`
function (or create a new plugin module and call it from `Application.kt`). HTML is written
in Kotlin, not in separate template files: render through `page()` from `plugins/Layout.kt` and style
with Bootstrap classes (no inline styles, no scripts). The admin CSP has `img-src 'self' data:` so
Bootstrap's inline `data:` icons (select caret, checkboxes, close button) render there; badges/alerts
on admin pages only wrap existing text, never add visible strings. Do not reuse a
Bootstrap class name for app semantics (prefix `vg-`, list it in `StaticAssetsTest`). Shell text
(nav, footer, head) never contains `/tips/`, `estaurant`, `null`, `@`, `<script`, `url(` or
`@import`, because tests assert these are absent from whole page bodies (`LandingPageTest`,
`ConfirmTest`, `ConfirmValidationTest`, `DailyCapTest`, `LookupTest`, `LookupValidationTest`); `LayoutTest` checks nav and footer
(only on the tips pages may the switcher link to `/tips/de|en`).

UI language: every page is in one language, the request's `call.uiLang()`. Resolve it in the
handler before `respondHtml` (it may add the `Vary` header) and pass it to `page(title, ui)`. Write
each string next to its use as `ui.t(de = "…", en = "…")` (`Lang.t` where only a `Lang` is at
hand); to add a language, add a `Lang` entry and a parameter to `Lang.t`, and the compiler lists
every string to translate. Switching uses links only (`?lang=xx`, no cookie, no script): with an
explicit `?lang` every internal link, form action and redirect goes through `ui.href(path)`, which
appends it; with only `Accept-Language` links stay clean. The mail-language `<select>` (endonyms
"Deutsch"/"English") starts at the UI language; the mail templates themselves are not UI text.
The admin OIDC callback does not carry `?lang` (the header decides after login).

Privacy rule: stored data is the address, language, status, attempts and timestamps, `pixel_token`
and `opened_at` (only with `READ_RECEIPT_ENABLED`), and discovered candidates (OSM id, name,
website, found address, language, looks-safe flag, status) kept only for admin approval. Lookups store nothing before the confirm. Never
logged or put in metrics: client IPs, full addresses, upload tokens, pixel tokens, OIDC codes, state, nonces,
verifiers, ID tokens, lookup ids, the lookup's name and city terms, found candidate data, bare hosts of lookup scrapes, admin subjects, session or CSRF values and candidate names, addresses and URLs
(`PrivacyLogTest` enforces it); worker logs carry only row id, recipient domain and failure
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
