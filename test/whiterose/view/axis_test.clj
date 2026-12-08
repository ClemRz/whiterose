(ns whiterose.view.axis-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.time.period :as period]
            [whiterose.view.axis :as axis])
  (:import (java.time LocalDate ZoneId)))

(def zone (ZoneId/of "America/Merida"))           ; UTC-6, no DST
(def dec-1 (first (period/day-bounds (LocalDate/parse "2026-12-01") zone)))

(defn- at [day] (first (period/day-bounds (LocalDate/parse day) zone)))

(deftest ticks-align-to-the-local-clock
  (let [ts (axis/ticks zone dec-1 (+ dec-1 86400))]
    (is (= "Tue, Dec 1" (:label (first ts))))
    (is (= "02:00" (:label (second ts))))
    (is (<= (count ts) 12)))
  (let [ts (axis/ticks zone (+ dec-1 600) (+ dec-1 2400))]
    (is (= ["00:10" "00:15" "00:20" "00:25" "00:30" "00:35"] (mapv :label ts)))))

(deftest long-windows-tick-on-midnights
  (let [ts (axis/ticks zone (at "2026-11-16") (at "2026-11-23"))]
    (is (= ["Mon, Nov 16" "Tue, Nov 17" "Wed, Nov 18" "Thu, Nov 19" "Fri, Nov 20" "Sat, Nov 21" "Sun, Nov 22"]
           (mapv :label ts))
        "a week: every day"))
  (let [ts (axis/ticks zone (at "2026-11-01") (at "2026-12-01"))]
    (is (= ["Mon, Nov 2" "Mon, Nov 9" "Mon, Nov 16" "Mon, Nov 23" "Mon, Nov 30"] (mapv :label ts))
        "a month: every Monday"))
  (let [ny (ZoneId/of "America/New_York")
        ts (axis/ticks ny (first (period/day-bounds (LocalDate/parse "2026-10-26") ny))
                       (first (period/day-bounds (LocalDate/parse "2026-11-02") ny)))]
    (is (= (first (period/day-bounds (LocalDate/parse "2026-11-01") ny)) (:at (last ts)))
        "on the midnight after a daylight-saving change, not an hour off")))
