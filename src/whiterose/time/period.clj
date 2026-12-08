(ns whiterose.time.period
  "Calendar periods in the zone: days, weeks (Monday to Sunday) and months,
  their first days, their bounds as epoch seconds, the periods before and
  after them, and the local days a window holds. Pure: the zone and the
  times are arguments.

  A `range` is :day, :week or :month."
  (:require [clojure.spec.alpha :as s]
            [whiterose.time :as time])
  (:import (java.time DayOfWeek LocalDate ZoneId)
           (java.time.temporal TemporalAdjusters)))

(defn period-start
  "The first day of the `range` (:day, :week from Monday, :month) holding
  local date `day`."
  ^LocalDate [range ^LocalDate day]
  (case range
    :day   day
    :week  (.with day (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY))
    :month (.withDayOfMonth day 1)))

(defn- plus-periods ^LocalDate [range ^LocalDate day n]
  (case range
    :day   (.plusDays day n)
    :week  (.plusWeeks day n)
    :month (.plusMonths day n)))

(defn previous-period
  "The first day of the `range` before the one holding `day`."
  [range day]
  (plus-periods range (period-start range day) -1))

(defn next-period
  "The first day of the `range` after the one holding `day`."
  [range day]
  (plus-periods range (period-start range day) 1))

(defn period-bounds
  "[start end) of the `range` holding local date `day` in `zone`, as epoch
  seconds (DST-aware)."
  [range ^LocalDate day ^ZoneId zone]
  (let [start (period-start range day)]
    [(time/day-start zone start) (time/day-start zone (plus-periods range start 1))]))

(defn day-bounds
  "[start end) of local date `day` in `zone`, as epoch seconds (DST-aware)."
  [^LocalDate day ^ZoneId zone]
  (period-bounds :day day zone))

(defn before-history?
  "Whether local date `day` in `zone` (or the `range` holding it) ends at or
  before epoch second `history-from`, when whiterose's history starts (nil:
  nothing fetched)."
  ([day zone history-from] (before-history? :day day zone history-from))
  ([range ^LocalDate day ^ZoneId zone history-from]
   (or (nil? history-from) (<= (second (period-bounds range day zone)) history-from))))

(defn day-edges
  "The local midnights in `zone` from epoch second `from` (a midnight) up to
  `to`, as epoch seconds: the edges of a month's daily bars, 23 or 25 hours
  apart where daylight saving time changes."
  [^ZoneId zone from to]
  (->> (iterate #(.plusDays ^LocalDate % 1) (time/local-date zone from))
       (map #(time/day-start zone %))
       (take-while #(<= % to))
       vec))

(defn split-days
  "[from, to) as {:days [ISO date ...] :spans [[from to] ...]}: the local
  days in `zone` lying wholly inside it, and the parts before and after
  them (none when empty). A domain list reads its days from the daily
  counts and only its spans from the raw log. Pure."
  [^ZoneId zone from to]
  (let [start (time/local-date zone from)
        days  (->> (iterate #(.plusDays ^LocalDate % 1) start)
                   (map (fn [d] [d (day-bounds d zone)]))
                   (take-while (fn [[_ [ds _]]] (< ds to)))
                   (filter (fn [[_ [ds de]]] (and (<= from ds) (<= de to)))))]
    (if (empty? days)
      {:days [] :spans [[from to]]}
      (let [a (first (second (first days)))
            b (second (second (last days)))]
        {:days  (mapv (comp str first) days)
         :spans (filterv (fn [[f t]] (< f t)) [[from a] [b to]])}))))

(defn today
  "The local date of epoch second `now` in `zone`."
  [^ZoneId zone now]
  (time/local-date zone now))

(s/def ::range #{:day :week :month})

(s/fdef before-history?
  :args (s/cat :range (s/? ::range) :day #(instance? LocalDate %) :zone #(instance? ZoneId %)
               :history-from (s/nilable number?))
  :ret  boolean?)

(s/fdef period-bounds
  :args (s/cat :range ::range :day #(instance? LocalDate %) :zone #(instance? ZoneId %))
  :ret  (s/and (s/tuple int? int?) #(< (first %) (second %))))

(s/fdef day-edges
  :args (s/cat :zone #(instance? ZoneId %) :from int? :to int?)
  :ret  (s/coll-of int? :kind vector?))

(s/fdef split-days
  :args (s/cat :zone #(instance? ZoneId %) :from number? :to number?)
  :ret  (s/keys :req-un [::days ::spans]))
(s/def ::days (s/coll-of string? :kind vector?))
(s/def ::spans (s/coll-of (s/tuple number? number?) :kind vector?))
