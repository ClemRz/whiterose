(ns whiterose.store.leases
  "Which device held an IP address, over time.

  A lease is an interval [valid_from, valid_to) during which `ip` belonged to
  `mac`. Observing (ip, mac) at time t extends the open lease of `ip` when it
  is the same MAC, or replaces it when it is not.

  The change of hands happened somewhere between the old owner's last
  sighting and t, and nothing says the old owner used the IP after its last
  sighting, so a replaced lease ends just after that sighting and the new one
  starts there, at most `backdate-limit-seconds` before t. A longer gap is
  left uncovered: no lease answers for it.

  Leases are never deleted, so `owner-at` answers for any past moment. Leases
  from before whiterose observed an IP can be entered by hand (`record!`)."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(def ^:private as-maps {:builder-fn rs/as-unqualified-lower-maps})

(defn open-lease
  [ds ip]
  (jdbc/execute-one! ds ["SELECT ip, mac, source, valid_from, last_seen FROM ip_lease
                          WHERE ip = ? AND valid_to IS NULL" ip]
                     as-maps))

(def backdate-limit-seconds
  "How far before its first sighting a new lease may start, when the IP's
  previous owner was last seen earlier: three runs at the default 5 minute
  interval, so a failed run in between is covered."
  (* 15 60))

(def ^:private epsilon
  "A lease ends this long after its last sighting, so the sighting itself
  stays covered."
  0.001)

(defn latest-lease
  "The most recent lease of `ip`, open or closed, or nil."
  [ds ip]
  (jdbc/execute-one! ds ["SELECT ip, mac, source, valid_from, last_seen, valid_to FROM ip_lease
                          WHERE ip = ? ORDER BY valid_from DESC LIMIT 1" ip]
                     as-maps))

(defn- start-after
  "When a new lease seen first at `at` starts, given the end of the IP's
  previous lease."
  [end at]
  (min at (max end (- at backdate-limit-seconds))))

(defn- open! [tx ip mac src start at]
  (jdbc/execute! tx ["INSERT INTO ip_lease (ip, mac, source, valid_from, last_seen)
                      VALUES (?, ?, ?, ?, ?)" ip mac src start at]))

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
      (let [prev (latest-lease tx ip)]
        (if (and prev (< (:valid_to prev) at))
          (open! tx ip mac src (start-after (:valid_to prev) at) at)
          (open! tx ip mac src at at))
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
      (let [end (min at (+ (:last_seen current) epsilon))]
        (jdbc/execute! tx ["UPDATE ip_lease SET valid_to = ? WHERE ip = ? AND valid_to IS NULL" end ip])
        (open! tx ip mac src (start-after end at) at)
        :replaced))))

(defn close-other-ips!
  "The Deco saw `mac` on `ip` at `at`: end its open Deco leases of other IPs
  just after their last sighting. Returns the closed leases as
  [{:ip :last_seen}]. Pi-hole leases are left alone: one device has several
  addresses there (IPv6)."
  [tx mac ip at]
  (let [stale (jdbc/execute! tx ["SELECT ip, last_seen FROM ip_lease
                                  WHERE mac = ? AND ip <> ? AND valid_to IS NULL
                                    AND source = 'deco' AND last_seen < ?" mac ip at]
                             as-maps)]
    (doseq [{l-ip :ip last-seen :last_seen} stale]
      (jdbc/execute! tx ["UPDATE ip_lease SET valid_to = ? WHERE ip = ? AND valid_to IS NULL"
                         (+ last-seen epsilon) l-ip]))
    stale))

(defn repair-history!
  "Apply the end-at-last-sighting rule to leases recorded before it: each
  lease replaced by the next one on its IP ends just after its last sighting,
  and the next one starts from there (at most `backdate-limit-seconds`
  earlier than it did). Also closes open Deco leases of a MAC the Deco has
  since seen on another IP. Returns the changed spans as [{:ip :from :to}]:
  the lookups in them may belong to another device now."
  [tx]
  (let [leases  (jdbc/execute! tx ["SELECT ip, mac, source, valid_from, last_seen, valid_to FROM ip_lease
                                    ORDER BY ip, valid_from"]
                               as-maps)
        handed  (for [[a b] (->> leases (partition-by :ip) (mapcat #(partition 2 1 %)))
                      :let [end   (min (:valid_to a) (+ (:last_seen a) epsilon))
                            start (min (:valid_from b) (max end (- (:valid_from b) backdate-limit-seconds)))]
                      :when (and (= (:valid_to a) (:valid_from b)) (< end (:valid_to a)))]
                  {:a a :b b :end end :start start})
        latest  (->> leases
                     (filter #(= "deco" (:source %)))
                     (group-by :mac)
                     (into {} (map (fn [[m ls]] [m (apply max-key :last_seen ls)]))))
        stale   (for [l leases
                      :let [newest (latest (:mac l))]
                      :when (and (nil? (:valid_to l)) (= "deco" (:source l))
                                 newest (not= (:ip newest) (:ip l)) (> (:last_seen newest) (:last_seen l)))]
                  l)]
    (doseq [{:keys [a b end start]} handed]
      (jdbc/execute! tx ["UPDATE ip_lease SET valid_to = ? WHERE ip = ? AND valid_from = ?"
                         end (:ip a) (:valid_from a)])
      (jdbc/execute! tx ["UPDATE ip_lease SET valid_from = ? WHERE ip = ? AND valid_from = ?"
                         start (:ip b) (:valid_from b)]))
    (doseq [l stale]
      (jdbc/execute! tx ["UPDATE ip_lease SET valid_to = ? WHERE ip = ? AND valid_from = ?"
                         (+ (:last_seen l) epsilon) (:ip l) (:valid_from l)]))
    (concat (for [{:keys [a b]} handed] {:ip (:ip a) :from (:last_seen a) :to (:valid_from b)})
            (for [l stale] {:ip (:ip l) :from (:last_seen l) :to nil}))))

(defn owner-at
  "The MAC that held `ip` at time `at`, from the leases, or nil when no lease
  covers that moment. An open lease covers from its start onward."
  [ds ip at]
  (:mac (jdbc/execute-one! ds ["SELECT mac FROM ip_lease
                                WHERE ip = ? AND valid_from <= ? AND (valid_to IS NULL OR valid_to > ?)
                                ORDER BY valid_from DESC LIMIT 1" ip at at]
                           as-maps)))

(defn next-lease
  "The first lease of `ip` starting after `at`, as {:mac :valid_from}, or nil."
  [ds ip at]
  (jdbc/execute-one! ds ["SELECT mac, valid_from FROM ip_lease
                          WHERE ip = ? AND valid_from > ? ORDER BY valid_from LIMIT 1" ip at]
                     as-maps))

(defn previous-lease
  "The last lease of `ip` ended at or before `at`, as {:mac :valid_to}, or nil."
  [ds ip at]
  (jdbc/execute-one! ds ["SELECT mac, valid_to FROM ip_lease
                          WHERE ip = ? AND valid_to <= ? ORDER BY valid_to DESC LIMIT 1" ip at]
                     as-maps))

(defn uncovered-before-leases
  "For each lease, the stretch of its IP before it that no lease covers:
  [{:ip :from :to :mac}] where `from` is the previous lease's end (0 for the
  first lease), `to` this lease's start and `mac` its holder."
  [ds]
  (->> (jdbc/execute! ds ["SELECT ip, mac, valid_from, valid_to FROM ip_lease ORDER BY ip, valid_from"]
                      as-maps)
       (partition-by :ip)
       (mapcat (fn [ls]
                 (map (fn [prev l] {:ip (:ip l) :from (or (:valid_to prev) 0) :to (:valid_from l) :mac (:mac l)})
                      (cons nil ls) ls)))
       (filter #(< (:from %) (:to %)))))

(defn record!
  "Record by hand that `ip` belonged to `mac` in [from, to) (source 'user').
  Refuses, with ex-info `:lease/overlap`, a span that overlaps another lease
  of `ip`: observed leases are facts and are not overwritten."
  [tx {:keys [ip mac from to]}]
  (when-not (< from to)
    (throw (ex-info "A lease must end after it starts" {:type :lease/empty :ip ip :from from :to to})))
  (when-let [other (jdbc/execute-one! tx ["SELECT mac, valid_from, valid_to FROM ip_lease
                                           WHERE ip = ? AND valid_from < ? AND (valid_to IS NULL OR valid_to > ?)
                                           LIMIT 1" ip to from]
                                      as-maps)]
    (throw (ex-info "The span overlaps another lease of this IP"
                    {:type :lease/overlap :ip ip :from from :to to :other other})))
  (jdbc/execute! tx ["INSERT INTO ip_lease (ip, mac, source, valid_from, last_seen, valid_to)
                      VALUES (?, ?, 'user', ?, ?, ?)" ip mac from to to]))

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

(defn last-seen
  "{mac epoch-seconds}: the latest sighting of each of `macs` by the Deco or
  Pi-hole. Leases entered by hand are not sightings; devices never sighted
  are left out."
  [ds macs]
  (if (empty? macs)
    {}
    (->> (jdbc/execute! ds (into [(str "SELECT mac, MAX(last_seen) AS seen FROM ip_lease
                                        WHERE source <> 'user' AND mac IN ("
                                       (str/join "," (repeat (count macs) "?")) ")
                                        GROUP BY mac")]
                                 macs)
                        as-maps)
         (into {} (map (juxt :mac :seen))))))

(defn online
  "The devices the Deco or Pi-hole saw online in [from, to):
  [{:mac :ips :last-seen}], `:ips` the addresses they held then (sorted),
  `:last-seen` their latest sighting at any time. Approximate: a lease spans
  its holder's sightings at one address, so a device that went offline and
  came back on the same address counts as online in between. Leases entered
  by hand are not sightings and are left out."
  [ds from to]
  (->> (jdbc/execute! ds ["SELECT l.mac, l.ip,
                             (SELECT MAX(o.last_seen) FROM ip_lease o
                              WHERE o.mac = l.mac AND o.source <> 'user') AS seen
                           FROM ip_lease l
                           WHERE l.source <> 'user' AND l.valid_from < ? AND l.last_seen >= ?"
                          to from]
                      as-maps)
       (group-by :mac)
       (mapv (fn [[mac rows]]
               {:mac       mac
                :ips       (vec (sort (distinct (map :ip rows))))
                :last-seen (:seen (first rows))}))))
