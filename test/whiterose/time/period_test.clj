(ns whiterose.time.period-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.time.period :as period])
  (:import (java.time LocalDate ZoneId)))

(def zone (ZoneId/of "America/Merida"))           ; UTC-6, no DST

(defn- at [day] (first (period/day-bounds (LocalDate/parse day) zone)))

(deftest a-day-before-the-history
  (let [zone (java.time.ZoneId/of "UTC")
        day  (java.time.LocalDate/parse "2026-11-24")
        end  (second (period/day-bounds day zone))]
    (is (period/before-history? day zone end) "ends exactly when the history starts")
    (is (not (period/before-history? day zone (dec end))))
    (is (period/before-history? day zone nil) "nothing fetched")))

(deftest the-whole-days-of-a-window
  (is (= {:days ["2026-11-16" "2026-11-17"] :spans [[(- (at "2026-11-16") 600) (at "2026-11-16")]
                                                     [(at "2026-11-18") (+ (at "2026-11-18") 60)]]}
         (period/split-days zone (- (at "2026-11-16") 600) (+ (at "2026-11-18") 60))))
  (is (= {:days ["2026-11-16"] :spans []} (period/split-days zone (at "2026-11-16") (at "2026-11-17"))) "one whole day")
  (is (= {:days [] :spans [[(at "2026-11-16") (+ (at "2026-11-16") 3600)]]}
         (period/split-days zone (at "2026-11-16") (+ (at "2026-11-16") 3600)))
      "an hour: no whole day"))

(deftest a-period-before-the-history
  (is (period/before-history? :week (LocalDate/parse "2026-11-18") zone (at "2026-11-23")))
  (is (not (period/before-history? :week (LocalDate/parse "2026-11-18") zone (dec (at "2026-11-23")))))
  (is (not (period/before-history? :month (LocalDate/parse "2026-11-18") zone (at "2026-11-23"))))
  (is (= (LocalDate/parse "2026-10-01") (period/previous-period :month (LocalDate/parse "2026-11-18"))))
  (is (= (LocalDate/parse "2026-11-23") (period/next-period :week (LocalDate/parse "2026-11-18")))))
