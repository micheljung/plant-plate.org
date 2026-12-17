# plant-plate.org

A web service for the plant-plate.org initiative. Visitors type a restaurant's name and pick it
from the suggestions; the app looks up its address (never shown) and shows how many people have
asked. The visitor enters their own e-mail address and confirms through a mailed link; each confirmed
request sends that restaurant one templated, non-commercial request to offer a plant-based menu,
throttled per restaurant (one a minute, `RESTAURANT_DAILY_CAP` a day) and stopped once the restaurant
answers through its link.

## Status

- Built: name search through suggestions (pick only), queue and sending worker, admin discovery through OSM/Overpass with manual
  review, DE/EN outreach template, health and Prometheus metrics, Docker image.
- Built: the upload page behind `{{Upload-URL}}` (`/upload/<token>`, a confirmation with an optional
  menu link or note, reviewed by an admin), the public catalogue behind `{{Verzeichnis-URL}}`
  (`/catalogue`), the public non-responder list `/no-reaction`, landing-page counts and admin delisting.
- Built: an admin-started import of OSM places tagged `diet:vegan=yes|only` (CH, DE) shown in a separate, labelled OpenStreetMap section of `/catalogue` (ODbL), published on the hero map counts and delistable on `/admin/listings`; imported places never get mail.
- Not built: bounce processing.
- Tips: `/tips/en` carries the English tips article; `/tips/de` is a placeholder until the German
  copy is supplied.
- Placeholders: `/impressum`, `/privacy`.
- Two flags, both off by default: `VISITOR_MAIL_ENABLED` (the intake, the confirmation link and the
  visitor mails; off: a pick shows the count and "requests are paused") and `SENDING_ENABLED`
  (restaurant mails; off: confirmed requests are counted and their mails stay queued). Either flag
  requires `VISITOR_DATA_KEY` and `VISITOR_HASH_KEY`; the legal gate in `docs/RUNBOOK.md` comes before
  `SENDING_ENABLED=true`.
- The read receipt (a first-open pixel) is opt-in (`READ_RECEIPT_ENABLED`, off by default).

## How it works

**Visitor flow.** `GET /` shows the landing page with one field, the restaurant name. While the
visitor types, `suggest.js` asks `POST /suggest` (our server asks Photon); a picked suggestion posts
its OSM id to `POST /lookup` (`plugins/Lookup.kt`), which runs these checks in order:

1. Per-IP and per-network rate limits.
2. Honeypot field `website`: a bot gets an empty "nothing found" page and nothing happens.
3. The host of `Origin` (else `Referer`) must equal the `PUBLIC_BASE_URL` host (otherwise 403); a request with neither header is allowed.
4. A pick is required: without one (no JavaScript, or the list was ignored) or with an invalid id
   the answer is 400 "please pick a suggestion", and nothing is searched or stored.
5. The daily queue cap, then one Overpass query for the picked object and its address (OSM tag or
   own website).
6. The pick answers the request form with the restaurant's live count (or "requests are paused"
   while `VISITOR_MAIL_ENABLED` is off). `POST /request` stores one unconfirmed request (the
   visitor's address encrypted, two keyed hashes, the consents) and its confirmation mail, and
   answers one neutral "check your inbox" page. The link's page (`/request/confirm/<token>`, GET
   never writes) posts the confirm, which counts the request and queues one restaurant mail
   (`plugins/RequestConfirm.kt`).

Without JavaScript, or while Photon is down, there is no search.

**Hero map.** With `TILES_BASE_URL` set, the landing page shows a map (MapLibre with PMTiles, vendored
under `static/vendor/`, `static/js/map.js`) of restaurants, cafes and fast food in CH and DE. The browser
loads `basemap.pmtiles` and `places.pmtiles` from the tile host and the per-business counts from
`GET /map/counts.json` (`plugins/MapCounts.kt`, hourly snapshot); a pin picks a business like a
suggestion does. Unset, there is no map and no route. The datasets are built offline with
`scripts/build-places-pmtiles.sh` and `scripts/build-basemap-pmtiles.sh`; the points step is
`tools/PlacesGeoJson.kt` (`./gradlew placesGeoJson`, an allowlist of properties, never an e-mail
address). See [docs/RUNBOOK.md#map-datasets](docs/RUNBOOK.md#map-datasets).

**Admin flow.** Pocket ID login (`/admin/login`, `/admin/callback`, group check), then a search
by country, city and region. `DiscoveryWorker` queries Overpass and scrapes the websites through
an SSRF-safe client. The admin reviews, edits and approves candidates; approval creates an `admin` request and its restaurant mail
(`RequestRepository.createAdmin`: a known restaurant is refused, capped at
`DAILY_QUEUE_CAP - ADMIN_QUEUE_RESERVE`), whose text says we write on our
own initiative. No `/admin` route exists unless all four `OIDC_*` variables
are set.

```mermaid
flowchart LR
  V[Visitor] -->|pick: POST /lookup| S[Checks]
  S --> Q[(SQLite outbox queue)]
  A[Admin] -->|search| D[DiscoveryWorker]
  D --> C[Candidates]
  C -->|review and approve| Q
  Q --> W[OutreachWorker]
  W --> M[Mailer] --> R[Restaurant]
```

`OutreachWorker` enforces the daily send cap, the per-restaurant throttle and daily cap, and handles retry, transport pause and the breaker.

## Architecture

Standard Ktor plugin-module layout under `src/main/kotlin/com/plantplate/`. `Application.kt`
reads the configuration, starts Netty and wires the modules.

| Package | Role |
|---|---|
| `config` | `AppConfig`: all environment variables, defaults and validation |
| `db` | SQLite through SQLDelight (`Recipient.sq`, `Submission.sq`, `Request.sq`, `Outbox.sq`; schema v4: one outbox row per mail); single statements, no transactions |
| `outreach` | `EmailAddress`, `RecipientRepository`, `SubmissionRepository`, `OutreachWorker`, `template/` |
| `mail` | `Mailer` (SMTP via Angus Mail, or disabled), SMTP failure classifier |
| `discovery` | Overpass place source, website scraper, SSRF guard, discovery worker and repository |
| `admin` | Pocket ID OIDC client, login, sessions, CSRF |
| `i18n` | UI language (de, en): `?lang`, then `Accept-Language`, then `en`; `ui.t(de, en)` strings |
| `plugins` | Routes and pages: landing, lookup and request, the confirmation link, upload (`Upload.kt`), catalogue and no-reaction (`Listings.kt`), admin (incl. submissions and listings), tips, legal, health, metrics, read receipt |
| `tools` | `inspectDb` task, `placesGeoJson` task (map dataset step) and the Docker health check |

To add a page, add a `routing { }` block inside a `configure*` function (or a new plugin module
called from `Application.kt`). Render it with `page()` from `plugins/Layout.kt`, use Bootstrap
classes and load CSS from `/static/css`. HTML is Kotlin (`kotlinx.html`), not template files.

Every page is in one UI language (German or English), resolved per request by `call.uiLang()`:
a `?lang=de|en` query parameter, else the browser's `Accept-Language`, else English. The shared nav
holds the `plant-plate.org` brand link and a DE | EN switcher (plain links, no cookie, no script;
admin pages add `adminNav`). A language chosen with `?lang` is carried on to links, forms and
redirects. UI strings live next to their use as `ui.t(de = "…", en = "…")`. The tips pages have a
fixed language; there the switcher links to the other tips page. Otherwise the tips pages are reached
by URL and as the default `{{Website-URL}}`: shell text must not contain `/tips/` and the other
strings that tests assert are absent from whole pages.

## E-mail template

The mail is data in `outreach/template/`: `GermanTemplate` is authoritative, `EnglishTemplate`
is a faithful translation with the same structure (`TemplateParityTest`). `TemplateRenderer`
substitutes `{{Placeholder}}` tokens and throws if any `{{` remains. The text is name-free and
states that the mail is a non-commercial request and why we write (`{{Anlass}}`: a guest asked, with
the count, or, for an admin approval, our own initiative), that one such message follows each further request within the daily limit
(`{{Tageslimit}}`) until the restaurant replies through its link, and where a reply goes
(`{{Antwort-Hinweis}}`); sending logic must stay consistent with that.

## Catalogue and non-responders

A visitor request stores the business with the address (OSM ref, name, city, website; admin-queued
and older rows have none and are listed only once a visitor request names them). The mail's `{{Upload-URL}}` opens
`/upload/<token>`, where the business confirms plant-based options (optional menu link or note); an admin
approves or rejects it on `/admin`. Two public lists are always on: `/catalogue` (approved) and
`/no-reaction` ("No reply received": mailed at least 30 days ago and no submission at all, with each
row's request count). Both show only name, city and website, no address, token or date, and link to `/impressum` for removal
requests; an admin delists a business on `/admin/listings`. `/` shows the sent, catalogue and
no-reaction counts. Before deploying, meet the requirements in
[docs/RUNBOOK.md#catalogue-and-non-responders](docs/RUNBOOK.md#catalogue-and-non-responders): a legal
check and a real `/impressum` contact, OIDC configured, a bounce check, the old-link check and the
rollback note.

## Privacy rules

- Stored: the restaurant address, language, each mail's status, attempts and timestamps;
  `pixel_token` and `opened_at` only with `READ_RECEIPT_ENABLED`; for visitor requests the business
  (OSM ref, name, city, website), the visitor's address encrypted (AES-GCM) only while a mail or
  consent needs it, `visitor_hash` (kept with the confirmed request: dedupe and count), `rate_hash`
  (until confirm or expiry), the consents and times; unconfirmed requests are purged after
  `CONFIRM_TTL_HOURS`; `delisted_at`; submissions (menu URL, note, status, times; nothing about the submitter);
  discovered candidates, kept only for admin approval.
- Public: `/catalogue` and `/no-reaction` (name, city, website, and the approved menu URL in the
  catalogue); never an address, token, pixel data or date.
- Never logged or put in metrics: client IPs, full addresses, tokens, OIDC codes, state, nonces,
  verifiers, ID tokens, admin subjects, session or CSRF values, candidate names, addresses and
  URLs, business names, cities, websites and OSM refs, menu URLs and notes, visitor addresses and
  their domains, confirm tokens, hashes and ciphertexts, and the admin listings search
  (`PrivacyLogTest`). The restaurant mail never carries the visitor's address in its text; only the
  Reply-To consent puts it in the Reply-To header. Worker logs carry only row id, mail kind, recipient domain and failure kind.
- Visitors never get a cookie (`VisitorCookieTest`). The only cookies are the admin login and
  session cookies with `Path=/admin`.
- The read receipt is off by default. With it off, `/o/<token>.gif` still returns the GIF and
  records nothing; with it on, only the first load stores `opened_at`, and the admin dashboard
  shows only the number of opened mails (never which addresses).
- No third-party assets or requests from pages (`NoThirdPartyAssetsTest`), with one opt-in
  exception: with `TILES_BASE_URL` set the landing page's map loads tiles from that host in the
  browser (it sees visitor IPs; `/privacy` names it).

## Security headers and styling

- Public pages: `frame-ancestors 'none'; base-uri 'none'; form-action 'self'` plus
  `X-Content-Type-Options: nosniff` (`plugins/Routing.kt`); `/` adds the tile origin to `connect-src` when
  `TILES_BASE_URL` is set.
- `/admin`: its own stricter CSP and headers (`admin/AdminAuth.kt`), not doubled by the public ones.
- Scripts are first-party only (`js/suggest.js`; with `TILES_BASE_URL` also `js/map.js` and the vendored MapLibre and PMTiles). Assets are self-hosted: the vendored `bootstrap.min.css` (SHA-384 pinned in
  `StaticAssetsTest`) and `app.css` under `src/main/resources/static/css/`.
- The admin CSP allows `img-src 'self' data:` because Bootstrap embeds its component icons (select
  caret, checkboxes, close button, accordion, validation) as `data:` URIs in the CSS. `data:` images
  cannot run script; scripts stay blocked by `default-src 'none'`. Any Bootstrap component may be
  used on admin pages.
- App class names must not collide with Bootstrap selectors; prefix new ones with `vg-`.
- Update Bootstrap by replacing the file byte-identically, verifying its SRI hash and updating
  `BOOTSTRAP_SRI`.

## Local development

Requires JDK 21.

```bash
./gradlew test                                              # all tests
./gradlew test --tests "com.plantplate.ApplicationTest"    # one test class
PUBLIC_BASE_URL=http://localhost:8080 SENDER_NAME=Test INITIATIVE_NAME=Test \
  ./gradlew run                                             # http://localhost:8080
./gradlew inspectDb --args=data/plant-plate.db             # read-only dump of the queue
```

Tests use `testApplication { }` with the fixtures in `src/test/kotlin/com/plantplate/support`
and call `module(..., startWorker = false)`, driving `processDue()` directly. Formatting follows
`.editorconfig` (2-space indent; the vendored CSS is exempt). There is no lint task.

## Configuration

All variables, defaults and validation: see [docs/RUNBOOK.md#configuration](docs/RUNBOOK.md#configuration).

## Deploy

The `Dockerfile` builds in two stages, runs as a non-root user, keeps the SQLite file in the
`/data` volume, defines a `HEALTHCHECK` and expects `docker stop -t 60`.

CI (`.github/workflows/ci.yml`) runs `./gradlew build` on every pull request and on pushes to
`main` and `v*` tags. The image is published to `ghcr.io/<repo>` only on pushes to `main` and
`v*` tags, never from a pull request, with the tags `latest` (main), `sha-<commit>` and the
version for `vX.Y.Z`.

Operations are in [docs/RUNBOOK.md](docs/RUNBOOK.md):
[image, volume, backup](docs/RUNBOOK.md#image-volume-backup),
[enabling sending](docs/RUNBOOK.md#enabling-sending),
[catalogue and non-responders](docs/RUNBOOK.md#catalogue-and-non-responders),
[admin and discovery](docs/RUNBOOK.md#admin-and-discovery),
[proxy and client IP](docs/RUNBOOK.md#proxy-and-client-ip),
[metrics](docs/RUNBOOK.md#metrics).

## History

The unmerged `draft` branch (Preact/WebSocket frontend, Google Maps) was replaced by this
server-rendered app. Its English tips article was ported as text to `/tips/en`; its "reacted" counter was not carried
over.

## License

See [LICENSE](LICENSE) (GNU GPL v3).
