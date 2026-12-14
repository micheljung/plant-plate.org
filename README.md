# plant-plate.org

A web service for the plant-plate.org initiative. Visitors type a restaurant's name and pick it
from the suggestions; the app looks up its address (never shown) and queues it, and a background
worker sends that restaurant one
templated, non-commercial request to offer a plant-based menu. Each address is contacted at most once;
there are no follow-ups.

## Status

- Built: name search through suggestions (pick only), queue and sending worker, admin discovery through OSM/Overpass with manual
  review, DE/EN outreach template, health and Prometheus metrics, Docker image.
- Built: the upload page behind `{{Upload-URL}}` (`/upload/<token>`, a confirmation with an optional
  menu link or note, reviewed by an admin), the public catalogue behind `{{Verzeichnis-URL}}`
  (`/catalogue`), the public non-responder list `/no-reaction`, landing-page counts and admin delisting.
- Not built: bounce processing.
- Tips: `/tips/en` carries the English tips article; `/tips/de` is a placeholder until the German
  copy is supplied.
- Placeholders: `/impressum`, `/privacy`.
- Sending is off by default (`SENDING_ENABLED=false`); submissions are queued and never sent.
- In progress: per-visitor requests. The backend (encrypted visitor address, confirmation and
  notification mails, `VISITOR_MAIL_ENABLED`, off by default) exists; the public intake does not yet.
  Either flag requires `VISITOR_DATA_KEY` and `VISITOR_HASH_KEY` (see `docs/RUNBOOK.md`).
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
6. With a known mail language the pick is queued at once; otherwise the visitor chooses the
   language and `POST /confirm` queues it. `repo.submit` inserts the row: dedupe on the address and
   the daily queue cap are one SQL statement.

Without JavaScript, or while Photon is down, there is no search.

**Admin flow.** Pocket ID login (`/admin/login`, `/admin/callback`, group check), then a search
by country, city and region. `DiscoveryWorker` queries Overpass and scrapes the websites through
an SSRF-safe client. The admin reviews, edits and approves candidates; approval uses the same
queue insert as a visitor submit. No `/admin` route exists unless all four `OIDC_*` variables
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
| `plugins` | Routes and pages: landing, lookup and confirm, upload (`Upload.kt`), catalogue and no-reaction (`Listings.kt`), admin (incl. submissions and listings), tips, legal, health, metrics, read receipt |
| `tools` | `inspectDb` task and the Docker health check |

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
states that the mail is a one-time, non-commercial request, so sending logic must stay a single
send per address.

## Catalogue and non-responders

A visitor confirm stores the business with the address (OSM ref, name, city, website; admin-queued
and older rows have none and are never listed). The mail's `{{Upload-URL}}` opens
`/upload/<token>`, where the business confirms plant-based options (optional menu link or note); an admin
approves or rejects it on `/admin`. Two public lists are always on: `/catalogue` (approved) and
`/no-reaction` ("No reply received": mailed at least 30 days ago and no submission at all). Both
show only name, city and website, no address, token or date, and link to `/impressum` for removal
requests; an admin delists a business on `/admin/listings`. `/` shows the sent, catalogue and
no-reaction counts. Before deploying, meet the requirements in
[docs/RUNBOOK.md#catalogue-and-non-responders](docs/RUNBOOK.md#catalogue-and-non-responders): a legal
check and a real `/impressum` contact, OIDC configured, a bounce check, the old-link check and the
rollback note.

## Privacy rules

- Stored: address, language, status, attempts and timestamps; `pixel_token` and `opened_at` only
  with `READ_RECEIPT_ENABLED`; for visitor confirms the business (OSM ref, name, city, website) and
  `delisted_at`; submissions (menu URL, note, status, times; nothing about the submitter);
  discovered candidates, kept only for admin approval.
- Public: `/catalogue` and `/no-reaction` (name, city, website, and the approved menu URL in the
  catalogue); never an address, token, pixel data or date.
- Never logged or put in metrics: client IPs, full addresses, tokens, OIDC codes, state, nonces,
  verifiers, ID tokens, admin subjects, session or CSRF values, candidate names, addresses and
  URLs, business names, cities, websites and OSM refs, menu URLs and notes, and the admin listings
  search (`PrivacyLogTest`). Worker logs carry only row id, mail kind, recipient domain and failure kind.
- Visitors never get a cookie (`VisitorCookieTest`). The only cookies are the admin login and
  session cookies with `Path=/admin`.
- The read receipt is off by default. With it off, `/o/<token>.gif` still returns the GIF and
  records nothing; with it on, only the first load stores `opened_at`, and the admin dashboard
  shows only the number of opened mails (never which addresses).
- No third-party assets or requests from pages (`NoThirdPartyAssetsTest`).

## Security headers and styling

- Public pages: `frame-ancestors 'none'; base-uri 'none'; form-action 'self'` plus
  `X-Content-Type-Options: nosniff` (`plugins/Routing.kt`).
- `/admin`: its own stricter CSP and headers (`admin/AdminAuth.kt`), not doubled by the public ones.
- No scripts. Assets are self-hosted: the vendored `bootstrap.min.css` (SHA-384 pinned in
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
