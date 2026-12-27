# Handoff: request basket (several restaurants, one e-mail, one confirm)

Status: design done, nothing implemented. Branch `claude/contact-fallback-20261225124251` (two small UX commits on top of `main`). Read `CLAUDE.md` first; it is authoritative for privacy and test rules.

## Why

A naive-user walkthrough showed the hurdle for "contact many restaurants": each restaurant costs a pick, an e-mail entry, a language click, one confirm mail and one confirm click, and the confirm mails are indistinguishable. Four or more unconfirmed requests per address are silently refused (`MAX_UNCONFIRMED_PER_ADDRESS`).

## Decisions (made by the product owner, do not re-litigate)

- The basket lives in the browser's **localStorage** (`suggest.js`): an opt-in "Add to list" on the pick result, a visible list with remove and "Empty list", then one form (e-mail, the two consents, language only where needed). No cookie, no server-side basket. `/privacy` must name what is stored (per item: OSM ref, name, lookup id, added time; never an address) and how to clear it. Clear the list after the "check your inbox" view.
- **One confirm mail, one link.** The confirm page (`GET /request/confirm/{token}`) lists every restaurant name with its count and has one "Confirm all" POST button. The mail text stays restaurant-name-free (confirm templates unchanged).
- At most **10 restaurants per basket**. Each restaurant stays one `request` row (dedupe by `visitor_hash`, public count, per-restaurant throttle and caps, `skipAnswered` unchanged). A basket of one behaves exactly as today.
- Caps: a basket is **one** slot for `MAX_UNCONFIRMED_PER_ADDRESS` and **one** for `VISITOR_MAIL_DAILY_CAP` (one confirm mail); `DAILY_QUEUE_CAP` counts N at confirm. Notify mails stay one per restaurant.

## Design (from the architect pass; line numbers as of this branch)

**Pick to item.** Store the **lookup id** `/lookup` already returns (plus ref and name for display), not a ref re-resolved at submit (that would run up to 10 scrapes in one request, bypass the lookup rate limits and double-charge `LOOKUP_GLOBAL_PER_HOUR`). The intake view (`plugins/Lookup.kt` ~119-132) gets an "Add to list" button. Lookup ids die after 15 min or a restart (`discovery/PendingLookups.kt:44-86`); the client refreshes a dead item by re-running `/lookup` for that item only. `PendingMatch` (`PendingLookups.kt:15-25`) gets a `languageHint` field so the basket form asks for a language only when some item has no hint; each item uses its own hint.

**Schema v6** (`db/Database.kt:42` `SCHEMA_VERSION` 5 to 6; `Request.sq`). Add nullable `basket_hash TEXT` at the end of the `request` CREATE; add an ordered ALTER list for `request` in `ensureSchema` (`Database.kt:79-122`) guarded by `PRAGMA table_info(request)`, run before `Schema.create`, same pattern as `addedColumns`; `CREATE INDEX IF NOT EXISTS request_basket_hash ON request(basket_hash)` in `Schema.create`; `user_version` still set last; no backfill; the v4 backfill must not re-run.

**Lead-row model.** The first row of a basket (the lead) keeps today's `confirm_hash`, `confirm_token_enc`, `rate_hash` and its one confirm outbox row, and gets `basket_hash = confirm_hash`. Members carry only `basket_hash` (= the lead's `confirm_hash`); `confirm_hash`, `confirm_token_enc`, `rate_hash` are NULL; each has its own `email_enc` (AAD bound to its own `visitor_hash`, `RequestRepository.kt:139`), the consents and the lead's `expires_at`. A single item writes exactly today's row with `basket_hash` NULL. `request.confirm_hash` is UNIQUE (`Request.sq:22`) and the confirm outbox row is unique per `(request_id, kind)` (`Outbox.sq:9,21`), which is why one token cannot sit on N rows.

**Intake without transactions** (`RequestRepository`): dedupe items by `match.address` first (two refs on one address share a `visitor_hash`). Insert the lead with the unchanged `createUnconfirmed` (`Request.sq:73-94`) plus `basket_hash`; if an item is refused (already confirmed by this visitor), try the next as lead; stop on `CapReached` (`RequestRepository.kt:151-154`). Each member through a new `createBasketMember`: `INSERT ... SELECT ... WHERE EXISTS (lead unconfirmed and unexpired) AND NOT EXISTS (confirmed visitor_hash)`. Last, `enqueueConfirmMail(lead)`. A crash midway is repaired by `reconcileUnconfirmed` (`Outbox.sq:160-166`), which mails the lead; the confirm page lists the rows that exist.

**Caps by construction.** `MAX_UNCONFIRMED_PER_ADDRESS` counts `rate_hash` rows (`Request.sq:89-92`), so only the lead counts. The creation count for `VISITOR_MAIL_DAILY_CAP` uses `confirm_hash IS NOT NULL` (`Request.sq:85-88`), so a basket counts once. `DAILY_QUEUE_CAP` counts confirmed rows, so N.

**Confirm-all.** Do NOT use one multi-row UPDATE (the cap subquery is evaluated once, so a basket could overshoot by up to 9, and one racing duplicate hits the unique index `request_visitor_hash_confirmed` (`Request.sq:28`) and aborts every row). Instead `selectBasket(:h)` returns ids `WHERE confirm_hash = :h OR basket_hash = :h`, then `confirmById(:id, :h)` (predicates from `Request.sq:136-142`) runs per row, each catching its own constraint error as `Duplicate`; then `completeConfirmed` (`RequestRepository.kt:195`) for every confirmed row. A repeat POST finishes rows a crash left; `reconcileConfirmed` covers a crash after the confirms. If the cap is hit partway show "k of N confirmed, the link stays valid until it expires". Outcome labels `partial`, `confirmed` for `request_confirm_total`.

**Must fix in the same commit as the schema change:** `wipeDone` (`Request.sq:186-214`) keys on the row's own confirm outbox row; members have none, so their `email_enc` would live up to `NOTIFY_RETENTION_DAYS` (365). Extend the first EXISTS with `OR EXISTS (SELECT 1 FROM request l JOIN outbox c ON c.request_id = l.id WHERE l.confirm_hash = request.basket_hash AND c.kind = 'confirm' AND c.status IN (...same set...))`. `wipeConfirmTokens` is fine (members have no token). `purgeExpired` removes members via `expires_at`.

**Endpoints.** `POST /request` (`Lookup.kt:185-264`) reads `params.getAll("lookup")`, distinct, max 10 (more: 400). Exactly one id runs today's path byte for byte, including the `invalid()` fragment (`Lookup.kt:205-219`). For N > 1: check language and e-mail, `peek` every id; if any is dead answer 400 with a status fragment carrying `data-vg-expired="<indices>"` (positions only, no ids or names) and spend nothing; else `take` all; apply the imported-place guard (`Lookup.kt:237`) and the `isListed` notify rule (`:249`) per item, dropping refused items silently; answer the one neutral `checkInboxView`. Honeypot, `sameOrigin`, `fragmentSiteAllowed`, `SubmitRateLimit` unchanged. `GET /request/confirm/{token}` (`RequestConfirm.kt:52-62`): `confirmPage` returns a list (`findConfirmPage ... OR basket_hash = :h`), each name with its own `countRequestsByAddress`; button "Confirm all" when N > 1; the form keeps no `action` (`:125`) so the token is never echoed. POST: same origin, same rate limit and headers.

## Conflicts with CLAUDE.md to resolve while implementing

- "`PendingLookups` ... holds no language": now holds `languageHint`; update the line.
- "`VISITOR_MAIL_DAILY_CAP` ... each costs one confirmation mail": a basket counts once (owner confirmed this reading). Update the line.
- "`rate_hash` until confirm or expiry": members never carry one; update the privacy rule.
- Privacy rule "Visitors never get a cookie ... store nothing": localStorage is not a cookie but stores visitor data client-side; update CLAUDE.md, `/privacy`, and add a test that no `Set-Cookie` appears (`VisitorCookieTest` incl. basket POST and confirm GET/POST).
- `suggest.js` bans (`innerHTML`, `eval`, absolute URLs) apply to the basket code too; update its SHA-384 pin in `StaticAssetsTest`; new CSS classes need the `vg-` prefix and an entry in the `StaticAssetsTest` list. Public copy must never say "vegan"; shell text must not contain the banned strings (see CLAUDE.md, e.g. no "estaurant" in page bodies that are asserted whole: use "place" in the UI copy).

## Implementation order

1. Schema v6 + `wipeDone` fix (risk: migration ordering). `MigrationTest`: a v5 file gets the column, `user_version` 6, v4 backfill not re-run.
2. Repository: basket intake, `createBasketMember`, confirm loop (risk: no transactions; use `FailingDriver`).
3. `POST /request` with several `lookup` ids and the confirm page list. This is the smallest valuable slice: several `lookup` fields work without any UI, driven by tests.
4. `suggest.js` basket UI (localStorage, add/remove/empty, refresh dead ids, send ids), copy in DE and EN via `data-vg-*`, `/privacy` and `docs/RUNBOOK.md` text, then pin and asset tests.

## Tests to add or update

New `BasketTest`: N rows, one confirm outbox row, one `rate_hash`; a basket is one unconfirmed slot; dedupe against an earlier confirmed item; address dedupe inside the basket; more than 10 gives 400; a dead id gives 400 with nothing spent; confirm-all confirms N rows and enqueues N restaurant mails; cap hit partway then retry on a later clock day; duplicate member via a pre-confirm; `FailingDriver` crash between member inserts and during confirm, then repeat or reconcile; `wipeDone` clears member `email_enc`; `purgeExpired` removes members. Update `PrivacyLogTest` (two-item basket with the sentinel `zq9visitor+tag@zq9sentinel.ch`), `VisitorCookieTest`, `NoVeganOnPublicPagesTest` (new states), `StaticAssetsTest`, add `TestModule.requestBasket(lookupIds, ...)`. Single-item tests must stay green unchanged: that is the regression gate. `./gradlew test` must pass.

## Already done on this branch (do not redo)

- Picked place's name no longer hidden (`.vg-picked h1` CSS), retry button on a failed pick, landing mail preview with sample values, "Ask about another place" on success pages, a hint on the check-inbox page that open requests per address are limited, phone nav on one line, rejected-address reasons, counter label "no reply after 30+ days".

## Not in scope

Pre-filling the e-mail address (would store the address), a "stop writing" option on the upload page (needs semantics), brand consistency (the mail brand comes from `INITIATIVE_NAME`; set it to `plant-plate.org` in deployment).

## Verifying in a browser without Overpass

The sandbox cannot reach Overpass, so `POST /lookup` fails with `DiscoveryException`. For a manual walkthrough use a throwaway entry point in `src/test/kotlin` (not committed) that calls `module(config, placeSource = <fake>)`, where the fake `PlaceSource.findById/findDetails` return `OsmPlace("node/<ref.id>", "Beizli <id>", "https://beizli-<id>.ch/", "info@beizli-<id>.ch", ...)` (use `ref.id`, `OsmRef.toString()` is redacted; avoid `.example` domains, they are junk-filtered), plus a small SMTP sink on 127.0.0.1:2525 (`SMTP_SECURITY=none`) that writes each mail to a file so confirm links can be followed. Real Photon suggestions still work. Raise `RATE_LIMIT_PER_HOUR`, `LOOKUP_RATE_LIMIT_PER_HOUR`, `LOOKUP_NET_RATE_LIMIT_PER_HOUR` for the walkthrough. Do not use `pkill -f` patterns that match your own command line.
