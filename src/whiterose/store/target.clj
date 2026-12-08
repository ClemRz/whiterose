(ns whiterose.store.target
  "The reads of the pivot (`whiterose.domain-devices`) that only a target
  has: a domain, {:domain name}, or a TrackerDB company's domains,
  {:company id}. Its bars, minutes and totals are the main view's reads
  with the target as their source (`whiterose.store.counts`).

  A merged device's MACs are one device (`intervals`, none when left out),
  and filter `qt` (`whiterose.query-types`, nil for every lookup) applies as
  in the main view (`whiterose.store.qtype-sql`)."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [whiterose.store.merges :as merges]
            [whiterose.store.qtype-sql :as qtype-sql]
            [whiterose.store.sql :as sql]))

(defn ids-sql
  "[sql params] selecting the domain ids of `target`: {:domain name}, that
  domain; {:company id}, every stored domain of that TrackerDB company."
  [{:keys [domain company]}]
  (if domain
    ["SELECT id FROM domain WHERE name = ?" [domain]]
    ["SELECT domain_id FROM domain_company WHERE company = ?" [company]]))

(defn day-totals
  "{device lookups} of `target` on `days` (ISO dates), from the counts kept
  forever; under filter `qt` (:names), without PTR lookups, and none on the
  days before its `:since-day`."
  ([ds target days] (day-totals ds target days []))
  ([ds target days intervals] (day-totals ds target days intervals nil))
  ([ds target days intervals qt]
   (let [days (qtype-sql/since-days days qt)]
     (if (empty? days)
       {}
       (let [[ids ps]    (ids-sql target)
             [dev dps]   (merges/device-sql intervals "c.device" {:day "c.day"})
             [join kept] (qtype-sql/daily-join qt "c" "p")
             n           (str/join " + " (map #(qtype-sql/daily-col qt "c" "p" %) ["allowed" "blocked" "other"]))]
         (->> (jdbc/execute! ds (into [(str "SELECT device, SUM(n) AS total
                                             FROM (SELECT " dev " AS device, " n " AS n
                                                   FROM daily_domain_count c" join "
                                                   WHERE c.domain_id IN (" ids ") AND c.day IN (" (sql/placeholders (count days)) ")" kept ")
                                             GROUP BY device")]
                                      (concat dps ps days))
                             sql/as-maps)
              (into {} (map (juxt :device :total)))))))))

(defn day-span
  "The first and last day each of `devices` looked `target` up, from the
  counts kept forever: {device {:first-day :last-day}} (ISO dates); devices
  that never did are left out. Under filter `qt` (:names), a day of PTR
  lookups only does not count (one before its `:since-day` always does: it
  cannot be told)."
  ([ds target devices] (day-span ds target devices []))
  ([ds target devices intervals] (day-span ds target devices intervals nil))
  ([ds target devices intervals qt]
   (if (empty? devices)
     {}
     (let [[ids ps]    (ids-sql target)
           [dev dps]   (merges/device-sql intervals "c.device" {:day "c.day"})
           [join kept] (qtype-sql/daily-join qt "c" "p")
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

(defn seen-at
  "{device at}: for each [device from to] of `spans`, the time of the first
  (`which` :first) or last (:last) lookup of `target` by the device in
  [from, to) still in the raw log; spans with none are left out. Filter
  `qt` applies to each lookup's query type."
  ([ds target which spans] (seen-at ds target which spans []))
  ([ds target which spans intervals] (seen-at ds target which spans intervals nil))
  ([ds target which spans intervals qt]
   (if (empty? spans)
     {}
     (let [[ids ps] (ids-sql target)
           [m mps]  (merges/match-sql intervals "l.device" {:t "l.at" :len 0} {:col "s.device"})
           agg      (case which :first "MIN" :last "MAX")]
       (->> (partition-all 300 spans)
            (mapcat (fn [chunk]
                      (jdbc/execute! ds (into [(str "WITH s (device, f, t) AS (VALUES "
                                                    (sql/value-rows (count chunk) 3) ")
                                                     SELECT s.device,
                                                            (SELECT " agg "(l.at) FROM lookup l
                                                             WHERE " m " AND l.at >= s.f AND l.at < s.t
                                                               AND l.domain_id IN (" ids ")" (qtype-sql/raw-cond qt "l.qtype") ") AS at
                                                     FROM s")]
                                              (concat (apply concat chunk) mps ps))
                                     sql/as-maps)))
            (into {} (keep (fn [{:keys [device at]}] (when at [device at])))))))))

(s/def ::domain string?)
(s/def ::company string?)
(s/def ::target (s/or :domain (s/keys :req-un [::domain]) :company (s/keys :req-un [::company])))

(s/fdef ids-sql
  :args (s/cat :target ::target)
  :ret  (s/tuple string? (s/coll-of string? :kind vector?)))
