# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What This Is

A Ktor 3 (Kotlin/JVM) web server for plant-plate.org. The site lets visitors search a
restaurant by name through suggestions only; the app looks the address up (OSM tag or the
restaurant's own website) and never shows it. After a pick the visitor sees the restaurant and its
public request count, enters their own e-mail address (two unchecked consents: Reply-To, notify me
once listed) and confirms through a mailed link; each confirmed request queues one templated mail to
that restaurant asking it to offer a plant-based menu (one mail per confirmed visitor request, at
most one per `RESTAURANT_MIN_INTERVAL_SECONDS` and `RESTAURANT_DAILY_CAP` a day per restaurant, until
an admin approves the proof it shows through its upload link or it opts out (`/optout/<token>`, `OptOut.kt`);
a restaurant mailed under the pre-v7 text stops on any submission; at-most-once per mail). Two flags, both off by default:
With JavaScript and browser storage the visitor may instead put up to 10 places on a request basket
(`localStorage` key `vg-basket`, never an address) and send them under one confirm mail and link.
`VISITOR_MAIL_ENABLED` (the intake `POST /request`, the confirmation link and the confirm and notify
mails; off: the pick shows the count and "requests are paused", `/request` and the link answer 503
and store nothing) and `SENDING_ENABLED` (restaurant mails only; the RUNBOOK legal gate comes first).
`MAIL_REDIRECT_TO` (optional, not a gate; `RedirectingMailer`, applied in the `OutreachWorker` constructor) sends
every mail to one address for end-to-end tests, prefixes the original recipient to the subject, and records plain `sent` (RUNBOOK env table).
There is no flag for the lookup: it is always on, `LOOKUP_GLOBAL_PER_HOUR=0` pauses it.
While the visitor types a name, a first-party script asks our server (`POST /suggest`) for
suggestions from Photon (komoot, OSM data; the browser never contacts Photon; with `TILES_BASE_URL` the browser does contact the tile host for the hero map, and `/privacy` names that host); a pick posts its OSM
ref to `POST /lookup`, which resolves that one object through Overpass. There is no other search:
the form is name-only, a submit without a pick answers 400 "please pick a suggestion" and stores
nothing, so without JS or while Photon is down there is no search. `SUGGEST_GLOBAL_PER_HOUR` and
`LOOKUP_GLOBAL_PER_HOUR` are hourly budgets; either at 0 makes `/suggest` answer 503 (`paused`), a used-up
one 503 (`global_limited`). Settings: `SUGGEST_*`, `PHOTON_URL`.
With Pocket ID OIDC configured, an admin area (`/admin`) discovers restaurants through OSM/Overpass
and an admin reviews the candidates before they are queued. DE/EN tips pages live at `/tips/{de,en}`;
an opt-in first-open pixel exists (`READ_RECEIPT_ENABLED`, off by default).
A visitor request also stores the business (OSM ref, name, city, website). The mail's `{{Upload-URL}}`
(`PUBLIC_BASE_URL/upload/<token>`, `Upload.kt`; only in a mail to a named recipient) lets that business confirm plant-based options (checkbox `offer_confirmed`) with a
menu link or a menu photo as proof (`MenuPhoto`, JPEG/PNG) and an optional note; a pending proof stops no mail, an admin approves (which stops its mail) or rejects it, and the business may replace a pending or rejected one. Two public lists are always on (`Listings.kt`):
`/catalogue` (approved; the public directory, `{{Verzeichnis-URL}}` = `PUBLIC_BASE_URL/catalogue`) and
`/no-reaction` (mailed at least 30 days ago, no pending or approved submission, not opted out; each row shows its request count, the only
public place besides the pick result and the confirm pages); `/` shows the sent, catalogue and
no-reaction counts, and an admin can delist a business (`/admin/listings`). Admin-queued and legacy
rows have no business data and are listed only after a visitor confirm names them; below the owner list `/catalogue` shows the OSM-imported places (`OsmListingRepository`, `osm_listing`, `osm_delisted`, `import_job`; an admin-started import of `diet:vegan=yes|only` for CH then DE through `DiscoveryWorker`, no address or e-mail read) in their own section with an ODbL note, two groups by neutral label (`only` "purely plant-based", `yes` "offers plant-based options"), paged by `?osm=n` independently of `?page=n`, owner entries winning dedupe, not counted in the landing tiles or bar; an imported place never gets mail (intake guard in `/details`, `/lookup`, `/request`; queued and already confirmed requests still send, and a delisted or stale place is mailable again like any unlisted one); `/no-reaction`
counts from the first visitor-requested mail. A recipient with confirmed requests for two or more distinct OSM refs (a chain on one address) shows its name without a city on `/catalogue`, `/no-reaction` and `/admin/listings` (read-time rule in the list queries, no stored change; one ref keeps the city), with the summed count; an owner delist writes every linked ref (as of the delist) to `osm_delisted`, and the OSM section dedupes against every linked ref of an approved owner. Not built yet: bounce processing. Impressum/privacy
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
./gradlew inspectDb --args=data/plant-plate.db   # read-only outbox dump: id, kind, recipient domain, status, failure_kind, attempts
./gradlew replayResolution --args="data/plant-plate.db --sample 200 --seed 1"   # CONTACTS third-party sites: old vs new address choice, aggregate counts only (docs/RUNBOOK.md)
docker build -t plant-plate .                    # multi-stage image, see docs/RUNBOOK.md
```

Tests live in `src/test/kotlin/`. The test stack is `ktor-server-test-host` +
`kotlin-test-junit` — use `testApplication { }` for endpoint tests. The `lookup(osm, ...)`/`request(...)`
helpers in `support/TestModule.kt` take a `path` (for `?lang=`) and `headers` (`lookup` posts the
`osm` ref of a pick, null or empty for a submit without one; `pickForLanguage(...)` picks a place
and returns the lookup id of its request form; `request(lookupId, email, language, reply, notify, ...)`
posts `/request` (a fresh visitor address per call by default); `TestModule.lastConfirmToken()`
decrypts the newest confirm token from the DB (what the confirm mail carries), `confirmRequest(token)`
posts the link and `requestAndConfirm(t, lookupId, ...)` does both; `TestModule.seedPick(...)` seeds
`FakePlaceSource.byId`; `suggest(q, ...)` posts to `/suggest`; `client.submitUpload(url, fields, photo)` posts the
multipart upload form; `Images` builds JPEG/PNG/GIF test images, EXIF segments and bare PNG headers in memory); `testConfig` turns both flags on; tests pass
`safeHttp = null` so they never build a real client. `support/` holds the
shared fixtures (`TestModule`, `TestConfig`, `FakeMailer`, `ScriptedSmtpStub`, `MutableClock`,
`FailingDriver` (`failAt = k` throws on the k-th call after `arm()`), `Seed` (every test seeds recipients and their restaurant mail here, through the request path: `enqueue` (`createAdmin` without a business, a visitor intake, its delivered confirm mail and the confirm with one), `queued`, `sending`, `sent`, `failed`, `send`, `fail`, `mail`; `testRequests(db, clock, cap, reserve)` builds a `RequestRepository` with the test keys; `anotherRequest` adds a further confirmed request for one restaurant), `FakePlaceSource` (also `findById`), `FakeScraper`, `FakeSuggestionSource`, `FakeOidcClient`, `FakeOidcProvider` (loopback OIDC provider signing ID tokens with
an in-test key), `CookieJar`, `Csp.kt` (the shared `PUBLIC_CSP` expected by `SecurityHeadersTest` and `StaticAssetsTest`)); tests call `module(..., startWorker = false)` and drive `processDue()` directly.
There is no lint task; formatting follows `.editorconfig` (2-space indent).

## Architecture

Standard Ktor plugin-module layout under `src/main/kotlin/com/plantplate/`. `Application.kt`
reads `AppConfig.fromEnv()` (exits 1 listing all problems), starts embedded Netty (5 s grace,
10 s timeout) and `module(config, ...)` wires everything: metrics registry, repositories,
`outbox.failInterrupted()` at start, then one synchronous `Maintenance.runOnce(startup = true)` (a
failure is logged, the app still starts), `configure*` plugin modules, the worker and the maintenance
loop (both only with `startWorker`), and the shutdown hook (cancels the outreach worker, the
maintenance loop and the discovery job and waits up to `SHUTDOWN_WAIT_SECONDS` for all, then closes the DB).

- `config/AppConfig.kt` — all environment variables and defaults (table in `docs/RUNBOOK.md`)
- `db/Database.kt` + `src/main/sqldelight/.../Recipient.sq`, `Submission.sq`, `Request.sq`, `Outbox.sq` and `MailStop.sq` — SQLite via SQLDelight
  (schema v7: business columns and `delisted_at` appended to `recipient` by ordered ALTERs (v3), the
  `submission` table (v3), the `request` and `outbox` tables (v4), `request.basket_hash` (v6),
  `recipient.opted_out_at`/`old_promise_at` and `submission.photo`/`revision` (v7); `ensureSchema` upgrades v1 to v6 files
  and, only while `user_version < 4`, backfills one `legacy` request and one `restaurant` outbox row per
  recipient with its send state (B1, B2) and freezes queued/sending recipients as `failed/internal`
  (B3), each guarded by `NOT EXISTS`, and only while `user_version < 7` sets `old_promise_at` on every
  recipient whose restaurant mail may have been delivered (B7, `markOldPromise`), `user_version` set last;
  v7 is forward-only, rollback in `docs/RUNBOOK.md`). The stop rule is one SQL view, `mail_stopped`
  (`MailStop.sq`: an approved submission, an opt-out, or any submission of an `old_promise_at` recipient;
  a column `reason`), used by `enqueueRestaurantMail`, `selectDueRestaurant`, `claim`, `skipStopped`,
  `selectUnenqueued` and `wipeDone`; `ensureSchema` drops and recreates it on every start (also on a file
  already at v7), before the ALTERs of an upgrade. `/no-reaction` and the landing counts have their own predicate. Every DDL is `IF NOT EXISTS`. Every
  operation is a single statement; the app uses no transactions (dedupe and daily queue cap are
  one `INSERT ... SELECT ... ON CONFLICT DO NOTHING`; an `INSERT ... SELECT ... ON CONFLICT` needs a
  `WHERE` in its `SELECT`); inserted ids come from `RETURNING`, never `last_insert_rowid()`. `recipient`
  is the restaurant identity (unique address, upload and pixel tokens, business, listing); its send
  columns are frozen (new rows carry the filler `failed/internal`). Every mail is one `outbox` row
  (`kind` `confirm`/`restaurant`/`notify`, status `queued`/`sending`/`sent`/`failed`/`skipped`), and
    every restaurant row has a `request` (origin `visitor`/`admin`/`legacy`). A request basket stays one
  `request` row per place: the lead row holds `confirm_hash`, the confirm token, `rate_hash` and the one
  confirm outbox row and has `basket_hash = confirm_hash`; members carry only `basket_hash` (no token, no
  `rate_hash`, own encrypted address), so `wipeDone` wipes a member's address by the lead's confirm mail
- `outreach/` — `EmailAddress` (normalisation and junk filter), `RecipientRepository` (the restaurant
  identity; every recipient is born from a confirmed request (`RequestRepository.upsertRecipient`);
  `isListed`; also `Business`,
  `LandingCounts` (sent, catalogue, no reaction, `replied`, and `open` = sent − replied − no reaction; the bar segments, definitions in `docs/RUNBOOK.md`), the public list queries, `listable(q)` with the recipient domain only, `delist`),
  `SubmissionRepository` (`findUploadable` (status and revision of the answer, never an approved one), single-statement `submit`
  (an upsert: a pending or rejected answer is replaced, `revision` + 1), `listPending` (`has_photo`, never the blob), `pendingPhoto`,
  `approve`/`reject` from `pending` in a required revision, deleting the photo (an approval also needs a proof left: a menu URL or an unexpired photo; the admin card then shows no Approve), `expirePhotos` (`PHOTO_RETENTION_DAYS`);
  uploadable once a restaurant mail is sent or failed `post_data`/`interrupted`), `MenuPhoto` (magic bytes, 24 MP and 12000 px edge header caps, a strict linear JPEG marker pass (`JpegCheck`: allowlisted segments only, one SOI and one SOF0/1/2, SOF and SOS before EOI, at most 64 scans, progressive or multi-scan sequential at most 36 M samples, the decoder must report the checked frame size),
  subsampled decode to 2000 px, EXIF orientation (`ExifOrientation`), flatten on white, JPEG re-encode without metadata,
  in-memory ImageIO streams only, at most two decodes at a time, `Busy` after 10 s),
  `OutboxRepository` (the send state machine: `selectDueRestaurant` one row per restaurant, `claim`
  re-checking the per-restaurant throttle `RESTAURANT_MIN_INTERVAL_SECONDS`, `RESTAURANT_DAILY_CAP`,
  `pre_data_permanent` and `mail_stopped` in one statement, `revertToQueued` clearing `last_attempt_at`,
  `skipStopped`, `countSendCapSince(since, kinds)`; `MailKind`, `TerminalFailure`, `OutboxRow`),
    `RequestRepository` (visitor requests: basket intake (`createBasketMember`; a basket is one
  `MAX_UNCONFIRMED_PER_ADDRESS` slot and counts once for `VISITOR_MAIL_DAILY_CAP`; `confirm` then confirms
  its rows one by one, so `DAILY_QUEUE_CAP` may stop it partway and a repeat finishes), `createUnconfirmed` (one INSERT with the
  encrypted address and confirm token, capped by `VISITOR_MAIL_DAILY_CAP` and
  `MAX_UNCONFIRMED_PER_ADDRESS`, neutral `Refused`), `enqueueConfirmMail`, `reconcileUnconfirmed`,
  `confirm` (idempotent, `DAILY_QUEUE_CAP` on requests confirmed today, the unique `visitor_hash` race
  mapped to `Duplicate`), `completeConfirmed` = `upsertRecipient` (a nameless recipient takes the first
  visitor business) + `linkRecipient` + `enqueueRestaurantMail`; admin approval `createAdmin` (cap minus
  `ADMIN_QUEUE_RESERVE`); `countRequests`, `countRequestsByAddress` (confirmed visitor and named legacy
  requests), `countRequestsByRef` (the summed count of the recipients linked to a ref, by own ref or a confirmed request's ref; the `/details` read, delisted recipients included, so a ref shared with a delisted recipient shows more than its pin; a never-requested location of a chain is linked to no recipient and shows 0 there while the `/lookup` intake view shows the chain's summed count), `OsmListingRepository.countRequestsByLinkedRef` (the same count for every ref in one query; it serves the map counts only, `listAdmin` and the OSM catalogue dedupe use the same linked-ref predicate inline), `countConfirmedSince`, `confirmPage`, `countUnconfirmed`, `purgeExpired`, `wipeDone`, `wipeConfirmTokens`,
  `wipeExpiredConsent`, `enqueueNotifications`, `skipNotifyDelisted`, `reconcileConfirmed`; the
  migration's `adoptOrphanRecipients` runs only inside `ensureSchema`), `VisitorEmail`/`VisitorCrypto` (canonical address, AES-GCM, HMAC hashes),
  `Maintenance` (the reconciles, purge, notifications and wipes, at start and every
  `MAINTENANCE_INTERVAL_SECONDS`; `maintenance.rows{action}`), `OutreachWorker` (per kind group: confirm
  and notify mails (`VISITOR_MAIL_ENABLED`, `VISITOR_MAIL_DAILY_CAP`), then restaurant mails
  (`SENDING_ENABLED`, `DAILY_SEND_CAP`), each with its own gate, daily cap and transport pause; retry; a
  breaker fed and gating only restaurant mail; Reply-To only with consent, dropped (never the mail) when
  unreadable; the guest or the admin ("wir Gäste") restaurant text by `OutboxRow.guestRequested`, the count
  line `{{Anzahl-Satz}}` from `RestaurantPhrases.countLine`, `{{Upload-URL}}` only for a named recipient
  (`OutboxRow.recipientNamed`), `{{Abmelde-URL}}` (a dead `/optout/redirect-test` under `MAIL_REDIRECT_TO`),
  `OutgoingMail.listUnsubscribe` only with `LIST_UNSUBSCRIBE_ENABLED` and no redirect; a confirm mail of an expired request is never selected; metrics `outreach.sent{mail}`,
  `outreach.failed{kind,mail}`, `outreach.reply_to.dropped`; gauges `outbox.queued{mail}`,
  `outbox.oldest_queued_seconds{mail}` registered in `module()`), `template/`
- `mail/` — `Mailer` (`JakartaMailer`, `DisabledMailer`), `SmtpFailureClassifier`
- `discovery/` — `PlaceSource` (`OverpassPlaceSource`), `Scraper` (`WebsiteScraper`), `SafeHttp` +
  `AddressPolicy` (SSRF guard: public addresses only, ports 80/443), `DiscoveryWorker` (one search
  job at a time; a candidate's address is chosen as in the lookup: an own-domain OSM tag (or a tag on a place without a website), else `LocationMatcher.choose` over the scraped hits for that place, 45 s per scrape; when it chooses nothing, `DiscoveryWorker.foreignHint` stores a foreign address as an admin hint (the scraper's first-page choice, else the first hit, else the foreign OSM tag), never when the site shows any own-domain address (no guess among own branches); a hint is never looks-safe; own domain = the OSM `website` host, so a redirect to another domain counts as foreign), `DiscoveryRepository` (`search_job`, `candidate`), `ReviewHeuristic` (looks-safe flag).
  The public lookup: `NameLookup` (`resolve(ref)` only: the picked object through Overpass, then an
  own-domain OSM tag, else the address `LocationMatcher.choose` picks from the scraped hits, with a `Match.languageHint`), `PendingLookups` (volatile 15 min map of found addresses, one request per lookup; keeps only the `languageHint`, no chosen language),
  `GlobalBudget` (hourly Overpass budget, charged only inside the Overpass lock via the `charge`
  callback of `PlaceSource.findById`; 0 pauses),
  `Scraper.scrape(url, budget)` returns a `ScrapeResult` (`address`, `htmlLang`, `hits` = one `AddressHit(address, context, at)` per occurrence, `complete`, `timedOut`, `formSeen` (a `<form>` with a `<textarea>` on a read page outside comments, scripts and styles, `ScraperParsing.hasContactForm`; only a metric label, `form_only` only when the scrape has no hits); `address` is informational, the lookup and the admin discovery choose from `hits`; `ScrapeResult.toString` prints only `complete` and the hit count, `AddressHit.toString` nothing). Both instances (lookup with `logHost = false`, admin with `logHost = true`) read the home, contact and impressum pages (a missing contact or impressum link filled by a privacy/about link, else a link after the last `<footer`; never a `/cdn-cgi/` path), at most three fetches (each parsed up to `PARSE_MAX` = 256 000 chars; each fetch in `withTimeoutOrNull` of the budget the caller passes, hits kept on a timeout); a failed page keeps the hits and makes the result incomplete, except a definitive absence (404/410 or a non-HTML 2xx, a dead site on the home page), which counts as fetched. `ScraperParsing.findHits` (every step linear in the page length, `ScraperParsingTest` runs adversarial 1 MiB pages) decodes Cloudflare-protected addresses locally (`data-cfemail` values become the address, `/cdn-cgi/l/email-protection#…` links `mailto:` links), turns `(at)`/`[at]` and `(dot)`/`[dot]` between address characters into `@` and `.` after entity decoding, in page text only (never inside a tag) and `(at)` only after a plausible local part (a generic one, or 3+ chars and no pronoun such as `uns`) (`&commat;` too; JSON-LD `email` fields are script addresses), cuts the page into blocks, drops `script`/`style`/`svg` elements from the text (their addresses stay as zero-width occurrences), strips markup and takes per occurrence a context window (address text excluded, `at` = the separating space; never across a block or a neighbouring occurrence, junk ones included; a run of one address with only blank text between, such as an attribute or `mailto:` tag and the same address as text right after it, is one occurrence). `LocationMatcher` (pure, logs nothing) ranks own and foreign hits by `Tier` (street, city, none; whole-word folded matching, postcode vetoes: the nearest postcode token on each side must be the pick's, else the context counts as none) and decides in this order: (a) one own address on a complete scrape and no foreign one in a higher tier, (b) the one own address alone in the best tier, (c) the first own generic (`info`, `kontakt`, `contact`, `hello`, `hallo`, `mail`, `office`, `post`), else not found (never a guess; an ambiguous site is `no_address_on_pages`, a partial scrape that ends not found shows the "did not respond in time" line). Contexts and hits live in memory only and are never logged or put in metrics (`PrivacyLogTest` runs a chain fixture). The lookup resolves a chain's pick to the address of its own location, else the generic one, else not found; the mail still goes to one recipient per address (identity, throttle and caps unchanged).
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
- `plugins/` — `Layout.kt` (`page(title, ui, ..., admin, wide)`: the one shared shell, `<html lang>` from `ui`, a
  Bootstrap navbar with the brand `a.vg-brand` (logo `static/img/logo.svg`, "plant-plate", `span.vg-brand-tld` ".org"),
  on public pages the main nav `ul.vg-mainnav` (How it works `/#how`, Numbers `/#numbers`, Directory `/catalogue`,
  For businesses `/#businesses`; a list inside the one `<nav>`), the DE | EN switcher, `main.container` (without
  `.container` when `wide`) and the footer (© line, impressum, privacy); public pages link `bootstrap.min.css`,
  `app.css` and `fonts.css`; every admin page renders through `adminPage(title, ui, refreshSeconds, navEnd)`, which
  sets `admin = true` (no `fonts.css`, which the admin CSP would block, no main nav) and passes
  `navEnd = { adminNav(session, ui) }`), `Routing.kt` (static assets at `/static`), `Templating.kt`
  (kotlinx.html DSL pages: `GET /` landing page through `page(..., wide = true)`, its sections each in their own `.container`, in this order: `#vg-hero` (eyebrow, headline with `span.vg-accent`, the name-only lookup form (name, hidden `osm`, honeypot), the pick stage `#vg-pick-stage` and, only with `TILES_BASE_URL`, the hero map `div#vg-map` (with tiles the hero text, form and pick stage sit in `div.vg-hero-card`; from 1200px, while the map runs (not hidden, not `.vg-map-off`), the map fills the whole hero card and `.vg-hero-card` floats over it (400px, top left); a pick zooms the map to it through the form events `vg:focus` (suggest.js to map.js, with coordinates) and `vg:clear` (on edit, the retry button back to the search and bfcache restore, never on a failed pick), emphasised by the runtime layers `vg-places-selected` and `vg-pick-point`; from 1200px up it is the background of a rounded card in the hero's content column, text and form in a left column on a paper fade, pure CSS in `app.css`; below that it sits under the form; hidden until `map.js` runs; `data-vg-*` tile base, counts, style, worker and every string; legend, panel `#vg-map-panel`, attribution as plain links)), `#how` (three `li.vg-step` cards), `#numbers` (the dark band: the `sent-count`, `catalogue-count` and `no-reaction-count` tiles and the bar `div.vg-bar` (`aria-hidden`, segments `span.vg-bar-seg.vg-bar-replied|open|none.vg-pct-N`, zero segments omitted, widths from `barPercents` by largest remainder) with its legend `ul.vg-bar-legend` carrying the counts), `#vg-vision`, `#vg-invitation` (the mail preview) and `#businesses` (the mint band, links only to `/catalogue` and `/impressum`), then the script (stage and script always rendered; with the map also `vendor/maplibre-gl.css` before `app.css` (`page(stylesheets = ...)`) and, after `suggest.js`, `vendor/pmtiles.js`, `js/map.js`; MapLibre 6 (ES modules `vendor/maplibre-gl.mjs` and `maplibre-gl-worker.mjs`) is loaded by `map.js` through dynamic `import()` from `data-vg-lib`, its module worker from `data-vg-worker`, same origin, no CSP change); the result pages; no longer holds the shell), `Lookup.kt` (`POST /lookup`, with an `osm` field the resolve of a pick, which answers the intake view: name, place, website link (new tab) and the live count (`requestCountText`), then with the intake off a paused line and no form, else the request form (`email` without an at sign in any placeholder, unchecked `reply` and `notify` (not offered for a listed restaurant), a hidden `language` when `Match.languageHint` is set, else two language buttons, hidden `lookup`, honeypot), whose failures answer 503 "temporarily unavailable" (status page or fragment, the name not echoed); a not-found pick counts one `NotFoundReason` as `lookup_resolve_total{outcome}` (`no_website`, `fetch_failed`, `timeout`, `no_address_on_pages`, `form_only`; of the first place with a website; meanings in `docs/RUNBOOK.md` "Not-found reasons"), the visitor's page the same for all; without an `osm` (missing or empty) or with an unparseable one 400 "please pick a suggestion" (`lookup_total{no_pick}` resp. `lookup_resolve_total{invalid}`), nothing searched or stored; `POST /request` (honeypot, origin, intake flag (503 paused), language and `VisitorEmail.check` (400, lookup not spent; in fragment mode the request form again with an inline `#vg-request-error` and the same lookup id via `pending.peek`), `pending.take`, `createUnconfirmed` + `enqueueConfirmMail`; every accepted outcome answers one neutral "check your inbox" view, the daily visitor cap 503; `request_total{outcome}`; with several `lookup` ids (max 10, else 400 `too_many`) a dead id answers 400 with `data-vg-expired="<positions>"` and spends nothing, else one basket is stored behind the same neutral view), `Basket.kt` (the hidden basket on the landing page below the hero; `suggest.js` sets type and name of its e-mail field and language buttons, so the served page has no e-mail or `language` input); `POST /confirm` and `POST /submit` no longer exist; both also answer an HTML fragment for the request header `X-VG-Fragment: 1` through `Fragment.kt` (`respondView`/`respondStatus`): in fragment mode `Sec-Fetch-Site` must be absent or `same-origin`, the response carries `X-VG-Fragment: 1` and `no-store`, and every response adds `Vary: X-VG-Fragment`), `RequestConfirm.kt` (`GET /request/confirm/{token}`: a page with the restaurant name (every name of a basket), the count and a POST button (no form action, so the token is never echoed), never a write; `POST` (own `ConfirmRequestRateLimit`, same origin) `confirm` then always `completeConfirmed`, thanks page with the count; unknown/expired one neutral 404 page, the daily cap 503, a duplicate of the same visitor a neutral page, the intake off 503 for both; `no-store`, `Referrer-Policy: same-origin`; `request_confirm_total{outcome}`), `Suggest.kt` (`POST /suggest`: JSON suggestions (items `ref`, `name`, optional `street`, `city`, `country` and, from a Photon Point, optional `lat`/`lon` rounded to 5 decimals, only for the map's zoom to the pick), `Cache-Control: no-store`, every refusal except 429 (400, 403, 503) answers `{"fallback":true}`; 503 `paused` when `SUGGEST_GLOBAL_PER_HOUR` or `LOOKUP_GLOBAL_PER_HOUR` is 0; 429 is the shared HTML page), `Health.kt` (`/health`), `Legal.kt` (`/impressum`,
  `/privacy` placeholders), `Admin.kt` (`/admin` search form, job and candidate review, approve into the queue (`createAdmin`; `room()` counts requests confirmed today); with `READ_RECEIPT_ENABLED` the dashboard shows the opened-mail count, an aggregate only; it always shows queued mails per kind, unconfirmed requests and the oldest queued restaurant mail's age; the pending-submissions card with CSRF approve/reject (409 when not pending; an approval runs `enqueueNotifications`); `POST /admin/osm-import` (CSRF; `enqueueImport` + nudge) and a dashboard card with the last import run (status, counts, failure kind, times; no refs or names); `/admin/listings` with a `?q=` name filter (max 100 chars) over owner and imported rows, name, city, status, request count and recipient domain (imported rows: an "OSM" tag, no domain), and a CSRF delist form per row (owner: `/admin/listings/{id}/delist`, imported: `/admin/listings/osm/delist` with the ref, writing `osm_delisted`; an owner delist of a recipient with an OSM ref marks it there too); a delist runs `skipNotifyDelisted` at once), `Tips.kt` (`/tips/en` article, `/tips/de` placeholder, the default
  `{{Website-URL}}` target; fixed language, the switcher links to the other tips page), `ReadReceipt.kt` (`/o/<token>.gif` pixel), `Upload.kt` (`GET`/`POST /upload/{token}`: form only for a named, possibly delivered token whose answer is not approved (a pending or rejected state line), else one neutral page; `multipart/form-data`; the POST checks the token before it reads any of the body, takes one of `UPLOAD_CONCURRENCY` process-wide slots (503 after 2 s) held until the response, caps the whole body at `UPLOAD_MAX_BYTES` with or without `Content-Length` (413) and its arrival at `UPLOAD_READ_TIMEOUT_SECONDS` (408) and parses it from memory with `CIOMultipartDataBase` in its own coroutine scope (Ktor's `formFieldLimit` is per part, and its parser failure would fail the call); proof = link or photo; `upload_total{outcome}`; a submission runs `skipStopped` (it stops only an old-promise restaurant); `no-store`, `Referrer-Policy: same-origin`), `OptOut.kt` (`GET /optout/{token}`: a page with one POST button, never a write; `POST` (own `OptOutRateLimit`, same origin, or the RFC 8058 one-click body with `LIST_UNSUBSCRIBE_ENABLED`) sets `opted_out_at` and runs `skipStopped`, the same page for every well-formed token; `optout_total{outcome}`), `MapCounts.kt` (`GET /map/counts.json`, only with `TILES_BASE_URL`: `{"node/123": {"n", "listed"}}` for named, not delisted businesses with a request count or a catalogue entry, one key per linked ref (the recipient's own ref and the ref of each confirmed request) each carrying the recipient's summed count (a ref shared by two recipients sums both), unrequested locations of a chain get no pin, an in-memory snapshot of at most 1 h, `public, max-age=3600`; it also lists imported OSM places (not stale, not delisted) with `listed: true` and their request count by ref, and `configureMapCounts` returns the `invalidate` function the `DiscoveryWorker` calls after a successful import), `Listings.kt` (`/catalogue` (owner list `?page=n`, then the OSM section `?osm=n`, each pager keeping the other parameter) and `/no-reaction`, always on, 50 rows per page, name, city and website host only (plus the request count on `/no-reaction`), a removal line to `/impressum`), `RateLimiting.kt` (per-IP request, confirm-link, upload and opt-out limits, per-IP and per-network lookup and suggest limits, forwarded headers, error
  pages), `Monitoring.kt` (Micrometer + Prometheus at `/metrics-micrometer`)
- `src/main/resources/static/` — `css/bootstrap.min.css` (vendored, byte-identical, SHA-384 pinned in
  `StaticAssetsTest`, exempt from `.editorconfig`), `css/app.css` (the design tokens `--vg-*` (paper `#F5F3EC`, ink, greens: `#1E6B3E` for buttons, links and small text, `#2F8A52` only for the logo, large text and decoration) mapped onto Bootstrap variables, shell, landing sections, the bar widths `.vg-pct-0` … `.vg-pct-100`, status, prose and suggestion-list styles),
  `css/fonts.css` (`@font-face` for the self-hosted variable fonts Inter (text) and Space Grotesk (headings, `.vg-display`, brand), relative `url(../fonts/…)` only; public pages only),
  `fonts/` (four woff2 files, latin and latin-ext, byte-identical to Google Fonts, SHA-384 pinned in `StaticAssetsTest`, with `LICENSES.txt` (SIL Open Font License) beside them),
  `img/logo.svg` (the brand mark, no external reference)
  and `js/suggest.js` (the suggestion dropdown and pick stage: vanilla, builds its own nodes with `textContent`, adopts server-rendered fragments via `DOMParser` only from same-origin responses with `Content-Type: text/html` and header `X-VG-Fragment: 1`, never `innerHTML`/`insertAdjacentHTML`/`eval`, no absolute URLs; SHA-384 pin and asset ban in `StaticAssetsTest`;
  its visible strings come from `data-vg-*` attributes rendered with `ui.t`; a failed suggestion request announces `data-vg-msg-unavailable`, a submit without a pick is stopped and announces `data-vg-msg-pick`; it also fires `vg:focus`/`vg:clear` (see the hero map); its "Back" (button or browser) goes from the request step to the kept details fragment and only from there to the search (the request step is its own history entry with the same hash); it keeps the request basket ("Add to list" on the request step, list with remove and "Empty list", one form posting every `lookup` id; dead ids are looked up again once; hidden without `localStorage`); it takes a pick from the hero map as the event `vg:pick` (detail `{name, ref}`, ref `N|W|R`+id) on the form; below 1200px, while the map runs (`#vg-map` shown, not `.vg-map-off`, its canvas built), such a map pick and a suggestion pick alike open the pick stage as a bottom sheet (`openSheet`; `.vg-sheet`, moved into `.vg-map-frame`, max 65% of it) so the card above the map keeps its height and the map never shifts, and `map.js` keeps that share (`SHEET_SHARE`) clear under the picked pin; a suggestion pick there also blurs the name field (the keyboard closes) and scrolls the frame into view; without a running map a pick opens in the card), `js/map.js` (the hero map: MapLibre with the PMTiles protocol, `map/style.json` (generated, see `map/README.txt`, SHA-384 pinned like `map/fonts/`), pins by state from `/map/counts.json`, the panel with textContent only, no `//` in the file; SHA-384 pin in `StaticAssetsTest`), `vendor/` (MapLibre GL JS 6 ES modules and PMTiles, pinned) and `map/` (style and Latin glyph ranges)
- `tools/` — `InspectDb.kt` (`inspectDb` task), `ReplayResolution.kt` (`replayResolution` task: scrapes the websites of a seeded sample of visible `osm_listing` rows (website and city only; the table has no street or postcode) through `SafeHttp`, one site at a time, and prints only aggregate counts of the old (the first page that shows any address; kept only if on the own domain) vs the new (`LocationMatcher`) choice; pure core `replay(sites, scraper, budget)`, `ReplayResolutionTest`), `PlacesGeoJson.kt` (`placesGeoJson` task: `osmium export --add-unique-id=type_id -f geojsonseq` on stdin, point features with the allowlisted properties `osm_ref`, `name`, `street`, `city`, `website` (rule W) on stdout; ways and relations become the bbox centre; no e-mail or other tag is ever copied, `PlacesGeoJsonTest`, which also runs a fixture of real osmium output, `src/test/resources/osmium-places.geojsonseq`) and `HealthCheck.kt` (Docker `HEALTHCHECK`). The map style reads three PMTiles files under `TILES_BASE_URL`: `basemap.pmtiles` (CH/DE bbox to z12), `overview.pmtiles` (the whole `MAX_BOUNDS` to z6; its `ov_` layers sit right above `background`, which has the land colour, below every detail layer, so CH/DE look unchanged and nothing outside is grey) and `places.pmtiles`. `scripts/build-places-pmtiles.sh` and `scripts/build-basemap-pmtiles.sh` (with `OVERVIEW=1` the overview; it prints the build date, use one date for both files) build the map datasets offline (osmium, tippecanoe, pmtiles are not in the repo or image; `docs/RUNBOOK.md` "Map datasets" has the commands, CORS, cadence and the measured sizes table)

To add a page or endpoint, add a `routing { }` block inside the relevant `configure*`
function (or create a new plugin module and call it from `Application.kt`). HTML is written
in Kotlin, not in separate template files: render through `page()` from `plugins/Layout.kt` (admin pages
through `adminPage()`, never `page()` directly) and style
with Bootstrap classes (no inline styles; no scripts except the one first-party `/static/js/suggest.js`
on the landing form (CSP `script-src 'self'`) and, only with `TILES_BASE_URL`, the map scripts after it, never
in the shell and on no other page; `NoThirdPartyAssetsTest` pins it). The public CSP adds only
`script-src 'self'; connect-src 'self'; object-src 'none'`, never `default-src` or `style-src` (the
honeypot's inline style would break). The admin CSP has `img-src 'self' data:` so
Bootstrap's inline `data:` icons (select caret, checkboxes, close button) render there; badges/alerts
on admin pages only wrap existing text, never add visible strings. Do not reuse a
Bootstrap class name for app semantics (prefix `vg-`, list it in `StaticAssetsTest`). Shell text
(nav, footer, head) never contains `/tips/`, `estaurant`, `null`, `@`, `<script`, `url(`,
`@import` or `vegan`, because tests assert these are absent from whole page bodies (`LandingPageTest`,
`ConfirmTest`, `ConfirmValidationTest`, `DailyCapTest`, `LookupTest`, `LookupValidationTest`); `LayoutTest` checks nav and footer
(only on the tips pages may the switcher link to `/tips/de|en`), the stylesheet set per page kind (public three, admin
two) and the brand markup on every page. Public copy never says "vegan" (any case; say "pflanzlich" /
"plant-based"): `NoVeganOnPublicPagesTest` fetches every public page and state in DE and EN; the admin
pages and the outreach mail templates are out of its scope, and business names are data, not copy.

UI language: every page is in one language, the request's `call.uiLang()`. Resolve it in the
handler before `respondHtml` (it may add the `Vary` header) and pass it to `page(title, ui)`. Write
each string next to its use as `ui.t(de = "…", en = "…")` (`Lang.t` where only a `Lang` is at
hand); to add a language, add a `Lang` entry and a parameter to `Lang.t`, and the compiler lists
every string to translate. Switching uses links only (`?lang=xx`, no cookie, no script): with an
explicit `?lang` every internal link, form action and redirect goes through `ui.href(path)`, which
appends it; with only `Accept-Language` links stay clean. The mail language is asked only without a
recommendation (a DE signal from OSM, else the website's `html lang`): after a pick as two buttons (endonyms "Deutsch"/"English",
the UI language first); with a recommendation the request form carries it hidden. The mail templates themselves are not UI text.
The admin OIDC callback does not carry `?lang` (the header decides after login).

Privacy rule: stored data is the restaurant address, language, the mail's status, attempts and timestamps (outbox), a request per mailed restaurant
(for a visitor request also its `visitor_hash` (HMAC of the canonical visitor address and the restaurant,
kept as long as the confirmed request exists, i.e. indefinitely: dedupe and count), `rate_hash` (never on basket members) until
confirm or expiry, the AES-GCM encrypted visitor address only while a mail or consent still needs it
(`wipeDone`, `NOTIFY_RETENTION_DAYS` at most), the encrypted confirm token until its mail is done, the
two consents, the UI language, expiry and confirm time; unconfirmed requests are purged at expiry,
`CONFIRM_TTL_HOURS`), `pixel_token`
and `opened_at` (only with `READ_RECEIPT_ENABLED`), the business of a visitor confirm (OSM ref, name,
city (OSM `addr:city`, else none), website by rule W; admin-queued rows store none), and for imported OSM places (`osm_listing`) their OSM ref, name, city, website (rule W) and label `yes`/`only`, public OSM data with no address or e-mail (`/privacy` says so and names ODbL)
and `delisted_at`, `opted_out_at` and `old_promise_at`, submissions (menu URL, the menu photo re-encoded without metadata until the
decision or `PHOTO_RETENTION_DAYS` (backups keep its pages until they rotate; never public), note, status, revision, created and decided
times; nothing about the submitter), and discovered candidates (OSM id, name,
website, found address, language, looks-safe flag, status) kept only for admin approval. With `TILES_BASE_URL` set, the OSM refs of confirmed businesses (every ref linked to a recipient, so each location of a chain) and the recipient's summed request count (and catalogue status) are published in `/map/counts.json` (hourly snapshot, nothing else; imported OSM places are published there too, with their refs); they are still never logged or put in metrics (`PrivacyLogTest`). Both public
lists (`/catalogue`, `/no-reaction`) are always shown and carry only name, city, website (and the
approved menu URL in the catalogue); never an address, token, pixel data or date (`/privacy` says so). The pick stores nothing on the server; the request basket stores OSM ref, name, lookup id, language hint
and added time per place in the visitor's `localStorage` (not a cookie, never an address; `/privacy`
says so), cleared after the "check your inbox" view or by "Empty list". `POST /request`
stores the request with the business fields and the encrypted visitor address until it is confirmed or
expires. A restaurant mail never carries the visitor's address in its text; only consent (a) puts it in
the Reply-To header. No response echoes the visitor's address or a confirm token, and none tells whether
an address asked before (one neutral page); no lookup response echoes the
posted name (`PrivacyLogTest` posts a sentinel name); suggestions store nothing (`/privacy` always discloses Photon, and with `TILES_BASE_URL` the tile host, its sight of visitor IPs and `/map/counts.json`). Never
logged or put in metrics: client IPs, full addresses, the `MAIL_REDIRECT_TO` address, upload tokens, pixel tokens, OIDC codes, state, nonces,
verifiers, ID tokens, lookup ids, the lookup's posted name, typed suggestion fragments, suggestion rows (including their optional coordinates) and OSM refs, found candidate data, scraped page text, address hits and their contexts, bare hosts of lookup scrapes, admin subjects, session or CSRF values and candidate names, addresses and URLs, business names,
cities, websites and OSM refs of confirmed businesses, menu URLs, notes, menu photos and their file names, opt-out tokens (the upload token), visitor addresses, their
local parts and their domains, confirm tokens, `visitor_hash`/`rate_hash` values, ciphertexts and
per-person consent state (the worker logs a confirm or notify mail by row id and kind only; a decrypt
failure by row id; `PrivacyLogTest` runs the whole visitor flow with the sentinel
`zq9visitor+tag@zq9sentinel.ch` over logs, `/metrics-micrometer` and every response body), and the admin Listings `?q=` value (`PrivacyLogTest` enforces it). Of URLs only full ones (website, menu URL, Upload-URL)
are never logged; the recipient domain stays loggable (worker logs) and is shown on `/admin/listings`; worker logs carry only row id, mail kind, the recipient domain of a restaurant mail and failure
kind, admin login logs only a fixed reason. Visitors never get a cookie (`VisitorCookieTest`, including `POST /request` and the confirm link's GET and POST); the
only cookies are the admin login and session cookies, `Path=/admin`. The read receipt (`/o/<pixel_token>.gif`, `ReadReceipt.kt`) is off by default:
only with `READ_RECEIPT_ENABLED=true` does the mail's HTML part carry the pixel and its first load
store `opened_at` (never an IP, user agent or count); with it off, the route still returns the GIF
and records nothing. The `/privacy` page states which mode is active.

## Outreach e-mail template

The outreach e-mail is data in `outreach/template/`: `GermanTemplate` (the approved guest baseline, verbatim,
authoritative), `GermanAdminTemplate` (the "wir Gäste" variant for a mail without a guest: admin approval,
nameless legacy request; a draft awaiting the user's sign-off, not approved copy) and `EnglishTemplate`/`EnglishAdminTemplate` (faithful translations, same paragraph/part structure, checked by
`TemplateParityTest`, which also checks the visitor mails: `GermanConfirmTemplate`/`EnglishConfirmTemplate`
(`{{Bestätigungs-URL}}`, `{{Gültigkeit}}`; no restaurant name) and `GermanNotifyTemplate`/`EnglishNotifyTemplate`
(`{{Restaurantname}}` as plain text, at most 80 characters, control characters and braces stripped)). `TemplateRenderer.render(template, values)` substitutes the
`{{Placeholder}}` tokens (restaurant mail: `{{Website-URL}}`, `{{Upload-URL}}`, `{{Abmelde-URL}}` and, in the guest
text only, `{{Anzahl-Satz}}` from `RestaurantPhrases.countLine` ("Ich bin nicht allein: N Gäste haben schon gefragt.",
only from a count of 2, else empty); the visitor mails use `{{Initiativenname}}` and `{{Verzeichnis-URL}}`; names in
`Placeholder`), drops a `Paragraph(requiresUpload = true)` when the values lack `{{Upload-URL}}` and every paragraph left
blank, and throws if any `{{` remains; `FlowContent.preview(template)` shows the guest text on the landing page with
sample values (count 3). The copy is name-free (no `{{Restaurantname}}`; only the notify mail names the restaurant). The
guest text speaks as "ein Gast" (disclosed in the `--` footer as sent through plant-plate.org on behalf of a guest); the
admin variant must never claim a guest (`TemplateCopyTest` bans `ein gast`, `im auftrag`, `ich würde`, … and the
English equivalents). The copy promises no stop after a reply and no daily limit; it asks for a link or photo, says
we then recommend the business in the directory, and ends with the opt-out link. Keep the sending logic consistent
(one mail per confirmed request, the throttle and caps, `mail_stopped` in every enqueue, select, claim, skip and wipe).
