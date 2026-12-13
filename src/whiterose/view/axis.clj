(ns whiterose.view.axis
  "The time axis of a chart and the heading of its window: ticks aligned to
  the local wall clock, and a label for [from to). Pure: the zone and the
  times are arguments."
  (:require [clojure.spec.alpha :as s]
            [whiterose.time :as time]
            [whiterose.time.period :as period])
  (:import (java.time DayOfWeek LocalDate ZoneId ZonedDateTime)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit TemporalAdjusters)))

(def tick-steps-minutes [1 2 5 10 15 30 60 120 180 360 720])
(def tick-steps-days
  "Longer windows tick on local midnights: every day, every other day, every
  Monday, every other Monday."
  [1 2 7 14])

(def ^:private day-label (DateTimeFormatter/ofPattern "EEE, MMM d"))
(def ^:private month-label (DateTimeFormatter/ofPattern "MMMM yyyy"))

(defn- wall-seconds
  "Seconds the local wall clock shows between epoch seconds `from` and `to`:
  an hour more or less than `to` - `from` across a daylight-saving change."
  [^ZoneId zone from to]
  (.between ChronoUnit/SECONDS (.toLocalDateTime (time/zoned zone from)) (.toLocalDateTime (time/zoned zone to))))

(defn- tick-times
  "The local times of ticks every `minutes` from the midnight before `from`,
  or, for windows too long for that, every `days` from the midnight (a
  Monday, for weekly ticks) before it. Ticks hours apart fall on wall-clock
  hours that are multiples of the step, also after a daylight-saving change
  (an hour the clock skips has no tick; one it repeats, one)."
  [^ZoneId zone from to max-ticks]
  (let [start   (.truncatedTo (time/zoned zone from) ChronoUnit/DAYS)
        span    (max (- to from) (wall-seconds zone from to))
        minutes (first (filter #(<= (/ span (* 60 %)) max-ticks) tick-steps-minutes))]
    (if minutes
      (if (<= minutes 60)
        (iterate #(.plusMinutes ^ZonedDateTime % minutes) start)
        (let [hours (quot minutes 60)]
          (->> (iterate #(.plusHours ^ZonedDateTime % 1) start)
               (filter (fn [^ZonedDateTime z]
                         (and (zero? (mod (.getHour z) hours))
                              (= z (.withEarlierOffsetAtOverlap z))))))))
      (let [days  (or (first (filter #(<= (/ span (* 86400 %)) max-ticks) tick-steps-days)) (peek tick-steps-days))
            d0    (cond-> (.toLocalDate start)
                    (>= days 7) (.with (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY)))]
        (map #(.atStartOfDay (.plusDays ^LocalDate d0 (* days %)) zone) (range))))))

(defn ticks
  "Axis ticks for [from to) in `zone`: [{:at epoch :label s}], aligned to the
  local wall clock, at most `max-ticks` of them (default 12). Midnight is
  labeled with the date."
  ([zone from to] (ticks zone from to 12))
  ([^ZoneId zone from to max-ticks]
   (->> (tick-times zone from to max-ticks)
        (map (fn [^ZonedDateTime z] [z (.toEpochSecond z)]))
        (drop-while (fn [[_ at]] (< at from)))
        (take-while (fn [[_ at]] (< at to)))
        (mapv (fn [[^ZonedDateTime z at]]
                {:at    at
                 :label (if (and (zero? (.getHour z)) (zero? (.getMinute z)))
                          (.format day-label z)
                          (.format ^DateTimeFormatter time/hm z))})))))

(defn range-label
  "A heading for [from to) in `zone`: \"Sun, Nov 29 · 00:00–24:00\" within a
  day, \"Mon, Nov 30 – Sun, Dec 6\" for whole days, \"November 2026\" for
  a calendar month."
  [^ZoneId zone from to]
  (let [zf       (time/zoned zone from)
        zt       (time/zoned zone to)
        zt-      (.minusSeconds zt 1)
        midnight #(= % (.truncatedTo ^ZonedDateTime % ChronoUnit/DAYS))]
    (cond
      (= (.toLocalDate zf) (.toLocalDate zt-))
      (str (.format day-label zf) " · " (.format ^DateTimeFormatter time/hm zf) "–"
           (if (and (zero? (.getHour zt)) (zero? (.getMinute zt))) "24:00" (.format ^DateTimeFormatter time/hm zt)))

      (and (midnight zf) (midnight zt) (= [from to] (period/period-bounds :month (.toLocalDate zf) zone)))
      (.format month-label zf)

      (and (midnight zf) (midnight zt))
      (str (.format day-label zf) " – " (.format day-label zt-))

      :else
      (str (.format day-label zf) " " (.format ^DateTimeFormatter time/hm zf) " – " (.format day-label zt) " " (.format ^DateTimeFormatter time/hm zt)))))

(s/fdef range-label
  :args (s/cat :zone #(instance? ZoneId %) :from int? :to int?)
  :ret  string?)

(s/fdef ticks
  :args (s/cat :zone #(instance? ZoneId %) :from int? :to int? :max-ticks (s/? pos-int?))
  :ret  (s/coll-of (s/keys :req-un [::at ::label]) :kind vector?))
(s/def ::at int?)
(s/def ::label string?)
