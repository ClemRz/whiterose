(ns whiterose.store.leases
  "Which device held an IP address, over time.

  A lease is an interval [valid_from, valid_to) during which `ip` belonged to
  `mac`. Observing (ip, mac) at time t extends the open lease of `ip` when it
  is the same MAC, or closes it at t and opens a new one when it is not.
  Leases are never deleted, so `owner-at` answers for any past moment."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(def ^:private as-maps {:builder-fn rs/as-unqualified-lower-maps})

(defn open-lease
  [ds ip]
  (jdbc/execute-one! ds ["SELECT ip, mac, source, valid_from, last_seen FROM ip_lease
                          WHERE ip = ? AND valid_to IS NULL" ip]
                     as-maps))

(def deco-precedence-seconds
  "A Deco observation outranks Pi-hole ones for this long: Pi-hole keeps
  refreshing stale neighbor entries, so its view of an IP the Deco has seen
  recently is not trusted."
  (* 30 60))

(defn observe!
  "Record that `ip` belonged to `mac` at time `at` (epoch seconds), seen by
  `source` (:deco or :pihole). Returns :extended, :opened, :replaced or
  :ignored (a Pi-hole observation against a recent Deco lease)."
  [tx {:keys [ip mac source at]}]
  (let [current (open-lease tx ip)
        src     (name source)]
    (cond
      (nil? current)
      (do (jdbc/execute! tx ["INSERT INTO ip_lease (ip, mac, source, valid_from, last_seen)
                              VALUES (?, ?, ?, ?, ?)" ip mac src at at])
          :opened)

      (= mac (:mac current))
      (do (jdbc/execute! tx ["UPDATE ip_lease SET last_seen = MAX(last_seen, ?),
                                     source = CASE WHEN ? = 'deco' THEN 'deco' ELSE source END
                              WHERE ip = ? AND valid_to IS NULL" at src ip])
          :extended)

      (and (= :pihole source)
           (= "deco" (:source current))
           (< (- at (:last_seen current)) deco-precedence-seconds))
      :ignored

      (<= at (:valid_from current))
      :ignored

      :else
      (do (jdbc/execute! tx ["UPDATE ip_lease SET valid_to = ? WHERE ip = ? AND valid_to IS NULL" at ip])
          (jdbc/execute! tx ["INSERT INTO ip_lease (ip, mac, source, valid_from, last_seen)
                              VALUES (?, ?, ?, ?, ?)" ip mac src at at])
          :replaced))))

(defn owner-at
  "The MAC that held `ip` at time `at`, from the leases, or nil when no lease
  covers that moment. An open lease covers from its start onward."
  [ds ip at]
  (:mac (jdbc/execute-one! ds ["SELECT mac FROM ip_lease
                                WHERE ip = ? AND valid_from <= ? AND (valid_to IS NULL OR valid_to > ?)
                                ORDER BY valid_from DESC LIMIT 1" ip at at]
                           as-maps)))

(defn earliest-lease-start
  "The start of the first lease of `ip`, or nil."
  [ds ip]
  (:start (jdbc/execute-one! ds ["SELECT MIN(valid_from) AS start FROM ip_lease WHERE ip = ?" ip]
                             as-maps)))

(defn nearest-owner
  "The MAC whose lease of `ip` is closest to time `at` (before or after),
  within `window` seconds, or nil. For moments no lease covers."
  [ds ip at window]
  (:mac (jdbc/execute-one! ds ["SELECT mac FROM ip_lease
                                WHERE ip = ? AND valid_from <= ? AND coalesce(valid_to, last_seen) >= ?
                                ORDER BY min(abs(valid_from - ?), abs(coalesce(valid_to, last_seen) - ?)) LIMIT 1"
                               ip (+ at window) (- at window) at at]
                           as-maps)))
