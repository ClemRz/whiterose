# AGENTS.md

Guidance for coding agents working in this repository.

## Layout

| Path | What |
|---|---|
| `src/whiterose/main.clj` | CLI: `serve`, `ingest`, `migrate`, `check-config` |
| `src/whiterose/launcher.clj` | the jar's only AOT namespace (see "Build") |
| `src/whiterose/system.clj` | Integrant components; `resources/config.edn` wires them |
| `src/whiterose/config.clj`, `config/secret.clj` | Aero config, `#env`, `#secret`, checks |
| `src/whiterose/time.clj`, `time/period.clj` | epoch seconds in the zone: the clock, local days, short time formats; calendar days, weeks and months (pure but the clock) |
| `src/whiterose/source/` | what whiterose reads from: `pihole/` and `deco/` read-only clients (Deco: RSA/AES protocol in `deco/crypto.clj`), `trackerdb` (download), `status` (whether the last run reached Pi-hole and the Deco, and why not; pure) |
| `src/whiterose/ingest.clj` | one ingest run as named steps: snapshot, attribution, fetch, backfill, prune |
| `src/whiterose/ingest/` | `schedule` (the background thread and Fetch now), `device-names` (the names-by-MAC file, re-read on every run; pure parse) |
| `src/whiterose/db/` | the SQLite connection and the migrations list |
| `src/whiterose/store/` | SQLite access, one namespace per table group; `sql` the row maps and `?` lists they share |
| `src/whiterose/store/lookups.clj` | the lookup log: inserts, re-attribution, the counts kept with it, pruning, raw-log reads |
| `src/whiterose/store/counts.clj` | the views' reads: bars, totals, busiest minutes from the count tables or a target's raw log; domain lists, first sightings, hours |
| `src/whiterose/store/target.clj` | the pivot's own reads of a domain or company: days, first and last lookups |
| `src/whiterose/store/retries.clj` | retries counted per minute (`minute_retry_count`) and read back |
| `src/whiterose/store/qtype_sql.clj` | the `?qtype=` filter as SQL pieces every read builds on (pure) |
| `src/whiterose/device/` | a device and its card: `mac`, `merges` (MACs merged into one device, as intervals; pure), `series` (per-device bars by verdict), `tags` (tags and the tag filter; pure), `presence` (online now, offline or unknown; pure) |
| `src/whiterose/domain/` | a domain: `info` (what it is for, `/domain-info`), `summary` (a device's domain lists; pure), `pivot` (the devices that reach a domain or company, first and last seen) |
| `src/whiterose/signal/` | what is worth a look in a window: `picks` (red-pen picks), `unusual-hours`, `retry-bursts` (answers probably not reaching a device), `first-seen`, `silent-devices`, `lan-lookups` (home devices looked up) |
| `src/whiterose/view/` | the view: `range` (URL → view and links, every query parameter described once in `url-params`), `axis` (ticks, window heading), `query-types` (`?qtype=-PTR`), `card-order` (`?sort=`), `card-groups` (`?group=`), `read-context` (what every view read takes: database, zone, now, merges, filter, when records begin), `trace-marks` (the `data-*` format `js/chart/marks.js` reads); pure but `read-context` |
| `src/whiterose/web/` | Pedestal routes, handlers, CSP, password sign-in; `response` the HTML, JSON, redirect and SSE responses |
| `src/whiterose/web/card_features.clj` | the card features as data (presence, you, firsts, unusual hours, retry bursts, home-network lookups, tags, reach, hidden): what each adds to the devices, its flag, and what the card draws for it |
| `src/whiterose/web/ui.clj` | the page's building blocks: hints, icons, view links, segmented switches, tag pills, numbers and spans in words |
| `src/whiterose/web/pages.clj`, `web/pages/` | the `#view` region and the handlers' entry points; one namespace per section: `layout`, `status`, `toolbar`, `tag_bar`, `pivot`, `card`, `breakdown`, `silent` |
| `test/whiterose/` | mirrors `src/`: `foo/bar.clj` is tested in `foo/bar_test.clj` |
| `resources/public/js/` | `<wr-chart>` element (`chart.js`, its parts in `chart/`) and navigation (no build step) |
| `resources/migrations/` | SQL migrations, never edited once released |
| `deploy/` | systemd unit, installer, Pi env template |

## Rules

- **Read-only toward Pi-hole and the Deco.** Never add a call that changes them.
- **Secrets** come only from `#secret` in `config.edn` and stay `Secret`s
  until the request that needs them (`secret/reveal`). Never log, print or put
  a revealed value in `ex-info` data. Error messages name variables, not values.
- **Time first.** The lookup log is append-only; changing facts are intervals
  (`valid_from` / `valid_to`). Do not update facts in place.
- **Merged MACs** (`device_merge`) apply when reading, never by rewriting
  rows: a read that groups or filters by device names it through
  `whiterose.store.merges/device-sql` or `match-sql`, with the `:intervals`
  of the read context.
- **One read context per request.** `render-view` builds it once
  (`whiterose.view.read-context/build`) and every view read takes it first, as
  `rc`, in place of `ds`, the zone, the merges and the query-type filter.
  A new cross-cutting filter is a key of it, not a new argument. Pure
  functions keep plain arguments; ingest and migrations, which are not
  views, keep theirs.
- **A card feature** (what a device's card shows besides its trace) is
  one entry of `whiterose.web.card-features/features`: the lists it runs
  on, its `:read` and `:enrich`, its flag, and its `:mark`, `:line`,
  `:pill`, `:note`, `:trace-text` or `:trace-attrs` (drawn by fns in
  `web/pages/card.clj`), in drawing order. Add one there, with its own
  namespace for what it computes, its CSS and its test; `render-view`,
  the card, the silent devices and the tag bar's flags read the list.
- **Schema changes** are new files in `resources/migrations/` listed in
  `whiterose.db.migrations/migrations`.
- **The page works without JavaScript.** Controls are links or GET forms;
  `navigate.js` enhances them. The URL holds the whole view state. One
  exception: ordering and filtering the open device's domain lists
  (`js/domain-lists.js`) lives in the page only; without JavaScript its
  control is hidden and the lists stay as listed.
- **CSP**: no inline scripts or styles. Scripts carry the request nonce;
  styles live in `app.css` (or a constructable stylesheet in a shadow root).
- **Memory budget**: the service runs in ~270 MB on a 1 GB Pi beside Pi-hole.
  Stream Pi-hole pages; do not hold a whole range in memory.

## Style

Follow the Clojure conventions of the code around you: threading macros over
nesting, plain maps, `ex-info` with data, specs (`s/fdef`) on pure functions
(instrumented in tests), names that say what a namespace does (no `utils`).

## Build and test

- `make test` (offline), `make lint`, `make uberjar`.
- Only `whiterose.launcher` is AOT-compiled; libraries compile on the target
  JVM. Some decide at compile time what the JVM supports (http-kit picks
  virtual threads when compiled on Java 21+), so a fully AOT jar built on a
  new JDK fails on the Pi's Java 17.
- CI runs on Java 17 and 21.

## Git

Do not commit or push unless asked.
