# AGENTS.md

Guidance for coding agents working in this repository.

## Layout

| Path | What |
|---|---|
| `src/whiterose/main.clj` | CLI: `serve`, `ingest`, `migrate`, `check-config` |
| `src/whiterose/launcher.clj` | the jar's only AOT namespace (see "Build") |
| `src/whiterose/system.clj` | Integrant components; `resources/config.edn` wires them |
| `src/whiterose/config.clj`, `secret.clj` | Aero config, `#env`, `#secret`, checks |
| `src/whiterose/ingest.clj` | one ingest run: snapshot, attribution, fetch, backfill, prune |
| `src/whiterose/pihole/`, `deco/` | read-only clients (Deco: RSA/AES protocol in `deco/crypto.clj`) |
| `src/whiterose/read_context.clj` | the read context every view read takes: database, zone, now, merges in force, `?qtype=` filter, when records begin |
| `src/whiterose/store/` | SQLite access, one namespace per table group; `store/sql.clj` the row maps and `?` lists they share |
| `src/whiterose/store/lookups.clj` | the lookup log: inserts, re-attribution, the counts kept with it, pruning, raw-log reads |
| `src/whiterose/store/counts.clj` | the views' reads: bars, totals, busiest minutes from the count tables or a target's raw log; domain lists, first sightings, hours |
| `src/whiterose/store/target.clj` | the pivot's own reads of a domain or company: days, first and last lookups |
| `src/whiterose/store/retries.clj` | retries counted per minute (`minute_retry_count`) and read back |
| `src/whiterose/store/qtype_sql.clj` | the `?qtype=` filter as SQL pieces every read builds on (pure) |
| `src/whiterose/time.clj` | epoch seconds in the zone: the clock, local days, the short time formats (pure but the clock) |
| `src/whiterose/view_range.clj` | URL → view and links; every query parameter described once in `url-params` (pure) |
| `src/whiterose/period.clj` | calendar days, weeks and months: bounds, previous and next, whole days of a window (pure) |
| `src/whiterose/axis.clj` | a chart's time axis ticks and its window's heading (pure) |
| `src/whiterose/device_series.clj`, `device_tags.clj` | per-device bars by verdict; tags and the tag filter (pure) |
| `src/whiterose/silent_devices.clj` | devices online in the window with no lookup in it |
| `src/whiterose/unusual_hours.clj` | per-device usual hours of the day, and busy hours it is usually quiet in |
| `src/whiterose/retry_bursts.clj` | minutes a device kept asking again (answers probably not reaching it) |
| `src/whiterose/domain_summary.clj` | a device's domain lists: blocked and allowed, busiest first, with totals (pure) |
| `src/whiterose/first_seen.clj` | domains, TrackerDB companies and devices first seen in the window |
| `src/whiterose/domain_devices.clj` | the pivot: devices that reach a domain or company, first and last seen |
| `src/whiterose/source_status.clj` | whether the last run reached Pi-hole and the Deco, and why not (pure) |
| `src/whiterose/device_merges.clj` | MACs merged into one device, as intervals; chains flattened (pure) |
| `src/whiterose/card_order.clj` | the `?sort=` order of the cards: busiest first, by name or by address (pure) |
| `src/whiterose/query_types.clj` | the `?qtype=-PTR` filter: names only, PTR lookups hidden (pure) |
| `src/whiterose/device_names.clj` | the names-by-MAC file, re-read on every ingest run (pure parse) |
| `src/whiterose/trace_marks.clj` | the `data-*` format of a trace's marks, as `js/chart/marks.js` reads them (pure) |
| `src/whiterose/presence.clj` | whether each device is online now, offline or unknown, from the last run (pure) |
| `src/whiterose/web/` | Pedestal routes, handlers, Hiccup pages, CSP, password sign-in; `web/response.clj` the HTML, JSON, redirect and SSE responses |
| `src/whiterose/web/card_features.clj` | the card features as data (presence, you, firsts, unusual hours, retry bursts, home-network lookups, tags, reach, hidden): what each adds to the devices, its flag, and what the card draws for it |
| `src/whiterose/web/ui.clj` | the page's building blocks: hints, icons, view links, segmented switches, tag pills, numbers and spans in words |
| `src/whiterose/web/pages.clj` | the `#view` region put together, and the entry points the handlers call |
| `src/whiterose/web/pages/` | one namespace per section: `layout` (head, header, footer, sign-in), `status` (freshness line), `toolbar`, `tag_bar`, `pivot`, `card` (a device row, and what each card feature draws), `breakdown` (its domains panel), `silent` |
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
  (`whiterose.read-context/build`) and every view read takes it first, as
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
  `navigate.js` enhances them. The URL holds the whole view state.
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
