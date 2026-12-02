-- What the Deco says about a device over time: the Wi-Fi network it uses, its
-- parental-control group, the Deco unit it is connected to, whether it is
-- isolated. One interval per value; valid_to NULL is the current value, which
-- stays open while the device is offline (its last known value).
CREATE TABLE device_attr (
  mac        TEXT NOT NULL,
  attr       TEXT NOT NULL,              -- network | group | deco | isolated
  value      TEXT NOT NULL,
  valid_from REAL NOT NULL,
  last_seen  REAL NOT NULL,
  valid_to   REAL,
  PRIMARY KEY (mac, attr, valid_from)
);

CREATE INDEX device_attr_open ON device_attr (mac, attr) WHERE valid_to IS NULL;
