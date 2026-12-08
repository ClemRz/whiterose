(ns whiterose.unusual-hours
  "Activity at a device's unusual hours: hours of the day when the device is
  usually quiet, and in which it was busy.

  A device's baseline is learned from its lookups per local hour of the day
  over the `history-days` days before the view's base window (the day, the
  last 24 h, the week or the month), from the hourly rollup: the window
  never teaches itself, and zooming never changes it. The usual level of an
  hour of the day is a high percentile of its days (`usual-rank`), so what a
  device did on a day or two of the four weeks is not usual. An hour of the
  day is usually quiet when its usual level is a small share
  (`quiet-share`) of the device's busiest hour; an hour of the window is
  unusual when its hour of the day is usually quiet and the device was busy
  in it, at least `busy-share` of its busiest hour and `min-lookups`.

  No baseline until there is enough history (`min-days` whole days of both
  whiterose's records and the device's own): a device is `:learning` rather
  than flagged everywhere. Hours of the day are local (`zone`): a
  daylight-saving hour that repeats adds to its hour of the day, one that
  is skipped has no lookups. In a zone whose offset is not whole hours, an
  hour of the rollup counts for the local hour it starts in.

  A mark, not a verdict, as the picks are (`whiterose.device-picks`);
  nothing leaves the network. A span is {:from :to :n :quiet [from to]}:
  epoch seconds, its lookups, and the usually quiet hours of the day it
  falls in. The chart reads spans from the `data-unusual` attribute
  (`encode`)."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [whiterose.store.lookups :as lookups])
  (:import (java.time Instant LocalDate ZoneId ZonedDateTime)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)))

(def history-days
  "A baseline learns from this many days before the window (four weeks)..."
  28)

(def min-days
  "...and is none until it has this many whole days of history."
  7)

(def usual-rank
  "The usual level of an hour of the day is this percentile of its days
  (nearest rank, days without lookups counting as zero): over four weeks,
  the third busiest day, so what happens on a day or two is not usual."
  0.9)

(def quiet-share
  "An hour of the day is usually quiet when its usual level is at most this
  share of the device's busiest usual hour..."
  0.1)

(def busy-share
  "...and an hour of the window in it is unusual when the device made at
  least this share of its busiest usual hour..."
  0.25)

(def min-lookups
  "...and at least this many lookups, so a near-idle device's few lookups
  stay unmarked."
  20)

(defn- local ^ZonedDateTime [^ZoneId zone at]
  (ZonedDateTime/ofInstant (Instant/ofEpochSecond (long at)) zone))

(defn- day-start [^LocalDate day ^ZoneId zone]
  (.toEpochSecond (.atStartOfDay day zone)))

(defn- first-whole-day
  "The first local date in `zone` that starts at or after epoch second `at`."
  ^LocalDate [^ZoneId zone at]
  (let [d (.toLocalDate (local zone at))]
    (if (< (day-start d zone) at) (.plusDays d 1) d)))

(defn history
  "[from to): the local dates a baseline for a window starting at epoch
  second `start` learns from, in `zone`: the `history-days` days before the
  window's day, from the first whole day of both the device's first lookup
  (`first-at`) and whiterose's records (`fetched-from`) on. Empty (`from` =
  `to`) when either is nil or not before the window's day. Pure."
  [^ZoneId zone start first-at fetched-from]
  (let [to (.toLocalDate (local zone start))]
    (if (or (nil? first-at) (nil? fetched-from))
      [to to]
      (let [from (reduce (fn [^LocalDate a ^LocalDate b] (if (.isAfter b a) b a))
                         (.minusDays to history-days)
                         [(first-whole-day zone first-at) (first-whole-day zone fetched-from)])]
        [(if (.isAfter from to) to from) to]))))

(defn days-between
  "The number of days in [from to) (local dates). Pure."
  [^LocalDate from ^LocalDate to]
  (max 0 (.between ChronoUnit/DAYS from to)))

(defn by-hour-of-day
  "{hour-of-day [n ...]}: the lookups of `hours` ([[epoch-hour n] ...]) per
  local day and hour of the day (0-23) in `zone`, on the days [from, to)
  only: each hour of the day lists its days with lookups. A daylight-saving
  hour that repeats adds to its hour of the day. Pure."
  [^ZoneId zone hours ^LocalDate from ^LocalDate to]
  (->> hours
       (reduce (fn [acc [h n]]
                 (let [z (local zone (* 3600 h))
                       d (.toLocalDate z)]
                   (if (and (not (.isBefore d from)) (.isBefore d to))
                     (update acc [d (.getHour z)] (fnil + 0) n)
                     acc)))
               {})
       (reduce (fn [acc [[_ hod] n]] (update acc hod (fnil conj []) n)) {})))

(defn usual-level
  "The usual level of an hour of the day over `days` days: the `usual-rank`
  percentile (nearest rank) of `counts`, its lookups on the days it had any,
  the other days counting as zero. Pure."
  [days counts]
  (let [sorted (vec (sort counts))
        zeros  (- days (count sorted))
        rank   (long (Math/ceil (* usual-rank days)))]
    (if (or (empty? sorted) (<= rank zeros))
      0
      (sorted (min (dec (count sorted)) (max 0 (- rank zeros 1)))))))

(defn baseline
  "A device's baseline from `days` days of history and its lookups per hour
  of the day on them (`by-hour-of-day`): {:state :ready :days :usual [24
  levels] :busy :quiet [24 booleans]}, or {:state :learning :days} before
  `min-days` days, or when its usual hours had no lookup at all (nothing to
  stand out from). Pure."
  [days by-hour]
  (let [usual (mapv #(usual-level days (get by-hour % [])) (range 24))
        busy  (reduce max 0 usual)]
    (if (or (< days min-days) (zero? busy))
      {:state :learning :days days}
      {:state :ready
       :days  days
       :usual usual
       :busy  busy
       :quiet (mapv #(<= % (* quiet-share busy)) usual)})))

(defn quiet-span
  "[from to]: the usually quiet hours of the day around hour `hod`, from
  `quiet` (24 booleans, not all of them true), `to` exclusive (1 to 24);
  `from` >= `to` when the span wraps midnight. Pure."
  [quiet hod]
  (let [q?   #(nth quiet (mod % 24))
        back (count (take-while #(q? (- hod %)) (range 1 24)))
        fwd  (count (take-while #(q? (+ hod %)) (range 1 24)))
        to   (mod (+ hod fwd 1) 24)]
    [(mod (- hod back) 24) (if (zero? to) 24 to)]))

(defn unusual?
  "Whether `n` lookups in an hour at hour of the day `hod` are unusual for
  `baseline`: the hour of the day is usually quiet and `n` is busy. Pure."
  [{:keys [state quiet busy]} hod n]
  (boolean (and (= :ready state)
                (nth quiet hod)
                (>= n (max min-lookups (* busy-share busy))))))

(defn spans
  "The unusual hours of `hours` ([[epoch-hour n] ...]) for `baseline` in
  `zone`: [{:from :to :n :quiet}], oldest first, consecutive hours in the
  same quiet span merged. None while learning. Pure."
  [baseline ^ZoneId zone hours]
  (if (not= :ready (:state baseline))
    []
    (->> (sort-by first hours)
         (keep (fn [[h n]]
                 (let [hod (.getHour (local zone (* 3600 h)))]
                   (when (unusual? baseline hod n)
                     {:from (* 3600 h) :to (* 3600 (inc h)) :n n :quiet (quiet-span (:quiet baseline) hod)}))))
         (reduce (fn [acc {:keys [from] :as span}]
                   (let [prev (peek acc)]
                     (if (and prev (= from (:to prev)) (= (:quiet span) (:quiet prev)))
                       (conj (pop acc) (assoc prev :to (:to span) :n (+ (:n prev) (:n span))))
                       (conj acc span))))
                 []))))

(defn quiet-hours
  "The usually quiet spans of the day of `baseline`, as `quiet-span`
  ([from to], wrapping midnight when `from` >= `to`), ordered by `from`;
  none while learning (or for no baseline). Pure."
  [{:keys [state quiet]}]
  (if (not= :ready state)
    []
    (->> (range 24)
         (filter #(nth quiet %))
         (map #(quiet-span quiet %))
         distinct
         (sort-by first)
         vec)))

(defn quiet-windows
  "The hours of the window [from, to) that `baseline` has usually quiet, in
  `zone`: [{:from :to :quiet}], epoch seconds clipped to the window,
  consecutive hours of one quiet span merged. Hours are the rollup's, each
  counting for the local hour it starts in, as in `spans`. None while
  learning (or for no baseline). Pure."
  [baseline ^ZoneId zone from to]
  (if (not= :ready (:state baseline))
    []
    (->> (range (quot (long from) 3600) (long (Math/ceil (/ to 3600.0))))
         (keep (fn [h]
                 (let [hod (.getHour (local zone (* 3600 h)))]
                   (when (nth (:quiet baseline) hod)
                     {:from  (max (long from) (* 3600 h))
                      :to    (min (long to) (* 3600 (inc h)))
                      :quiet (quiet-span (:quiet baseline) hod)}))))
         (reduce (fn [acc {:keys [from] :as w}]
                   (let [prev (peek acc)]
                     (if (and prev (= from (:to prev)) (= (:quiet w) (:quiet prev)))
                       (conj (pop acc) (assoc prev :to (:to w)))
                       (conj acc w))))
                 []))))

(def ^:private hm (DateTimeFormatter/ofPattern "HH:mm"))
(def ^:private dated-hm (DateTimeFormatter/ofPattern "MMM d HH:mm"))

(defn- hod-text [h] (format "%02d:00" (long h)))

(defn span-time
  "\"03:00–05:00\" (\"23:00–24:00\" when it ends at midnight), or with
  `dated?` (a window longer than a day) \"Dec 2 03:00–05:00\", and \"Dec 2
  23:00–Dec 3 01:00\" across midnight. Pure."
  [^ZoneId zone {:keys [from to]} dated?]
  (let [zf    (local zone from)
        zt    (local zone to)
        day   (.toLocalDate zf)
        same? (= day (.toLocalDate (local zone (dec to))))]
    (str (.format ^DateTimeFormatter (if dated? dated-hm hm) zf) "–"
         (cond (and same? (not= day (.toLocalDate zt))) "24:00"
               (or same? (not dated?))                (.format ^DateTimeFormatter hm zt)
               :else                                  (.format ^DateTimeFormatter dated-hm zt)))))

(defn quiet-label
  "\"usually quiet 01:00–06:00\" for a `quiet-span`. Pure."
  [[qf qt]]
  (str "usually quiet " (hod-text qf) "–" (hod-text qt)))

(defn quiet-text
  "A device's usually quiet hours of the day in words: \"usually quiet
  01:00–06:00, 13:00–14:00\"; nil while learning. Pure."
  [baseline]
  (when-let [qs (seq (quiet-hours baseline))]
    (str "usually quiet " (str/join ", " (map (fn [[qf qt]] (str (hod-text qf) "–" (hod-text qt))) qs)))))

(defn label
  "What an unusual `span` says: \"unusual 03:00–05:00 · 1,234 lookups ·
  usually quiet 01:00–06:00\", its time dated as `span-time`. Pure."
  [zone {:keys [n quiet] :as span} dated?]
  (str "unusual " (span-time zone span dated?)
       " · " (format "%,d" (long n)) (if (= 1 n) " lookup" " lookups")
       " · " (quiet-label quiet)))

(defn encode
  "The `data-unusual` attribute for `spans`: \"from|to|label\" entries joined
  by \";\". Pure."
  [zone spans dated?]
  (str/join ";" (map (fn [{:keys [from to] :as span}]
                       (str from "|" to "|" (str/replace (label zone span dated?) #"[;|]" " ")))
                     spans)))

(defn encode-quiet
  "The `data-quiet` attribute for `windows` (`quiet-windows`):
  \"from|to|usually quiet 01:00–06:00\" entries joined by \";\". Pure."
  [windows]
  (str/join ";" (map (fn [{:keys [from to quiet]}] (str from "|" to "|" (quiet-label quiet))) windows)))

(defn- ceil-hour [t] (long (Math/ceil (/ t 3600.0))))

(defn for-view
  "{device {:baseline :spans}} for the cards `devices` (keys) of view `v`:
  each one's `baseline`, learned from the days before its base window
  (`history`), and its unusual hours (`spans`) in the visible window, whose
  hours may reach past its edges. `fetched-from` is when whiterose's records
  begin. A device still learning costs no read of its hours. A merged
  device's MACs are one device (`intervals`, `whiterose.store.merges`).

  Under a query-type filter `qt` (`whiterose.query-types`), the baseline and
  the window count the same lookups (PTR ones left out), so like is weighed
  with like; its history starts no earlier than the filter's `:since`, when
  PTR lookups begin to be told apart."
  ([ds zone v devices fetched-from] (for-view ds zone v devices fetched-from [] nil))
  ([ds zone v devices fetched-from intervals] (for-view ds zone v devices fetched-from intervals nil))
  ([ds ^ZoneId zone {:keys [from to base]} devices fetched-from intervals qt]
   (let [start   (first (or base [from to]))
         records (if-let [s (:since qt)] (some-> fetched-from (max s)) fetched-from)
         firsts  (lookups/first-hours ds devices intervals)
         hist    (into {} (map (fn [d] [d (history zone start (some-> (get firsts d) (* 3600)) records)]))
                       devices)
         ripe    (filterv #(>= (apply days-between (get hist %)) min-days) devices)
         day     (.toLocalDate (local zone start))
         past    (lookups/hour-totals ds ripe
                                      (quot (day-start (.minusDays day history-days) zone) 3600)
                                      (ceil-hour (day-start day zone))
                                      1
                                      intervals
                                      qt)
         bases   (into {} (map (fn [d]
                                 (let [[f t] (get hist d)]
                                   [d (baseline (days-between f t) (by-hour-of-day zone (get past d []) f t))])))
                       devices)
         ready   (filterv #(= :ready (:state (get bases %))) devices)
         now     (lookups/hour-totals ds ready (quot from 3600) (ceil-hour to) min-lookups intervals qt)]
     (into {}
           (map (fn [d] [d {:baseline (get bases d) :spans (spans (get bases d) zone (get now d []))}]))
           devices))))

(s/def ::zone #(instance? ZoneId %))
(s/def ::date #(instance? LocalDate %))
(s/def ::hours (s/coll-of (s/tuple int? nat-int?)))
(s/def ::days nat-int?)
(s/def ::state #{:ready :learning})
(s/def ::usual (s/coll-of nat-int? :kind vector? :count 24))
(s/def ::quiet (s/coll-of boolean? :kind vector? :count 24))
(s/def ::busy pos-int?)
(s/def ::baseline (s/keys :req-un [::state ::days] :opt-un [::usual ::busy ::quiet]))
(s/def ::from int?)
(s/def ::to int?)
(s/def ::n pos-int?)
(s/def ::quiet-span (s/tuple (s/int-in 0 24) (s/int-in 1 25)))
(s/def ::span (s/and (s/keys :req-un [::from ::to ::n]) #(< (:from %) (:to %)) #(s/valid? ::quiet-span (:quiet %))))

(s/fdef history
  :args (s/cat :zone ::zone :start number? :first-at (s/nilable number?) :fetched-from (s/nilable number?))
  :ret  (s/and (s/tuple ::date ::date) (fn [[^LocalDate f t]] (not (.isAfter f t)))))

(s/fdef days-between
  :args (s/cat :from ::date :to ::date)
  :ret  nat-int?)

(s/fdef by-hour-of-day
  :args (s/cat :zone ::zone :hours ::hours :from ::date :to ::date)
  :ret  (s/map-of (s/int-in 0 24) (s/coll-of nat-int? :kind vector?)))

(s/fdef usual-level
  :args (s/cat :days nat-int? :counts (s/coll-of nat-int?))
  :ret  nat-int?)

(s/fdef baseline
  :args (s/cat :days nat-int? :by-hour (s/map-of (s/int-in 0 24) (s/coll-of nat-int?)))
  :ret  ::baseline)

(s/fdef quiet-span
  :args (s/cat :quiet (s/and ::quiet #(not-every? true? %)) :hod (s/int-in 0 24))
  :ret  ::quiet-span)

(s/fdef unusual?
  :args (s/cat :baseline ::baseline :hod (s/int-in 0 24) :n nat-int?)
  :ret  boolean?)

(s/fdef spans
  :args (s/cat :baseline ::baseline :zone ::zone :hours ::hours)
  :ret  (s/coll-of ::span :kind vector?))

(s/fdef span-time
  :args (s/cat :zone ::zone :span (s/keys :req-un [::from ::to]) :dated? boolean?)
  :ret  string?)

(s/fdef label
  :args (s/cat :zone ::zone :span ::span :dated? boolean?)
  :ret  string?)

(s/fdef encode
  :args (s/cat :zone ::zone :spans (s/coll-of ::span) :dated? boolean?)
  :ret  string?)

(s/def ::window (s/and (s/keys :req-un [::from ::to]) #(< (:from %) (:to %)) #(s/valid? ::quiet-span (:quiet %))))

(s/fdef quiet-hours
  :args (s/cat :baseline (s/nilable ::baseline))
  :ret  (s/coll-of ::quiet-span :kind vector?))

(s/fdef quiet-windows
  :args (s/and (s/cat :baseline (s/nilable ::baseline) :zone ::zone :from nat-int? :to nat-int?)
               #(<= (:from %) (:to %)))
  :ret  (s/coll-of ::window :kind vector?))

(s/fdef quiet-text
  :args (s/cat :baseline (s/nilable ::baseline))
  :ret  (s/nilable string?))
