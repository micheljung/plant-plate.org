# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What This Is

A Ktor 3 (Kotlin/JVM) web server for plant-plate.org. The site lets visitors search a
restaurant by name (a picked suggestion is the confirmation) or by name and city (country CH or DE, then confirm one match); the app looks the address up
(OSM tag or the restaurant's own website), never shows it, and queues the confirmed one in SQLite and a background worker
sends that restaurant a templated request to offer a vegan menu. Each address is contacted only
once (unique address, at-most-once sending). Sending is off by default (`SENDING_ENABLED=false`). There is no flag for the lookup: it is
always on, `LOOKUP_GLOBAL_PER_HOUR=0` pauses it.
While the visitor types a name, a first-party script asks our server (`POST /suggest`) for
suggestions from Photon (komoot, OSM data; the browser never contacts Photon); a pick posts its OSM
ref to `POST /lookup`, which resolves that one object through Overpass. Suggestions run only when
`suggestionsEnabled` (`SUGGEST_GLOBAL_PER_HOUR > 0` and `LOOKUP_GLOBAL_PER_HOUR > 0`); without JS,
or when they fail, the name + city + country form works as before. Settings: `SUGGEST_*`, `PHOTON_URL`.
With Pocket ID OIDC configured, an admin area (`/admin`) discovers restaurants through OSM/Overpass
and an admin reviews the candidates before they are queued. DE/EN tips pages live at `/tips/{de,en}`;
an opt-in first-open pixel exists (`READ_RECEIPT_ENABLED`, off by default).
A visitor confirm also stores the business (OSM ref, name, city, website). The mail's `{{Upload-URL}}`
(`PUBLIC_BASE_URL/upload/<token>`, `Upload.kt`) lets that business confirm vegan options with an optional
menu link or note; an admin approves or rejects it. Two public lists are always on (`Listings.kt`):
`/catalogue` (approved; the public directory, `{{Verzeichnis-URL}}` = `PUBLIC_BASE_URL/catalogue`) and
`/no-reaction` (mailed at least 30 days ago, no submission); `/` shows the sent, catalogue and
no-reaction counts, and an admin can delist a business (`/admin/listings`). Admin-queued and legacy
rows have no business data and are never listed. Not built yet: bounce processing. Impressum/privacy
pages are placeholders. Operations: `docs/RUNBOOK.md` (pre-deploy requirements for the lists).

Stack: Ktor 3.5.x, Kotlin 2.4.x, Gradle 9.5.x (wrapper), SQLDelight + SQLite, Angus Mail (SMTP),
OkHttp (discovery HTTP), Nimbus oauth2-oidc-sdk (admin login), micrometer + Prometheus, logback.
Requires JDK 25 (set via `kotlin { jvmToolchain(25) }` in `build.gradle.kts`).

## Commands

```bash
./gradlew build          # compile + test
./gradlew test           # run tests
./gradlew test --tests "com.plantplate.ApplicationTest"   # run a single test class
./gradlew run            # start the server on http://0.0.0.0:8080 (needs the env vars below)
./gradlew inspectDb --args=data/plant-plate.db   # read-only dump: address, status, failure_kind, attempts
docker build -t plant-plate .                    # multi-stage image, see docs/RUNBOOK.md
```

Tests live in `src/test/kotlin/`. The test stack is `ktor-server-test-host` +
`kotlin-test-junit` — use `testApplication { }` for endpoint tests. The `lookup(...)`/`confirm(...)`
helpers in `support/TestModule.kt` take a `path` (for `?lang=`) and `headers` (`lookup` also an
`osm` ref for the resolve path; `suggest(q, ...)` posts to `/suggest`); tests pass
`safeHttp = null` so they never build a real client. `support/` holds the
shared fixtures (`TestModule`, `TestConfig`, `FakeMailer`, `ScriptedSmtpStub`, `MutableClock`,
`FailingDriver`, `FakePlaceSource` (also `findById`), `FakeScraper`, `FakeSuggestionSource`, `FakeOidcClient`, `FakeOidcProvider` (loopback OIDC provider signing ID tokens with
an in-test key), `CookieJar`, `Csp.kt` (the shared `PUBLIC_CSP` expected by `SecurityHeadersTest` and `StaticAssetsTest`)); tests call `module(..., startWorker = false)` and drive `processDue()` directly.
There is no lint task; formatting follows `.editorconfig` (2-space indent).

## Architecture

Standard Ktor plugin-module layout under `src/main/kotlin/com/plantplate/`. `Application.kt`
reads `AppConfig.fromEnv()` (exits 1 listing all problems), starts embedded Netty (5 s grace,
10 s timeout) and `module(config, ...)` wires everything: metrics registry, repository,
`failInterrupted()` at start, `configure*` plugin modules, the worker, and the shutdown hook
(cancels the outreach worker and discovery job and waits up to `SHUTDOWN_WAIT_SECONDS` for both, then closes the DB).

- `config/AppConfig.kt` — all environment variables and defaults (table in `docs/RUNBOOK.md`)
- `db/Database.kt` + `src/main/sqldelight/.../Recipient.sq` and `Submission.sq` — SQLite via SQLDelight
  (schema v3: business columns and `delisted_at` appended to `recipient` by ordered ALTERs, plus the
  `submission` table; `ensureSchema` upgrades v1/v2 files). Every
  operation is a single statement; the app uses no transactions (dedupe and daily queue cap are
  one `INSERT ... SELECT ... ON CONFLICT DO NOTHING`)
- `outreach/` — `EmailAddress` (normalisation and junk filter), `RecipientRepository` (also `Business`,
  landing counts, the public list queries, `listable(q)` with the recipient domain only, `delist`),
  `SubmissionRepository` (`findUploadable`, single-statement `submit`, `listPending`, `approve`/`reject`
  from `pending` only), `OutreachWorker` (retry, daily send cap, transport pause, breaker), `template/`
- `mail/` — `Mailer` (`JakartaMailer`, `DisabledMailer`), `SmtpFailureClassifier`
- `discovery/` — `PlaceSource` (`OverpassPlaceSource`), `Scraper` (`WebsiteScraper`), `SafeHttp` +
  `AddressPolicy` (SSRF guard: public addresses only, ports 80/443), `DiscoveryWorker` (one search
  job at a time), `DiscoveryRepository` (`search_job`, `candidate`), `ReviewHeuristic` (looks-safe flag).
  The public name lookup: `NameLookup` (Overpass name search, then an own-domain OSM tag or scraped address,
  up to 5 matches, each with a `Match.languageHint`), `PendingLookups` (volatile 15 min map of found addresses, one confirm per lookup; holds no language),
  `GlobalBudget` (hourly Overpass budget, charged only inside the Overpass lock via the `charge`
  callback of `PlaceSource.findByName`/`findById`; 0 pauses), `NameFold` (accent and `ß` folding),
  `StorableUrl` (rule W: `storableUrl(raw)` keeps a trimmed http(s) URL of at most 500 chars, else null;
  used for stored websites and menu URLs and again before linking them).
  Suggestions: `SuggestionSource` (`PhotonSuggestionSource` on `SafeHttp.photonClient` with its own
  dispatcher, `DisabledSuggestionSource`), `Suggestion` and `OsmRef` (`N|W|R` + id, strict parse,
  `toString()` prints only the type); `NameLookup.resolve(ref)` resolves one picked object via
  `PlaceSource.findById` (Overpass id query, CH/DE, restaurant/cafe/fast_food).
  `MailLanguage` recommends the mail language: a DE signal from OSM, else the website's `html lang`, else null (the UI language).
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
  Bootstrap nav with the `plant-plate.org` brand link and the DE | EN switcher, `main.container` and
  the footer; admin pages pass `navEnd = { adminNav(session, ui) }`), `Routing.kt` (static assets at `/static`), `Templating.kt`
  (kotlinx.html DSL pages: `GET /` landing page with the lookup form, the pick stage `#vg-pick-stage` and the result pages; no longer holds the shell), `Lookup.kt` (`POST /lookup`, with an `osm` field the resolve of a pick, which queues it at once when `Match.languageHint` is set and otherwise asks only for the mail language (two buttons posting to `/confirm`), whose failures re-render the landing form with 503; `POST /confirm`, which takes the mail `language` and validates it before spending the lookup; `POST /submit` no longer exists; both also answer an HTML fragment for the request header `X-VG-Fragment: 1` through `Fragment.kt` (`respondView`/`respondStatus`): in fragment mode `Sec-Fetch-Site` must be absent or `same-origin`, the response carries `X-VG-Fragment: 1` and `no-store`, and every response adds `Vary: X-VG-Fragment`), `Suggest.kt` (`POST /suggest`: JSON suggestions, `Cache-Control: no-store`, every refusal except 429 (400, 403, 503) answers `{"fallback":true}`; 429 is the shared HTML page), `Health.kt` (`/health`), `Legal.kt` (`/impressum`,
  `/privacy` placeholders), `Admin.kt` (`/admin` search form, job and candidate review, approve into the queue; with `READ_RECEIPT_ENABLED` the dashboard shows the opened-mail count, an aggregate only; the pending-submissions card with CSRF approve/reject (409 when not pending); `/admin/listings` with a `?q=` name filter (max 100 chars), name, city, status and recipient domain, and a CSRF delist form per row), `Tips.kt` (`/tips/en` article, `/tips/de` placeholder, the default
  `{{Website-URL}}` target; fixed language, the switcher links to the other tips page), `ReadReceipt.kt` (`/o/<token>.gif` pixel), `Upload.kt` (`GET`/`POST /upload/{token}`: form only for a named, possibly delivered, unused token, else one neutral page; `no-store`, `Referrer-Policy: same-origin`), `Listings.kt` (`/catalogue` and `/no-reaction`, always on, 50 rows per `?page=n`, name, city and website host only, a removal line to `/impressum`), `RateLimiting.kt` (per-IP confirm and upload limits, per-IP and per-network lookup and suggest limits, forwarded headers, error
  pages), `Monitoring.kt` (Micrometer + Prometheus at `/metrics-micrometer`)
- `src/main/resources/static/` — `css/bootstrap.min.css` (vendored, byte-identical, SHA-384 pinned in
  `StaticAssetsTest`, exempt from `.editorconfig`), `css/app.css` (green theme set through Bootstrap variables, landing, status, prose and suggestion-list styles)
  and `js/suggest.js` (the suggestion dropdown and pick stage: vanilla, builds its own nodes with `textContent`, adopts server-rendered fragments via `DOMParser` only from same-origin responses with `Content-Type: text/html` and header `X-VG-Fragment: 1`, never `innerHTML`/`insertAdjacentHTML`/`eval`, no absolute URLs; SHA-384 pin and asset ban in `StaticAssetsTest`;
  its visible strings come from `data-vg-*` attributes rendered with `ui.t`; any failure reveals city and country)
- `tools/` — `InspectDb.kt` (`inspectDb` task) and `HealthCheck.kt` (Docker `HEALTHCHECK`)

To add a page or endpoint, add a `routing { }` block inside the relevant `configure*`
function (or create a new plugin module and call it from `Application.kt`). HTML is written
in Kotlin, not in separate template files: render through `page()` from `plugins/Layout.kt` and style
with Bootstrap classes (no inline styles; no scripts except the one first-party `/static/js/suggest.js`
on the landing form, including its 503 fallback after a failed resolve (CSP `script-src 'self'`), never
in the shell and on no other page; `NoThirdPartyAssetsTest` pins it). The public CSP adds only
`script-src 'self'; connect-src 'self'; object-src 'none'`, never `default-src` or `style-src` (the
honeypot's inline style would break). The admin CSP has `img-src 'self' data:` so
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
appends it; with only `Accept-Language` links stay clean. The mail language is asked only without a
recommendation (a DE signal from OSM, else the website's `html lang`): after a pick as two buttons (endonyms "Deutsch"/"English",
the UI language first), on a matches card as a `<select>` preset to the UI language; with a recommendation it travels as a hidden field. The mail templates themselves are not UI text.
The admin OIDC callback does not carry `?lang` (the header decides after login).

Privacy rule: stored data is the address, language, status, attempts and timestamps, `pixel_token`
and `opened_at` (only with `READ_RECEIPT_ENABLED`), the business of a visitor confirm (OSM ref, name,
city (OSM `addr:city`, else the visitor's typed city), website by rule W; admin-queued rows store none)
and `delisted_at`, submissions (menu URL, note, status, created and decided times; nothing about the
submitter), and discovered candidates (OSM id, name,
website, found address, language, looks-safe flag, status) kept only for admin approval. Both public
lists (`/catalogue`, `/no-reaction`) are always shown and carry only name, city, website (and the
approved menu URL in the catalogue); never an address, token, pixel data or date (`/privacy` says so). Lookups store nothing before the confirm; the 503 page after a failed resolve echoes the validated
(`RestaurantName`-normalised) name back into the name input's `value` attribute, neither logged nor
stored; suggestions store nothing (`/privacy` discloses Photon when `suggestionsEnabled`). Never
logged or put in metrics: client IPs, full addresses, upload tokens, pixel tokens, OIDC codes, state, nonces,
verifiers, ID tokens, lookup ids, the lookup's name and city terms, typed suggestion fragments, suggestion rows and OSM refs, found candidate data, bare hosts of lookup scrapes, admin subjects, session or CSRF values and candidate names, addresses and URLs, business names,
cities, websites and OSM refs of confirmed businesses, menu URLs and notes, and the admin Listings
`?q=` value (`PrivacyLogTest` enforces it). Of URLs only full ones (website, menu URL, Upload-URL)
are never logged; the recipient domain stays loggable (worker logs) and is shown on `/admin/listings`; worker logs carry only row id, recipient domain and failure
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
