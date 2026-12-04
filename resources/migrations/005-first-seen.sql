-- First sightings: the first time a device looked up a domain or reached a
-- TrackerDB company (`whiterose.first-seen`).
--
--  * The daily counts by device and domain: the first day a device looked a
--    domain up is a seek, and the counts are kept forever.
--  * domain_company: the TrackerDB company of each stored domain TrackerDB
--    lists. Reference data, like TrackerDB: rebuilt whole when another release
--    is imported, extended with the domains stored since
--    (`whiterose.store.domain-companies/refresh!`).

CREATE INDEX daily_domain_count_device_domain ON daily_domain_count (device, domain_id, day);

CREATE TABLE domain_company (
  domain_id INTEGER PRIMARY KEY REFERENCES domain (id),
  company   TEXT    NOT NULL                   -- a tracker_org id
);
CREATE INDEX domain_company_company ON domain_company (company);
