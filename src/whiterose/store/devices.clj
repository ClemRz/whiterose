(ns whiterose.store.devices
  "Devices (by MAC) and their names over time."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(def ^:private as-maps {:builder-fn rs/as-unqualified-lower-maps})

(defn seen!
  "Record that device `mac` was seen at `at`, with `vendor` when known."
  [tx {:keys [mac vendor at]}]
  (jdbc/execute! tx ["INSERT INTO device (mac, vendor, first_seen, last_seen) VALUES (?, ?, ?, ?)
                      ON CONFLICT (mac) DO UPDATE SET
                        vendor    = COALESCE(NULLIF(excluded.vendor, ''), device.vendor),
                        last_seen = MAX(device.last_seen, excluded.last_seen),
                        first_seen = MIN(device.first_seen, excluded.first_seen)"
                     mac vendor at at]))

(defn current-name
  [ds mac]
  (jdbc/execute-one! ds ["SELECT name, source, valid_from FROM device_name
                          WHERE mac = ? AND valid_to IS NULL" mac]
                     as-maps))

(defn named!
  "Record that device `mac` was called `name` at `at`, by `source` (:deco or
  :user). A name set by the user is never replaced by a Deco name. Returns
  :unchanged, :named or :renamed."
  [tx {:keys [mac name source at]}]
  (let [current (current-name tx mac)]
    (cond
      (= name (:name current))                         :unchanged
      (and (= :deco source) (= "user" (:source current))) :unchanged
      :else
      (do (when current
            (jdbc/execute! tx ["UPDATE device_name SET valid_to = ? WHERE mac = ? AND valid_to IS NULL" at mac]))
          (jdbc/execute! tx ["INSERT INTO device_name (mac, name, source, valid_from) VALUES (?, ?, ?, ?)"
                             mac name (clojure.core/name source) at])
          (if current :renamed :named)))))

(defn unname-users-except!
  "Close, at `at`, the names set by the user for devices not in `keep` (a set
  of MACs): their name is no longer configured, so the Deco's applies again.
  Returns the MACs whose name was closed."
  [tx keep at]
  (let [macs (->> (jdbc/execute! tx ["SELECT mac FROM device_name WHERE source = 'user' AND valid_to IS NULL"]
                                 as-maps)
                  (map :mac)
                  (remove (set keep)))]
    (doseq [m macs]
      (jdbc/execute! tx ["UPDATE device_name SET valid_to = ? WHERE mac = ? AND valid_to IS NULL" at m]))
    (vec macs)))

(defn first-seen-between
  "{mac first-seen} for the devices first seen in [from, to)."
  [ds from to]
  (->> (jdbc/execute! ds ["SELECT mac, first_seen FROM device WHERE first_seen >= ? AND first_seen < ?" from to]
                      as-maps)
       (into {} (map (juxt :mac :first_seen)))))

(defn first-seen-of
  "{mac first-seen} for those of `macs` whiterose has seen."
  [ds macs]
  (if (empty? macs)
    {}
    (->> (jdbc/execute! ds (into [(str "SELECT mac, first_seen FROM device WHERE mac IN ("
                                       (str/join "," (repeat (count macs) "?")) ")")]
                                 macs)
                        as-maps)
         (into {} (map (juxt :mac :first_seen))))))

(defn records-from
  "When whiterose first saw any device, or nil."
  [ds]
  (:t (jdbc/execute-one! ds ["SELECT MIN(first_seen) AS t FROM device"] as-maps)))

(defn labels
  "{mac {:name :vendor}} for `macs`, with each device's name at time `at`
  (the current name when `at` is nil)."
  [ds macs at]
  (if (empty? macs)
    {}
    (let [ph   (str/join "," (repeat (count macs) "?"))
          rows (jdbc/execute! ds (into [(str "SELECT d.mac, d.vendor,
                                                (SELECT n.name FROM device_name n
                                                 WHERE n.mac = d.mac AND n.valid_from <= ?
                                                 ORDER BY n.valid_from DESC LIMIT 1) AS name
                                              FROM device d WHERE d.mac IN (" ph ")")
                                        (or at Double/MAX_VALUE)]
                                       macs)
                              as-maps)]
      (into {} (map (juxt :mac #(select-keys % [:name :vendor]))) rows))))
