(ns whiterose.domain-devices
  "The devices that reach a domain, or any domain of a TrackerDB company, and
  since when: the pivot of `?domain=` and `?company=` (`whiterose.view-range`).

  The traces count the target's lookups only, from the raw log (indexed by
  domain). A day the raw log no longer holds is known from the daily counts
  only: a device that looked the target up on such a day of the window is
  listed, its minutes hatched as not fetched.

  First and last sightings are over all of whiterose's records, as the
  first-seen marks are (`whiterose.first-seen`): the day from the daily
  counts (kept forever), the minute while the raw log still has that day. A
  first sighting in the records' first `whiterose.first-seen/grace-seconds`
  was most likely there before, so it reads \"since records began\"."
  (:require [clojure.spec.alpha :as s]
            [whiterose.first-seen :as first-seen]
            [whiterose.period :as period]
            [whiterose.store.domain-companies :as domain-companies]
            [whiterose.store.counts :as counts]
            [whiterose.store.lookups :as lookups]
            [whiterose.store.target :as target])
  (:import (java.time LocalDate ZoneId)))

(defn target
  "The pivot of view `v`: {:domain name}, {:company id}, or nil. Pure."
  [{:keys [domain company]}]
  (cond domain  {:domain domain}
        company {:company company}))

(defn pruned-days
  "The local days (ISO dates) lying wholly inside [from, to) in `zone` that
  start before `log-from`, the oldest lookup still in the raw log (nil: the
  raw log is empty): days only the daily counts still hold. Pure."
  [^ZoneId zone from to log-from]
  (->> (iterate #(.plusDays ^LocalDate % 1) (period/today zone from))
       (map (fn [d] [d (period/day-bounds d zone)]))
       (take-while (fn [[_ [ds _]]] (< ds to)))
       (filter (fn [[_ [ds de]]] (and (<= from ds) (<= de to) (or (nil? log-from) (< ds log-from)))))
       (mapv (comp str first))))

(defn sighting
  "When a first or last sighting on ISO date `day` was: {:at :exact?}, `at`
  being the raw log's time of it, or nil once pruned, when it is the start of
  the day. Pure."
  [^ZoneId zone day at]
  {:at     (if at (double at) (double (first (period/day-bounds (LocalDate/parse day) zone))))
   :exact? (some? at)})

(defn reach
  "{device {:first sighting :last sighting :since-records? bool}} from
  `spans` ({device {:first-day :last-day}}) and the raw log's times of the
  first lookup on the first day (`firsts`, {device at}) and the last on the
  last day (`lasts`). `:since-records?` when the first sighting falls in the
  records' first `grace-seconds` from `records-from`. Pure."
  [zone spans firsts lasts records-from]
  (into {}
        (map (fn [[device {:keys [first-day last-day]}]]
               (let [f (sighting zone first-day (get firsts device))]
                 [device {:first          f
                          :last           (sighting zone last-day (get lasts device))
                          :since-records? (boolean (and records-from
                                                        (< (:at f) (+ records-from first-seen/grace-seconds))))}])))
        spans))

(defn- day-span [zone day] (period/day-bounds (LocalDate/parse day) zone))

(defn- daily-only
  "{device n}: the lookups of `target` on `days` (consecutive ISO dates)
  that the raw log no longer holds: the daily counts less what is left of
  them in the raw log (a day may be pruned in part). Under query-type filter
  `qt`, the lookups it counts."
  [ds zone target days intervals qt]
  (if (empty? days)
    {}
    (let [kept (counts/device-totals ds target
                                      (first (day-span zone (first days)))
                                      (second (day-span zone (peek days)))
                                      intervals
                                      qt)]
      (into {}
            (keep (fn [[device n]] (let [m (- n (get kept device 0))] (when (pos? m) [device m]))))
            (target/day-totals ds target days intervals qt)))))

(defn for-view
  "The pivot of view `v`, or nil without one: {:target :name :known? :counts
  {:rows :histogram :base-totals} :daily {device n} :reach {device ...} :log-from}.
  `:counts` feed `whiterose.device-series/series`; `:daily` are the lookups
  on days of the base window only the daily counts hold (`pruned-days`);
  `:name` is the domain, or the company's TrackerDB name (its id when
  TrackerDB does not list it: `:known?` false). `records` are
  {:lookups-from}; `intervals` the merges in force
  (`whiterose.store.merges`): a merged device's MACs are one device. Under
  query-type filter `qt` (`whiterose.query-types`) every count, and the
  first and last sightings, leave out the lookups it hides."
  ([ds zone v records] (for-view ds zone v records [] nil))
  ([ds zone v records intervals] (for-view ds zone v records intervals nil))
  ([ds zone {:keys [from to base] :as v} {:keys [lookups-from]} intervals qt]
   (when-let [t (target v)]
     (let [[bf bt]  (or base [from to])
           log-from (lookups/oldest-at ds)
           raw      (counts/device-totals ds t bf bt intervals qt)
           daily    (daily-only ds zone t (pruned-days zone bf bt log-from) intervals qt)
           devices  (into (set (keys raw)) (keys daily))
           spans    (target/day-span ds t devices intervals qt)
           edge     (fn [k which]
                      (target/seen-at ds t which
                                      (mapv (fn [[d span]] (into [d] (day-span zone (get span k)))) spans)
                                      intervals
                                      qt))
           company  (when-let [c (:company t)] (get (domain-companies/names ds [c]) c))]
       {:target   t
        :name     (or (:domain t) company (:company t))
        :known?   (boolean (or (:domain t) company))
        :counts   {:rows        (counts/bar-counts ds t v intervals qt)
                   :histogram   (counts/minute-histogram ds t from to intervals qt)
                   :base-totals (merge-with max raw daily)}
        :daily    daily
        :reach    (reach zone spans (edge :first-day :first) (edge :last-day :last) lookups-from)
        :log-from log-from}))))

(s/def ::at number?)
(s/def ::exact? boolean?)
(s/def ::sighting (s/keys :req-un [::at ::exact?]))
(s/def ::first ::sighting)
(s/def ::last ::sighting)
(s/def ::since-records? boolean?)
(s/def ::first-day string?)
(s/def ::last-day string?)

(s/fdef target
  :args (s/cat :v map?)
  :ret  (s/nilable map?))

(s/fdef pruned-days
  :args (s/cat :zone #(instance? ZoneId %) :from int? :to int? :log-from (s/nilable number?))
  :ret  (s/coll-of string? :kind vector?))

(s/fdef sighting
  :args (s/cat :zone #(instance? ZoneId %) :day string? :at (s/nilable number?))
  :ret  ::sighting)

(s/fdef reach
  :args (s/cat :zone #(instance? ZoneId %)
               :spans (s/map-of string? (s/keys :req-un [::first-day ::last-day]))
               :firsts (s/map-of string? number?) :lasts (s/map-of string? number?)
               :records-from (s/nilable number?))
  :ret  (s/map-of string? (s/keys :req-un [::first ::last ::since-records?])))
