-- Lookups per device per hour (epoch seconds / 3600), kept forever like
-- minute_count, of which it is the rollup: a week or a month view reads
-- about 170 or 750 rows per device instead of 10,000 or 45,000 minutes
-- (`whiterose.store.lookups/bar-counts`). `insert!` and `reattribute!`
-- change both with the same deltas.
CREATE TABLE hour_count (
  device  TEXT    NOT NULL,
  hour    INTEGER NOT NULL,
  allowed INTEGER NOT NULL DEFAULT 0,
  blocked INTEGER NOT NULL DEFAULT 0,
  other   INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (device, hour)
) WITHOUT ROWID;
CREATE INDEX hour_count_hour ON hour_count (hour);

INSERT INTO hour_count (device, hour, allowed, blocked, other)
SELECT device, minute / 60, SUM(allowed), SUM(blocked), SUM(other)
FROM minute_count
GROUP BY device, minute / 60;
