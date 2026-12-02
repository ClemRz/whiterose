(ns whiterose.view-range-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.view-range :as vr])
  (:import (java.time LocalDate ZoneId)))

(def zone (ZoneId/of "America/Merida"))           ; UTC-6, no DST
(def now 1796235024)                               ; Wed, Dec 2 2026 12:10:24 local
(def dec-1 (first (vr/day-bounds (LocalDate/parse "2026-12-01") zone)))

(deftest default-view-is-the-last-24-hours
  (let [v (vr/view {} zone now)]
    (is (= :last24 (:mode v)))
    (is (= 86400 (- (:to v) (:from v))))
    (is (zero? (mod (:to v) 60)))
    (is (> (:to v) now))
    (is (= [60 1440] [(:bucket v) (:bars v)]))))

(deftest day-view
  (let [v (vr/view {"day" "2026-12-01"} zone now)]
    (is (= :day (:mode v)))
    (is (= [dec-1 (+ dec-1 86400)] [(:from v) (:to v)]))
    (is (= "Tue, Dec 1 · 00:00–24:00" (vr/range-label zone (:from v) (:to v))))))

(deftest days-follow-daylight-saving
  (let [ny (ZoneId/of "America/New_York")
        [f t] (vr/day-bounds (LocalDate/parse "2026-03-08") ny)]
    (is (= (* 23 3600) (- t f)) "spring forward: a 23-hour day")
    (is (<= (:bars (vr/view {"day" "2026-03-08"} ny now)) 1440))))

(deftest bad-parameters-fall-back
  (testing "a future day shows the last 24 h"
    (is (= :last24 (:mode (vr/view {"day" "2027-01-01"} zone now)))))
  (testing "garbage is ignored"
    (is (= :last24 (:mode (vr/view {"day" "yesterday" "from" "x" "to" "y"} zone now))))
    (is (false? (:zoomed? (vr/view {"day" "2026-12-01" "from" "9" "to" "1"} zone now))))))

(deftest zoom-is-clamped-snapped-and-bounded
  (let [v (vr/view {"day" "2026-12-01" "from" (str (+ dec-1 3601)) "to" (str (+ dec-1 7199))} zone now)]
    (is (:zoomed? v))
    (is (= [(+ dec-1 3600) (+ dec-1 7200)] [(:from v) (:to v)]) "snapped outward to minutes"))
  (testing "a zoom under 5 minutes is refused"
    (is (false? (:zoomed? (vr/view {"day" "2026-12-01" "from" (str dec-1) "to" (str (+ dec-1 120))} zone now)))))
  (testing "a zoom past the day is clamped to it"
    (let [v (vr/view {"day" "2026-12-01" "from" (str (- dec-1 999)) "to" (str (+ dec-1 600))} zone now)]
      (is (= dec-1 (:from v))))))

(deftest links
  (let [day (vr/view {"day" "2026-12-01"} zone now)
        l   (vr/links day)]
    (is (= "?day=2026-11-30" (:prev-day l)))
    (is (= "?day=2026-12-02" (:next-day l)))
    (is (nil? (:zoom-out l)))
    (is (nil? (:next-day (vr/links (vr/view {"day" "2026-12-02"} zone now)))) "no next day after today"))
  (testing "zoom out doubles the window around its middle, back to the base at the end"
    (let [z (vr/view {"day" "2026-12-01" "from" (str (+ dec-1 36000)) "to" (str (+ dec-1 39600))} zone now)]
      (is (= (str "?day=2026-12-01&from=" (+ dec-1 34200) "&to=" (+ dec-1 41400)) (:zoom-out (vr/links z))))
      (is (= "?day=2026-12-01" (:reset (vr/links z)))))
    (let [z (vr/view {"day" "2026-12-01" "from" (str dec-1) "to" (str (+ dec-1 50000))} zone now)]
      (is (= "?day=2026-12-01" (:zoom-out (vr/links z)))))))

(deftest ticks-align-to-the-local-clock
  (let [ts (vr/ticks zone dec-1 (+ dec-1 86400))]
    (is (= "Tue, Dec 1" (:label (first ts))))
    (is (= "02:00" (:label (second ts))))
    (is (<= (count ts) 12)))
  (let [ts (vr/ticks zone (+ dec-1 600) (+ dec-1 2400))]
    (is (= ["00:10" "00:15" "00:20" "00:25" "00:30" "00:35"] (mapv :label ts)))))

(deftest bucket-seconds
  (is (= 60 (vr/bucket-seconds 86400)))
  (is (= 120 (vr/bucket-seconds 86401)))
  (is (= 420 (vr/bucket-seconds (* 7 86400)))))
