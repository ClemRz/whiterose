(ns whiterose.store.counts
  "What devices looked up, as the views read it: bars, totals, busiest
  minutes, hours of the day, domain lists and first sightings.

  `bar-counts`, `device-totals` and `minute-histogram` read from `source`:
  `:tables`, every lookup from the counts by time (`minute_count` and its
  hourly rollup `hour_count`), or a target, {:domain name} or {:company
  id} (`whiterose.store.target`), that target's lookups only, from the raw
  log (indexed by domain). Either way the rows have the same shape, so the
  pivot (`whiterose.domain-devices`) draws its traces as the main view does.

  Reads that group or filter by device take the merges in force
  (`intervals`, `whiterose.store.merges/intervals`; none when left out) and
  name the device a row is through `whiterose.store.merges/device-sql`, so
  merged MACs read as one device. Reads of what a view counts also take its
  query-type filter (`qt`, `whiterose.query-types`; nil, every lookup, when
  left out): the PTR counts are subtracted, or read alone
  (`whiterose.store.qtype-sql`)."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [whiterose.domain-summary :as domain-summary]
            [whiterose.store.merges :as merges]
            [whiterose.store.qtype-sql :as qtype-sql]
            [whiterose.store.sql :as sql]
            [whiterose.store.target :as target]))

(defn minute-counts
  "Rows {:device :minute :allowed :blocked :other} with minute in
  [from-minute, to-minute)."
  [ds from-minute to-minute]
  (jdbc/execute! ds ["SELECT device, minute, allowed, blocked, other FROM minute_count
                      WHERE minute >= ? AND minute < ?" from-minute to-minute]
                 sql/as-maps))

;; ---------------------------------------------------------------------------
;; Where the rows come from: the count tables or a target's raw log
;; ---------------------------------------------------------------------------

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
  is a whole hour, else `minute_count` (see `source-rows` for the keys).
  The rows (`whiterose.store.qtype-sql/count-source`) may come negated, so
  `:net?`: a sum can be nothing."
  [{:keys [from to] :as w} intervals qt]
  (let [[table unit size] (if (whole-hours? w) ["hour_count" "hour" 3600] ["minute_count" "minute" 60])
        t                 (str unit " * " size)
        [src sps]         (qtype-sql/count-source table unit size (quot from size) (quot (+ to size -1) size) qt)]
    {:t      t
     :device (merges/device-sql intervals "device" {:t t :len size})
     :from   [(str "(" src ")") sps]
     :cols   "allowed, blocked, other"
     :sum    #(str "SUM(" % ")")
     :n      "allowed + blocked + other"
     :net?   true}))

(defn- target-rows
  "What a read of `target`'s lookups in [from, to) selects from: the raw
  log, by domain, each lookup's query type under filter `qt` (see
  `source-rows` for the keys). A row is one lookup."
  [target from to intervals qt]
  (let [[ids ps] (target/ids-sql target)]
    {:t      "at"
     :device (merges/device-sql intervals "device" {:t "at" :len 0})
     :from   [(str "lookup
                    WHERE domain_id IN (" ids ") AND at >= ? AND at < ?" (qtype-sql/raw-cond qt "qtype"))
              (concat ps [from to])]
     :cols   "verdict"
     :sum    #(str "SUM(verdict = '" % "')")
     :n      "1"
     :net?   false}))

(defn- source-rows
  "What a read of `source` (`:tables` or a target) in window `w` {:from :to
  :bucket :edges} selects from: {:t the SQL of a row's time (epoch
  seconds), :device [sql params] the device a row is, through the merges
  `intervals`, :from [sql params] the rows, :cols the verdict columns a
  row has, :sum verdict -> the SQL of its sum, :n the SQL of a row's
  lookups, :net? whether a sum can be nothing}."
  [source {:keys [from to] :as w} intervals qt]
  (if (= :tables source)
    (counted w intervals qt)
    (target-rows source from to intervals qt)))

;; ---------------------------------------------------------------------------
;; Bars, totals and busiest minutes, of every lookup or of a target
;; ---------------------------------------------------------------------------

(defn bar-counts
  "Rows {:device :bar :allowed :blocked :other}: each device's lookups from
  `source` per bar of window `w` {:from :to :bucket :edges} (epoch seconds,
  whole minutes; see `bar-index`), bars without any left out. Summed in
  SQL; from the count tables, from the hourly rollup when the bars are
  whole hours, so a month is read as hours, never as minutes. Under filter
  `qt`, the count tables' bars before its `:since` count nothing and devices
  left with nothing are left out; a target's lookups are filtered by query
  type."
  ([ds source w] (bar-counts ds source w []))
  ([ds source w intervals] (bar-counts ds source w intervals nil))
  ([ds source w intervals qt]
   (let [{:keys [t cols sum net?] [dev dps] :device [src sps] :from} (source-rows source w intervals qt)
         [bar ps] (bar-index t w)]
     (jdbc/execute! ds (into [(str "SELECT device, bar, " (sum "allowed") " AS allowed,
                                           " (sum "blocked") " AS blocked, " (sum "other") " AS other
                                    FROM (SELECT " dev " AS device, " bar " AS bar, " cols "
                                          FROM " src ")
                                    GROUP BY device, bar"
                                   (when (and qt net?) " HAVING SUM(allowed) <> 0 OR SUM(blocked) <> 0 OR SUM(other) <> 0"))]
                             (concat dps ps sps))
                    sql/as-maps))))

(defn device-totals
  "{device lookups} from `source` in [from, to) (epoch seconds, whole
  minutes); from the count tables, from the hourly rollup when both are
  whole hours. Under filter `qt`, nothing before its `:since` in the count
  tables, and devices with none left out."
  ([ds source from to] (device-totals ds source from to []))
  ([ds source from to intervals] (device-totals ds source from to intervals nil))
  ([ds source from to intervals qt]
   (let [{:keys [n net?] [dev dps] :device [src sps] :from}
         (source-rows source {:from from :to to :bucket 3600} intervals qt)]
     (->> (jdbc/execute! ds (into [(str "SELECT device, SUM(n) AS total
                                         FROM (SELECT " dev " AS device, " n " AS n
                                               FROM " src ")
                                         GROUP BY device"
                                        (when (and qt net?) " HAVING SUM(n) > 0"))]
                                  (concat dps sps))
                         sql/as-maps)
          (into {} (map (juxt :device :total)))))))

(defn- minute-rows
  "What `minute-histogram` reads `source` from in [from, to): {:with [sql
  params] what the query starts with, :device [sql params], :minute the SQL
  of a row's minute, :n of its lookups, :from [sql params] the rows}. From
  the count tables, the devices come from the hourly rollup and each one's
  minutes are read along the primary key, which a month of them makes much
  faster than the minute index; under filter `qt` (:names), each minute's
  PTR lookups are taken away, and minutes before its `:since` left out."
  [source from to intervals qt]
  (if (= :tables source)
    (let [fm       (qtype-sql/since-unit (quot from 60) 60 qt)
          tm       (quot (+ to 59) 60)
          [join n] (if (= :names (:kind qt))
                     [" LEFT JOIN minute_ptr_count p ON p.device = m.device AND p.minute = m.minute"
                      "m.allowed + m.blocked + m.other - coalesce(p.allowed + p.blocked + p.other, 0)"]
                     ["" "m.allowed + m.blocked + m.other"])]
      {:with   ["WITH d AS MATERIALIZED (
                   SELECT DISTINCT device FROM hour_count WHERE hour >= ? AND hour < ?)
                 " [(quot fm 60) (quot (+ tm 59) 60)]]
       :device (merges/device-sql intervals "m.device" {:t "m.minute * 60" :len 60})
       :minute "m.minute"
       :n      n
       :from   [(str "d CROSS JOIN minute_count m ON m.device = d.device AND m.minute >= ? AND m.minute < ?" join)
                [fm tm]]})
    (let [{:keys [t] :as rows} (target-rows source from to intervals qt)]
      (assoc rows :with ["" []] :minute (str "CAST(" t " / 60 AS INTEGER)")))))

(defn minute-histogram
  "Rows {:device :n :minutes :first_minute}: for each device and each number
  `n` > 0 of lookups from `source` a minute in [from, to) had, how many
  minutes had it and the first of them. What a device's busiest and usual
  minutes are read from (`whiterose.device-series/histogram-stats`), at a
  few rows per device whatever the window (see `minute-rows`). With merges,
  the minutes of a merged device's MACs add up first."
  ([ds source from to] (minute-histogram ds source from to []))
  ([ds source from to intervals] (minute-histogram ds source from to intervals nil))
  ([ds source from to intervals qt]
   (let [{:keys [minute n] [with wps] :with [dev dps] :device [src sps] :from}
         (minute-rows source from to intervals qt)]
     (if (and (= :tables source) (empty? intervals))
       (jdbc/execute! ds (into [(str with "SELECT m.device, " n " AS n,
                                             COUNT(*) AS minutes, MIN(m.minute) AS first_minute
                                      FROM " src "
                                      WHERE " n " > 0
                                      GROUP BY m.device, n")]
                               (concat wps sps))
                      sql/as-maps)
       (jdbc/execute! ds (into [(str with "SELECT device, n, COUNT(*) AS minutes, MIN(minute) AS first_minute
                                      FROM (SELECT device, minute, SUM(n) AS n
                                            FROM (SELECT " dev " AS device, " minute " AS minute, " n " AS n
                                                  FROM " src ")
                                            GROUP BY device, minute)
                                      WHERE n > 0
                                      GROUP BY device, n")]
                               (concat wps dps sps))
                      sql/as-maps)))))

;; ---------------------------------------------------------------------------
;; Domains: the open device's lists and first sightings
;; ---------------------------------------------------------------------------

(defn domain-counts
  "The domains `device` looked up (`whiterose.domain-summary/summarize`,
  lists cut to `limit`) in the windows `spans` ([[from to] ...]) from the
  raw log plus on `days` (ISO dates) from the daily counts, kept forever
  (`whiterose.view-range/split-days`). Under filter `qt` (:names), PTR
  lookups are left out, and so are the days before its `:since-day`."
  ([ds device split limit] (domain-counts ds device split limit []))
  ([ds device split limit intervals] (domain-counts ds device split limit intervals nil))
  ([ds device {:keys [spans days]} limit intervals qt]
   (let [days        (qtype-sql/since-days days qt)
         [join kept] (qtype-sql/daily-join qt "c" "p")]
    (domain-summary/summarize
     (concat
      (mapcat (fn [[from to]]
                (let [[m mps] (merges/match-sql intervals "l.device" {:t "l.at" :len 0} {:value device})]
                  (jdbc/execute! ds (into [(str "SELECT d.name AS domain, l.verdict, COUNT(*) AS n
                                                 FROM lookup l JOIN domain d ON d.id = l.domain_id
                                                 WHERE " m " AND l.at >= ? AND l.at < ?
                                                   AND l.verdict IN ('allowed', 'blocked')" (qtype-sql/raw-cond qt "l.qtype") "
                                                 GROUP BY l.domain_id, l.verdict")]
                                          (concat mps [from to]))
                                 sql/as-maps)))
              spans)
      (when (seq days)
        (->> (let [[m mps] (merges/match-sql intervals "c.device" {:day "c.day"} {:value device})]
               (jdbc/execute! ds (into [(str "SELECT d.name AS domain, SUM(" (qtype-sql/daily-col qt "c" "p" "allowed") ") AS allowed,
                                                     SUM(" (qtype-sql/daily-col qt "c" "p" "blocked") ") AS blocked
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
         [cj ck]   (qtype-sql/daily-join qt "c" "p")
         [ej ek]   (qtype-sql/daily-join qt "e" "pe")
         [kj kk]   (qtype-sql/daily-join qt "k" "pk")]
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
                                                WHERE l.domain_id = w.domain_id AND l.at >= ? AND " l (qtype-sql/raw-cond qt "l.qtype") "
                                                ORDER BY l.at LIMIT 1) AS first_id
                                        FROM win w
                                        WHERE NOT EXISTS (
                                          SELECT 1 FROM daily_domain_count e INDEXED BY daily_domain_count_device_domain" ej "
                                          WHERE " e " AND e.domain_id = w.domain_id AND e.day < ?" ek "))
                                      SELECT f.device, f.domain_id, d.name AS domain, dc.company, f.first_day,
                                             l.at AS first_at, l.verdict AS first_verdict,
                                             SUM(" (qtype-sql/daily-col qt "k" "pk" "allowed") ") AS day_allowed,
                                             SUM(" (qtype-sql/daily-col qt "k" "pk" "blocked") ") AS day_blocked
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

;; ---------------------------------------------------------------------------
;; Each device's last minute, and its hours: silent devices
;; (`whiterose.silent-devices`) and unusual hours (`whiterose.unusual-hours`)
;; ---------------------------------------------------------------------------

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
   (let [from-hour (qtype-sql/since-unit from-hour 3600 qt)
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
