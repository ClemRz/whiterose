(ns whiterose.store.qtype-sql
  "The query-type filter (`whiterose.view.query-types`) in SQL: the pieces a read
  builds its query from so that it counts what filter `qt` counts.

  `qt` is nil (every lookup) or {:kind :since :since-day}: `:kind` :names
  (PTR lookups left out) or :ptr (the PTR lookups only). The counts by time
  (`minute_count`, `hour_count`) have PTR twins to subtract or read alone
  (`count-source`); the daily counts have one to join (`daily-join`,
  `daily-col`); the raw log has the query type of each lookup (`raw-cond`).
  Nothing before `:since` (`since-unit`) or `:since-day` (`since-days`) can
  be told apart, so a filtered read counts none of it. Pure."
  (:require [clojure.spec.alpha :as s]
            [whiterose.view.query-types :as query-types]))

(def ^:private ptr-table
  {"minute_count" "minute_ptr_count" "hour_count" "hour_ptr_count"})

(defn since-unit
  "The first `unit` (of `size` seconds) at or after `lo` that a read under
  filter `qt` may count: none before its `:since`."
  [lo size qt]
  (if-let [s (:since qt)]
    (max lo (quot (+ (long s) size -1) size))
    lo))

(defn count-source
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

(defn raw-cond
  "The condition on the raw log's query type column `col` that filter `qt`
  adds (\"\" for every lookup)."
  [qt col]
  (case (:kind qt)
    nil    ""
    :names (str " AND " col " IS NOT 'PTR'")
    :ptr   (str " AND " col " = 'PTR'")))

(defn daily-join
  "[join cond]: for the daily counts row `c` (an alias), the PTR counts row
  `p` joined to it and the condition that `c` holds lookups filter `qt`
  counts (\"\" and \"\" without a filter). Only :names is supported."
  [qt c p]
  (if (= :names (:kind qt))
    [(str " LEFT JOIN daily_domain_ptr_count " p " ON " p ".day = " c ".day AND " p ".device = " c ".device"
          " AND " p ".domain_id = " c ".domain_id")
     (str " AND " c ".allowed + " c ".blocked + " c ".other > coalesce(" p ".allowed + " p ".blocked + " p ".other, 0)")]
    ["" ""]))

(defn daily-col
  "The SQL of verdict column `col` of daily counts row `c` as filter `qt`
  counts it, `p` being its joined PTR row (`daily-join`)."
  [qt c p col]
  (if (= :names (:kind qt))
    (str "(" c "." col " - coalesce(" p "." col ", 0))")
    (str c "." col)))

(defn since-days
  "`days` (ISO dates) that filter `qt` can count: none before its
  `:since-day`."
  [days qt]
  (if-let [d (:since-day qt)]
    (filterv #(not (neg? (compare % d))) days)
    (vec days)))

(s/def ::qt (s/nilable (s/keys :req-un [::query-types/kind]
                               :opt-un [::query-types/since ::query-types/since-day])))
(s/def ::sql (s/tuple string? (s/coll-of any?)))

(s/fdef since-unit
  :args (s/cat :lo number? :size pos-int? :qt ::qt)
  :ret  number?)

(s/fdef count-source
  :args (s/cat :table (set (keys ptr-table)) :unit string? :size pos-int? :lo number? :hi number? :qt ::qt)
  :ret  ::sql)

(s/fdef raw-cond
  :args (s/cat :qt ::qt :col string?)
  :ret  string?)

(s/fdef daily-join
  :args (s/cat :qt ::qt :c string? :p string?)
  :ret  (s/tuple string? string?))

(s/fdef daily-col
  :args (s/cat :qt ::qt :c string? :p string? :col string?)
  :ret  string?)

(s/fdef since-days
  :args (s/cat :days (s/coll-of string?) :qt ::qt)
  :ret  (s/coll-of string? :kind vector?))
