-- Leases entered by hand (`whiterose lease`): who held an IP before whiterose
-- observed it, e.g. recovered from the traffic's domains after a backfill.
-- SQLite cannot change a CHECK, so the table is rebuilt.

CREATE TABLE ip_lease_new (
  ip         TEXT NOT NULL,
  mac        TEXT NOT NULL,
  source     TEXT NOT NULL CHECK (source IN ('deco', 'pihole', 'user')),
  valid_from REAL NOT NULL,
  last_seen  REAL NOT NULL,
  valid_to   REAL,                             -- NULL while the lease is open
  PRIMARY KEY (ip, valid_from)
);

INSERT INTO ip_lease_new (ip, mac, source, valid_from, last_seen, valid_to)
SELECT ip, mac, source, valid_from, last_seen, valid_to FROM ip_lease;

DROP TABLE ip_lease;

ALTER TABLE ip_lease_new RENAME TO ip_lease;

CREATE INDEX ip_lease_open ON ip_lease (ip) WHERE valid_to IS NULL;
