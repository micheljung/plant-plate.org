# Runbook

Operating notes for the plant-plate.org outreach service. One instance per SQLite file.

## Configuration

All configuration is read from environment variables at start. An invalid configuration prints
every problem and exits with status 1. Values are trimmed; empty counts as unset. Integers must
be >= 1 (except `LOOKUP_GLOBAL_PER_HOUR` and `SUGGEST_GLOBAL_PER_HOUR`, which may be 0); booleans are `true` or `false`.

| Variable | Default | Required | Meaning |
|---|---|---|---|
| `PUBLIC_BASE_URL` | none | yes | Public `https://` origin of the site (`http://` only for localhost). Used by the `Origin`/`Referer` check on `POST /lookup`, `POST /request`, `POST /request/confirm/<token>`, `POST /upload/<token>` and `POST /optout/<token>`, and as the base of the mail links: `{{Upload-URL}}` (`$PUBLIC_BASE_URL/upload/<token>`) and `{{Abmelde-URL}}` (`$PUBLIC_BASE_URL/optout/<token>`) in the restaurant mail, the confirmation link in the confirm mail, and `{{Verzeichnis-URL}}` (`$PUBLIC_BASE_URL/catalogue`) in the notify mail. |
| `WEBSITE_URL` | `$PUBLIC_BASE_URL/tips/<lang>` | no | `{{Website-URL}}` in the e-mail. `https://` URL, used verbatim when set. Unset, each mail links the built-in tips page in its own language (`/tips/de`, `/tips/en`). |
| `SENDER_NAME` | none | yes | The display name in the `From` header of every mail (the restaurant mail's text signs as "ein Gast" or "das Team von plant-plate.org"). |
| `INITIATIVE_NAME` | none | yes | `{{Initiativenname}}` in the confirm and notify mails. |
| `PORT` | `8080` | no | HTTP port. |
| `DB_PATH` | `./data/plant-plate.db` | no | SQLite file. The image sets `/data/plant-plate.db`. |
| `SENDING_ENABLED` | `false` | no | `true` turns on restaurant mails. While `false`, confirmed requests are counted and their restaurant mails stay queued. **Pass the [legal gate](#legal-gate-before-sending_enabledtrue) first.** |
| `VISITOR_MAIL_ENABLED` | `false` | no | `true` opens the visitor intake (`POST /request`, the confirmation link) and turns on visitor mails (confirmation and notification). While `false`, a pick shows the restaurant and its count with "requests are paused", and `/request` and the link answer 503 and store nothing. See [Visitor requests](#visitor-requests). |
| `VISITOR_DATA_KEY` | unset | if either flag | AES-256 key for visitor addresses and confirmation tokens at rest: base64 of exactly 32 bytes (`openssl rand -base64 32`). Required when `VISITOR_MAIL_ENABLED` or `SENDING_ENABLED` is `true`. |
| `VISITOR_HASH_KEY` | unset | if either flag | HMAC key for the visitor hashes (dedupe, count, per-address limit): base64 of exactly 32 bytes, different from `VISITOR_DATA_KEY`. Required when either flag is `true`. |
| `CONFIRM_TTL_HOURS` | `24` | no | How long a confirmation link stays valid; an unconfirmed request is purged afterwards. |
| `VISITOR_MAIL_DAILY_CAP` | `200` | no | Confirmation and notification mails per UTC day, and new visitor requests per UTC day (each costs one confirmation mail; a basket of several places counts once). |
| `MAX_UNCONFIRMED_PER_ADDRESS` | `3` | no | Unexpired unconfirmed requests per visitor address (canonical form: plus tags and Gmail dots do not multiply it). |
| `NOTIFY_RETENTION_DAYS` | `365` | no | The longest a visitor address kept for a notification waits for the restaurant to be listed; then it is deleted. |
| `PHOTO_RETENTION_DAYS` | `30` | no | The longest a menu photo of a still pending submission is kept (maintenance action `expire_photos`); a decision deletes it at once. |
| `UPLOAD_MAX_BYTES` | `5308416` (5 MiB + 64 KiB) | no | The largest upload request body, photo and fields together, with or without `Content-Length`; larger answers 413. |
| `UPLOAD_CONCURRENCY` | `4` | no | Upload POSTs handled at a time, process-wide (from reading the body to the response); a further one waits 2 s for a slot, then answers 503 without its body being read. Bounds the upload bodies held in memory. |
| `UPLOAD_READ_TIMEOUT_SECONDS` | `30` | no | The longest an upload body may take to arrive; a slower one answers 408 and frees its slot. |
| `LIST_UNSUBSCRIBE_ENABLED` | `false` | no | `true` adds `List-Unsubscribe: <$PUBLIC_BASE_URL/optout/<token>>` and the RFC 8058 `List-Unsubscribe-Post: List-Unsubscribe=One-Click` header to restaurant mails, and lets `POST /optout/<token>` accept that one-click body from another origin. **Enable only after DKIM signing of the `SMTP_FROM` domain is verified** (without it mail clients ignore the one-click header). Never set under `MAIL_REDIRECT_TO`. |
| `SMTP_HOST` | empty | if either flag | SMTP server. |
| `SMTP_PORT` | `587` | no | SMTP port. |
| `SMTP_USER` | unset | no | SMTP login. |
| `SMTP_PASSWORD` | unset | no | SMTP password (masked in logs). |
| `SMTP_FROM` | empty | if either flag | Envelope and header sender. Bounces go here and are never processed. |
| `MAIL_REDIRECT_TO` | unset | no | End-to-end test only: every outgoing mail (confirm, restaurant, notify) goes to this one address instead of its recipient; the original recipient is prefixed to the subject (`[to: info@example.ch] …`), bodies and Reply-To are unchanged, neither address is logged. A redirected restaurant mail never carries `List-Unsubscribe`, and its opt-out link is a dead one (`$PUBLIC_BASE_URL/optout/redirect-test`, which answers the neutral page); its upload link still carries the restaurant's real token, which also works on `/optout/<token>`, so a test recipient who edits that URL could opt out the real restaurant. Not a gate: confirm and notify mails still need `VISITOR_MAIL_ENABLED`, restaurant mails `SENDING_ENABLED` and the legal gate. Plus tags are allowed; a reserved or junk domain (`EXTRA_JUNK_DOMAINS` included) fails at startup. A redirected mail is recorded as plain `sent`: the restaurant counts as mailed (and appears on `/no-reaction` after 30 days without a submission), its throttle and the daily caps are consumed, and while it is set real visitors' requests never reach the restaurant. A 5xx on the redirect address marks the restaurant mail `failed/pre_data_permanent`; one mailbox receiving everything may rate-limit (a 4xx is retried with backoff and the rows wait). Keep it on briefly, and test the address with one confirm mail first. |
| `SMTP_SECURITY` | `starttls` | no | `starttls`, `ssl` or `none`. `none` is accepted only for a localhost `SMTP_HOST`. |
| `RATE_LIMIT_PER_HOUR` | `5` | no | Requests (`POST /request`) per client IP per hour; the confirmation link's POST, the upload POST and the opt-out POST each have their own bucket of the same size. |
| `LOOKUP_RATE_LIMIT_PER_HOUR` | `10` | no | Lookups (`POST /lookup`) per client IP per hour. |
| `LOOKUP_NET_RATE_LIMIT_PER_HOUR` | `30` | no | Lookups per IPv4 /24 or IPv6 /48 per hour. |
| `DETAILS_RATE_LIMIT_PER_HOUR` | `30` | no | Pick details (`POST /details`) per client IP per hour. Integer > 0. |
| `DETAILS_NET_RATE_LIMIT_PER_HOUR` | `90` | no | Pick details per IPv4 /24 or IPv6 /48 per hour. Integer > 0. `LOOKUP_GLOBAL_PER_HOUR` is the shared Overpass budget; `0` pauses details too. |
| `LOOKUP_GLOBAL_PER_HOUR` | `120` | no | Overpass requests per hour for visitor lookups, process-wide. Integer >= 0; `0` pauses the lookup (see Pausing the lookup). |
| `LOOKUP_TIMEOUT_SECONDS` | `25` | no | Time budget of one lookup (Overpass and website scrapes together). |
| `LOOKUP_LOCK_WAIT_SECONDS` | `2` | no | Longest a lookup waits behind an admin job's Overpass query before answering "try later". Must be less than `LOOKUP_TIMEOUT_SECONDS`. |
| `OVERPASS_API_KEY` | none | no | API key sent as the `X-API-Key` header to `OVERPASS_URL` only (never logged, printed as `***`). Required by overpass.ch; leave unset for an endpoint without keys such as `https://overpass-api.de/api/interpreter`. No spaces or control characters. |
| `PHOTON_URL` | `https://photon.komoot.io/api/` | no | Photon endpoint for the name suggestions (called by the server only). Same rules as `OVERPASS_URL`: a public `https://` endpoint on port 443 (or 80). |
| `TILES_BASE_URL` | unset | no | `https://` base of the map tile host (port 443, no user, password, query or fragment; a path is allowed, e.g. `https://tiles.example.org/plant-plate`). Enables the hero map, the `/map/counts.json` route and adds the tile host's origin to `connect-src` of the landing page `/` only. The browser loads tiles from that host directly, so the tile host sees visitor IPs. |
| `SUGGEST_RATE_LIMIT_PER_HOUR` | `120` | no | Suggestion requests (`POST /suggest`) per client IP per hour. |
| `SUGGEST_NET_RATE_LIMIT_PER_HOUR` | `360` | no | Suggestion requests per IPv4 /24 or IPv6 /48 per hour. |
| `SUGGEST_GLOBAL_PER_HOUR` | `1800` | no | Photon requests per hour, process-wide. Integer >= 0; `0` blocks suggestions, and with them the only search (see Suggestions). Suggestions are also blocked while `LOOKUP_GLOBAL_PER_HOUR=0`. |
| `SUGGEST_TIMEOUT_SECONDS` | `3` | no | Time budget of one suggestion request; a slower Photon answer shows "suggestions are unavailable". |
| `SUGGEST_MAX_ROWS` | `6` | no | Suggestion rows shown (15 are asked of Photon, then filtered to CH/DE and deduplicated). |
| `DAILY_QUEUE_CAP` | `100` | no | Requests confirmed per UTC day (visitor confirms and admin approvals; unconfirmed requests never count). |
| `DAILY_SEND_CAP` | `50` | no | Restaurant-mail attempts that reached (or may have reached) SMTP DATA per UTC day, across all restaurants. |
| `MAX_ATTEMPTS` | `5` | no | Attempts before `retry_exhausted`. |
| `RETRY_BASE_SECONDS` | `300` | no | First retry delay; multiplied by 4 per attempt (5, 20, 80, 320 min with the defaults). |
| `RETRY_MAX_SECONDS` | `21600` | no | Upper bound of the retry delay. |
| `TRANSPORT_PAUSE_SECONDS` | `60` | no | Worker pause after a connect/TLS/auth, `MAIL FROM` or pre-DATA 421 failure; doubles from this value up to 30 min until a send succeeds. |
| `BREAKER_THRESHOLD` | `5` | no | Counted failures (across at least 3 domains) that trip the breaker: 5.7.x policy rejections and post-DATA failures without a 5.1.x/5.2.x code. 5.1.x/5.2.x never count; other outcomes neither count nor reset the streak. A success resets it. |
| `BREAKER_PAUSE_SECONDS` | `3600` | no | First breaker pause; doubles per consecutive trip. |
| `BREAKER_MAX_PAUSE_SECONDS` | `86400` | no | Upper bound of the breaker pause. |
| `WORKER_POLL_SECONDS` | `15` | no | Worker poll interval. |
| `RESTAURANT_MIN_INTERVAL_SECONDS` | `60` | no | Shortest gap between two mails to one restaurant (integer >= 60). Further mails wait, oldest first; none is dropped. |
| `RESTAURANT_DAILY_CAP` | `10` | no | Mails to one restaurant per UTC day (integer >= 0, `0` = no cap). Over-cap mails wait for the next day; none is dropped. |
| `MAINTENANCE_INTERVAL_SECONDS` | `300` | no | How often the reconciles run (see [Outbox and maintenance](#outbox-and-maintenance)); they also run once at every start. |
| `SHUTDOWN_WAIT_SECONDS` | `40` | no | How long shutdown waits for an in-flight send, the maintenance loop and a running discovery job together (one shared wait, not one each). |
| `OIDC_ISSUER` | unset | with admin | Pocket ID issuer URL (`https://`). Set all four `OIDC_*` variables or none: with none, every `/admin` route returns 404 and discovery is off. |
| `OIDC_CLIENT_ID` | unset | with admin | OIDC client id. |
| `OIDC_CLIENT_SECRET` | unset | with admin | OIDC client secret (masked in logs). |
| `OIDC_ADMIN_GROUP` | unset | with admin | Group name that grants admin access (read from the `groups` claim). |
| `OIDC_ALLOW_PRIVATE_ISSUER` | `false` | no | `true` lets the app reach an issuer on a private network address (for example Pocket ID in the same Docker network). Only the issuer host is allowed this; scraping stays public-only. |
| `OVERPASS_URL` | `https://api.overpass.ch/v1/interpreter` | no | Overpass endpoint for place discovery and the name lookup (overpass.ch, which needs `OVERPASS_API_KEY`). Must be a public `https://` endpoint on port 443 (or 80); localhost and private or numeric-only addresses are refused at start, and a host name resolving to a private address fails every search. A self-hosted Overpass on a private network is not supported. |
| `DISCOVERY_MAX_PLACES` | `300` | no | Upper bound of places one search job stores. |
| `ADMIN_QUEUE_RESERVE` | `0` | no | Slots of `DAILY_QUEUE_CAP` that admin approvals leave for visitors. Must be below `DAILY_QUEUE_CAP`; checked only when admin is configured. |
| `READ_RECEIPT_ENABLED` | `false` | no | `true` adds a 1x1 image `/o/<token>.gif` to each mail's HTML part (never the text part); its first load stores `opened_at`, nothing else. While `false`, mails carry no image and loads record nothing. Get a legal check (TDDDG §25 / ePrivacy) before enabling; opens are unreliable (image blocking, Apple Mail pre-fetch). |
| `EXTRA_JUNK_DOMAINS` | empty | no | Comma-separated recipient domains to reject in addition to the built-in list. |
| `TRUST_FORWARDED_HEADERS` | `false` | no | Trust `X-Forwarded-For` for the client IP (see Proxy). |
| `TRUSTED_PROXY_COUNT` | `1` | no | Number of trusted proxies in front of the app (>= 1). |

## Image, volume, backup

```bash
docker build -t plant-plate .
docker run -d --name plant-plate -p 8080:8080 -v plant-plate-data:/data \
  -e PUBLIC_BASE_URL=https://plant-plate.org -e SENDER_NAME=... -e INITIATIVE_NAME=... plant-plate
```

The SQLite file (WAL mode, so also `-wal` and `-shm` files) lives in the `/data` volume, owned by
uid 10001. Losing it loses the "already contacted" memory, so back it up. Backups (and the WAL until
its next checkpoint) also keep the pages of menu photos the app has already deleted, until the backup
is overwritten or rotated: keep backup rotation at or below `PHOTO_RETENTION_DAYS` where you can.

**Memory.** The start script runs the JVM headless with `-XX:MaxRAMPercentage=50` (`build.gradle.kts`),
so half the container RAM is heap and half is left for native memory. Give the container at least
**768 MiB**. Uploads hold at most `UPLOAD_CONCURRENCY` (4) bodies of up to `UPLOAD_MAX_BYTES` (about
21 MiB together) and decode at most two photos at a time: two concurrent 24-megapixel decodes needed
48 to 64 MiB of heap in a measurement. A progressive JPEG (and a sequential one in several scans)
keeps all of its coefficients in native memory, 2 bytes per sample, so such files are limited to 36 M
samples (width x height x components, a 12 MP colour photo): about 72 MB native per decode, 144 MB for
two. With 768 MiB that leaves about 240 MB of the native half for the JVM itself (metaspace, code,
threads, buffers); in the measurement a JVM doing two 24 MP progressive decodes peaked at about 266 MB
resident in total. A JPEG whose markers are not in the expected order, with more than 64 scans, an
edge above 12000 px or more than 24 MP is refused from its headers before decoding. Stop the app first, then
copy with a throwaway container that has the `sqlite3` CLI (the app image does not):

```bash
docker stop -t 60 plant-plate
docker run --rm -v plant-plate-data:/data -v "$PWD":/backup alpine \
  sh -c 'apk add --no-cache sqlite && sqlite3 /data/plant-plate.db ".backup /backup/plant-plate.db"'
```

## Enabling sending

Sending is off until `SENDING_ENABLED=true` with `SMTP_HOST`, `SMTP_FROM` and both visitor keys set (see [Visitor requests](#visitor-requests)). Use
`SMTP_SECURITY=starttls` (port 587) or `ssl` (port 465). Before enabling, set up SPF, DKIM and
DMARC for the `SMTP_FROM` domain. A restaurant gets one mail per confirmed visitor request (at most
one per `RESTAURANT_MIN_INTERVAL_SECONDS` and `RESTAURANT_DAILY_CAP` a day) until an admin approves the
proof it shows through its upload link, or it opts out through the link at the end of every mail (a
restaurant mailed under the pre-v7 text: until any submission, see [Schema v7](#schema-v7-upgrade-grandfathering-and-rollback)).
Start with the default caps and watch the first sends.

### Legal gate before `SENDING_ENABLED=true`

Do not set `SENDING_ENABLED=true` (and do not open the intake with `VISITOR_MAIL_ENABLED=true`)
before this check is signed off here (date, who, scope):

1. **Repeated business mail with an opt-out, in a guest's voice.** Each confirmed visitor request sends
   the restaurant one more mail (bounded by the throttle and `RESTAURANT_DAILY_CAP`) until an admin
   approves its proof (a menu link or photo) or it opts out through the link at the end of every mail.
   The text (`outreach/template/`, re-check it: the schema v7 release replaced it) is a short note
   signed "ein Gast", disclosed in the footer as sent through plant-plate.org on behalf of a guest,
   with "N Gäste haben schon gefragt" from two requests on; it no longer mentions the daily limit or a
   stop after a reply. A mail without a guest (admin approval) speaks as "wir Gäste" and signs as the
   team. The guest's diet is asserted ("esse aber pflanzlich") and the `From` name is `SENDER_NAME`.
   Have a lawyer check this against CH (UWG Art. 3 Abs. 1 lit. o) and DE (UWG §7, GDPR for sole
   traders), including the opt-out (`/optout/<token>`, one POST, no login) and, before enabling it,
   `LIST_UNSUBSCRIBE_ENABLED`.
2. **Visitor data.** The visitor's address stored encrypted until no mail needs it, the two hashes
   (one kept as long as the confirmed request exists), the consents, the confirmation expiry, and the
   `/privacy` text that describes them.
3. **Reply-To.** With the visitor's consent the restaurant mail carries the visitor's address as
   Reply-To.
4. **Confirmation and notification mails** go only to the visitor who typed the address and
   confirmed; they carry no advertising.

Signed off: _(date, name, scope)_

## Upload page

`{{Upload-URL}}` in a restaurant mail is `$PUBLIC_BASE_URL/upload/<token>`; only a mail to a named
recipient carries it (the mail then drops the whole paragraph). There the business confirms that it
offers clearly labelled plant-based dishes (checkbox `offer_confirmed`) and shows it with a menu link
or a photo of the menu (JPEG or PNG, `multipart/form-data`, at most `UPLOAD_MAX_BYTES` for the whole
body and 24 megapixels), plus an optional short note; the checkbox or a note alone is refused (400).
The submission waits as `pending` for an admin and stops no mail: only an approval (or an opt-out)
does. Only a named recipient (confirmed by a visitor) whose mail may have been delivered (`sent`, or
`failed` with `post_data`/`interrupted`) and whose answer is not approved gets the form; every other
link shows one neutral page. A pending answer is replaced by the next upload ("a new upload replaces
the one under review", `revision` + 1), a rejected one may be sent again ("not accepted yet"); an
approved one is final. The token is checked before any byte of the body is read; then the upload takes
one of `UPLOAD_CONCURRENCY` slots (503 after 2 s) and the body is read into memory up to
`UPLOAD_MAX_BYTES` (413 beyond, also without `Content-Length`) within `UPLOAD_READ_TIMEOUT_SECONDS`
(408 for a slower body).

A photo is recognised by its magic bytes (never the file name or declared type), refused above 24
megapixels or with an edge above 12000 px from its header (a JPEG also, from one strict pass over its
markers, with any unexpected segment, a second image header, more than 64 scans, or, if progressive or
sequential in several scans, above 36 M samples), decoded subsampled to at most 2000 px on the longest edge, turned upright
by its EXIF orientation, flattened on white and re-encoded as JPEG without any metadata, in memory
only. At most two photos are decoded at a time; a request that gets no slot within 10 s answers 503
and stores nothing. ImageIO refuses some files (CMYK, unusual encodings); the error page suggests a
link instead. The photo is shown only to admins (`/admin/submissions/<id>/photo`) and deleted by the
decision or after `PHOTO_RETENTION_DAYS`.

`POST` is limited per client like `POST /request` (`RATE_LIMIT_PER_HOUR`).
Metric: `upload_total{outcome}` (`form`, `neutral`, `submitted`, `resubmitted`, `invalid`,
`photo_invalid`, `too_large`, `busy`, `timeout`, `forbidden`). Watch `too_large`, `photo_invalid`,
`busy` and `timeout`.

## Opt-out

Every restaurant mail ends with `{{Abmelde-URL}}` = `$PUBLIC_BASE_URL/optout/<token>` (the recipient's
upload token). `GET` shows one button and never writes (an unknown token gets the neutral page);
`POST` (same origin, rate limited like the upload) sets `recipient.opted_out_at`, skips the queued
restaurant mails and answers the same "no further mails" page for every well-formed token. An opted-out
restaurant is never mailed again, is not listed (unless an earlier approval listed it) and is left off
`/no-reaction`; its requests still count, and its upload link still works. There is no undo in the UI
(clear `opted_out_at` by hand only on the restaurant's own request). Clearing it queues one restaurant
mail for every request confirmed while it was opted out (those got no mail): the periodic reconcile
picks up the ones of the last 7 days, the next start all of them, subject to the throttle and caps.
Check `SELECT count(*) FROM request WHERE recipient_id = <id> AND confirmed_at IS NOT NULL AND id NOT IN
(SELECT request_id FROM outbox WHERE kind = 'restaurant')` first. With `LIST_UNSUBSCRIBE_ENABLED` the
mail also carries the RFC 8058 headers and the POST accepts `List-Unsubscribe=One-Click` (urlencoded
or multipart) from another origin. Metric: `optout_total{outcome}` (`page`, `neutral`, `done`,
`forbidden`).

### Upgrade note: `UPLOAD_BASE_URL` and `DIRECTORY_URL` retired

Both variables are gone; if still set they are ignored. `{{Upload-URL}}` is now
`$PUBLIC_BASE_URL/upload/<token>` and `{{Verzeichnis-URL}}` is `$PUBLIC_BASE_URL/catalogue`.
Before deploying, compare the old `UPLOAD_BASE_URL` with `$PUBLIC_BASE_URL/upload` and the old
`DIRECTORY_URL` with `$PUBLIC_BASE_URL/catalogue`, and count the `sent` rows with
`./gradlew inspectDb --args=<db>`: mails already sent keep their old links (and the old photo
wording) and are not reissued, so their links work only if the old values matched exactly.
Rollback (pre-v4 upgrades only): the previous binary runs on the new database file (it skips migration and ignores the
new columns and the `submission` table) but needs `UPLOAD_BASE_URL` and `DIRECTORY_URL` set again.

## Catalogue and non-responders

A visitor confirm stores the business with the address: OSM ref, name, city (OSM `addr:city`, else
none; such a business is listed without a city) and website (only an http(s) URL of at most 500 characters). Rows queued
by an admin and rows from before this release have no business data: they count in "sent" but are
never listed, and their upload link shows the neutral page.

- `GET /catalogue`: businesses whose submission an admin approved (name, city, website host, optional
  menu link). This is the public directory behind `{{Verzeichnis-URL}}`.
- `GET /no-reaction`: businesses whose first restaurant mail was sent at least 30 days ago, that have
  no pending or approved submission and have not opted out, under the neutral heading "Keine
  Rückmeldung erhalten" / "No reply received". A business with failed mails only never appears; a
  rejected business is back on it (a rejected proof is no answer). This list has its own predicate and
  does not use the `mail_stopped` view: a pending proof keeps a business off it although it stops no
  mail, and a rejected one puts it back even where the old promise stops mail.
- Below the owner list `/catalogue` shows, when there are any, a separate section "From OpenStreetMap" with
  an ODbL source note: places imported from OSM (see "OSM import" below) in two groups, "Purely plant-based"
  (`diet:vegan=only`) and "Offers plant-based options" (`yes`), paged independently by `?osm=n` (the owner
  list by `?page=n`; each pager keeps the other parameter and `?lang`). A place that is also in the owner
  catalogue appears only there. Imported places are not counted on `/` (sent, catalogue and the bar mean
  owner-confirmed).
- Both lists are always on (no flag), 50 rows per `?page=n`, sorted by name, without any address,
  token or date, and carry a removal-request line linking `/impressum`. `/` shows three counts: sent
  (businesses with at least one sent restaurant mail), catalogue and no-reaction (the list totals).
- **The bar** in the numbers band on `/` splits the sent count into three disjoint segments (one
  `landingCounts` statement, counts only):
  - *im Verzeichnis / in the directory* (`replied`): a sent mail, approved submission, named, not
    delisted;
  - *keine Reaktion (30+ Tage) / no reaction (30+ days)*: the rows of `/no-reaction` (first mail sent
    at least 30 days ago, named, not delisted, not opted out, no pending or approved submission);
  - *noch offen / still open* (`open`): every other mailed business, i.e. first mailed less than 30
    days ago, a pending submission, opted out, delisted, or unnamed admin-queued and legacy rows of
    any age.

  `replied + open + no reaction = sent`. The catalogue tile can exceed `replied`: an approved upload
  after a `failed` `post_data` mail is listed but was never `sent`. Widths are whole percent by largest
  remainder; a non-zero segment is at least 1 %.
- **Review**: `/admin` lists pending submissions (name, city, website, menu URL, a link to the photo,
  note, sent date) with Approve and Reject. Each form names the revision it showed; if the business
  uploaded again in between, the decision answers 409 and the dashboard shows the new proof. An
  approval lists the business, skips its queued mails and queues the notify mails; both decisions delete
  the photo. Without OIDC nothing can be approved, so the catalogue stays empty.
- **Delisting**: `/admin/listings` shows named, not delisted businesses (name, city, status of the latest restaurant mail, recipient
  domain; at most 50; `?q=` filters by name). "Delist" sets `delisted_at`: the business leaves both
  lists and their counts for good; the sent count is unchanged and nothing is mailed. Use it for
  removal requests and bounced mails. There is no relisting from the UI.

### Before deploying

1. **Legal check**: have the `/no-reaction` wording and the removal route checked (UWG/UCA,
   DSGVO/nDSG), and put a real contact for removal requests on `/impressum` instead of the
   placeholder; both list pages point there.
2. **OIDC configured** (see [Admin and discovery](#admin-and-discovery)): without it submissions
   cannot be approved and nothing can be delisted, while both lists are public from the first deploy.
3. **Bounce check**: bounces are not processed, so a bounced mail stays `sent` and its business
   appears on `/no-reaction` after 30 days. Review the `SMTP_FROM` bounce mailbox before deploying
   and regularly afterwards, and delist every business whose mail bounced.
4. **Old links**: follow the [upgrade note](#upgrade-note-upload_base_url-and-directory_url-retired)
   (compare the old link bases, count `sent` rows with `inspectDb`).
5. **Rollback**: see [Schema v4](#schema-v4-upgrade-and-rollback): never run a pre-v4 binary on a v4 file.

## OSM import

An admin starts an import with "Start import" on `/admin` (`POST /admin/osm-import`; only one queued or
running at a time). The discovery worker runs it: for CH, then DE, one Overpass query (JSON, `timeout:80`)
for `amenity=restaurant|cafe|fast_food` with `diet:vegan=yes|only`, requesting only OSM ref, name, city,
website and the tag value (never an e-mail tag). Rows go to `osm_listing` (public OSM data, no address);
the dashboard card shows the last run (status, seen CH/DE, added, updated, hidden, failure kind, times).

- **Run it off-peak.** The import holds the shared Overpass lock for up to 80 s per country (released
  between the countries), so visitor picks, details and admin searches answer 503 "try later" meanwhile.
  Cadence is manual; once a month is plenty, since OSM tags change slowly.
- **Measure DE once.** The response is capped at 16 MiB (the Overpass client's body cap). Run the first
  import, check that the DE run is `done` (a `failed`/`overpass` run with a "too large" log line means the
  cap is hit), and record the seen counts and the duration here.
- **Freshness.** Places a successful import of both countries no longer sees are hidden (`stale_at`); a
  place reappearing returns. A country is pruned only if the run saw at least half of its active rows,
  else the run is `failed`/`prune_guard` and nothing is hidden.
- **Delisting.** `/admin/listings` lists owner and imported rows together (`?q=` filters both, imported rows
  carry an "OSM" tag and no domain). Removing an imported place writes `osm_delisted`, which a re-import never
  touches; removing an owner business with an OSM ref also delists that place. Owners ask for removal via
  `/impressum`.
- **Intake-only guarantee.** An imported place cannot be picked into a new visitor request (`/details`,
  `/lookup`, `/request` check the ref). A request confirmed before the import, or a restaurant mail already
  queued, still sends within the existing caps. A delisted or stale imported place is mailable again through a
  visitor request like any unlisted place.
- **Counts.** `/map/counts.json` (with `TILES_BASE_URL`) now also publishes the refs of imported places
  (not stale, not delisted) with `listed: true` and their request count; the snapshot is rebuilt right after
  a successful import. `/privacy` states this. The imported count by ref and the post-lookup count by address
  can differ for chains sharing an address (accepted).

## Visitor requests

After a pick the visitor sees the restaurant and its count ("N people have asked"), enters their own
e-mail address and may tick two consents, both off by default: (a) Reply-To, (b) notify me once the
restaurant is listed ((b) is not offered for a restaurant already in the catalogue). `POST /request`
answers one neutral "check your inbox" page for every accepted outcome (created, already asked, per
address limit), so a response never tells whether an address asked before; only
`VISITOR_MAIL_DAILY_CAP` answers 503. The confirmation mail links `PUBLIC_BASE_URL/request/confirm/<token>`;
the link's page shows a button, and only its POST confirms (mail link scanners only GET). A repeat
POST finishes a flow a crash interrupted and shows the same thanks page. `DAILY_QUEUE_CAP` counts
requests confirmed per UTC day; a confirm over it answers 503 and the link stays valid until its TTL.

**Request basket.** With JavaScript and browser storage a visitor can put up to 10 places on a list
(`localStorage` key `vg-basket`: OSM ref, name, lookup id, language, added time; never an address) and
send them with one address. The result is one confirmation mail and one link whose page lists every
place; the button confirms all. A basket takes one slot of the per-address limit and of
`VISITOR_MAIL_DAILY_CAP`, while `DAILY_QUEUE_CAP` counts every place: if the cap is reached partway,
the page says "k of N requests are confirmed" and the same link finishes the rest on a later day,
as long as it has not expired. Each place stays its own request (schema v6 adds
`request.basket_hash`; the rows of one basket share it). Lookup ids live 15 minutes, so the page
looks an expired place up again (counted against the lookup limits).

**Flag states.**

| `VISITOR_MAIL_ENABLED` | `SENDING_ENABLED` | Behaviour |
|---|---|---|
| `false` | `false` | Default. Picks show the count and "requests are paused"; nothing is stored or mailed. |
| `true` | `false` | Visitors request and confirm; confirmation mails go out; counts grow; restaurant mails stay queued. |
| `false` | `true` | No new requests; queued restaurant mails (admin approvals, earlier requests) are sent; links answer 503. |
| `true` | `true` | Full flow. Only after the [legal gate](#legal-gate-before-sending_enabledtrue). |

A visitor request stores the restaurant, the business, the mail language, the
visitor's address encrypted with `VISITOR_DATA_KEY` (AES-GCM), a keyed hash of visitor and
restaurant (`visitor_hash`, dedupe and count) and of the visitor alone (`rate_hash`, per-address
limit, deleted at confirm), the two consents (Reply-To, notification) and an encrypted confirmation
token. Only the confirmation link (a POST from its page) confirms a request; unconfirmed requests are
purged after `CONFIRM_TTL_HOURS`. A confirmed request queues one restaurant mail; with the Reply-To
consent that mail carries the visitor's address as Reply-To (a Reply-To that cannot be decrypted is
dropped, never the mail: `outreach_reply_to_dropped_total`). Approving a restaurant's upload queues
one notification mail per request with the notification consent; delisting skips it. The visitor's
address is deleted as soon as no mail needs it (and after `NOTIFY_RETENTION_DAYS` at the latest).

Confirmation and notification mails form their own worker group: `VISITOR_MAIL_ENABLED`,
`VISITOR_MAIL_DAILY_CAP` and their own transport pause; the breaker counts and gates only restaurant
mail. With visitor mail on and sending off, requests are confirmed and counted and restaurant mails
stay queued.

**Keys.** Generate two keys with `openssl rand -base64 32` (run it twice; they must differ) and keep
them only in the environment. Losing `VISITOR_DATA_KEY` loses pending notifications and Reply-To
addresses (restaurant mails are still sent, without Reply-To); losing or rotating `VISITOR_HASH_KEY`
resets the dedupe (a visitor could ask the same restaurant once more). Rotation is manual: rotate both
and accept the reset.

### Upgrade note: visitor keys

Set both keys before turning on either flag. **A deployment already running `SENDING_ENABLED=true`
will not start after this upgrade until both `VISITOR_DATA_KEY` and `VISITOR_HASH_KEY` are set**
(start-up lists the missing variables and exits 1). With both flags off the keys are optional.

## Outbox and maintenance

Since schema v4 every outbound mail is one row of the `outbox` table with its own state
(`queued`, `sending`, `sent`, `failed`, `skipped`), and every mail belongs to a `request` (origin
`visitor`, `admin` or `legacy`). The `recipient` table is the restaurant only (unique address, upload
and pixel tokens, business, listing); its send columns are frozen (new rows carry `failed/internal`
as an inert filler). A restaurant gets at most one mail per `RESTAURANT_MIN_INTERVAL_SECONDS` and at
most `RESTAURANT_DAILY_CAP` per UTC day; `DAILY_SEND_CAP` bounds all restaurant mails together. A mail
over any cap, the throttle or a transport pause waits, oldest first, and is never dropped. Queued
mails of a restaurant whose mail is stopped become `skipped`, and no new mail is queued for it, nor
for a restaurant after a `pre_data_permanent` failure. "Stopped" is defined once, by the SQL view
`mail_stopped` (`MailStop.sq`, recreated at every start): an approved submission, an opt-out, or any
submission of a restaurant with `old_promise_at` (mailed under the pre-v7 text). A pending or rejected
submission stops nothing. Gauge `recipients_stopped{reason}` (`approved`, `opt_out`, `old_promise`; a
restaurant may count under two).

Every write is one statement; a flow stopped between two (a crash, a deploy) is finished by the
maintenance run: at every start (right after `sending` mails become `failed/interrupted`) and every
`MAINTENANCE_INTERVAL_SECONDS` while the app runs. It links and enqueues confirmed requests and skips
mails of restaurants whose mail is stopped; then it
purges expired unconfirmed requests, adds missing confirmation mails, queues notifications of listed
restaurants, skips those of delisted ones, deletes confirmation tokens and visitor addresses that no
mail needs any more, and deletes menu photos pending longer than `PHOTO_RETENTION_DAYS`. A failed
start-up run is logged (`startup maintenance failed`) and the app still starts. `maintenance_rows_total{action}`
counts what it repaired; a steady non-zero `reconcile_confirmed` means writes are being interrupted.
(Adopting recipients without a request runs only inside the v4 migration: since then every
recipient is born from a confirmed request.)

### Schema v4 upgrade and rollback

The first start of this release migrates the file to `user_version` 4: each existing recipient gets one
`legacy` request and one `restaurant` mail with exactly its former state (status, failure kind,
attempts, due time, send time), then queued and sending recipients are frozen as `failed/internal`, so a
pre-v4 binary on this file never mails them again. Every step is idempotent; a crashed migration is
completed by the next start.

- **Back up before deploying** (see [backup](#image-volume-backup)). Check with `inspectDb` before and
  after: the outbox counts by status equal the former recipient counts by status.
- **Never run a pre-v4 binary on a v4 file.** It would see every recipient as failed and new
  restaurants as failed too, so it mails nothing, but it also misses every mail queued since the
  upgrade.
- **Rollback** means restoring the backup and keeping `SENDING_ENABLED=false` until the mails sent
  since the upgrade have been reviewed (they would be sent again from the restored file). Prefer a
  forward fix.

### Schema v7 upgrade, grandfathering and rollback

The first start of the release with the new restaurant mail migrates the file to `user_version` 7:
`recipient` gains `opted_out_at` and `old_promise_at`, `submission` gains `photo` and `revision`, and
the `mail_stopped` view is created (and recreated at every later start). Only while below v7, every
restaurant whose mail may already have been delivered (a restaurant mail `sent`, `sending`, or
`failed` with `post_data`/`interrupted`) gets `old_promise_at`: it may have read the old text, which
promised "we stop after your reply", so **any** submission stops its mail for good, even a rejected one
and even one sent after the upgrade. Old `skipped` rows stay skipped. Without this, the start-up
reconcile would queue a mail for every request an old submission had blocked.

v7 is **forward-only**. A v6 binary on a v7 file skips the migration, ignores `opted_out_at`,
`old_promise_at` and the view, and treats any submission as a stop: it would mail opted-out
restaurants that never submitted.

1. **Before deploying**: stop the app and copy the DB file (and `-wal`) as the rollback point (see
   [backup](#image-volume-backup)). On the copy run `./gradlew inspectDb --args=<copy>` and record the
   queued restaurant mails, and record how many restaurants will get `old_promise_at`:
   `sqlite3 <copy> "SELECT count(DISTINCT recipient_id) FROM outbox WHERE kind = 'restaurant' AND (status IN ('sent','sending') OR (status = 'failed' AND failure_kind IN ('post_data','interrupted')))"`.
   (`sending` rows become `failed/interrupted` at the start anyway.)
2. **First start of v7 with `SENDING_ENABLED=false`.** Check `/admin` (queued mails per kind) and
   `SELECT count(*) FROM recipient WHERE old_promise_at IS NOT NULL`: it must equal the number from step
   1. (The gauge `recipients_stopped{reason="old_promise"}` is smaller: it counts only old-promise
   restaurants that also have a submission, the ones actually stopped.) Check that no new restaurant
   mail was queued for an old-promise restaurant with a submission. Re-sign the [legal gate](#legal-gate-before-sending_enabledtrue)
   for the new text, then enable sending.
3. **Rollback**: set `SENDING_ENABLED=false` **before** starting a v6 binary and keep it off until a
   fixed v7 binary runs again. Restoring the step-1 copy loses every opt-out since the deploy: first
   export the opted-out tokens (`SELECT upload_token FROM recipient WHERE opted_out_at IS NOT NULL`) and
   re-apply them to the restored file before sending is enabled again; if that is impossible, keep
   sending off. v6 never expires photos and its decisions do not delete them: clear `submission.photo`
   by hand (`UPDATE submission SET photo = NULL`) if v6 stays.

The metric `maintenance_rows_total{action="skip_answered"}` is now `skip_stopped`; update dashboards
and alerts. New: `expire_photos`, `upload_total` outcomes `resubmitted`, `photo_invalid`, `too_large`,
`busy`, `timeout` (`duplicate` is gone), `optout_total`, and the gauges `submission_oldest_pending_seconds` and
`recipients_stopped{reason}`.

### Upgrade note: the visitor intake

This release replaces "one mail per restaurant address" with "one mail per confirmed visitor
request". `POST /confirm` is gone; a pick now leads to the request form and a picked place is never
queued at once. Both flags stay off unless set. Before deploying: back up, set both visitor keys
(see above), keep `VISITOR_MAIL_ENABLED=false` and `SENDING_ENABLED=false` until the
[legal gate](#legal-gate-before-sending_enabledtrue) is signed off, then turn on
`VISITOR_MAIL_ENABLED` first (counts grow, no restaurant mail) and `SENDING_ENABLED` last. For a
rollback see [Schema v4 upgrade and rollback](#schema-v4-upgrade-and-rollback): never run a pre-v4
binary on the v4 file.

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
`email` or `contact:email` tag when it is on the website's own domain or the place has no website;
otherwise the website is scraped (public hosts only, with SSRF protection) and the location matcher
picks the address for that place (see "Chains" below). Places are stored once, by OSM id: a place
already stored keeps its address, even if OSM gains an e-mail tag later or the address choice changes
(candidates stored before the location matcher keep their old address; pending ones are not re-matched).

*Foreign hint (owner decision).* When the matcher finds no own-domain address, the candidate still
gets a hint for the admin to approve or edit: the scraper's first-page choice if it is foreign, else
the first scraped address, else the foreign OSM tag (a foreign tag next to a website is scraped first,
and is the hint only when the site shows no address). A site that shows own-domain addresses the
matcher cannot tell apart (a chain whose branches do not match the place) gets no address and no
hint: the app never guesses among own branches. A hint is never on the website's own domain, so it
is never flagged looks-safe and never bulk-approved; the visitor lookup takes no hints.

*Job duration.* A search job scrapes up to `DISCOVERY_MAX_PLACES` candidates (default 300), 4 at a
time, each site at most three fetches (home, contact, impressum) within a 45 s budget. Worst case
(every site at its budget): 300 / 4 × 45 s = 3 375 s, about 56 minutes, plus the Overpass query.
Typical sites answer in a second or two, so a job usually takes a few minutes. Only one job runs at a
time; a later search waits.

*Redirect to another domain.* "Own domain" is the host of the OSM `website` tag (without `www.`),
not the host the site redirects to: a site that redirects to a new domain shows its addresses on that
new domain, which then count as foreign. In the admin discovery such an address can only become a
foreign hint (never looks-safe); in the visitor lookup it is not found. Fixing the OSM `website` tag
fixes both.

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
creates an `admin` request, refused for an address that is already known (a restaurant, or a
confirmed request; an unconfirmed visitor request never blocks it), so an address that is already
queued or contacted is not approved twice. The candidate status is informational; the requests and
the outbox decide what is sent. Sending still needs `SENDING_ENABLED=true`.

**Daily cap and `ADMIN_QUEUE_RESERVE`.** Admin approvals and visitor confirms share
`DAILY_QUEUE_CAP` per UTC day (requests confirmed that day). With the default reserve of 0, a large bulk approve can use all of
today's remaining slots, and visitors then see "daily limit reached" until the next UTC day. The
admin pages show the approvals left today, and bulk approve states how many it will queue before
it runs. Set `ADMIN_QUEUE_RESERVE` to keep slots for visitors.

**Candidate data** (OSM id, name, website, found address, language, looks-safe flag, status) is
stored only for this review. There is no delete function; remove rows with `sqlite3` if needed
(tables `search_job` and `candidate`).

**Upgrade.** The first start on a version 1 database migrates it to version 2 (new tables and
columns) automatically; re-running is safe. Back up `/data` before the first start of a new
version, as usual.

## Name lookup

The public form on `/` has one field, the business name. While the visitor types, the script
offers suggestions (see Suggestions); the search works only through them: a picked suggestion's
OSM id (`osm`) is posted to `POST /lookup`, which resolves that one object through Overpass. A
submit without a pick (no JavaScript, or the visitor ignored the list) answers 400 "please pick a
suggestion" and searches and stores nothing (metric `lookup_total{outcome="no_pick"}`); an
unparseable id gets the same answer (`lookup_resolve_total{outcome="invalid"}`). **Without
JavaScript, or while Photon is down, the site has no search.**

For the picked place the app takes its OSM e-mail tag or reads its website. An address (OSM tag
or scraped) counts only on the place's own website domain; an OSM e-mail tag on a foreign domain is
ignored and the website is read instead. A tag on a place without a website cannot be checked and
is used as is, so the daily caps are the only backstop there. The pick answers the request form (see
[Visitor requests](#visitor-requests)) with the live count; with a known mail language (a DE
signal from OSM, else the website's `html lang`) the form carries it, otherwise the visitor chooses
the language with the request. One request is for at most one address. There is no
feature flag: the lookup is always on, with or without OIDC, and **every deployment talks to
Overpass and to restaurant websites as soon as a visitor picks a suggestion**, including a local
`./gradlew run` without OIDC. Set `LOOKUP_GLOBAL_PER_HOUR=0` for offline development.

A found address waiting for the request is held only in memory for 15 minutes; it is lost at
restart, and the pick stores nothing. `POST /request` stores the request until it is confirmed or
expires. `SENDING_ENABLED` is independent: with sending off, confirmed requests are counted and not
sent, and the lookup keeps answering.

**Limits.** Per client IP (`LOOKUP_RATE_LIMIT_PER_HOUR`), per IPv4 /24 or IPv6 /48
(`LOOKUP_NET_RATE_LIMIT_PER_HOUR`) and a global Overpass budget (`LOOKUP_GLOBAL_PER_HOUR`). The
budget is charged only for requests actually sent to Overpass, not for lookups refused by a rate
limit or a busy lock. It is a fixed hourly window, so up to 2x the limit can pass across an hour
boundary. A lookup waits at most `LOOKUP_LOCK_WAIT_SECONDS` behind an admin search (they share one
Overpass connection) and otherwise answers 503 "try later". Rate limits need
`TRUST_FORWARDED_HEADERS=true` behind a proxy (see Proxy).

**Overpass fair use.** The public instance is a shared resource. One query at a time, a
`User-Agent` naming the site, and the budget above keep the load small. For heavy use point
`OVERPASS_URL` at another public Overpass endpoint over https.

**Chains and several addresses.** The lookup reads the home, contact and impressum pages of the
website (a missing contact or impressum link is replaced by a privacy or about link, else a footer
link; still at most three fetches; Cloudflare-protected addresses (`data-cfemail`,
`/cdn-cgi/l/email-protection#…`) are decoded locally, `name (at) domain [dot] ch` forms and JSON-LD
`email` fields count as addresses) and picks the address by the place's street, city and postcode near it in the page text (an
OSM e-mail tag on the website's domain still wins; with one address on a completely read site it is
that address; otherwise the generic `info`, `kontakt`, `contact`, `hello`, `hallo`, `mail`, `office`,
`post`; otherwise not found, never a guess). A site that stays ambiguous ends as
`lookup_resolve_total{outcome="no_address_on_pages"}` (or `form_only`, see "Not-found reasons"); a
partial read (a page timed out or answered 403/5xx) that does not resolve ends not found
(`timeout` resp. `fetch_failed`) with the "did not respond in time" line. Page text and contexts are never
logged. The admin discovery chooses the same way for each candidate (its OSM place's street, city and
postcode; an OSM tag only on the website's own domain or without a website; up to three pages, 45 s per
site), so a chain's candidates get their own location's address and an ambiguous site gives none; only
there a foreign address may stand as a hint (see "Foreign hint" under the admin search). Both compare
with the host of the OSM `website` tag, so a site that redirects to another domain counts as foreign
(see "Redirect to another domain").

*Monitoring and rollback (proposal).* Baseline: the share of `not_found_website` (since the
not-found reasons: `fetch_failed` + `timeout` + `no_address_on_pages` + `form_only`) among all
`lookup_resolve_total` outcomes over the 14 days before the deploy. Compare the rolling 7-day share
after it. If it rises by more than 5 percentage points over baseline (with at least 50 resolves in the
window), revert the address choice (`NameLookup.settle` uses `result.address` again and sets
`incomplete` only for a null result; the early stop is gone, but the scraper's `address` is still
the first page's choice, except that a failed page no longer ends the scrape with none); the
list, map and delist changes do not depend on it and stay. Before reverting everything, check the
share of the postcode vetoes (a phone number or year read as a postcode only lowers resolutions).

*Offline replay before the deploy (owner decision).* An earlier signal than the 7-day window. On an
operator machine with a copy of the database:

```bash
./gradlew replayResolution --args="plant-plate.db --sample 200 --seed 1"
```

It **contacts third-party websites**: the websites of a random sample (`--sample`, default 100;
`--seed`, default 1, the same seed gives the same sample) of the visible, not delisted `osm_listing` rows,
one site at a time, home, contact and impressum page within 20 s per site (not the lookup's
`LOOKUP_TIMEOUT_SECONDS`, which also covers the Overpass query; so `unresolved_incomplete_read` is not
directly comparable with the lookup's incomplete reads), through the same SSRF guard
as the app (public hosts, ports 80/443) and with the app's `User-Agent` (`PUBLIC_BASE_URL`, else
`https://plant-plate.org`; `EXTRA_JUNK_DOMAINS` is honoured). Run it deliberately, once before a
deploy, not in a loop. The pick is the row's city only: `osm_listing` stores no street or postcode and
no e-mail tag. It prints only these counts (never a website, host, name, address, ref or context):

| Count | Meaning |
|---|---|
| `sampled` | sites scraped |
| `fetched_ok` | read completely (every page, or a dead home page) |
| `both_resolved_same` | old and new choose the same address |
| `both_resolved_different` | both resolve, to different addresses (a chain's location instead of the first address) |
| `new_resolves_old_not` | only the new choice resolves |
| `old_resolved_new_not_found` | the regression: resolved before, not found now; compare its share of `sampled` with the 5-point rollback threshold above |
| `both_none` | neither resolves |
| `unresolved_incomplete_read` | of the new not-found ones: a page failed or the 20 s ran out |
| `unresolved_ambiguous` | of the new not-found ones: own addresses, none fits the city, none generic |
| `unresolved_none_found` | of the new not-found ones: no own address on the site |

The five comparison counts add up to `sampled`; the three reasons add up to
`old_resolved_new_not_found` + `both_none`. The old choice is read from the same full scrape (the first
page that shows any address; kept only if on the own domain); the old early stop gave none when a page failed before it, so the regression
count is an upper bound. City-only picks resolve fewer chain locations than the lookup, which also has
the street and postcode. Nothing is stored; it is not part of the image.

### Pausing the lookup

Set `LOOKUP_GLOBAL_PER_HOUR=0` and restart. The form stays visible, `/suggest` answers 503
(`suggest_total{outcome="paused"}`, the script says suggestions are unavailable), a pick posted
anyway answers "temporarily unavailable" (503, `lookup_resolve_total{outcome="paused"}`), and
nothing reaches Photon, Overpass or any restaurant site. The restart also drops pending lookups. Restore the value and restart to resume.
`SENDING_ENABLED=false` stays the switch for mail.

## Suggestions

While a visitor types a name (at least 3 characters), the landing form asks `POST /suggest` for
matching restaurants, cafés and fast-food places in CH and DE. Our server asks Photon
(`PHOTON_URL`, OSM autocomplete by komoot); the browser never contacts Photon, so Photon sees the
typed text but not the visitor's IP. Nothing is stored or logged. A picked row posts its OSM id
(`osm`) with the form to `POST /lookup`, which resolves that one object with one Overpass query
(charged to `LOOKUP_GLOBAL_PER_HOUR` and the per-IP lookup limit, also when it ends not-found) and
then reads its e-mail tag or scrapes its website as usual. If that fails (busy lock, budget,
Overpass down, paused) the visitor gets "temporarily unavailable" (503): with JavaScript a fragment
in place with a "New search" button that restores the form, else a status page with a Back link.
The posted name is never echoed.

`/suggest` answers 503 `{"fallback":true}` (outcome `paused`) while `SUGGEST_GLOBAL_PER_HOUR` or
`LOOKUP_GLOBAL_PER_HOUR` is 0, and 503 (`global_limited`) once the hourly Photon budget is used up.
There is no other search: **while Photon is down the site has no search.** Watch
`suggest_total{outcome}` (`error`, `timeout`, `global_limited`) for outages.

**Photon fair use.** The public instance is free with "please be fair": extensive use is throttled
and there is no availability guarantee. `SUGGEST_GLOBAL_PER_HOUR` (default 1800, about 0.5 requests
per second) is the binding cap, at most 8 Photon requests run at once, and every Photon failure,
timeout or limit shows "suggestions are unavailable" (no search until Photon answers again). To use another instance, point `PHOTON_URL` at
it (public https only).

**Not-found picks.** Photon cannot tell which places lack a website or e-mail tag, so some picks end
not-found and still cost a lookup token and an Overpass unit. If `lookup_resolve_total` shows more
than about 60 % not-found (the five reasons below together), or `global_limited` appears daily, raise
`LOOKUP_RATE_LIMIT_PER_HOUR` and/or `LOOKUP_GLOBAL_PER_HOUR` within Overpass fair use.

**Not-found reasons.** Every pick that ends not found counts one fixed reason as its
`lookup_resolve_total` outcome (labels only, never a name, ref, host or URL; the visitor's page is the
same for all of them):

| Outcome | Meaning |
|---|---|
| `no_website` | the place has neither a usable e-mail tag nor a website (or the ref is no such place) |
| `fetch_failed` | the scrape threw or a page failed (error status, redirect error, unreachable) |
| `timeout` | the scrape or one of its pages ran out of the lookup time |
| `no_address_on_pages` | the pages were read and no usable address was chosen (none, only foreign, ambiguous, or a dead site), and it is not `form_only` |
| `form_only` | the pages were read, they show no address at all, and a read page has a contact form (a `<form>` with a `<textarea>` outside comments, scripts and styles; a heuristic) |

The reason is that of the first place with a website (one per pick). How to read it before deciding
on contact-form submission (phase B): after about four weeks of real lookups compare `form_only` with
the sum of the five reasons. At 25 % or more a form-submission spec is worth writing; below that the
address search is the better lever. A high `fetch_failed` or `timeout` share points at the scraper
budget (`LOOKUP_TIMEOUT_SECONDS`), not at missing addresses.

### Pausing suggestions

Set `SUGGEST_GLOBAL_PER_HOUR=0` and restart: `/suggest` answers 503 (metric outcome `paused`), the
script says suggestions are unavailable, and the site has no search. Restore the value and restart
to resume.

## Read receipt

Off by default. With `READ_RECEIPT_ENABLED=true`, each mail's HTML part carries a 1x1 image
`/o/<token>.gif`; its first load stores `opened_at` for that restaurant. Every mail to one
restaurant carries its one token, so `opened_at` is the first open of any of them. Nothing else is
stored (no IP, no user agent, no count), the mail status and send caps are untouched, and unknown tokens answer
200 too. Opens are unreliable: clients that block images record nothing, and Apple Mail Privacy
Protection pre-fetches images and records opens that never happened. For a cold mail, German
TDDDG section 25 / ePrivacy may require consent. Get a legal check before enabling it together
with `SENDING_ENABLED=true`. The privacy page follows the switch.

## Health

`GET /health` returns 200 `ok` while the database can be read, otherwise 503. The image
`HEALTHCHECK` runs a small Java client (`com.plantplate.tools.HealthCheckKt`, honouring `PORT`)
because the JRE image should not be assumed to ship curl or wget.

## Shutdown

Stop with `docker stop -t 60` (compose: `stop_grace_period: 60s`). Worst case is 10 s Netty
shutdown plus the 40 s wait (`SHUTDOWN_WAIT_SECONDS`) plus under 1 s. The outreach worker, the
maintenance loop and the discovery job (only when admin is configured) are cancelled together and
share that one wait, so the budget does not grow. A send still running after the wait ends as `failed/interrupted` at the
next start and is never resent. A search job still running is marked failed ("interrupted by
restart") at the next start and is not resumed; searching again picks up its unscraped candidates.

## Proxy and client IP

- Run behind a TLS-terminating reverse proxy. Without it, leave `TRUST_FORWARDED_HEADERS=false`.
- **Behind the reverse proxy `TRUST_FORWARDED_HEADERS` must be `true`.** Otherwise every visitor
  shares the proxy's IP and the per-IP lookup and confirm limits become global ones.
- With `TRUST_FORWARDED_HEADERS=true`, the proxy must **append** the real client IP to
  `X-Forwarded-For` (not pass the client's value through unchecked). The app takes the address
  `TRUSTED_PROXY_COUNT` entries from the right, so set the count to the number of proxies you run.
  A wrong setting lets clients spoof their IP and bypass the rate limit, or puts everyone behind one IP.
- `POST /lookup`, `POST /request` and the confirmation link's POST reject a cross-origin `Origin`/`Referer` (and `Origin: null`) with 403. Only the
  host is compared with `PUBLIC_BASE_URL` (scheme and port are ignored).
- Restrict `/metrics-micrometer` at the proxy; it is not authenticated.

## Metrics

At `/metrics-micrometer` (Prometheus format):

- `outreach_sent_total{mail}`: e-mails accepted by the SMTP server, by mail kind (`restaurant`, `confirm`, `notify`).
- `outreach_reply_to_dropped_total`: restaurant mails sent without the consented Reply-To because the
  visitor address could not be decrypted (wrong or rotated `VISITOR_DATA_KEY`).
- `outreach_failed_total{kind,mail}`: terminal failures by `failure_kind` and mail kind.
- `outreach_transport_unavailable_total`: connect/TLS/auth failures.
- `outreach_worker_paused{reason="transport"|"breaker"}`: 1 while the worker is paused.
- `maintenance_rows_total{action}`: rows the maintenance run repaired or cleaned (`reconcile_confirmed`,
  `skip_stopped` (renamed in schema v7, see its upgrade note), `purge_expired`, `reconcile_unconfirmed`,
  `enqueue_notifications`, `skip_notify_delisted`, `wipe_confirm_tokens`, `wipe_done`,
  `wipe_expired_consent`, `expire_photos`).
- `upload_total{outcome}` and `optout_total{outcome}`: see [Upload page](#upload-page) and [Opt-out](#opt-out).
- `submission_oldest_pending_seconds`: the age of the oldest pending submission (the review backlog).
- `recipients_stopped{reason}`: restaurants whose mail is stopped (`approved`, `opt_out`, `old_promise`).
- `lookup_total{outcome}`: `POST /lookup` without a pick (`no_pick` only: no JavaScript, or a submit
  that ignored the suggestion list).
- `request_total{outcome}`: `POST /request` (`created`, `refused` for an address that already asked or
  hit its per-address limit (the visitor sees the same page), `queue_full`, `paused`, `expired`,
  `invalid_language`, `invalid_email`, `too_many` for more than 10 places). A basket counts once.
- `request_confirm_total{outcome}`: the confirmation link's POST (`confirmed`, `repeat`, `duplicate`,
  `expired`, `queue_full`, `paused`, `forbidden`, `partial` for a basket stopped by the daily cap).
- `outbox_queued{mail}` and `outbox_oldest_queued_seconds{mail}`: queued mails per kind and the age of
  the oldest. **Alert** when `outbox_oldest_queued_seconds{mail="restaurant"}` exceeds 48 h while
  `SENDING_ENABLED=true` (throttle, caps, pause or breaker holding mails back).
- **Alert on the visitor mail failure rate**: `outreach_failed_total{mail=~"confirm|notify"}` divided by
  `outreach_sent_total{mail=~"confirm|notify"}` above 10 % over 24 h (bounced confirmation mails hurt
  the same sender domain as restaurant mail). No breaker acts on it; check for abuse of the intake
  (typo or throwaway addresses) and lower `VISITOR_MAIL_DAILY_CAP` if needed.
- `suggest_total{outcome}`: suggestion requests (`ok`, `empty`, `invalid`, `forbidden`, `paused`
  when either budget is 0, `global_limited`, `timeout`, `error`). Alert on the share of `timeout` plus
  `error` (Photon health): without Photon the site has no search.
- `lookup_resolve_total{outcome}`: picked suggestions resolved through `POST /lookup` (`found`,
  the not-found reasons `no_website`, `fetch_failed`, `timeout`, `no_address_on_pages`, `form_only`
  (see "Not-found reasons"), `invalid`, `unavailable`, `lock_busy`, `global_limited`, `paused`). Alert on the share of `unavailable` plus `global_limited`.
  `lock_busy` means an admin search was running; it says nothing about Overpass health.
- `lookup_pending`: picks waiting for a request; bounded by `2 x LOOKUP_GLOBAL_PER_HOUR`.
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
delivered, and each mail must be sent at most once. The statement only touches restaurant mails that
never reached DATA (the frozen `recipient` send columns are not read by the app):

```sql
UPDATE outbox
   SET status = 'queued', attempts = 0, failure_kind = NULL,
       next_attempt_at = CAST(strftime('%s','now') AS INTEGER) * 1000,
       updated_at      = CAST(strftime('%s','now') AS INTEGER) * 1000
 WHERE kind = 'restaurant' AND status = 'failed'
   AND failure_kind IN ('pre_data_permanent', 'retry_exhausted', 'internal');
```

Run it with the Alpine container from the backup section (`sqlite3 /data/plant-plate.db`),
after taking a backup.

## Inspecting the database

The app image has no `sqlite3` CLI. From a checkout, with the app stopped or running (read-only):

```bash
./gradlew inspectDb --args=data/plant-plate.db
```

It prints id, kind, the recipient domain of a restaurant mail, status, `failure_kind` and attempts
per outbox row (never a full address). To inspect a Docker volume, copy the file out first
(`docker cp plant-plate:/data/plant-plate.db .`), or use the Alpine `sqlite3` container. Mails are in
`outbox` (statuses `queued`, `sending`, `sent`, `failed`, `skipped`); `recipient` holds the
restaurants, whose `status` column is frozen.

## Known limitations

- A shared-link hash (`#node/123`) works only with JavaScript; without it the link just opens the landing page.
- Bounces and delivery reports go to the `SMTP_FROM` mailbox and are never processed. A
  delivered-then-bounced address stays `sent` and its business appears on `/no-reaction` after 30
  days until an admin delists it.
- Several alias mailboxes of one restaurant (`info@`, `kontakt@`) are not detected; each is its own restaurant with its own requests.
- Non-ASCII local parts are rejected; IDN domains are accepted.

## Legal

Unsolicited business e-mail is regulated in Switzerland and the EU (unfair-competition,
ePrivacy and national law); check the current rules for your recipients. Whether this mailing is permitted, and the sender identification
and opt-out wording, is the operator's responsibility; this software does not decide it.

Before going live, replace the placeholders served at `/impressum` and `/privacy`
(`plugins/Legal.kt`, marked `PLATZHALTER / PLACEHOLDER`) with the real Impressum and privacy
policy, including the visitor data of a request (encrypted address and its deletion triggers, the
two hashes and their retention, the consents, the confirmation expiry, what the restaurant sees),
the request basket kept in the visitor's browser storage,
that restaurant addresses, an upload token and the business data (OSM ref, name, city,
website) are stored, that submissions (menu URL or photo, note, revision; the photo re-encoded without
metadata, deleted by the decision or after `PHOTO_RETENTION_DAYS`, kept in backups until they rotate)
are stored, that an opt-out and whether a restaurant may have read the old mail text are stored, that `/catalogue` and
`/no-reaction` are public lists, that typed names go to Photon and a picked place's OSM id to Overpass and the business's website is read (a found match is kept in memory for at most 15 minutes), and, depending on
configuration, the first-open time (`READ_RECEIPT_ENABLED`) and discovered candidate data (admin).

## Published image

`.github/workflows/ci.yml` runs `./gradlew build` on every pull request and on pushes to `main` and `v*` tags. Pushes to `main`
and `v*` tags then publish `ghcr.io/micheljung/plant-plate.org` with these tags: `latest` (from
`main`), `sha-<commit>`, and the version for a `vX.Y.Z` tag. After the first push, set the package
visibility under the repository's Packages settings if the image should be pullable without login.

## Map counts

With `TILES_BASE_URL` set, `GET /map/counts.json` publishes `{"<osm_ref>": {"n": <public request count>, "listed": <in the catalogue or imported>}}` for named, not delisted businesses with `n > 0` or a catalogue entry, and for imported OSM places; no dates, submission state or other field. The key is the stored OSM ref in the form `node/123`, `way/45` or `relation/6` (lower-case type, slash, decimal id; anything else is left out). The dataset script for the points layer must emit the same form in its `osm_ref` property. The hero map (`static/js/map.js`) reads `<TILES_BASE_URL>/basemap.pmtiles` (Protomaps basemap schema) and `<TILES_BASE_URL>/places.pmtiles` (source layer `places`, properties `osm_ref`, `name`, `street` (street and house number, may be empty), `city`, `website`; never an e-mail address); the tile host must answer range requests with CORS for this site's origin. Its view (CH and DE), pan bounds and zoom range are constants at the top of `map.js`. The body is an in-memory snapshot rebuilt at most once an hour (a new request, delist or approval shows up within the hour); the response is `Cache-Control: public, max-age=3600` and sets no cookie. Every ref linked to a named, not delisted recipient is a key (its own ref and the ref of each confirmed request, so every requested location of a chain), each with the recipient's summed count; a location nobody requested yet gets no pin, and `/details` shows 0 for it while the pick view shows the chain's summed count. A ref shared by two recipients sums both; `/details` also counts a delisted recipient, a pin does not. Imported OSM places (not stale, not delisted) are included with `listed: true` (see OSM import); the snapshot is also rebuilt after an import. Without `TILES_BASE_URL` the route answers 404.

## Map datasets

The hero map needs three PMTiles files under `TILES_BASE_URL`: `basemap.pmtiles` (Protomaps basemap
schema, CH/DE bbox to z12), `overview.pmtiles` (the same schema over the map's whole `MAX_BOUNDS`
`1.5,43,19.5,57.5` to z6) and `places.pmtiles` (layer `places`, properties `osm_ref`, `name`, `street`,
`city`, `website`; contract under [Map counts](#map-counts)). All are built offline with the scripts in
`scripts/` (usage in each script's header) and uploaded to a bucket; the app never builds or serves them.
Data: OpenStreetMap contributors (ODbL), basemap by Protomaps.

**Overview.** Without it every spot inside `MAX_BOUNDS` but outside the basemap bbox (Paris, Vienna,
Copenhagen, the edges at low zoom) shows the grey background. The style draws its `ov_` layers right
above `background` and below every detail layer; the detail `earth` and `water` fills cover every
present detail tile, so CH/DE look unchanged (checked pixel by pixel on 2027-01-01) and the overview
shows only where the basemap has no tile, coarse when zoomed in (MapLibre overzooms z6), with a visible
edge where the detail stops. The style's `background` has the land colour `#e2dfda` (not the upstream
grey), so the hairline gaps an overzoomed overview leaves between land and water show land colour. Build it with `OVERVIEW=1 scripts/build-basemap-pmtiles.sh D
build/overview.pmtiles`. **One build date `D` for basemap and overview:** `latest` is resolved per run and
two runs can pick different days, so resolve it once (the script prints `using build YYYYMMDD` on stderr)
and pass that date to both runs; rebuild and publish both files together. The overview must exist before
the style that reads it is served: without it (404) the map still loads and CH/DE render (checked
2027-01-01, no lingering "unavailable" state), but everything outside is plain land colour (no water,
borders or labels). On mj-server both happen without a manual step (below).

**Tools** (not part of the repository or the image): `osmium-tool` >= 1.16, `tippecanoe` >= 2.17 (PMTiles
output), `curl`, a JDK 25 for `./gradlew`, and the `pmtiles` CLI (go-pmtiles; `pmtiles extract` with
`--bbox` and `--maxzoom` is documented at https://docs.protomaps.com/pmtiles/cli). The `aws` CLI (or another
S3 client) uploads.

**Dry run (issue #25, 2026-12-17).** Both scripts ran end to end with osmium-tool 1.18.0 and 1.19.0,
tippecanoe v2.53.0 and the go-pmtiles CLI. Confirmed: `nwr/amenity=restaurant,cafe,fast_food` and
`--add-unique-id=type_id` give ids `n<k>`, `w<k>` (a closed way as LineString) and `a<k>` (area: way `k/2`
for even k, relation `(k-1)/2` for odd k; a closed way arrives twice, as `w23764472` and `a47528944`, and
the points step keeps one); on the Switzerland extract 29,824 exported lines became 25,094 places, all with
an `osm_ref` of the form `node/123`, `way/45` or `relation/6` (the keys of `/map/counts.json`) and exactly
the five allowlisted properties; tippecanoe accepts the `-y` flags; `./gradlew -q placesGeoJson` pipes stdin
to stdout cleanly (Gradle prints nothing else to stdout; its summary goes to stderr). `PlacesGeoJsonTest`
runs a fixture of real osmium output (`src/test/resources/osmium-places.geojsonseq`, e-mail and phone
values replaced). The build URL form `https://build.protomaps.com/<YYYYMMDD>.pmtiles` answers 200.

**Commands.**

```bash
# points layer: downloads the Geofabrik extracts (switzerland-latest and germany-latest) when absent
MAXZOOM=12 scripts/build-places-pmtiles.sh build/places     # build/places/places.pmtiles
# basemap and overview: pick one recent daily build date from https://maps.protomaps.com/builds/
MAXZOOM=12 scripts/build-basemap-pmtiles.sh 20260101 build/basemap.pmtiles
OVERVIEW=1 scripts/build-basemap-pmtiles.sh 20260101 build/overview.pmtiles
```

The points script runs `osmium tags-filter nwr/amenity=restaurant,cafe,fast_food` on both extracts,
merges them, runs `osmium export --add-unique-id=type_id -f geojsonseq` and pipes the result through
`./gradlew -q placesGeoJson` (`tools/PlacesGeoJson.kt`, tested by `PlacesGeoJsonTest`). That step keeps
only amenity restaurant, cafe and fast_food with a name and copies only `osm_ref`, `name`, `street`,
`city` and `website` (rule W: a trimmed http(s) URL of at most 500 characters, else empty); no e-mail,
`contact:email`, phone or other tag ever reaches the tiles. A way or relation becomes one point, the centre
of its bounding box (an approximation; it can lie outside a concave building). `tippecanoe -y` repeats
the allowlist. `MAXZOOM` defaults to 12 in both scripts, must be an
integer 0..16 (both check it) and becomes `-z`. The points are built with `--drop-densest-as-needed`:
where a tile would exceed tippecanoe's size or feature limit the densest points are thinned at every zoom,
the maximum included, so a dense city can lose pins even at `MAXZOOM`; no flag exempts the maximum zoom, so
spot-check pin counts in the biggest cities after a build. Geofabrik extracts are downloaded to `<file>.part`
and moved into place on success; one older than 7 days is downloaded again unless `KEEP_INPUTS=1`. A closed
way can be exported twice by osmium (as a line and as an area); the points step keeps one point per OSM
object (area id `a<k>`: way `k/2` for even k, relation `(k-1)/2` for odd k). A name containing `@` drops the
place and a website with user or password is left empty. The basemap bbox
`5.85,45.8,15.05,55.1` is the smallest box covering Switzerland and Germany; the overview bbox
`1.5,43,19.5,57.5` is `MAX_BOUNDS` of `static/js/map.js` (`OVERVIEW=1` sets it, the default `MAXZOOM` 6
and the default output `overview.pmtiles`).

**Cadence.** Rebuild all three monthly (basemap and overview together, from one build date) (Geofabrik extracts are daily; a monthly run is enough for a pin map)
and replace the files in the bucket. Replacing a file while visitors read it can give a mismatch between
header and body for a request in flight; upload under the same key last, and keep the old object
cache-lifetime short (for example `Cache-Control: public, max-age=3600`).

**Production (mj-server).** The tiles are not in a bucket: Caddy serves `/persist/plant-plate-tiles` under
`https://plant-plate.org/tiles` (same origin as the app, so no CORS; no `encode`, so `Range` gives `206`;
`Cache-Control: public, max-age=3600`), and `TILES_BASE_URL=https://plant-plate.org/tiles`. A systemd timer
in the `mj-server` repo (`modules/plant-plate.nix`) rebuilds all three files monthly on the server: it
resolves one Protomaps build date, builds the basemap and (`OVERVIEW=1`) the overview from it, the points with `scripts/build-places-pmtiles.sh` and
`PLACES_GEOJSON_CMD` running `com.plantplate.tools.PlacesGeoJsonKt` from the pinned app image, then moves
each finished file into place (same filesystem, so the replace is atomic), the overview first. A failed build
leaves the old files. On deploy, `plant-plate-tiles-overview.service` builds `overview.pmtiles` once if it is
missing (about 3 MB, a minute), so a deploy of a style that reads it needs no manual step; check with
`systemctl status plant-plate-tiles-overview.service`. Check with `systemctl status plant-plate-tiles.service` and `journalctl -u plant-plate-tiles`; start
one by hand with `systemctl start plant-plate-tiles.service`. The sections below describe a separate
bucket and apply only if the tiles move there.

**Upload (bucket).**

```bash
aws s3 cp build/basemap.pmtiles s3://BUCKET/PREFIX/basemap.pmtiles --content-type application/octet-stream
aws s3 cp build/overview.pmtiles s3://BUCKET/PREFIX/overview.pmtiles --content-type application/octet-stream
aws s3 cp build/places/places.pmtiles s3://BUCKET/PREFIX/places.pmtiles --content-type application/octet-stream
```

`TILES_BASE_URL` is `https://<tile host>/PREFIX` (https, port 443). Use a bucket in an EU or CH region
(for example Exoscale `ch-gva-2` or an AWS EU region) and mention the host on `/privacy` (done by the app
from `TILES_BASE_URL`).

**CORS** on the bucket (replace the origin with `PUBLIC_BASE_URL`'s origin; no wildcard):

```json
[
  {
    "AllowedOrigins": ["https://plant-plate.org"],
    "AllowedMethods": ["GET", "HEAD"],
    "AllowedHeaders": ["Range", "If-Match"],
    "ExposeHeaders": ["Content-Length", "Content-Range", "ETag"],
    "MaxAgeSeconds": 3600
  }
]
```

**Range requests and CDNs.** The browser reads PMTiles with HTTP `Range` requests and sends `If-Match` with
the file's ETag. A CDN in front must pass `Range` through (or cache by range), return `206 Partial
Content` with `Content-Range`, keep the ETag stable and not compress the body. Test with
`curl -H 'Range: bytes=0-16383' -i https://<tile host>/PREFIX/basemap.pmtiles` (expect `206`, a
`Content-Range` header and the CORS headers when `Origin` is sent).

### Measured sizes and zoom range

Spike gate P2-0: the first-load bytes and the zoom range were agreed with the owner on 2026-12-17:
`MAXZOOM=12`, the default of both scripts.

Measured 2026-12-17 with the two scripts (basemap from the Protomaps build `20261216`, places from the
Geofabrik extracts of that day, 202,796 features). First-load bytes are not a browser measurement: the
app needs `TILES_BASE_URL` on https port 443, so they were computed by reading the files with the PMTiles
library for the tiles the initial view loads (desktop 1280x720: four z5 tiles; phone 390x500: one z4
tile), gzip as on the wire, plus the gzip size of the static map assets (about 481 KB since the MapLibre 6
migration, was about 399 KB with 5.24.2: MapLibre 305 KB (5.x: 249 KB), worker 150 KB (5.x: 124 KB), pmtiles 8 KB,
css 10 KB, `map.js` 4 KB, `style.json` 4 KB; glyph files, up to about 93 KB, come on top when labels show). The tile bytes do not depend on `MAXZOOM` for the basemap (the initial
view is z4/z5); only the places layer changes, because tippecanoe thins the low zooms harder the higher
`-z` is.

| File | MAXZOOM | File size | Initial tiles, desktop (gzip) | Status |
|---|---|---|---|---|
| `basemap.pmtiles` | 10 | 188.6 MB | 391 KB | measured |
| `basemap.pmtiles` | 12 | 1.04 GB | 391 KB | measured |
| `basemap.pmtiles` | 14 | 4.14 GB | 391 KB | measured |
| `overview.pmtiles` | 6 | 2.6 MB | see below | measured 2027-01-01 |
| `overview.pmtiles` | 8 | 48.0 MB | 414 KB (see below) | measured 2027-01-01 |
| `places.pmtiles` (points) | 10 | 14.9 MB | 104 KB | measured |
| `places.pmtiles` (points) | 12 | 18.7 MB | 20 KB | measured |
| `places.pmtiles` (points) | 14 | 30.9 MB | 4 KB | measured |

Pin density: at `MAXZOOM` the densest tiles (Berlin, Zürich, München, Hamburg centres) hold every source
feature (the counts include tippecanoe's tile buffer), so `--drop-densest-as-needed` thins nothing at the
maximum zoom for 10, 12 or 14. Below the maximum it does: the z5 overview carries about 100 KB of pins at
`MAXZOOM=10`, about 20 KB at 12 and about 4 KB at 14, i.e. a sparser country view the higher the maximum.
Browser measurement (2026-12-17, Chrome, cold cache, MAXZOOM=12 files served by Caddy at
`https://plant-plate.org/tiles`, `PerformanceResourceTiming.transferSize` summed over the landing page `/`):
about 1.24 MB on the wire, in a 2560x1311 window (larger than the 1280x720 model above, so more tiles).
Of that, the HTML is 7 KB, `/tiles` 453 KB (12 range requests, headers included), the map's glyph files
283 KB (six files; more than the 93 KB estimated above), MapLibre, its worker and pmtiles 276 KB (with MapLibre 5.24.2; 6.22.0 is
about 463 KB, not re-measured in a browser), and the
page's own Inter and Space Grotesk fonts 71 KB. A phone-sized window was not measured.
Owner decision (2026-12-17): `MAXZOOM=12`.

Overview (2027-01-01, Protomaps build `20261231`; the basemap of the same build is 1,042,808,247
bytes). `MAXZOOM=8` (336 tiles, 48,037,059 bytes) was measured first. The overview's tiles load wherever the view is, also where
the basemap covers them; at z8 that roughly doubles the basemap bytes of a view. Range bytes served to headless
Chromium until the first idle (header and directories included, tiles gzip as on the wire), overview vs
basemap: 1280x720 without a region hint (z5.6) 414 KB vs 425 KB; 1280x720 with the Swiss start view
(timezone `Europe/Zurich`, z7.4) 1.95 MB vs 1.25 MB; 390x844 190-196 KB vs 154-207 KB. Measured
alternatives: `MAXZOOM=7` loads the same bytes at these views; `MAXZOOM=6` is a 2.6 MB file and 776 KB
at the Swiss start view. JS heap at Zürich z16: about 16-30 MB more with the overview (z8); frame time
while panning unchanged (60 fps in both). Owner decision (2027-01-01): `MAXZOOM=6` for the overview
(+0.78 MB instead of +1.95 MB at the Swiss start view); grey-free at the corners, cities and seams of
check M1/M2 and CH/DE pixel-identical (M3), rechecked with the z6 file.
