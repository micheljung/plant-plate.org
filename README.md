# vegan-gastro.com

A web service for the vegan-gastro.com initiative. Visitors submit a restaurant's e-mail address
and a language. The app queues the address, and a background worker sends that restaurant one
templated, non-commercial request to offer a vegan menu. Each address is contacted at most once;
there are no follow-ups.

## Status

- Built: submit form, queue and sending worker, admin discovery through OSM/Overpass with manual
  review, DE/EN outreach template, health and Prometheus metrics, Docker image.
- Not built: the upload endpoint behind `{{Upload-URL}}`, the public directory, bounce processing.
- Tips: `/tips/en` carries the English tips article; `/tips/de` is a placeholder until the German
  copy is supplied.
- Placeholders: `/impressum`, `/privacy`.
- Sending is off by default (`SENDING_ENABLED=false`); submissions are queued and never sent.
- The read receipt (a first-open pixel) is opt-in (`READ_RECEIPT_ENABLED`, off by default).

## How it works

**Visitor flow.** `GET /` shows the landing page; `POST /submit` runs these checks in order
(`plugins/Templating.kt`):

1. Per-IP rate limit.
2. Honeypot field `website`: a bot gets the "queued" page and nothing happens.
3. The host of `Origin` (else `Referer`) must equal the `PUBLIC_BASE_URL` host (otherwise 403); a request with neither header is allowed.
4. Validation with `EmailAddress.normalize` and the language (otherwise 400).
5. `repo.submit` inserts the row: dedupe on the address and the daily queue cap are one SQL
   statement.

**Admin flow.** Pocket ID login (`/admin/login`, `/admin/callback`, group check), then a search
by country, city and region. `DiscoveryWorker` queries Overpass and scrapes the websites through
an SSRF-safe client. The admin reviews, edits and approves candidates; approval uses the same
queue insert as a visitor submit. No `/admin` route exists unless all four `OIDC_*` variables
are set.

```mermaid
flowchart LR
  V[Visitor] -->|POST /submit| S[Checks]
  S --> Q[(SQLite recipient queue)]
  A[Admin] -->|search| D[DiscoveryWorker]
  D --> C[Candidates]
  C -->|review and approve| Q
  Q --> W[OutreachWorker]
  W --> M[Mailer] --> R[Restaurant]
```

`OutreachWorker` enforces the daily send cap and handles retry, transport pause and the breaker.

## Architecture

Standard Ktor plugin-module layout under `src/main/kotlin/com/vegangastro/`. `Application.kt`
reads the configuration, starts Netty and wires the modules.

| Package | Role |
|---|---|
| `config` | `AppConfig`: all environment variables, defaults and validation |
| `db` | SQLite through SQLDelight (`Recipient.sq`); single statements, no transactions |
| `outreach` | `EmailAddress`, `RecipientRepository`, `OutreachWorker`, `template/` |
| `mail` | `Mailer` (SMTP via Angus Mail, or disabled), SMTP failure classifier |
| `discovery` | Overpass place source, website scraper, SSRF guard, discovery worker and repository |
| `admin` | Pocket ID OIDC client, login, sessions, CSRF |
| `i18n` | UI language (de, en): `?lang`, then `Accept-Language`, then `en`; `ui.t(de, en)` strings |
| `plugins` | Routes and pages: landing, admin, tips, legal, health, metrics, read receipt |
| `tools` | `inspectDb` task and the Docker health check |

To add a page, add a `routing { }` block inside a `configure*` function (or a new plugin module
called from `Application.kt`). Render it with `page()` from `plugins/Layout.kt`, use Bootstrap
classes and load CSS from `/static/css`. HTML is Kotlin (`kotlinx.html`), not template files.

Every page is in one UI language (German or English), resolved per request by `call.uiLang()`:
a `?lang=de|en` query parameter, else the browser's `Accept-Language`, else English. The shared nav
holds the `vegan-gastro.com` brand link and a DE | EN switcher (plain links, no cookie, no script;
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

## Privacy rules

- Stored: address, language, status, attempts and timestamps; `pixel_token` and `opened_at` only
  with `READ_RECEIPT_ENABLED`; discovered candidates, kept only for admin approval.
- Never logged or put in metrics: client IPs, full addresses, tokens, OIDC codes, state, nonces,
  verifiers, ID tokens, admin subjects, session or CSRF values, candidate names, addresses and
  URLs (`PrivacyLogTest`). Worker logs carry only row id, recipient domain and failure kind.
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
./gradlew test --tests "com.vegangastro.ApplicationTest"    # one test class
PUBLIC_BASE_URL=http://localhost:8080 DIRECTORY_URL=https://example.org/dir \
  UPLOAD_BASE_URL=https://example.org/upload SENDER_NAME=Test INITIATIVE_NAME=Test \
  ./gradlew run                                             # http://localhost:8080
./gradlew inspectDb --args=data/vegan-gastro.db             # read-only dump of the queue
```

Tests use `testApplication { }` with the fixtures in `src/test/kotlin/com/vegangastro/support`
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
[admin and discovery](docs/RUNBOOK.md#admin-and-discovery),
[proxy and client IP](docs/RUNBOOK.md#proxy-and-client-ip),
[metrics](docs/RUNBOOK.md#metrics).

## History

The unmerged `draft` branch (Preact/WebSocket frontend, Google Maps) was replaced by this
server-rendered app. Its English tips article was ported as text to `/tips/en`; its "reacted" counter was not carried
over.

## License

See [LICENSE](LICENSE) (GNU GPL v3).
