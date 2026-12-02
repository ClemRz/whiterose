-- whiterose schema, version 1.
--
-- Time is a first-class dimension: nothing is updated in place except the
-- end of an interval and running counts.
--
--  * lookup      the DNS lookup log, append-only, one row per Pi-hole query.
--                Rows older than the raw retention are deleted; the counts
--                below are not.
--  * ip_lease    which device (MAC) held an IP address, as intervals.
--  * device_name what a device was called, as intervals.
--  * minute_count / daily_domain_count  counts kept forever.
--
-- Times are epoch seconds (REAL for lookups, which carry sub-second precision).

CREATE TABLE domain (
  id   INTEGER PRIMARY KEY,
  name TEXT NOT NULL UNIQUE
);

CREATE TABLE lookup (
  id        INTEGER PRIMARY KEY,               -- the Pi-hole query id
  at        REAL    NOT NULL,                  -- when the lookup happened
  client_ip TEXT    NOT NULL,
  device    TEXT    NOT NULL,                  -- a MAC, or 'ip:<address>' when unresolved
  domain_id INTEGER NOT NULL REFERENCES domain (id),
  qtype     TEXT,                              -- A, AAAA, HTTPS, PTR...
  status    TEXT    NOT NULL,                  -- Pi-hole's status: GRAVITY, FORWARDED, CACHE...
  verdict   TEXT    NOT NULL CHECK (verdict IN ('allowed', 'blocked', 'other'))
);
CREATE INDEX lookup_at        ON lookup (at);
CREATE INDEX lookup_device_at ON lookup (device, at);
CREATE INDEX lookup_domain_at ON lookup (domain_id, at);

CREATE TABLE minute_count (
  device  TEXT    NOT NULL,
  minute  INTEGER NOT NULL,                    -- epoch seconds / 60
  allowed INTEGER NOT NULL DEFAULT 0,
  blocked INTEGER NOT NULL DEFAULT 0,
  other   INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (device, minute)
) WITHOUT ROWID;
CREATE INDEX minute_count_minute ON minute_count (minute);

CREATE TABLE daily_domain_count (
  day       TEXT    NOT NULL,                  -- ISO date in the configured time zone
  device    TEXT    NOT NULL,
  domain_id INTEGER NOT NULL REFERENCES domain (id),
  allowed   INTEGER NOT NULL DEFAULT 0,
  blocked   INTEGER NOT NULL DEFAULT 0,
  other     INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (day, device, domain_id)
) WITHOUT ROWID;

CREATE TABLE device (
  mac        TEXT PRIMARY KEY,
  vendor     TEXT,
  first_seen REAL NOT NULL,
  last_seen  REAL NOT NULL
);

CREATE TABLE ip_lease (
  ip         TEXT NOT NULL,
  mac        TEXT NOT NULL,
  source     TEXT NOT NULL CHECK (source IN ('deco', 'pihole')),
  valid_from REAL NOT NULL,
  last_seen  REAL NOT NULL,
  valid_to   REAL,                             -- NULL while the lease is open
  PRIMARY KEY (ip, valid_from)
);
CREATE INDEX ip_lease_open ON ip_lease (ip) WHERE valid_to IS NULL;

CREATE TABLE device_name (
  mac        TEXT NOT NULL,
  name       TEXT NOT NULL,
  source     TEXT NOT NULL CHECK (source IN ('deco', 'user')),
  valid_from REAL NOT NULL,
  valid_to   REAL,
  PRIMARY KEY (mac, valid_from)
);
CREATE INDEX device_name_open ON device_name (mac) WHERE valid_to IS NULL;

-- Ingest progress: the newest and oldest times fetched, the last prune.
CREATE TABLE ingest_state (
  key   TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
