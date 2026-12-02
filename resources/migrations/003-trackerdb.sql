-- Ghostery's TrackerDB (https://github.com/ghostery/trackerdb, CC BY-NC-SA
-- 4.0): which service and company a domain belongs to, and its category.
-- Reference data, not history: each import replaces it whole, in one
-- transaction, and tracker_import says which release is loaded.
CREATE TABLE tracker_category (
  id          TEXT PRIMARY KEY,
  name        TEXT NOT NULL,
  description TEXT
) WITHOUT ROWID;

CREATE TABLE tracker_org (
  id          TEXT PRIMARY KEY,
  name        TEXT NOT NULL,
  description TEXT,
  website_url TEXT,
  country     TEXT
) WITHOUT ROWID;

CREATE TABLE tracker_pattern (
  id           TEXT PRIMARY KEY,
  name         TEXT NOT NULL,
  category     TEXT,
  organization TEXT,
  website_url  TEXT
) WITHOUT ROWID;

-- A domain and every subdomain of it belong to the pattern.
CREATE TABLE tracker_domain (
  domain  TEXT PRIMARY KEY,
  pattern TEXT NOT NULL
) WITHOUT ROWID;

CREATE TABLE tracker_import (
  id          INTEGER PRIMARY KEY CHECK (id = 1),
  source_url  TEXT NOT NULL,
  imported_at REAL NOT NULL,
  domains     INTEGER NOT NULL
);
