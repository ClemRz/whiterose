(ns whiterose.store.lookups
  "The DNS lookup log and the counts derived from it.

  `insert!` is idempotent: a lookup id already stored is skipped, and only the
  lookups actually inserted are added to `minute_count` and
  `daily_domain_count`, so re-reading an overlapping range never double counts."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (java.time Instant ZoneId LocalDate)))

(def ^:private as-maps {:builder-fn rs/as-unqualified-lower-maps})

(defn- placeholders [n] (str/join "," (repeat n "?")))

(defn domain-ids!
  "{domain-name id} for `names`, inserting the new ones."
  [tx names]
  (let [names (vec (distinct names))]
    (doseq [chunk (partition-all 400 names)]
      (jdbc/execute! tx (into [(str "INSERT OR IGNORE INTO domain (name) VALUES "
                                    (str/join "," (repeat (count chunk) "(?)")))]
                              chunk)))
    (->> (partition-all 400 names)
         (mapcat #(jdbc/execute! tx (into [(str "SELECT id, name FROM domain WHERE name IN ("
                                                (placeholders (count %)) ")")]
                                          %)
                                 as-maps))
         (into {} (map (juxt :name :id))))))

(defn- existing-ids
  [tx ids]
  (->> (partition-all 400 ids)
       (mapcat #(jdbc/execute! tx (into [(str "SELECT id FROM lookup WHERE id IN (" (placeholders (count %)) ")")]
                                        %)
                               as-maps))
       (into #{} (map :id))))

(defn local-day
  "The ISO date of epoch seconds `at` in `zone`."
  [^ZoneId zone at]
  (str (LocalDate/ofInstant (Instant/ofEpochMilli (long (* 1000 at))) zone)))

(defn- count-columns [verdict]
  (case verdict :allowed [1 0 0] :blocked [0 1 0] [0 0 1]))

(defn- add-counts [acc k verdict]
  (update acc k #(mapv + (or % [0 0 0]) (count-columns verdict))))

(defn insert!
  "Insert `lookups` (each with :id :at :client-ip :device :domain :qtype
  :status :verdict) in transaction `tx`, skipping ids already stored, and add
  the new ones to the counts. Day boundaries use `zone`. Returns the number
  inserted."
  [tx zone lookups]
  (let [seen   (existing-ids tx (map :id lookups))
        fresh  (->> lookups
                    (remove (comp seen :id))
                    (into (sorted-map) (map (juxt :id identity)))   ; one per id
                    vals
                    vec)
        domain (domain-ids! tx (map :domain fresh))]
    (when (seq fresh)
      (jdbc/execute-batch! tx "INSERT INTO lookup (id, at, client_ip, device, domain_id, qtype, status, verdict)
                               VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
                           (mapv (fn [{:keys [id at client-ip device qtype status verdict] :as l}]
                                   [id at client-ip device (domain (:domain l)) qtype status (name verdict)])
                                 fresh)
                           {})
      (let [{:keys [minutes days]}
            (reduce (fn [acc {:keys [at device verdict] :as l}]
                      (-> acc
                          (update :minutes add-counts [device (long (quot (long at) 60))] verdict)
                          (update :days add-counts [(local-day zone at) device (domain (:domain l))] verdict)))
                    {:minutes {} :days {}}
                    fresh)]
        (jdbc/execute-batch! tx "INSERT INTO minute_count (device, minute, allowed, blocked, other)
                                 VALUES (?, ?, ?, ?, ?)
                                 ON CONFLICT (device, minute) DO UPDATE SET
                                   allowed = allowed + excluded.allowed,
                                   blocked = blocked + excluded.blocked,
                                   other   = other   + excluded.other"
                             (mapv (fn [[[device minute] counts]] (into [device minute] counts)) minutes)
                             {})
        (jdbc/execute-batch! tx "INSERT INTO daily_domain_count (day, device, domain_id, allowed, blocked, other)
                                 VALUES (?, ?, ?, ?, ?, ?)
                                 ON CONFLICT (day, device, domain_id) DO UPDATE SET
                                   allowed = allowed + excluded.allowed,
                                   blocked = blocked + excluded.blocked,
                                   other   = other   + excluded.other"
                             (mapv (fn [[[day device domain-id] counts]] (into [day device domain-id] counts)) days)
                             {})))
    (count fresh)))

(defn prune!
  "Delete raw lookups older than `before` (epoch seconds); counts are kept.
  Returns the number deleted."
  [ds before]
  (-> (jdbc/execute-one! ds ["DELETE FROM lookup WHERE at < ?" before])
      :next.jdbc/update-count))

(defn minute-counts
  "Rows {:device :minute :allowed :blocked :other} with minute in
  [from-minute, to-minute)."
  [ds from-minute to-minute]
  (jdbc/execute! ds ["SELECT device, minute, allowed, blocked, other FROM minute_count
                      WHERE minute >= ? AND minute < ?" from-minute to-minute]
                 as-maps))

(defn device-totals
  "{device total-requests} for minutes in [from-minute, to-minute)."
  [ds from-minute to-minute]
  (->> (jdbc/execute! ds ["SELECT device, SUM(allowed + blocked + other) AS total FROM minute_count
                           WHERE minute >= ? AND minute < ? GROUP BY device" from-minute to-minute]
                      as-maps)
       (into {} (map (juxt :device :total)))))

(defn devices-ips
  "{device #{client-ip}} for the lookups in [from, to) still in the raw log."
  [ds from to]
  (->> (jdbc/execute! ds ["SELECT DISTINCT device, client_ip FROM lookup WHERE at >= ? AND at < ?" from to]
                      as-maps)
       (reduce (fn [acc {:keys [device client_ip]}] (update acc device (fnil conj (sorted-set)) client_ip)) {})))
