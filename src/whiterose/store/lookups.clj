(ns whiterose.store.lookups
  "The DNS lookup log and the counts derived from it.

  `insert!` is idempotent: a lookup id already stored is skipped, and only the
  lookups actually inserted are added to `minute_count`, its hourly rollup
  `hour_count` and `daily_domain_count`, so re-reading an overlapping range
  never double counts. PTR lookups are also added to their own counts
  (`minute_ptr_count`, `hour_ptr_count`, `daily_domain_ptr_count`).

  Reads that group or filter by device take the merges in force
  (`intervals`, `whiterose.store.merges/intervals`; none when left out) and
  name the device a row is through `whiterose.store.merges/device-sql`, so
  merged MACs read as one device. Reads of what a view counts also take its
  query-type filter (`qt`, `whiterose.query-types`; nil, every lookup, when
  left out): the PTR counts are subtracted, or read alone."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [whiterose.store.merges :as merges]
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

;; ---------------------------------------------------------------------------
;; Retries: lookups asked again after a longer wait (`whiterose.retry-bursts`)
;; ---------------------------------------------------------------------------

(def retry-min-wait
  "A lookup is a retry when the device asked the same name and type twice
  before it, each wait at least this long (seconds): closer asks are one
  query seen twice, not a retry..."
  0.8)

(def retry-first-wait
  "...the first wait under this many seconds..."
  12)

(def retry-last-wait
  "...the second under this many..."
  20)

(def retry-growth
  "...and the second at least this many times the first: a resolver with no
  answer backs off (iOS waits about 1, 2, 4 then 8 s), while an app that
  polls a name asks again at a steady rhythm."
  1.5)

(def ^:private retry-reach
  "How far after a lookup (seconds) a lookup can be a retry because of it."
  (+ retry-first-wait retry-last-wait))

(defn- retry-sql
  "[sql params]: per device and minute, the retries (`retry-min-wait`...)
  among the lookups in [from, to), and the PTR ones among them, reading the
  log from `retry-reach` before `from` for the asks before them."
  [from to]
  ["SELECT device, CAST(at / 60 AS INTEGER) AS minute, SUM(retry) AS retried,
                SUM(CASE WHEN retry = 1 AND qtype = 'PTR' THEN 1 ELSE 0 END) AS retried_ptr
         FROM (SELECT device, at, qtype,
                      CASE WHEN w1 >= ? AND w1 < ? AND w2 >= ? AND w2 < ? AND w2 >= ? * w1
                           THEN 1 ELSE 0 END AS retry
               FROM (SELECT device, at, qtype,
                            LAG(at, 1) OVER w - LAG(at, 2) OVER w AS w1,
                            at - LAG(at, 1) OVER w AS w2
                     FROM lookup
                     WHERE at >= ? AND at < ?
                     WINDOW w AS (PARTITION BY device, domain_id, qtype ORDER BY at)))
         WHERE at >= ?
         GROUP BY device, CAST(at / 60 AS INTEGER)
         HAVING SUM(retry) > 0"
   [retry-min-wait retry-first-wait retry-min-wait retry-last-wait retry-growth
    (- from retry-reach) to from]])

(def ^:private retry-chunk-seconds
  "A recount sorts at most this much of the log at once (a day)."
  86400)

(defn- recount-minutes!
  "Count afresh the retries of the minutes [m0, m1)."
  [tx m0 m1]
  (let [[sql ps] (retry-sql (* 60 m0) (* 60 m1))]
    (jdbc/execute! tx ["DELETE FROM minute_retry_count WHERE minute >= ? AND minute < ?" m0 m1])
    (jdbc/execute! tx (into [(str "INSERT INTO minute_retry_count (device, minute, retried, retried_ptr) " sql)] ps))))

(defn recount-retries!
  "Recount the retries (`minute_retry_count`) of every minute a change to
  the lookups at times [from, to] can touch: up to `retry-reach` after
  `to`, whole minutes, a day of the log at a time (`retry-chunk-seconds`),
  so a long span is never sorted at once. Each minute is counted afresh
  from the raw log, so a page read newest first, or a lookup moved to
  another device, leaves the same counts as one read in order. Returns the
  number of chunks counted."
  [tx from to]
  (let [m0    (long (Math/floor (/ from 60.0)))
        m1    (inc (long (Math/floor (/ (+ to retry-reach) 60.0))))
        chunk (quot retry-chunk-seconds 60)]
    (->> (range m0 m1 chunk)
         (reduce (fn [n m] (recount-minutes! tx m (min m1 (+ m chunk))) (inc n)) 0))))

(defn backfill-retries!
  "Count the retries of the whole raw log into `minute_retry_count`
  (`recount-retries!`): the second part of migration 009. `zone` is unused
  (minutes need none). Returns the number of chunks counted."
  [tx _zone]
  (let [{:keys [lo hi]} (jdbc/execute-one! tx ["SELECT MIN(at) AS lo, MAX(at) AS hi FROM lookup"] sql/as-maps)]
    (if lo (recount-retries! tx lo hi) 0)))

(defn insert!
  "Insert `lookups` (each with :id :at :client-ip :device :domain :qtype
  :status :verdict) in transaction `tx`, skipping ids already stored, and add
  the new ones to the counts, their retries recounted (`recount-retries!`).
  Day boundaries use `zone`. Returns the number inserted."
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
      (recount-retries! tx (reduce min (map :at fresh)) (reduce max (map :at fresh))))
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
        (recount-retries! tx (reduce min (map :at moves)) (reduce max (map :at moves)))))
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

;; ---------------------------------------------------------------------------
;; The query-type filter (`whiterose.query-types`) in SQL
;; ---------------------------------------------------------------------------

(def ^:private ptr-table
  {"minute_count" "minute_ptr_count" "hour_count" "hour_ptr_count"})

(defn- since-unit
  "The first `unit` (of `size` seconds) at or after `lo` that a read under
  filter `qt` may count: none before its `:since`."
  [lo size qt]
  (if-let [s (:since qt)]
    (max lo (quot (+ (long s) size -1) size))
    lo))

(defn- count-source
  "[sql params]: a select of the rows (device, `unit`, allowed, blocked,
  other) of count table `table` (`unit` of `size` seconds) with `unit` in
  [lo, hi), as filter `qt` counts them: every lookup (nil), the PTR lookups
  only (:ptr), or the others (:names: the PTR rows come negated, to be
  summed away)."
  [table unit size lo hi qt]
  (let [lo  (since-unit lo size qt)
        sel (fn [t sign]
              (str "SELECT device, " unit ", " sign "allowed AS allowed, " sign "blocked AS blocked, "
                   sign "other AS other FROM " t " WHERE " unit " >= ? AND " unit " < ?"))]
    (case (:kind qt)
      nil    [(sel table "") [lo hi]]
      :ptr   [(sel (ptr-table table) "") [lo hi]]
      :names [(str (sel table "") " UNION ALL " (sel (ptr-table table) "-")) [lo hi lo hi]])))

(defn- raw-cond
  "The condition on the raw log's query type column `col` that filter `qt`
  adds (\"\" for every lookup)."
  [qt col]
  (case (:kind qt)
    nil    ""
    :names (str " AND " col " IS NOT 'PTR'")
    :ptr   (str " AND " col " = 'PTR'")))

(defn- daily-join
  "[join cond]: for the daily counts row `c` (an alias), the PTR counts row
  `p` joined to it and the condition that `c` holds lookups filter `qt`
  counts (\"\" and \"\" without a filter). Only :names is supported."
  [qt c p]
  (if (= :names (:kind qt))
    [(str " LEFT JOIN daily_domain_ptr_count " p " ON " p ".day = " c ".day AND " p ".device = " c ".device"
          " AND " p ".domain_id = " c ".domain_id")
     (str " AND " c ".allowed + " c ".blocked + " c ".other > coalesce(" p ".allowed + " p ".blocked + " p ".other, 0)")]
    ["" ""]))

(defn- daily-col
  "The SQL of verdict column `col` of daily counts row `c` as filter `qt`
  counts it, `p` being its joined PTR row (`daily-join`)."
  [qt c p col]
  (if (= :names (:kind qt))
    (str "(" c "." col " - coalesce(" p "." col ", 0))")
    (str c "." col)))

(defn- since-days
  "`days` (ISO dates) that filter `qt` can count: none before its
  `:since-day`."
  [days qt]
  (if-let [d (:since-day qt)]
    (filterv #(not (neg? (compare % d))) days)
    (vec days)))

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

(defn minute-counts
  "Rows {:device :minute :allowed :blocked :other} with minute in
  [from-minute, to-minute)."
  [ds from-minute to-minute]
  (jdbc/execute! ds ["SELECT device, minute, allowed, blocked, other FROM minute_count
                      WHERE minute >= ? AND minute < ?" from-minute to-minute]
                 sql/as-maps))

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

(defn- counted
  "What a read of the counts in window `w` {:from :to :bucket :edges} selects
  from, as filter `qt` counts them: `hour_count` when every boundary of `w`
  is a whole hour, else `minute_count`. {:t the SQL of a row's start (epoch
  seconds), :src [sql params] the rows (`count-source`), :device [sql
  params] the device a row is, through the merges `intervals`}."
  [{:keys [from to] :as w} intervals qt]
  (let [[table unit size] (if (whole-hours? w) ["hour_count" "hour" 3600] ["minute_count" "minute" 60])
        t                 (str unit " * " size)]
    {:t      t
     :src    (count-source table unit size (quot from size) (quot (+ to size -1) size) qt)
     :device (merges/device-sql intervals "device" {:t t :len size})}))

(defn bar-counts
  "Rows {:device :bar :allowed :blocked :other}: each device's lookups per
  bar of window `w` {:from :to :bucket :edges} (epoch seconds, whole
  minutes; see `bar-index`), bars without any left out. Summed in SQL, from
  the hourly rollup when the bars are whole hours, so a month is read as
  hours, never as minutes. Under filter `qt`, bars before its `:since`
  count nothing and devices left with nothing are left out."
  ([ds w] (bar-counts ds w []))
  ([ds w intervals] (bar-counts ds w intervals nil))
  ([ds w intervals qt]
   (let [{:keys [t] [dev dps] :device [src sps] :src} (counted w intervals qt)
         [bar ps] (bar-index t w)]
     (jdbc/execute! ds (into [(str "SELECT device, bar, SUM(allowed) AS allowed,
                                           SUM(blocked) AS blocked, SUM(other) AS other
                                    FROM (SELECT " dev " AS device, " bar " AS bar, allowed, blocked, other
                                          FROM (" src "))
                                    GROUP BY device, bar"
                                   (when qt " HAVING SUM(allowed) <> 0 OR SUM(blocked) <> 0 OR SUM(other) <> 0"))]
                             (concat dps ps sps))
                    sql/as-maps))))

(defn device-totals
  "{device lookups} in [from, to) (epoch seconds, whole minutes), from the
  hourly rollup when both are whole hours. Under filter `qt`, nothing before
  its `:since`, and devices with none left out."
  ([ds from to] (device-totals ds from to []))
  ([ds from to intervals] (device-totals ds from to intervals nil))
  ([ds from to intervals qt]
   (let [{[dev dps] :device [src sps] :src} (counted {:from from :to to :bucket 3600} intervals qt)]
     (->> (jdbc/execute! ds (into [(str "SELECT device, SUM(n) AS total
                                         FROM (SELECT " dev " AS device, allowed + blocked + other AS n
                                               FROM (" src "))
                                         GROUP BY device"
                                        (when qt " HAVING SUM(n) > 0"))]
                                  (concat dps sps))
                         sql/as-maps)
          (into {} (map (juxt :device :total)))))))

(defn minute-histogram
  "Rows {:device :n :minutes :first_minute}: for each device and each number
  `n` > 0 of lookups a minute in [from, to) had, how many minutes had it and
  the first of them. What a device's busiest and usual minutes are read
  from (`whiterose.device-series/histogram-stats`), at a few rows per device
  whatever the window. The devices come from the hourly rollup, and each
  one's minutes are read along the primary key, which a month of them makes
  much faster than the minute index. With merges, the minutes of a merged
  device's MACs add up first. Under filter `qt` (:names), each minute's PTR
  lookups are taken away, and minutes before its `:since` are left out."
  ([ds from to] (minute-histogram ds from to []))
  ([ds from to intervals] (minute-histogram ds from to intervals nil))
  ([ds from to intervals qt]
   (let [fm (since-unit (quot from 60) 60 qt) tm (quot (+ to 59) 60)
         ps [(quot fm 60) (quot (+ tm 59) 60) fm tm]
         [join n] (if (= :names (:kind qt))
                    [" LEFT JOIN minute_ptr_count p ON p.device = m.device AND p.minute = m.minute"
                     "m.allowed + m.blocked + m.other - coalesce(p.allowed + p.blocked + p.other, 0)"]
                    ["" "m.allowed + m.blocked + m.other"])]
     (if (empty? intervals)
       (jdbc/execute! ds (into [(str "WITH d AS MATERIALIZED (
                                        SELECT DISTINCT device FROM hour_count WHERE hour >= ? AND hour < ?)
                                      SELECT m.device, " n " AS n,
                                             COUNT(*) AS minutes, MIN(m.minute) AS first_minute
                                      FROM d CROSS JOIN minute_count m ON m.device = d.device AND m.minute >= ? AND m.minute < ?"
                                     join "
                                      WHERE " n " > 0
                                      GROUP BY m.device, n")]
                               ps)
                      sql/as-maps)
       (let [[dev dps] (merges/device-sql intervals "m.device" {:t "m.minute * 60" :len 60})]
         (jdbc/execute! ds (into [(str "WITH d AS MATERIALIZED (
                                          SELECT DISTINCT device FROM hour_count WHERE hour >= ? AND hour < ?)
                                        SELECT device, n, COUNT(*) AS minutes, MIN(minute) AS first_minute
                                        FROM (SELECT device, minute, SUM(n) AS n
                                              FROM (SELECT " dev " AS device, m.minute, " n " AS n
                                                    FROM d CROSS JOIN minute_count m
                                                      ON m.device = d.device AND m.minute >= ? AND m.minute < ?"
                                       join ")
                                              GROUP BY device, minute)
                                        WHERE n > 0
                                        GROUP BY device, n")]
                                 (concat (take 2 ps) dps (drop 2 ps)))
                        sql/as-maps))))))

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
  "The domains `device` looked up (`domain-summary`, lists cut to `limit`)
  in the windows `spans` ([[from to] ...]) from the raw log plus on `days`
  (ISO dates) from the daily counts, kept forever
  (`whiterose.view-range/split-days`). Under filter `qt` (:names), PTR
  lookups are left out, and so are the days before its `:since-day`."
  ([ds device split limit] (domain-counts ds device split limit []))
  ([ds device split limit intervals] (domain-counts ds device split limit intervals nil))
  ([ds device {:keys [spans days]} limit intervals qt]
   (let [days        (since-days days qt)
         [join kept] (daily-join qt "c" "p")]
    (domain-summary
     (concat
      (mapcat (fn [[from to]]
                (let [[m mps] (merges/match-sql intervals "l.device" {:t "l.at" :len 0} {:value device})]
                  (jdbc/execute! ds (into [(str "SELECT d.name AS domain, l.verdict, COUNT(*) AS n
                                                 FROM lookup l JOIN domain d ON d.id = l.domain_id
                                                 WHERE " m " AND l.at >= ? AND l.at < ?
                                                   AND l.verdict IN ('allowed', 'blocked')" (raw-cond qt "l.qtype") "
                                                 GROUP BY l.domain_id, l.verdict")]
                                          (concat mps [from to]))
                                 sql/as-maps)))
              spans)
      (when (seq days)
        (->> (let [[m mps] (merges/match-sql intervals "c.device" {:day "c.day"} {:value device})]
               (jdbc/execute! ds (into [(str "SELECT d.name AS domain, SUM(" (daily-col qt "c" "p" "allowed") ") AS allowed,
                                                     SUM(" (daily-col qt "c" "p" "blocked") ") AS blocked
                                              FROM daily_domain_count c JOIN domain d ON d.id = c.domain_id" join "
                                              WHERE c.day IN (" (sql/placeholders (count days)) ") AND " m kept "
                                              GROUP BY c.domain_id")]
                                       (concat days mps))
                              sql/as-maps))
             (mapcat (fn [{:keys [domain allowed blocked]}]
                       [{:domain domain :verdict "allowed" :n allowed}
                        {:domain domain :verdict "blocked" :n blocked}])))))
     limit))))

(defn first-domains
  "The domains each device looked up for the first time on a day in
  [day-from, day-to] (ISO dates): none on an earlier day, from the counts
  kept forever. With `device`, that device's only. [{:device :domain_id
  :domain :company :first_day :first_at :first_verdict :day_allowed
  :day_blocked}]: `:company` is the domain's TrackerDB company (nil when it
  lists none); `:first_at` and `:first_verdict` are the time and verdict of
  the first lookup at or after `since` (the start of `day-from`) still in the
  raw log, nil once pruned; `:day_allowed` and `:day_blocked` the counts of
  the first day. A merged device's MACs are one device (`intervals`). Under
  filter `qt` (:names), PTR lookups do not count, and days before its
  `:since-day` are not searched (on them, any lookup counts as earlier)."
  ([ds opts] (first-domains ds opts []))
  ([ds opts intervals] (first-domains ds opts intervals nil))
  ([ds {:keys [day-from day-to since device]} intervals qt]
   (let [day-from  (let [d (:since-day qt)] (if (and d (neg? (compare day-from d))) d day-from))
         day       {:day "c.day"}
         [dev dps] (merges/device-sql intervals "c.device" day)
         [own ops] (if device (merges/match-sql intervals "c.device" day {:value device}) ["1" []])
         [l lps]   (merges/match-sql intervals "l.device" {:t "l.at" :len 0} {:col "w.device"})
         [e eps]   (merges/match-sql intervals "e.device" {:day "e.day"} {:col "w.device"})
         [k kps]   (merges/match-sql intervals "k.device" {:day "k.day"} {:col "f.device"})
         [cj ck]   (daily-join qt "c" "p")
         [ej ek]   (daily-join qt "e" "pe")
         [kj kk]   (daily-join qt "k" "pk")]
     (if (pos? (compare day-from day-to))
       []
       (jdbc/execute! ds (into [(str "WITH win AS (
                                        SELECT device, domain_id, MIN(day) AS first_day
                                        FROM (SELECT " dev " AS device, c.domain_id, c.day FROM daily_domain_count c" cj "
                                              WHERE c.day >= ? AND c.day <= ? AND " own ck ")
                                        GROUP BY device, domain_id),
                                      firsts AS (
                                        SELECT w.*,
                                               (SELECT l.id FROM lookup l INDEXED BY lookup_domain_at
                                                WHERE l.domain_id = w.domain_id AND l.at >= ? AND " l (raw-cond qt "l.qtype") "
                                                ORDER BY l.at LIMIT 1) AS first_id
                                        FROM win w
                                        WHERE NOT EXISTS (
                                          SELECT 1 FROM daily_domain_count e INDEXED BY daily_domain_count_device_domain" ej "
                                          WHERE " e " AND e.domain_id = w.domain_id AND e.day < ?" ek "))
                                      SELECT f.device, f.domain_id, d.name AS domain, dc.company, f.first_day,
                                             l.at AS first_at, l.verdict AS first_verdict,
                                             SUM(" (daily-col qt "k" "pk" "allowed") ") AS day_allowed,
                                             SUM(" (daily-col qt "k" "pk" "blocked") ") AS day_blocked
                                      FROM firsts f
                                      JOIN domain d ON d.id = f.domain_id
                                      JOIN daily_domain_count k
                                        ON k.day = f.first_day AND k.domain_id = f.domain_id AND " k kj "
                                      LEFT JOIN domain_company dc ON dc.domain_id = f.domain_id
                                      LEFT JOIN lookup l ON l.id = f.first_id
                                      WHERE 1" kk "
                                      GROUP BY f.device, f.domain_id")]
                               (concat dps [day-from day-to] ops [since] lps eps [day-from] kps))
                      sql/as-maps)))))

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

(defn last-lookup-at
  "{device epoch-seconds}: the start of the latest minute with a lookup from
  each of `devices`, from the counts (kept forever). Devices with none are
  left out. A merged device's MACs are one device (`intervals`)."
  ([ds devices] (last-lookup-at ds devices []))
  ([ds devices intervals]
   (if (empty? devices)
     {}
     (let [macs      (vec (merges/macs-of intervals devices))
           [dev dps] (merges/device-sql intervals "device" {:t "minute * 60" :len 60})]
       (->> (jdbc/execute! ds (into [(str "SELECT device, MAX(minute) AS minute
                                           FROM (SELECT " dev " AS device, minute FROM minute_count
                                                 WHERE device IN (" (sql/placeholders (count macs)) "))
                                           GROUP BY device")]
                                    (concat dps macs))
                           sql/as-maps)
            (filter #((set devices) (:device %)))
            (into {} (map (fn [{:keys [device minute]}] [device (* 60 minute)]))))))))

;; ---------------------------------------------------------------------------
;; Hours of the day: the baseline of unusual hours (`whiterose.unusual-hours`)
;; ---------------------------------------------------------------------------

(defn hour-totals
  "{device [[hour n] ...]}: the lookups of each of `devices` per hour (epoch
  seconds / 3600) in [from-hour, to-hour), from the hourly rollup, hours
  with fewer than `min-n` left out, oldest first. Read along the primary
  key, one device at a time, and folded as they come, so a month of hours
  is never a list of row maps. A merged device's MACs are one device
  (`intervals`): their hours add up. Under filter `qt` (:names), each hour's
  PTR lookups are taken away, and hours before its `:since` left out."
  ([ds devices from-hour to-hour min-n] (hour-totals ds devices from-hour to-hour min-n []))
  ([ds devices from-hour to-hour min-n intervals] (hour-totals ds devices from-hour to-hour min-n intervals nil))
  ([ds devices from-hour to-hour min-n intervals qt]
   (let [from-hour (since-unit from-hour 3600 qt)
         [join n]  (if (= :names (:kind qt))
                     [" LEFT JOIN hour_ptr_count p ON p.device = h.device AND p.hour = h.hour"
                      "h.allowed + h.blocked + h.other - coalesce(p.allowed + p.blocked + p.other, 0)"]
                     ["" "h.allowed + h.blocked + h.other"])]
     (reduce (fn [acc device]
               (let [[m mps] (merges/match-sql intervals "h.device" {:t "h.hour * 3600" :len 3600} {:value device})
                     sql     (if (= "h.device = ?" m)
                               [(str "SELECT h.hour AS hour, " n " AS n FROM hour_count h" join "
                                      WHERE h.device = ? AND h.hour >= ? AND h.hour < ?
                                        AND " n " >= ?
                                      ORDER BY h.hour")
                                device from-hour to-hour min-n]
                               (into [(str "SELECT h.hour AS hour, SUM(" n ") AS n FROM hour_count h" join "
                                            WHERE " m " AND h.hour >= ? AND h.hour < ?
                                            GROUP BY h.hour HAVING SUM(" n ") >= ?
                                            ORDER BY h.hour")]
                                     (concat mps [from-hour to-hour min-n])))
                     hours   (reduce (fn [v row] (conj v [(:hour row) (:n row)])) [] (jdbc/plan ds sql))]
                 (cond-> acc (seq hours) (assoc device hours))))
             {}
             (distinct devices)))))

(defn first-hours
  "{device hour}: the first hour (epoch seconds / 3600) with a lookup from
  each of `devices`, from the hourly rollup (kept forever); devices with
  none are left out. A merged device's MACs are one device (`intervals`)."
  ([ds devices] (first-hours ds devices []))
  ([ds devices intervals]
   (if (empty? devices)
     {}
     (let [[m mps] (merges/match-sql intervals "h.device" {:t "h.hour * 3600" :len 3600} {:col "d.device"})]
       (->> (partition-all sql/chunk-size (distinct devices))
            (mapcat (fn [chunk]
                      (jdbc/execute! ds (into [(str "WITH d (device) AS (VALUES "
                                                    (sql/value-rows (count chunk) 1) ")
                                                     SELECT d.device,
                                                            (SELECT MIN(h.hour) FROM hour_count h WHERE " m ") AS hour
                                                     FROM d")]
                                              (concat chunk mps))
                                     sql/as-maps)))
            (into {} (keep (fn [{:keys [device hour]}] (when hour [device hour])))))))))

;; ---------------------------------------------------------------------------
;; Retries by minute: retry bursts (`whiterose.retry-bursts`)
;; ---------------------------------------------------------------------------

(defn retry-minutes
  "{device [[minute retried n] ...]}: the minutes (epoch seconds / 60) in
  [from-minute, to-minute) with retries, oldest first, with each one's
  retries and lookups. A merged device's MACs are one device (`intervals`):
  their minutes add up (their lookups only where they retried). Under
  filter `qt` (:names), PTR lookups and their retries are taken away, and
  minutes before its `:since` left out."
  ([ds from-minute to-minute] (retry-minutes ds from-minute to-minute [] nil))
  ([ds from-minute to-minute intervals qt]
   (let [from-minute (since-unit from-minute 60 qt)
         names?      (= :names (:kind qt))
         [d dps]     (merges/device-sql intervals "r.device" {:t "r.minute * 60" :len 60})
         sql         (str "SELECT " d " AS device, r.minute AS minute,
                                  SUM(r.retried" (when names? " - r.retried_ptr") ") AS retried,
                                  SUM(c.allowed + c.blocked + c.other"
                          (when names? " - coalesce(p.allowed + p.blocked + p.other, 0)") ") AS n
                           FROM minute_retry_count r
                           JOIN minute_count c ON c.device = r.device AND c.minute = r.minute"
                          (when names? " LEFT JOIN minute_ptr_count p ON p.device = r.device AND p.minute = r.minute") "
                           WHERE r.minute >= ? AND r.minute < ?
                           GROUP BY 1, 2
                           ORDER BY 1, 2")]
     (reduce (fn [acc {:keys [device minute retried n]}]
               (cond-> acc
                 (pos? retried) (update device (fnil conj []) [minute retried n])))
             {}
             (jdbc/plan ds (into [sql] (concat dps [from-minute to-minute])))))))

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
  domain): the shape of `bar-counts`. Filter `qt` applies to each lookup's
  query type."
  ([ds target w] (target-bar-counts ds target w []))
  ([ds target w intervals] (target-bar-counts ds target w intervals nil))
  ([ds target {:keys [from to] :as w} intervals qt]
   (let [[ids ps]  (target-ids target)
         [bar bps] (bar-index "at" w)
         [dev dps] (merges/device-sql intervals "device" {:t "at" :len 0})]
     (jdbc/execute! ds (into [(str "SELECT device, bar,
                                           SUM(verdict = 'allowed') AS allowed,
                                           SUM(verdict = 'blocked') AS blocked,
                                           SUM(verdict = 'other') AS other
                                    FROM (SELECT " dev " AS device, " bar " AS bar, verdict
                                          FROM lookup
                                          WHERE domain_id IN (" ids ") AND at >= ? AND at < ?" (raw-cond qt "qtype") ")
                                    GROUP BY device, bar")]
                             (concat dps bps ps [from to]))
                    sql/as-maps))))

(defn target-minute-histogram
  "`minute-histogram` of `target`'s lookups in [from, to), from the raw log,
  under filter `qt`."
  ([ds target from to] (target-minute-histogram ds target from to []))
  ([ds target from to intervals] (target-minute-histogram ds target from to intervals nil))
  ([ds target from to intervals qt]
   (let [[ids ps]  (target-ids target)
         [dev dps] (merges/device-sql intervals "device" {:t "at" :len 0})]
     (jdbc/execute! ds (into [(str "SELECT device, n, COUNT(*) AS minutes, MIN(minute) AS first_minute
                                    FROM (SELECT device, minute, COUNT(*) AS n
                                          FROM (SELECT " dev " AS device, CAST(at / 60 AS INTEGER) AS minute
                                                FROM lookup
                                                WHERE domain_id IN (" ids ") AND at >= ? AND at < ?" (raw-cond qt "qtype") ")
                                          GROUP BY device, minute)
                                    GROUP BY device, n")]
                             (concat dps ps [from to]))
                    sql/as-maps))))

(defn target-device-totals
  "{device lookups} of `target` in [from, to), from the raw log, under
  filter `qt`."
  ([ds target from to] (target-device-totals ds target from to []))
  ([ds target from to intervals] (target-device-totals ds target from to intervals nil))
  ([ds target from to intervals qt]
   (let [[ids ps]  (target-ids target)
         [dev dps] (merges/device-sql intervals "device" {:t "at" :len 0})]
     (->> (jdbc/execute! ds (into [(str "SELECT device, COUNT(*) AS total
                                         FROM (SELECT " dev " AS device FROM lookup
                                               WHERE domain_id IN (" ids ") AND at >= ? AND at < ?" (raw-cond qt "qtype") ")
                                         GROUP BY device")]
                                  (concat dps ps [from to]))
                         sql/as-maps)
          (into {} (map (juxt :device :total)))))))

(defn target-day-totals
  "{device lookups} of `target` on `days` (ISO dates), from the counts kept
  forever; under filter `qt` (:names), without PTR lookups, and none on the
  days before its `:since-day`."
  ([ds target days] (target-day-totals ds target days []))
  ([ds target days intervals] (target-day-totals ds target days intervals nil))
  ([ds target days intervals qt]
   (let [days (since-days days qt)]
     (if (empty? days)
       {}
       (let [[ids ps]    (target-ids target)
             [dev dps]   (merges/device-sql intervals "c.device" {:day "c.day"})
             [join kept] (daily-join qt "c" "p")
             n           (str/join " + " (map #(daily-col qt "c" "p" %) ["allowed" "blocked" "other"]))]
         (->> (jdbc/execute! ds (into [(str "SELECT device, SUM(n) AS total
                                             FROM (SELECT " dev " AS device, " n " AS n
                                                   FROM daily_domain_count c" join "
                                                   WHERE c.domain_id IN (" ids ") AND c.day IN (" (sql/placeholders (count days)) ")" kept ")
                                             GROUP BY device")]
                                      (concat dps ps days))
                             sql/as-maps)
              (into {} (map (juxt :device :total)))))))))

(defn target-day-span
  "The first and last day each of `devices` looked `target` up, from the
  counts kept forever: {device {:first-day :last-day}} (ISO dates); devices
  that never did are left out. A merged device's MACs are one device
  (`intervals`). Under filter `qt` (:names), a day of PTR lookups only does
  not count (one before its `:since-day` always does: it cannot be told)."
  ([ds target devices] (target-day-span ds target devices []))
  ([ds target devices intervals] (target-day-span ds target devices intervals nil))
  ([ds target devices intervals qt]
   (if (empty? devices)
     {}
     (let [[ids ps]    (target-ids target)
           [dev dps]   (merges/device-sql intervals "c.device" {:day "c.day"})
           [join kept] (daily-join qt "c" "p")
           wanted      (set devices)]
       (->> (partition-all sql/chunk-size (merges/macs-of intervals devices))
            (mapcat (fn [chunk]
                      (jdbc/execute! ds (into [(str "SELECT device, MIN(day) AS first_day, MAX(day) AS last_day
                                                     FROM (SELECT " dev " AS device, c.day AS day
                                                           FROM daily_domain_count c" join "
                                                           WHERE c.device IN (" (sql/placeholders (count chunk)) ")
                                                             AND c.domain_id IN (" ids ")" kept ")
                                                     GROUP BY device")]
                                              (concat dps chunk ps))
                                     sql/as-maps)))
            (filter (comp wanted :device))
            ;; A device's MACs may fall in different chunks.
            (reduce (fn [acc {:keys [device first_day last_day]}]
                      (update acc device (fn [{f :first-day l :last-day}]
                                           {:first-day (if (and f (neg? (compare f first_day))) f first_day)
                                            :last-day  (if (and l (pos? (compare l last_day))) l last_day)})))
                    {}))))))

(defn target-at
  "{device at}: for each [device from to] of `spans`, the time of the first
  (`which` :first) or last (:last) lookup of `target` by the device in
  [from, to) still in the raw log; spans with none are left out. A merged
  device's MACs are one device (`intervals`). Filter `qt` applies to each
  lookup's query type."
  ([ds target which spans] (target-at ds target which spans []))
  ([ds target which spans intervals] (target-at ds target which spans intervals nil))
  ([ds target which spans intervals qt]
   (if (empty? spans)
     {}
     (let [[ids ps] (target-ids target)
           [m mps]  (merges/match-sql intervals "l.device" {:t "l.at" :len 0} {:col "s.device"})
           agg      (case which :first "MIN" :last "MAX")]
       (->> (partition-all 300 spans)
            (mapcat (fn [chunk]
                      (jdbc/execute! ds (into [(str "WITH s (device, f, t) AS (VALUES "
                                                    (sql/value-rows (count chunk) 3) ")
                                                     SELECT s.device,
                                                            (SELECT " agg "(l.at) FROM lookup l
                                                             WHERE " m " AND l.at >= s.f AND l.at < s.t
                                                               AND l.domain_id IN (" ids ")" (raw-cond qt "l.qtype") ") AS at
                                                     FROM s")]
                                              (concat (apply concat chunk) mps ps))
                                     sql/as-maps)))
            (into {} (keep (fn [{:keys [device at]}] (when at [device at])))))))))
