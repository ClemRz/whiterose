(ns whiterose.store.lookups
  "The DNS lookup log: its writes, the counts derived from it, and the reads
  of the raw log alone (who asked from an IP, reverse lookups, how far back
  it goes). The views' reads of the counts are in `whiterose.store.counts`.

  `insert!` is idempotent: a lookup id already stored is skipped, and only the
  lookups actually inserted are added to `minute_count`, its hourly rollup
  `hour_count` and `daily_domain_count`, so re-reading an overlapping range
  never double counts. PTR lookups are also added to their own counts
  (`minute_ptr_count`, `hour_ptr_count`, `daily_domain_ptr_count`), and the
  retries of the minutes touched recounted (`whiterose.store.retries`).

  Reads that group by device take the merges in force (`intervals`,
  `whiterose.store.merges/intervals`; none when left out) and name the
  device a row is through `whiterose.store.merges/device-sql`, so merged
  MACs read as one device."
  (:require [next.jdbc :as jdbc]
            [whiterose.store.merges :as merges]
            [whiterose.store.retries :as retries]
            [whiterose.store.sql :as sql]
            [whiterose.time :as time])
  (:import (java.time ZoneId LocalDate)))

(defn domain-ids!
  "{domain-name id} for `names`, inserting the new ones."
  [tx names]
  (let [names (vec (distinct names))]
    (doseq [chunk (partition-all sql/chunk-size names)]
      (jdbc/execute! tx (into [(str "INSERT OR IGNORE INTO domain (name) VALUES "
                                    (sql/value-rows (count chunk) 1))]
                              chunk)))
    (->> (partition-all sql/chunk-size names)
         (mapcat #(jdbc/execute! tx (into [(str "SELECT id, name FROM domain WHERE name IN ("
                                                (sql/placeholders (count %)) ")")]
                                          %)
                                 sql/as-maps))
         (into {} (map (juxt :name :id))))))

(defn- existing-ids
  [tx ids]
  (->> (partition-all sql/chunk-size ids)
       (mapcat #(jdbc/execute! tx (into [(str "SELECT id FROM lookup WHERE id IN (" (sql/placeholders (count %)) ")")]
                                        %)
                               sql/as-maps))
       (into #{} (map :id))))

(defn- count-columns [verdict]
  (case verdict :allowed [1 0 0] :blocked [0 1 0] [0 0 1]))

(defn- add-counts [acc k verdict sign]
  (update acc k #(mapv + (or % [0 0 0]) (map (partial * sign) (count-columns verdict)))))

(def ^:private no-deltas
  {:minutes {} :hours {} :days {} :ptr-minutes {} :ptr-hours {} :ptr-days {}})

(defn- count-lookup
  "Add one lookup (`sign` 1) or take it away (-1) in the count deltas `acc`;
  a PTR lookup (`qtype`) in the PTR counts too."
  [acc zone at device domain-id verdict qtype sign]
  (let [minute [device (long (quot (long at) 60))]
        hour   [device (long (quot (long at) 3600))]
        day    [(time/local-day zone at) device domain-id]]
    (cond-> (-> acc
                (update :minutes add-counts minute verdict sign)
                (update :hours add-counts hour verdict sign)
                (update :days add-counts day verdict sign))
      (= "PTR" qtype) (-> (update :ptr-minutes add-counts minute verdict sign)
                          (update :ptr-hours add-counts hour verdict sign)
                          (update :ptr-days add-counts day verdict sign)))))

(def ^:private time-tables
  "The counts by device and time: [delta key, table, time column]."
  [[:minutes "minute_count" "minute"] [:hours "hour_count" "hour"]
   [:ptr-minutes "minute_ptr_count" "minute"] [:ptr-hours "hour_ptr_count" "hour"]])

(def ^:private day-tables
  "The counts by day, device and domain: [delta key, table]."
  [[:days "daily_domain_count"] [:ptr-days "daily_domain_ptr_count"]])

(defn- add-counts!
  "Apply count deltas {:minutes {[device minute] [a b o]} :hours {[device
  hour] [a b o]} :days {[day device domain-id] [a b o]}}, and the same of
  PTR lookups under :ptr-minutes :ptr-hours :ptr-days, to their tables
  (`time-tables`, `day-tables`)."
  [tx deltas]
  (doseq [[k table unit] time-tables
          :let [ds (get deltas k)]
          :when (seq ds)]
    (jdbc/execute-batch! tx (str "INSERT INTO " table " (device, " unit ", allowed, blocked, other)
                                  VALUES (?, ?, ?, ?, ?)
                                  ON CONFLICT (device, " unit ") DO UPDATE SET
                                    allowed = allowed + excluded.allowed,
                                    blocked = blocked + excluded.blocked,
                                    other   = other   + excluded.other")
                         (mapv (fn [[[device t] counts]] (into [device t] counts)) ds)
                         {}))
  (doseq [[k table] day-tables
          :let [ds (get deltas k)]
          :when (seq ds)]
    (jdbc/execute-batch! tx (str "INSERT INTO " table " (day, device, domain_id, allowed, blocked, other)
                                  VALUES (?, ?, ?, ?, ?, ?)
                                  ON CONFLICT (day, device, domain_id) DO UPDATE SET
                                    allowed = allowed + excluded.allowed,
                                    blocked = blocked + excluded.blocked,
                                    other   = other   + excluded.other")
                         (mapv (fn [[[day device domain-id] counts]] (into [day device domain-id] counts)) ds)
                         {})))

(defn insert!
  "Insert `lookups` (each with :id :at :client-ip :device :domain :qtype
  :status :verdict) in transaction `tx`, skipping ids already stored, and add
  the new ones to the counts, their retries recounted
  (`whiterose.store.retries/recount-retries!`). Day boundaries use `zone`.
  Returns the number inserted."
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
      (add-counts! tx (reduce (fn [acc {:keys [at device verdict qtype] :as l}]
                                (count-lookup acc zone at device (domain (:domain l)) verdict qtype 1))
                              no-deltas
                              fresh))
      (retries/recount-retries! tx (reduce min (map :at fresh)) (reduce max (map :at fresh))))
    (count fresh)))

(defn reattribute!
  "Re-resolve the device of every lookup from `ip` in [from, to] with
  `resolve` (ip, at) -> device, moving the ones that change and their counts.
  Returns the number moved."
  [tx zone ip from to resolve]
  (let [rows  (jdbc/execute! tx ["SELECT id, at, device, domain_id, qtype, verdict FROM lookup
                                  WHERE at >= ? AND at <= ? AND client_ip = ?" from to ip]
                             sql/as-maps)
        moves (keep (fn [{:keys [at device] :as r}]
                      (let [d (resolve ip at)]
                        (when (not= d device) (assoc r :to d))))
                    rows)]
    (when (seq moves)
      (jdbc/execute-batch! tx "UPDATE lookup SET device = ? WHERE id = ?"
                           (mapv (juxt :to :id) moves) {})
      (let [deltas (reduce (fn [acc {:keys [at device to domain_id qtype verdict]}]
                             (let [v (keyword verdict)]
                               (-> acc
                                   (count-lookup zone at device domain_id v qtype -1)
                                   (count-lookup zone at to domain_id v qtype 1))))
                           no-deltas
                           moves)
            moved  (set (map :device moves))]
        (add-counts! tx deltas)
        ;; Rows emptied by the move go, so the old device does not linger.
        (doseq [[k table unit] time-tables
                [device t] (keys (get deltas k))
                :when (moved device)]
          (jdbc/execute! tx [(str "DELETE FROM " table " WHERE device = ? AND " unit " = ?
                                   AND allowed = 0 AND blocked = 0 AND other = 0")
                             device t]))
        (doseq [[k table] day-tables
                [day device domain-id] (keys (get deltas k))
                :when (moved device)]
          (jdbc/execute! tx [(str "DELETE FROM " table " WHERE day = ? AND device = ? AND domain_id = ?
                                   AND allowed = 0 AND blocked = 0 AND other = 0")
                             day device domain-id]))
        (retries/recount-retries! tx (reduce min (map :at moves)) (reduce max (map :at moves)))))
    (count moves)))

(defn backfill-ptr-days!
  "Count the raw log's PTR lookups by local day in `zone`, device and domain
  into `daily_domain_ptr_count`, in SQL one day at a time, so the log is
  never held in memory: the daily part of migration 008, which SQL alone
  cannot do without the zone. Returns the number of days read."
  [tx ^ZoneId zone]
  (let [{:keys [lo hi]} (jdbc/execute-one! tx ["SELECT MIN(at) AS lo, MAX(at) AS hi FROM lookup WHERE qtype = 'PTR'"]
                                           sql/as-maps)
        start           #(time/day-start zone %)]
    (if-not lo
      0
      (->> (iterate #(.plusDays ^LocalDate % 1) (time/local-date zone lo))
           (take-while #(<= (start %) hi))
           (reduce (fn [n ^LocalDate day]
                     (jdbc/execute! tx ["INSERT INTO daily_domain_ptr_count (day, device, domain_id, allowed, blocked, other)
                                         SELECT ?, device, domain_id, SUM(verdict = 'allowed'),
                                                SUM(verdict = 'blocked'), SUM(verdict = 'other')
                                         FROM lookup
                                         WHERE at >= ? AND at < ? AND qtype = 'PTR'
                                         GROUP BY device, domain_id"
                                        (str day) (start day) (start (.plusDays day 1))])
                     (inc n))
                   0)))))

(defn last-before-gap
  "The time of the latest lookup from `ip` in [from, to) followed by more than
  `gap` seconds without one from that IP (counting `to` as the end), or nil.
  Lookups up to it are cut off from `to` by the silence."
  [ds ip from to gap]
  (:at (jdbc/execute-one! ds ["SELECT MAX(at) AS at FROM (
                                 SELECT at, LEAD(at) OVER (ORDER BY at) AS next_at FROM lookup
                                 WHERE client_ip = ? AND at >= ? AND at < ?)
                               WHERE coalesce(next_at, ?) - at > ?"
                              ip from to to gap]
                          sql/as-maps)))

(defn prune!
  "Delete raw lookups older than `before` (epoch seconds); counts are kept.
  Returns the number deleted."
  [ds before]
  (-> (jdbc/execute-one! ds ["DELETE FROM lookup WHERE at < ?" before])
      :next.jdbc/update-count))

(defn devices-ips
  "{device #{client-ip}} for the lookups in [from, to) still in the raw log."
  ([ds from to] (devices-ips ds from to []))
  ([ds from to intervals]
   (let [[dev dps] (merges/device-sql intervals "device" {:t "at" :len 0})]
     (->> (jdbc/execute! ds (into [(str "SELECT DISTINCT " dev " AS device, client_ip FROM lookup
                                         WHERE at >= ? AND at < ?")]
                                  (concat dps [from to]))
                         sql/as-maps)
          (reduce (fn [acc {:keys [device client_ip]}] (update acc device (fnil conj (sorted-set)) client_ip)) {})))))

(defn oldest-at
  "The time of the oldest lookup still in the raw log, or nil."
  [ds]
  (:at (jdbc/execute-one! ds ["SELECT MIN(at) AS at FROM lookup"] sql/as-maps)))

(defn reverse-lookups
  "The IPv4 reverse lookups (`*.in-addr.arpa`) in [from, to), except
  Pi-hole's own: [{:device :client_ip :at :domain}], oldest first, the
  device as merged (`intervals`)."
  ([ds from to] (reverse-lookups ds from to []))
  ([ds from to intervals]
   (let [[dev dps] (merges/device-sql intervals "l.device" {:t "l.at" :len 0})]
     (jdbc/execute! ds (into [(str "SELECT " dev " AS device, l.client_ip, l.at, d.name AS domain
                                    FROM lookup l JOIN domain d ON d.id = l.domain_id
                                    WHERE l.domain_id IN (SELECT id FROM domain WHERE name LIKE '%.in-addr.arpa')
                                      AND l.at >= ? AND l.at < ? AND l.device <> '00:00:00:00:00:00'
                                    ORDER BY l.at")]
                             (concat dps [from to]))
                    sql/as-maps))))

(defn device-near
  "The device whose own lookups came from `ip` closest to time `at`, within
  `window` seconds either side, or nil."
  [ds ip at window]
  (:device (jdbc/execute-one! ds ["SELECT device FROM lookup
                                   WHERE client_ip = ? AND at BETWEEN ? AND ? AND device NOT LIKE 'ip:%'
                                   ORDER BY abs(at - ?) LIMIT 1"
                                  ip (- at window) (+ at window) at]
                              sql/as-maps)))
