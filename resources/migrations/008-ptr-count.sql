-- PTR lookups (address to name, and DNS service discovery) counted apart,
-- so a view can hide them (`?qtype=-PTR`, `whiterose.query-types`): the
-- same counts as minute_count, hour_count and daily_domain_count, of the
-- PTR lookups only, with rows only where there are any. A filtered read
-- subtracts them from the counts. `insert!` and `reattribute!` change them
-- with the same deltas.
--
-- Backfilled from the raw log here; the daily rows need the configured time
-- zone, so `whiterose.store.lookups/backfill-ptr-days!` writes them right
-- after this file. Lookups already pruned cannot be told apart: ingest_state
-- `ptr-counted-from` is when these counts begin, 0 when the raw log reaches
-- back to the first count (nothing was pruned).
CREATE TABLE minute_ptr_count (
  device  TEXT    NOT NULL,
  minute  INTEGER NOT NULL,
  allowed INTEGER NOT NULL DEFAULT 0,
  blocked INTEGER NOT NULL DEFAULT 0,
  other   INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (device, minute)
) WITHOUT ROWID;
CREATE INDEX minute_ptr_count_minute ON minute_ptr_count (minute);

CREATE TABLE hour_ptr_count (
  device  TEXT    NOT NULL,
  hour    INTEGER NOT NULL,
  allowed INTEGER NOT NULL DEFAULT 0,
  blocked INTEGER NOT NULL DEFAULT 0,
  other   INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (device, hour)
) WITHOUT ROWID;
CREATE INDEX hour_ptr_count_hour ON hour_ptr_count (hour);

CREATE TABLE daily_domain_ptr_count (
  day       TEXT    NOT NULL,
  device    TEXT    NOT NULL,
  domain_id INTEGER NOT NULL REFERENCES domain (id),
  allowed   INTEGER NOT NULL DEFAULT 0,
  blocked   INTEGER NOT NULL DEFAULT 0,
  other     INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (day, device, domain_id)
) WITHOUT ROWID;

INSERT INTO minute_ptr_count (device, minute, allowed, blocked, other)
SELECT device, CAST(at / 60 AS INTEGER),
       SUM(verdict = 'allowed'), SUM(verdict = 'blocked'), SUM(verdict = 'other')
FROM lookup
WHERE qtype = 'PTR'
GROUP BY device, CAST(at / 60 AS INTEGER);

INSERT INTO hour_ptr_count (device, hour, allowed, blocked, other)
SELECT device, minute / 60, SUM(allowed), SUM(blocked), SUM(other)
FROM minute_ptr_count
GROUP BY device, minute / 60;

INSERT INTO ingest_state (key, value)
SELECT 'ptr-counted-from',
       CASE
         WHEN (SELECT MIN(at) FROM lookup) IS NULL
           THEN coalesce((SELECT (MAX(minute) + 1) * 60 FROM minute_count), 0)
         WHEN (SELECT MIN(at) FROM lookup) < (SELECT (MIN(minute) + 1) * 60 FROM minute_count)
           THEN 0
         ELSE (SELECT MIN(at) FROM lookup)
       END;
