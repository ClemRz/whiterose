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

(deftest ticks-stay-on-the-local-clock-across-daylight-saving
  (let [paris (ZoneId/of "Europe/Paris")
        day   #(period/day-bounds (LocalDate/parse %) paris)]
    (let [[f t] (day "2026-03-29")]
      (is (= ["Sun, Mar 29" "04:00" "06:00" "08:00" "10:00" "12:00" "14:00" "16:00" "18:00" "20:00" "22:00"]
             (mapv :label (axis/ticks paris f t)))
          "the clock skips 02:00, so the even hours after it keep their ticks"))
    (let [[f t] (day "2026-10-25")]
      (is (= ["Sun, Oct 25" "03:00" "06:00" "09:00" "12:00" "15:00" "18:00" "21:00"]
             (mapv :label (axis/ticks paris f t)))
          "a 25-hour day ticks every 3 hours of the clock"))
    (let [[f] (day "2026-03-29")
          from (+ f (* 12 3600))]
      (is (= ["14:00" "16:00" "18:00" "20:00" "22:00" "Mon, Mar 30" "02:00" "04:00" "06:00" "08:00" "10:00" "12:00"]
             (mapv :label (axis/ticks paris from (+ from 86400))))
          "the last 24 h after the change keep the midnight tick and its date")))
  (let [london (ZoneId/of "Europe/London")
        [f]    (period/day-bounds (LocalDate/parse "2026-03-29") london)
        ts     (axis/ticks london f (+ f 86400))]
    (is (<= (count ts) 12) "25 hours of clock in 24 h: still at most 12 ticks")
    (is (every? #(re-matches #"\d\d:00|.*Mar.*" %) (map :label ts)))))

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
