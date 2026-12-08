(ns whiterose.time
  "Epoch seconds in a zone: the clock, local dates and days, and the short
  formats the page, the trace labels and the hints share (\"10:50\", \"Dec 2
  10:50\", \"Dec 2\"). Pure, except the clock (`now-seconds`,
  `now-whole-seconds`).

  Times are epoch seconds, whole or not: a fraction never moves a time to
  another minute or day."
  (:require [clojure.spec.alpha :as s])
  (:import (java.time Instant LocalDate ZoneId ZonedDateTime)
           (java.time.format DateTimeFormatter)))

(defn now-seconds
  "Now, in epoch seconds with a fraction: what an ingest run or a merge is
  stamped with."
  []
  (/ (System/currentTimeMillis) 1000.0))

(defn now-whole-seconds
  "Now, in whole epoch seconds: what a request reads its view and its
  session at."
  []
  (quot (System/currentTimeMillis) 1000))

(defn- instant ^Instant [at]
  (Instant/ofEpochMilli (long (* 1000 at))))

(defn zoned
  "Epoch seconds `at` as a date-time in `zone`."
  ^ZonedDateTime [^ZoneId zone at]
  (ZonedDateTime/ofInstant (instant at) zone))

(defn local-date
  "The local date of epoch seconds `at` in `zone`."
  ^LocalDate [^ZoneId zone at]
  (LocalDate/ofInstant (instant at) zone))

(defn local-day
  "The ISO date (\"2026-12-02\") of epoch seconds `at` in `zone`: what the
  daily counts are keyed by."
  [zone at]
  (str (local-date zone at)))

(defn day-start
  "The epoch second `day` (a `LocalDate` or an ISO date) starts at in `zone`."
  [^ZoneId zone day]
  (let [^LocalDate d (if (instance? LocalDate day) day (LocalDate/parse day))]
    (.toEpochSecond (.atStartOfDay d zone))))

(def hm
  "\"10:50\"."
  (DateTimeFormatter/ofPattern "HH:mm"))

(def dated-hm
  "\"Dec 2 10:50\"."
  (DateTimeFormatter/ofPattern "MMM d HH:mm"))

(def short-day
  "\"Dec 2\"."
  (DateTimeFormatter/ofPattern "MMM d"))

(defn- fmt [^DateTimeFormatter f zone at]
  (.format f (zoned zone at)))

(defn fmt-time
  "\"Dec 2 10:50\", or nil without `at`."
  [zone at]
  (when at (fmt dated-hm zone at)))

(defn fmt-day
  "\"Dec 2\"."
  [zone at]
  (fmt short-day zone at))

(defn clock
  "\"10:50\", or with `dated?` (a window longer than a day) \"Dec 2 10:50\"."
  [zone at dated?]
  (fmt (if dated? dated-hm hm) zone at))

(defn span-time
  "When a span {:from :to} was: \"03:00–05:00\" (\"23:00–24:00\" when it
  ends at midnight), or with `dated?` (a window longer than a day) \"Dec 2
  03:00–05:00\", and \"Dec 2 23:00–Dec 3 01:00\" across midnight."
  [zone {:keys [from to]} dated?]
  (let [zf    (zoned zone from)
        zt    (zoned zone to)
        day   (.toLocalDate zf)
        same? (= day (.toLocalDate (zoned zone (dec to))))]
    (str (.format ^DateTimeFormatter (if dated? dated-hm hm) zf) "–"
         (cond (and same? (not= day (.toLocalDate zt))) "24:00"
               (or same? (not dated?))                (.format ^DateTimeFormatter hm zt)
               :else                                  (.format ^DateTimeFormatter dated-hm zt)))))

(s/def ::zone #(instance? ZoneId %))
(s/def ::at number?)
(s/def ::from number?)
(s/def ::to number?)
(s/def ::day (s/or :date #(instance? LocalDate %) :iso string?))

(s/fdef zoned
  :args (s/cat :zone ::zone :at ::at)
  :ret  #(instance? ZonedDateTime %))

(s/fdef local-date
  :args (s/cat :zone ::zone :at ::at)
  :ret  #(instance? LocalDate %))

(s/fdef local-day
  :args (s/cat :zone ::zone :at ::at)
  :ret  string?)

(s/fdef day-start
  :args (s/cat :zone ::zone :day ::day)
  :ret  int?)

(s/fdef fmt-time
  :args (s/cat :zone ::zone :at (s/nilable ::at))
  :ret  (s/nilable string?))

(s/fdef fmt-day
  :args (s/cat :zone ::zone :at ::at)
  :ret  string?)

(s/fdef clock
  :args (s/cat :zone ::zone :at ::at :dated? (s/nilable boolean?))
  :ret  string?)

(s/fdef span-time
  :args (s/cat :zone ::zone :span (s/keys :req-un [::from ::to]) :dated? (s/nilable boolean?))
  :ret  string?)
