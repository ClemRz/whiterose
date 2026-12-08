(ns whiterose.store.retries
  "Retries: lookups asked again after a longer wait, counted per device and
  minute in `minute_retry_count` (`whiterose.retry-bursts` reads them).

  The count of a minute is always made afresh from the raw log
  (`recount-retries!`), so the order lookups arrive in, or a lookup moved to
  another device, never changes it."
  (:require [next.jdbc :as jdbc]
            [whiterose.store.merges :as merges]
            [whiterose.store.qtype-sql :as qtype-sql]
            [whiterose.store.sql :as sql]))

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

(defn retry-minutes
  "{device [[minute retried n] ...]}: the minutes (epoch seconds / 60) in
  [from-minute, to-minute) with retries, oldest first, with each one's
  retries and lookups. A merged device's MACs are one device (`intervals`):
  their minutes add up (their lookups only where they retried). Under
  filter `qt` (:names), PTR lookups and their retries are taken away, and
  minutes before its `:since` left out."
  ([ds from-minute to-minute] (retry-minutes ds from-minute to-minute [] nil))
  ([ds from-minute to-minute intervals qt]
   (let [from-minute (qtype-sql/since-unit from-minute 60 qt)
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
