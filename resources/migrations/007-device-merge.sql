-- Device merges entered by hand (`whiterose merge`): from valid_from (until
-- valid_to, NULL while open) the lookups of `mac` are those of the device
-- `into_mac`, e.g. a phone's rotated private Wi-Fi address
-- (`whiterose.device-merges`). Applied when reading: lookups and counts keep
-- the MAC that made them. Undone by closing the interval
-- (`whiterose unmerge`); one closed at its start never applied.
CREATE TABLE device_merge (
  id          INTEGER PRIMARY KEY,
  mac         TEXT NOT NULL,
  into_mac    TEXT NOT NULL CHECK (into_mac <> mac),
  valid_from  REAL NOT NULL,
  valid_to    REAL CHECK (valid_to IS NULL OR valid_to >= valid_from),
  recorded_at REAL NOT NULL
);
CREATE INDEX device_merge_mac ON device_merge (mac, valid_from);
