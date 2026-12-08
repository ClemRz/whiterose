-- Lookups that were retries, per device per minute: a device asked the same
-- name and type again, after a wait longer than the one before
-- (`whiterose.store.lookups/retry-sql`), as a resolver does when its answers
-- do not arrive. Rows only where there are any; `retried_ptr` counts the PTR
-- ones apart, so a view hiding PTR lookups (`?qtype=-PTR`) can take them
-- away. Derived from the raw log, kept forever like minute_count:
-- `insert!` and `reattribute!` recount the minutes their lookups can touch
-- (`recount-retries!`), and `backfill-retries!` fills it from the raw log
-- right after this file.
CREATE TABLE minute_retry_count (
  device      TEXT    NOT NULL,
  minute      INTEGER NOT NULL,
  retried     INTEGER NOT NULL,
  retried_ptr INTEGER NOT NULL,
  PRIMARY KEY (device, minute)
) WITHOUT ROWID;
CREATE INDEX minute_retry_count_minute ON minute_retry_count (minute);
