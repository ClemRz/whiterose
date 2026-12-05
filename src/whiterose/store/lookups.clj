(ns whiterose.store.lookups
  "The DNS lookup log and the counts derived from it.

  `insert!` is idempotent: a lookup id already stored is skipped, and only the
  lookups actually inserted are added to `minute_count`, its hourly rollup
  `hour_count` and `daily_domain_count`, so re-reading an overlapping range
  never double counts."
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

(defn- add-counts [acc k verdict sign]
  (update acc k #(mapv + (or % [0 0 0]) (map (partial * sign) (count-columns verdict)))))

(defn- count-lookup
  "Add one lookup (`sign` 1) or take it away (-1) in the count deltas `acc`."
  [acc zone at device domain-id verdict sign]
  (-> acc
      (update :minutes add-counts [device (long (quot (long at) 60))] verdict sign)
      (update :hours add-counts [device (long (quot (long at) 3600))] verdict sign)
      (update :days add-counts [(local-day zone at) device domain-id] verdict sign)))

(defn- add-counts!
  "Apply count deltas {:minutes {[device minute] [a b o]} :hours {[device
  hour] [a b o]} :days {[day device domain-id] [a b o]}} to `minute_count`,
  `hour_count` and `daily_domain_count`."
  [tx {:keys [minutes hours days]}]
  (doseq [[table unit deltas] [["minute_count" "minute" minutes] ["hour_count" "hour" hours]]
          :when (seq deltas)]
    (jdbc/execute-batch! tx (str "INSERT INTO " table " (device, " unit ", allowed, blocked, other)
                                  VALUES (?, ?, ?, ?, ?)
                                  ON CONFLICT (device, " unit ") DO UPDATE SET
                                    allowed = allowed + excluded.allowed,
                                    blocked = blocked + excluded.blocked,
                                    other   = other   + excluded.other")
                         (mapv (fn [[[device t] counts]] (into [device t] counts)) deltas)
                         {}))
  (when (seq days)
    (jdbc/execute-batch! tx "INSERT INTO daily_domain_count (day, device, domain_id, allowed, blocked, other)
                             VALUES (?, ?, ?, ?, ?, ?)
                             ON CONFLICT (day, device, domain_id) DO UPDATE SET
                               allowed = allowed + excluded.allowed,
                               blocked = blocked + excluded.blocked,
                               other   = other   + excluded.other"
                         (mapv (fn [[[day device domain-id] counts]] (into [day device domain-id] counts)) days)
                         {})))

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
      (add-counts! tx (reduce (fn [acc {:keys [at device verdict] :as l}]
                                (count-lookup acc zone at device (domain (:domain l)) verdict 1))
                              {:minutes {} :hours {} :days {}}
                              fresh)))
    (count fresh)))

(defn reattribute!
  "Re-resolve the device of every lookup from `ip` in [from, to] with
  `resolve` (ip, at) -> device, moving the ones that change and their counts.
  Returns the number moved."
  [tx zone ip from to resolve]
  (let [rows  (jdbc/execute! tx ["SELECT id, at, device, domain_id, verdict FROM lookup
                                  WHERE at >= ? AND at <= ? AND client_ip = ?" from to ip]
                             as-maps)
        moves (keep (fn [{:keys [at device] :as r}]
                      (let [d (resolve ip at)]
                        (when (not= d device) (assoc r :to d))))
                    rows)]
    (when (seq moves)
      (jdbc/execute-batch! tx "UPDATE lookup SET device = ? WHERE id = ?"
                           (mapv (juxt :to :id) moves) {})
      (let [deltas (reduce (fn [acc {:keys [at device to domain_id verdict]}]
                             (let [v (keyword verdict)]
                               (-> acc
                                   (count-lookup zone at device domain_id v -1)
                                   (count-lookup zone at to domain_id v 1))))
                           {:minutes {} :hours {} :days {}}
                           moves)
            moved  (set (map :device moves))]
        (add-counts! tx deltas)
        ;; Rows emptied by the move go, so the old device does not linger.
        (doseq [[device minute] (keys (:minutes deltas)) :when (moved device)]
          (jdbc/execute! tx ["DELETE FROM minute_count WHERE device = ? AND minute = ?
                                AND allowed = 0 AND blocked = 0 AND other = 0" device minute]))
        (doseq [[device hour] (keys (:hours deltas)) :when (moved device)]
          (jdbc/execute! tx ["DELETE FROM hour_count WHERE device = ? AND hour = ?
                                AND allowed = 0 AND blocked = 0 AND other = 0" device hour]))
        (doseq [[day device domain-id] (keys (:days deltas)) :when (moved device)]
          (jdbc/execute! tx ["DELETE FROM daily_domain_count WHERE day = ? AND device = ? AND domain_id = ?
                                AND allowed = 0 AND blocked = 0 AND other = 0" day device domain-id]))))
    (count moves)))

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
                          as-maps)))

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

(defn- bar-index
  "[sql params]: the bar of window `w` that time `x` (an SQL expression in
  epoch seconds, inside the window) falls in: uniform bars of `:bucket`
  seconds from `:from`, or the bars between `:edges` (epoch seconds, the
  first bar's start to the last one's end) when given."
  [x {:keys [from bucket edges]}]
  (if edges
    (let [inner (subvec (vec edges) 1 (dec (count edges)))]
      [(str "CASE " (str/join " " (repeat (count inner) (str "WHEN " x " < ? THEN ?"))) " ELSE ? END")
       (conj (into [] (comp (map-indexed (fn [i e] [e i])) cat) inner) (count inner))])
    [(str "CAST((" x " - ?) / ? AS INTEGER)") [from bucket]]))

(defn- whole-hours?
  "Whether every boundary of window `w` falls on a whole hour, so its bars
  can be summed from `hour_count`."
  [{:keys [from to bucket edges]}]
  (let [hour? #(zero? (mod (long %) 3600))]
    (and (hour? from) (hour? to) (if edges (every? hour? edges) (hour? bucket)))))

(defn bar-counts
  "Rows {:device :bar :allowed :blocked :other}: each device's lookups per
  bar of window `w` {:from :to :bucket :edges} (epoch seconds, whole
  minutes; see `bar-index`), bars without any left out. Summed in SQL, from
  the hourly rollup when the bars are whole hours, so a month is read as
  hours, never as minutes."
  [ds {:keys [from to] :as w}]
  (let [[table unit size] (if (whole-hours? w) ["hour_count" "hour" 3600] ["minute_count" "minute" 60])
        [bar ps] (bar-index (str unit " * " size) w)]
    (jdbc/execute! ds (into [(str "SELECT device, " bar " AS bar, SUM(allowed) AS allowed,
                                          SUM(blocked) AS blocked, SUM(other) AS other
                                   FROM " table " WHERE " unit " >= ? AND " unit " < ?
                                   GROUP BY device, bar")]
                            (concat ps [(quot from size) (quot (+ to size -1) size)]))
                   as-maps)))

(defn device-totals
  "{device lookups} in [from, to) (epoch seconds, whole minutes), from the
  hourly rollup when both are whole hours."
  [ds from to]
  (let [[table unit size] (if (whole-hours? {:from from :to to :bucket 3600})
                            ["hour_count" "hour" 3600]
                            ["minute_count" "minute" 60])]
    (->> (jdbc/execute! ds [(str "SELECT device, SUM(allowed + blocked + other) AS total FROM " table "
                                  WHERE " unit " >= ? AND " unit " < ? GROUP BY device")
                            (quot from size) (quot (+ to size -1) size)]
                        as-maps)
         (into {} (map (juxt :device :total))))))

(defn minute-histogram
  "Rows {:device :n :minutes :first_minute}: for each device and each number
  `n` > 0 of lookups a minute in [from, to) had, how many minutes had it and
  the first of them. What a device's busiest and usual minutes are read
  from (`whiterose.device-series/histogram-stats`), at a few rows per device
  whatever the window. The devices come from the hourly rollup, and each
  one's minutes are read along the primary key, which a month of them makes
  much faster than the minute index."
  [ds from to]
  (let [fm (quot from 60) tm (quot (+ to 59) 60)]
    (jdbc/execute! ds ["WITH d AS MATERIALIZED (
                          SELECT DISTINCT device FROM hour_count WHERE hour >= ? AND hour < ?)
                        SELECT m.device, m.allowed + m.blocked + m.other AS n,
                               COUNT(*) AS minutes, MIN(m.minute) AS first_minute
                        FROM d CROSS JOIN minute_count m ON m.device = d.device AND m.minute >= ? AND m.minute < ?
                        WHERE m.allowed + m.blocked + m.other > 0
                        GROUP BY m.device, n"
                       (quot fm 60) (quot (+ tm 59) 60) fm tm]
                   as-maps)))

(defn devices-ips
  "{device #{client-ip}} for the lookups in [from, to) still in the raw log."
  [ds from to]
  (->> (jdbc/execute! ds ["SELECT DISTINCT device, client_ip FROM lookup WHERE at >= ? AND at < ?" from to]
                      as-maps)
       (reduce (fn [acc {:keys [device client_ip]}] (update acc device (fnil conj (sorted-set)) client_ip)) {})))

(defn domain-summary
  "Rows {:domain :verdict :n} (a domain may repeat) as {:blocked {:domains
  [{:domain :count}] :count n :requests n} :allowed {...}}: each list
  busiest first (ties by name) and cut to `limit`; `:count` and `:requests`
  cover every domain, listed or not. Other verdicts are left out. Pure."
  [rows limit]
  (let [by (->> rows
                (reduce (fn [acc {:keys [domain verdict n]}] (update acc [verdict domain] (fnil + 0) n)) {})
                (group-by (comp first key)))]
    (into {}
          (map (fn [k]
                 (let [rs (->> (get by (name k))
                               (keep (fn [[[_ domain] n]] (when (pos? n) {:domain domain :count n})))
                               (sort-by (juxt (comp - :count) :domain)))]
                   [k {:domains  (into [] (take limit) rs)
                       :count    (count rs)
                       :requests (reduce + 0 (map :count rs))}])))
          [:blocked :allowed])))

(defn domain-counts
  "The domains `device` looked up (`domain-summary`, lists cut to `limit`):
  in [from, to), from the raw log; or in the windows `spans` ([[from to]
  ...]) from the raw log plus on `days` (ISO dates) from the daily counts,
  kept forever (`whiterose.view-range/split-days`)."
  ([ds device from to limit] (domain-counts ds device {:spans [[from to]] :days []} limit))
  ([ds device {:keys [spans days]} limit]
   (domain-summary
    (concat
     (mapcat (fn [[from to]]
               (jdbc/execute! ds ["SELECT d.name AS domain, l.verdict, COUNT(*) AS n
                                   FROM lookup l JOIN domain d ON d.id = l.domain_id
                                   WHERE l.device = ? AND l.at >= ? AND l.at < ?
                                     AND l.verdict IN ('allowed', 'blocked')
                                   GROUP BY l.domain_id, l.verdict"
                                  device from to]
                              as-maps))
             spans)
     (when (seq days)
       (->> (jdbc/execute! ds (into [(str "SELECT d.name AS domain, SUM(c.allowed) AS allowed, SUM(c.blocked) AS blocked
                                           FROM daily_domain_count c JOIN domain d ON d.id = c.domain_id
                                           WHERE c.day IN (" (placeholders (count days)) ") AND c.device = ?
                                           GROUP BY c.domain_id")]
                                    (concat days [device]))
                           as-maps)
            (mapcat (fn [{:keys [domain allowed blocked]}]
                      [{:domain domain :verdict "allowed" :n allowed}
                       {:domain domain :verdict "blocked" :n blocked}])))))
    limit)))

(defn first-domains
  "The domains each device looked up for the first time on a day in
  [day-from, day-to] (ISO dates): none on an earlier day, from the counts
  kept forever. With `device`, that device's only. [{:device :domain_id
  :domain :company :first_day :first_at :first_verdict :day_allowed
  :day_blocked}]: `:company` is the domain's TrackerDB company (nil when it
  lists none); `:first_at` and `:first_verdict` are the time and verdict of
  the first lookup at or after `since` (the start of `day-from`) still in the
  raw log, nil once pruned; `:day_allowed` and `:day_blocked` the counts of
  the first day."
  [ds {:keys [day-from day-to since device]}]
  (jdbc/execute! ds (into [(str "WITH win AS (
                                   SELECT device, domain_id, MIN(day) AS first_day FROM daily_domain_count
                                   WHERE day >= ? AND day <= ?" (when device " AND device = ?") "
                                   GROUP BY device, domain_id),
                                 firsts AS (
                                   SELECT w.*,
                                          (SELECT l.id FROM lookup l INDEXED BY lookup_domain_at
                                           WHERE l.domain_id = w.domain_id AND l.at >= ? AND l.device = w.device
                                           ORDER BY l.at LIMIT 1) AS first_id
                                   FROM win w
                                   WHERE NOT EXISTS (
                                     SELECT 1 FROM daily_domain_count e INDEXED BY daily_domain_count_device_domain
                                     WHERE e.device = w.device AND e.domain_id = w.domain_id AND e.day < ?))
                                 SELECT f.device, f.domain_id, d.name AS domain, dc.company, f.first_day,
                                        l.at AS first_at, l.verdict AS first_verdict,
                                        k.allowed AS day_allowed, k.blocked AS day_blocked
                                 FROM firsts f
                                 JOIN domain d ON d.id = f.domain_id
                                 JOIN daily_domain_count k
                                   ON k.day = f.first_day AND k.device = f.device AND k.domain_id = f.domain_id
                                 LEFT JOIN domain_company dc ON dc.domain_id = f.domain_id
                                 LEFT JOIN lookup l ON l.id = f.first_id")]
                          (concat [day-from day-to] (when device [device]) [since day-from]))
                 as-maps))

(defn oldest-at
  "The time of the oldest lookup still in the raw log, or nil."
  [ds]
  (:at (jdbc/execute-one! ds ["SELECT MIN(at) AS at FROM lookup"] as-maps)))

(defn reverse-lookups
  "The IPv4 reverse lookups (`*.in-addr.arpa`) in [from, to), except
  Pi-hole's own: [{:device :client_ip :at :domain}], oldest first."
  [ds from to]
  (jdbc/execute! ds ["SELECT l.device, l.client_ip, l.at, d.name AS domain
                      FROM lookup l JOIN domain d ON d.id = l.domain_id
                      WHERE l.domain_id IN (SELECT id FROM domain WHERE name LIKE '%.in-addr.arpa')
                        AND l.at >= ? AND l.at < ? AND l.device <> '00:00:00:00:00:00'
                      ORDER BY l.at" from to]
                 as-maps))

(defn device-near
  "The device whose own lookups came from `ip` closest to time `at`, within
  `window` seconds either side, or nil."
  [ds ip at window]
  (:device (jdbc/execute-one! ds ["SELECT device FROM lookup
                                   WHERE client_ip = ? AND at BETWEEN ? AND ? AND device NOT LIKE 'ip:%'
                                   ORDER BY abs(at - ?) LIMIT 1"
                                  ip (- at window) (+ at window) at]
                              as-maps)))

(defn last-lookup-at
  "{device epoch-seconds}: the start of the latest minute with a lookup from
  each of `devices`, from the counts (kept forever). Devices with none are
  left out."
  [ds devices]
  (if (empty? devices)
    {}
    (->> (jdbc/execute! ds (into [(str "SELECT device, MAX(minute) AS minute FROM minute_count
                                        WHERE device IN (" (placeholders (count devices)) ")
                                        GROUP BY device")]
                                 devices)
                        as-maps)
         (into {} (map (fn [{:keys [device minute]}] [device (* 60 minute)]))))))

;; ---------------------------------------------------------------------------
;; Hours of the day: the baseline of unusual hours (`whiterose.unusual-hours`)
;; ---------------------------------------------------------------------------

(defn hour-totals
  "{device [[hour n] ...]}: the lookups of each of `devices` per hour (epoch
  seconds / 3600) in [from-hour, to-hour), from the hourly rollup, hours
  with fewer than `min-n` left out, oldest first. Read along the primary
  key, one device at a time, and folded as they come, so a month of hours
  is never a list of row maps."
  [ds devices from-hour to-hour min-n]
  (reduce (fn [acc device]
            (let [hours (reduce (fn [v row] (conj v [(:hour row) (:n row)]))
                                []
                                (jdbc/plan ds ["SELECT hour, allowed + blocked + other AS n FROM hour_count
                                                WHERE device = ? AND hour >= ? AND hour < ?
                                                  AND allowed + blocked + other >= ?
                                                ORDER BY hour"
                                               device from-hour to-hour min-n]))]
              (cond-> acc (seq hours) (assoc device hours))))
          {}
          (distinct devices)))

(defn first-hours
  "{device hour}: the first hour (epoch seconds / 3600) with a lookup from
  each of `devices`, from the hourly rollup (kept forever); devices with
  none are left out."
  [ds devices]
  (if (empty? devices)
    {}
    (->> (partition-all 400 (distinct devices))
         (mapcat (fn [chunk]
                   (jdbc/execute! ds (into [(str "WITH d (device) AS (VALUES "
                                                 (str/join "," (repeat (count chunk) "(?)")) ")
                                                  SELECT d.device,
                                                         (SELECT MIN(h.hour) FROM hour_count h WHERE h.device = d.device) AS hour
                                                  FROM d")]
                                           chunk)
                                  as-maps)))
         (into {} (keep (fn [{:keys [device hour]}] (when hour [device hour])))))))

;; ---------------------------------------------------------------------------
;; A domain or a company's domains: the pivot (`whiterose.domain-devices`)
;; ---------------------------------------------------------------------------

(defn- target-ids
  "[sql params] selecting the domain ids of `target`: {:domain name}, that
  domain; {:company id}, every stored domain of that TrackerDB company."
  [{:keys [domain company]}]
  (if domain
    ["SELECT id FROM domain WHERE name = ?" [domain]]
    ["SELECT domain_id FROM domain_company WHERE company = ?" [company]]))

(defn target-bar-counts
  "Rows {:device :bar :allowed :blocked :other} of `target`'s lookups in
  window `w` {:from :to :bucket :edges}, from the raw log (indexed by
  domain): the shape of `bar-counts`."
  [ds target {:keys [from to] :as w}]
  (let [[ids ps]  (target-ids target)
        [bar bps] (bar-index "at" w)]
    (jdbc/execute! ds (into [(str "SELECT device, " bar " AS bar,
                                          SUM(verdict = 'allowed') AS allowed,
                                          SUM(verdict = 'blocked') AS blocked,
                                          SUM(verdict = 'other') AS other
                                   FROM lookup
                                   WHERE domain_id IN (" ids ") AND at >= ? AND at < ?
                                   GROUP BY device, bar")]
                            (concat bps ps [from to]))
                   as-maps)))

(defn target-minute-histogram
  "`minute-histogram` of `target`'s lookups in [from, to), from the raw log."
  [ds target from to]
  (let [[ids ps] (target-ids target)]
    (jdbc/execute! ds (into [(str "SELECT device, n, COUNT(*) AS minutes, MIN(minute) AS first_minute
                                   FROM (SELECT device, CAST(at / 60 AS INTEGER) AS minute, COUNT(*) AS n
                                         FROM lookup
                                         WHERE domain_id IN (" ids ") AND at >= ? AND at < ?
                                         GROUP BY device, minute)
                                   GROUP BY device, n")]
                            (concat ps [from to]))
                   as-maps)))

(defn target-device-totals
  "{device lookups} of `target` in [from, to), from the raw log."
  [ds target from to]
  (let [[ids ps] (target-ids target)]
    (->> (jdbc/execute! ds (into [(str "SELECT device, COUNT(*) AS total FROM lookup
                                        WHERE domain_id IN (" ids ") AND at >= ? AND at < ?
                                        GROUP BY device")]
                                 (concat ps [from to]))
                        as-maps)
         (into {} (map (juxt :device :total))))))

(defn target-day-totals
  "{device lookups} of `target` on `days` (ISO dates), from the counts kept
  forever."
  [ds target days]
  (if (empty? days)
    {}
    (let [[ids ps] (target-ids target)]
      (->> (jdbc/execute! ds (into [(str "SELECT device, SUM(allowed + blocked + other) AS total
                                          FROM daily_domain_count
                                          WHERE domain_id IN (" ids ") AND day IN (" (placeholders (count days)) ")
                                          GROUP BY device")]
                                   (concat ps days))
                          as-maps)
           (into {} (map (juxt :device :total)))))))

(defn target-day-span
  "The first and last day each of `devices` looked `target` up, from the
  counts kept forever: {device {:first-day :last-day}} (ISO dates); devices
  that never did are left out."
  [ds target devices]
  (if (empty? devices)
    {}
    (let [[ids ps] (target-ids target)]
      (->> (partition-all 400 (set devices))
           (mapcat (fn [chunk]
                     (jdbc/execute! ds (into [(str "SELECT device, MIN(day) AS first_day, MAX(day) AS last_day
                                                    FROM daily_domain_count
                                                    WHERE device IN (" (placeholders (count chunk)) ")
                                                      AND domain_id IN (" ids ")
                                                    GROUP BY device")]
                                             (concat chunk ps))
                                    as-maps)))
           (into {} (map (fn [{:keys [device first_day last_day]}]
                           [device {:first-day first_day :last-day last_day}])))))))

(defn target-at
  "{device at}: for each [device from to] of `spans`, the time of the first
  (`which` :first) or last (:last) lookup of `target` by the device in
  [from, to) still in the raw log; spans with none are left out."
  [ds target which spans]
  (if (empty? spans)
    {}
    (let [[ids ps] (target-ids target)
          agg      (case which :first "MIN" :last "MAX")]
      (->> (partition-all 300 spans)
           (mapcat (fn [chunk]
                     (jdbc/execute! ds (into [(str "WITH s (device, f, t) AS (VALUES "
                                                   (str/join "," (repeat (count chunk) "(?, ?, ?)")) ")
                                                    SELECT s.device,
                                                           (SELECT " agg "(l.at) FROM lookup l
                                                            WHERE l.device = s.device AND l.at >= s.f AND l.at < s.t
                                                              AND l.domain_id IN (" ids ")) AS at
                                                    FROM s")]
                                             (concat (apply concat chunk) ps))
                                    as-maps)))
           (into {} (keep (fn [{:keys [device at]}] (when at [device at]))))))))
