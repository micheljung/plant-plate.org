# Runbook

Operating notes for the vegan-gastro.com outreach service. One instance per SQLite file.

## Configuration

All configuration is read from environment variables at start. An invalid configuration prints
every problem and exits with status 1. Values are trimmed; empty counts as unset. Integers must
be >= 1; booleans are `true` or `false`.

| Variable | Default | Required | Meaning |
|---|---|---|---|
| `PUBLIC_BASE_URL` | none | yes | Public `https://` origin of the site (`http://` only for localhost). Used by the `Origin`/`Referer` check on `POST /submit`. |
| `WEBSITE_URL` | `$PUBLIC_BASE_URL/tips/<lang>` | no | `{{Website-URL}}` in the e-mail. `https://` URL, used verbatim when set. Unset, each mail links the built-in tips page in its own language (`/tips/de`, `/tips/en`). |
| `DIRECTORY_URL` | none | yes | `{{Verzeichnis-URL}}` in the e-mail. `https://` URL. |
| `UPLOAD_BASE_URL` | none | yes | Base of `{{Upload-URL}}` in the e-mail. `https://` URL. |
| `SENDER_NAME` | none | yes | `{{Absendername}}` in the e-mail. |
| `INITIATIVE_NAME` | none | yes | `{{Initiativenname}}` in the e-mail. |
| `PORT` | `8080` | no | HTTP port. |
| `DB_PATH` | `./data/vegan-gastro.db` | no | SQLite file. The image sets `/data/vegan-gastro.db`. |
| `SENDING_ENABLED` | `false` | no | `true` turns on real sending. While `false`, submissions are queued and never sent. |
| `SMTP_HOST` | empty | if sending | SMTP server. |
| `SMTP_PORT` | `587` | no | SMTP port. |
| `SMTP_USER` | unset | no | SMTP login. |
| `SMTP_PASSWORD` | unset | no | SMTP password (masked in logs). |
| `SMTP_FROM` | empty | if sending | Envelope and header sender. Bounces go here and are never processed. |
| `SMTP_SECURITY` | `starttls` | no | `starttls`, `ssl` or `none`. `none` is accepted only for a localhost `SMTP_HOST`. |
| `RATE_LIMIT_PER_HOUR` | `5` | no | Submits per client IP per hour. |
| `DAILY_QUEUE_CAP` | `100` | no | New addresses accepted per UTC day. |
| `DAILY_SEND_CAP` | `50` | no | Attempts that reached (or may have reached) SMTP DATA per day. |
| `MAX_ATTEMPTS` | `5` | no | Attempts before `retry_exhausted`. |
| `RETRY_BASE_SECONDS` | `300` | no | First retry delay; multiplied by 4 per attempt (5, 20, 80, 320 min with the defaults). |
| `RETRY_MAX_SECONDS` | `21600` | no | Upper bound of the retry delay. |
| `TRANSPORT_PAUSE_SECONDS` | `60` | no | Worker pause after a connect/TLS/auth, `MAIL FROM` or pre-DATA 421 failure; doubles from this value up to 30 min until a send succeeds. |
| `BREAKER_THRESHOLD` | `5` | no | Counted failures (across at least 3 domains) that trip the breaker: 5.7.x policy rejections and post-DATA failures without a 5.1.x/5.2.x code. 5.1.x/5.2.x never count; other outcomes neither count nor reset the streak. A success resets it. |
| `BREAKER_PAUSE_SECONDS` | `3600` | no | First breaker pause; doubles per consecutive trip. |
| `BREAKER_MAX_PAUSE_SECONDS` | `86400` | no | Upper bound of the breaker pause. |
| `WORKER_POLL_SECONDS` | `15` | no | Worker poll interval. |
| `SHUTDOWN_WAIT_SECONDS` | `40` | no | How long shutdown waits for an in-flight send and a running discovery job together (one shared wait, not one each). |
| `OIDC_ISSUER` | unset | with admin | Pocket ID issuer URL (`https://`). Set all four `OIDC_*` variables or none: with none, every `/admin` route returns 404 and discovery is off. |
| `OIDC_CLIENT_ID` | unset | with admin | OIDC client id. |
| `OIDC_CLIENT_SECRET` | unset | with admin | OIDC client secret (masked in logs). |
| `OIDC_ADMIN_GROUP` | unset | with admin | Group name that grants admin access (read from the `groups` claim). |
| `OIDC_ALLOW_PRIVATE_ISSUER` | `false` | no | `true` lets the app reach an issuer on a private network address (for example Pocket ID in the same Docker network). Only the issuer host is allowed this; scraping stays public-only. |
| `OVERPASS_URL` | `https://overpass-api.de/api/interpreter` | no | Overpass endpoint for place discovery. Must be a public `https://` endpoint on port 443 (or 80); localhost and private or numeric-only addresses are refused at start, and a host name resolving to a private address fails every search. A self-hosted Overpass on a private network is not supported. |
| `DISCOVERY_MAX_PLACES` | `300` | no | Upper bound of places one search job stores. |
| `ADMIN_QUEUE_RESERVE` | `0` | no | Slots of `DAILY_QUEUE_CAP` that admin approvals leave for visitors. Must be below `DAILY_QUEUE_CAP`; checked only when admin is configured. |
| `READ_RECEIPT_ENABLED` | `false` | no | `true` adds a 1x1 image `/o/<token>.gif` to each mail's HTML part (never the text part); its first load stores `opened_at`, nothing else. While `false`, mails carry no image and loads record nothing. Get a legal check (TDDDG §25 / ePrivacy) before enabling; opens are unreliable (image blocking, Apple Mail pre-fetch). |
| `EXTRA_JUNK_DOMAINS` | empty | no | Comma-separated recipient domains to reject in addition to the built-in list. |
| `TRUST_FORWARDED_HEADERS` | `false` | no | Trust `X-Forwarded-For` for the client IP (see Proxy). |
| `TRUSTED_PROXY_COUNT` | `1` | no | Number of trusted proxies in front of the app (>= 1). |

## Image, volume, backup

```bash
docker build -t vegan-gastro .
docker run -d --name vegan-gastro -p 8080:8080 -v vegan-gastro-data:/data \
  -e PUBLIC_BASE_URL=https://vegan-gastro.com -e DIRECTORY_URL=... \
  -e UPLOAD_BASE_URL=... -e SENDER_NAME=... -e INITIATIVE_NAME=... vegan-gastro
```

The SQLite file (WAL mode, so also `-wal` and `-shm` files) lives in the `/data` volume, owned by
uid 10001. Losing it loses the "already contacted" memory, so back it up. Stop the app first, then
copy with a throwaway container that has the `sqlite3` CLI (the app image does not):

```bash
docker stop -t 60 vegan-gastro
docker run --rm -v vegan-gastro-data:/data -v "$PWD":/backup alpine \
  sh -c 'apk add --no-cache sqlite && sqlite3 /data/vegan-gastro.db ".backup /backup/vegan-gastro.db"'
```

## Enabling sending

Sending is off until `SENDING_ENABLED=true` with `SMTP_HOST` and `SMTP_FROM` set. Use
`SMTP_SECURITY=starttls` (port 587) or `ssl` (port 465). Before enabling, set up SPF, DKIM and
DMARC for the `SMTP_FROM` domain. Each address is mailed once, with no follow-ups. Start with the
default caps and watch the first sends.

## Admin and discovery

Admin is off unless all four `OIDC_*` variables are set. Then `/admin` offers a login through
Pocket ID, a search form, and a review of the places found. Nothing is queued without an admin
approving it.

**Pocket ID client.** Create an OIDC client with redirect URI `$PUBLIC_BASE_URL/admin/callback` and
scopes `openid profile groups`. Create a group, add the admins, and put its name in
`OIDC_ADMIN_GROUP`. A user outside the group gets 403 and no session.

**Sessions** live in encrypted, stateless cookies with random keys per process: a restart revokes
every session and admins log in again. Cookies are valid for at most 8 hours, are limited to
`/admin`, and visitors never get one. The server keeps no session list, so logout only clears the
cookie in that browser, and removing a user from the admin group takes effect only when their
session expires (up to 8 hours) or at the next restart.

**Search.** The admin picks a country (CH or DE), a city and optionally a region. The app asks
Overpass for restaurants, cafes and fast food places inside the matching administrative area
(`name` or `name:de`). CH matches municipalities (`admin_level` 8); DE matches levels 4, 6 and 8.
The region, if given, must be a higher area (canton or state) containing the city. A German state
name such as `Hessen` matches level 4 and searches the whole state, and an ambiguous city name
without a region (several `Neustadt` in DE) searches all matching areas together; either way the
result is cut at `DISCOVERY_MAX_PLACES`. One search runs at a time. The address comes from the OSM
`email` or `contact:email` tag first; only if it is missing is the website scraped (public hosts
only, with SSRF protection). Places are stored once, by OSM id: a place already stored keeps its
address, even if OSM gains an e-mail tag later.

**Overpass etiquette and attribution.** Searches start only when an admin submits the form, one
query at a time, with a `User-Agent` naming the site. For heavy use point `OVERPASS_URL` at
another public Overpass endpoint over https; an instance on a private network or localhost is not
supported (the SSRF guard refuses it). The data is OpenStreetMap, licensed under the ODbL; the
admin pages carry the attribution and the link to the copyright page.

**Approval flow.** Each candidate is `pending`, then `approved`, `duplicate` (the address was
already queued or contacted) or `ignored`. The admin can edit the address and language first; an
edit is final, so a scrape still running or a later search finding the same place never replaces
it. Candidates with a foreign-looking or missing address are listed
apart and need a single, explicit approval; "approve all safe" queues the whole safe list. Approving
queues the address in the `recipient` table through the same dedupe as `/submit`, so an address
that is already queued or contacted is never sent twice. The candidate status is informational; the
`recipient` table decides what is sent. Sending still needs `SENDING_ENABLED=true`.

**Daily cap and `ADMIN_QUEUE_RESERVE`.** Admin approvals and visitor submissions share
`DAILY_QUEUE_CAP` per UTC day. With the default reserve of 0, a large bulk approve can use all of
today's remaining slots, and visitors then see "daily limit reached" until the next UTC day. The
admin pages show the approvals left today, and bulk approve states how many it will queue before
it runs. Set `ADMIN_QUEUE_RESERVE` to keep slots for visitors.

**Candidate data** (OSM id, name, website, found address, language, looks-safe flag, status) is
stored only for this review. There is no delete function; remove rows with `sqlite3` if needed
(tables `search_job` and `candidate`).

**Upgrade.** The first start on a version 1 database migrates it to version 2 (new tables and
columns) automatically; re-running is safe. Back up `/data` before the first start of a new
version, as usual.

## Read receipt

Off by default. With `READ_RECEIPT_ENABLED=true`, each mail's HTML part carries a 1x1 image
`/o/<token>.gif`; its first load stores `opened_at` for that row. Nothing else is stored (no IP,
no user agent, no count), the `status` and send caps are untouched, and unknown tokens answer
200 too. Opens are unreliable: clients that block images record nothing, and Apple Mail Privacy
Protection pre-fetches images and records opens that never happened. For a cold mail, German
TDDDG section 25 / ePrivacy may require consent. Get a legal check before enabling it together
with `SENDING_ENABLED=true`. The privacy page follows the switch.

## Health

`GET /health` returns 200 `ok` while the database can be read, otherwise 503. The image
`HEALTHCHECK` runs a small Java client (`com.vegangastro.tools.HealthCheckKt`, honouring `PORT`)
because the JRE image should not be assumed to ship curl or wget.

## Shutdown

Stop with `docker stop -t 60` (compose: `stop_grace_period: 60s`). Worst case is 10 s Netty
shutdown plus the 40 s wait (`SHUTDOWN_WAIT_SECONDS`) plus under 1 s. The outreach worker and the
discovery job (only when admin is configured) are cancelled together and share that one wait, so
the budget does not grow. A send still running after the wait ends as `failed/interrupted` at the
next start and is never resent. A search job still running is marked failed ("interrupted by
restart") at the next start and is not resumed; searching again picks up its unscraped candidates.

## Proxy and client IP

- Run behind a TLS-terminating reverse proxy. Without it, leave `TRUST_FORWARDED_HEADERS=false`.
- With `TRUST_FORWARDED_HEADERS=true`, the proxy must **append** the real client IP to
  `X-Forwarded-For` (not pass the client's value through unchecked). The app takes the address
  `TRUSTED_PROXY_COUNT` entries from the right, so set the count to the number of proxies you run.
  A wrong setting lets clients spoof their IP and bypass the rate limit, or puts everyone behind one IP.
- `POST /submit` rejects a cross-origin `Origin`/`Referer` (and `Origin: null`) with 403. Only the
  host is compared with `PUBLIC_BASE_URL` (scheme and port are ignored).
- Restrict `/metrics-micrometer` at the proxy; it is not authenticated.

## Metrics

At `/metrics-micrometer` (Prometheus format):

- `outreach_sent_total`: e-mails accepted by the SMTP server.
- `outreach_failed_total{kind}`: terminal failures by `failure_kind`.
- `outreach_transport_unavailable_total`: connect/TLS/auth failures.
- `outreach_worker_paused{reason="transport"|"breaker"}`: 1 while the worker is paused.
- The standard Ktor/JVM Micrometer metrics.

## Worker paused

- `transport`: network, TLS, password or provider outage. Check connectivity, `SMTP_USER`,
  `SMTP_PASSWORD` and the provider status. Also triggered by `MAIL FROM` failures and any 421 before DATA. It resumes by itself after `TRANSPORT_PAUSE_SECONDS`, which doubles up to 30 min until a send succeeds.
- `breaker`: many 5.7.x policy rejections and post-DATA failures (without a 5.1.x/5.2.x code) across several domains, which usually means a
  sender problem. Check `SMTP_FROM`, SPF/DKIM/DMARC, provider notices and blacklists. It resumes
  after the pause (1 h, doubling up to 24 h). Fix the cause, restart, then requeue the affected
  `pre_data_permanent` rows (below).

## failure_kind

| Value | Meaning | Reached DATA? | Requeue? |
|---|---|---|---|
| `pre_data_permanent` | Server refused the recipient (5xx at RCPT). | no | yes, if the cause was on our side |
| `retry_exhausted` | Temporary failures before DATA used up `MAX_ATTEMPTS`. | no | yes |
| `internal` | Template render or MIME build error; nothing was sent. | no | yes, after the fix |
| `post_data` | Failure during or after DATA, outcome unknown. | maybe | **no** |
| `interrupted` | Shutdown or crash during the send. | maybe | **no** |

If many rows turn `failed/internal` at once, the template or config is broken (an unfilled
placeholder, a bad URL). Fix it, deploy, then run the requeue SQL.

## Requeue

Stop the app first. Never requeue `post_data` or `interrupted`: the message may already have been
delivered, and each address must be contacted only once. The statement only touches rows that
never reached DATA:

```sql
UPDATE recipient
   SET status = 'queued', attempts = 0, failure_kind = NULL,
       next_attempt_at = CAST(strftime('%s','now') AS INTEGER) * 1000,
       updated_at      = CAST(strftime('%s','now') AS INTEGER) * 1000
 WHERE status = 'failed'
   AND failure_kind IN ('pre_data_permanent', 'retry_exhausted', 'internal');
```

Run it with the Alpine container from the backup section (`sqlite3 /data/vegan-gastro.db`),
after taking a backup.

## Inspecting the database

The app image has no `sqlite3` CLI. From a checkout, with the app stopped or running (read-only):

```bash
./gradlew inspectDb --args=data/vegan-gastro.db
```

It prints address, status, `failure_kind` and attempts per row. To inspect a Docker volume, copy
the file out first (`docker cp vegan-gastro:/data/vegan-gastro.db .`), or use the Alpine
`sqlite3` container. The table is `recipient`; statuses are `queued`, `sending`, `sent`, `failed`.

## Known limitations

- Bounces and delivery reports go to the `SMTP_FROM` mailbox and are never processed. A
  delivered-then-bounced address stays `sent`.
- Several alias mailboxes of one restaurant (`info@`, `kontakt@`) are not detected and may each be contacted once.
- Non-ASCII local parts are rejected; IDN domains are accepted.

## Legal

Unsolicited business e-mail is regulated in Switzerland and the EU (unfair-competition,
ePrivacy and national law); check the current rules for your recipients. Whether this mailing is permitted, and the sender identification
and opt-out wording, is the operator's responsibility; this software does not decide it.

Before going live, replace the placeholders served at `/impressum` and `/privacy`
(`plugins/Legal.kt`, marked `PLATZHALTER / PLACEHOLDER`) with the real Impressum and privacy
policy, including that submitted addresses and an upload token are stored, and, depending on
configuration, the first-open time (`READ_RECEIPT_ENABLED`) and discovered candidate data (admin).

## Published image

`.github/workflows/ci.yml` runs `./gradlew build` on every pull request and on pushes to `main` and `v*` tags. Pushes to `main`
and `v*` tags then publish `ghcr.io/micheljung/vegan-gastro.com` with these tags: `latest` (from
`main`), `sha-<commit>`, and the version for a `vX.Y.Z` tag. After the first push, set the package
visibility under the repository's Packages settings if the image should be pullable without login.
