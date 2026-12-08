(ns whiterose.unusual-hours-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [whiterose.test-db :refer [*ds* with-db]]
            [whiterose.unusual-hours :as unusual])
  (:import (java.time Instant LocalDate ZoneId)))

(use-fixtures :each with-db)

(def utc (ZoneId/of "UTC"))
(def paris (ZoneId/of "Europe/Paris"))

(defn- epoch [s] (.getEpochSecond (Instant/parse s)))
(defn- hour-of [s] (quot (epoch s) 3600))
(defn- date [s] (LocalDate/parse s))

(def dec2 (epoch "2026-12-02T00:00:00Z"))

(def laptop
  "A laptop's lookups per hour of the day over 14 days: busy from 06:00 to
  01:00, quiet 01:00-06:00 but for a few lookups at 03:00 on two days."
  {0 (vec (repeat 14 100)) 3 [4 6]
   6 (vec (repeat 14 200)) 7 (vec (repeat 14 200)) 8 (vec (repeat 14 200)) 9 (vec (repeat 14 200))
   10 (vec (repeat 14 200)) 11 (vec (repeat 14 200)) 12 (vec (repeat 14 200)) 13 (vec (repeat 14 200))
   14 (vec (repeat 14 200)) 15 (vec (repeat 14 200)) 16 (vec (repeat 14 200)) 17 (vec (repeat 14 200))
   18 (vec (repeat 14 200)) 19 (vec (repeat 14 200)) 20 (vec (repeat 14 200)) 21 (vec (repeat 14 200))
   22 (vec (repeat 14 200)) 23 (vec (repeat 14 200))})

(deftest the-usual-level-is-a-high-percentile-of-the-days
  (is (= 0 (unusual/usual-level 28 [300 9])) "two busy days of 28 are not usual")
  (is (= 5 (unusual/usual-level 28 [5 9 300])) "the third busiest day of four weeks")
  (is (= 9 (unusual/usual-level 10 [1 2 3 4 5 6 7 8 9 10])))
  (is (= 7 (unusual/usual-level 7 [7])) "a week: the busiest day")
  (is (= 0 (unusual/usual-level 0 [])))
  (is (= 0 (unusual/usual-level 14 [])) "never any lookup"))

(deftest no-baseline-until-there-is-enough-history
  (is (= {:state :learning :days 6} (unusual/baseline 6 laptop)) "under a week")
  (is (= {:state :learning :days 0} (unusual/baseline 0 {})))
  (is (= {:state :learning :days 14} (unusual/baseline 14 {3 [50]}))
      "lookups on one day only: no usual hour to stand out from")
  (let [b (unusual/baseline 14 laptop)]
    (is (= :ready (:state b)))
    (is (= 200 (:busy b)))
    (is (= 4 (get-in b [:usual 3])) "over two weeks, the second busiest day: still quiet")
    (is (= [false true true true true true false] (subvec (:quiet b) 0 7)) "quiet 01:00-06:00")
    (is (not-any? true? (subvec (:quiet b) 6)))))

(deftest the-quiet-span-runs-around-the-hour-and-may-wrap-midnight
  (let [quiet (:quiet (unusual/baseline 14 laptop))]
    (is (= [1 6] (unusual/quiet-span quiet 3)))
    (is (= [1 6] (unusual/quiet-span quiet 1)))
    (is (= [1 6] (unusual/quiet-span quiet 5))))
  (let [night (assoc (vec (repeat 24 false)) 22 true 23 true 0 true 1 true)]
    (is (= [22 2] (unusual/quiet-span night 23)) "wraps midnight")
    (is (= [22 2] (unusual/quiet-span night 0))))
  (is (= [20 24] (unusual/quiet-span (assoc (vec (repeat 24 false)) 20 true 21 true 22 true 23 true) 21))
      "ends at midnight"))

(deftest busy-quiet-hours-are-unusual-and-merge-into-spans
  (let [b     (unusual/baseline 14 laptop)
        at    #(hour-of (str "2026-12-02T" % ":00:00Z"))
        hours [[(at "02") 19] [(at "03") 150] [(at "04") 60] [(at "05") 30] [(at "10") 900] [(at "00") 400]]]
    (is (unusual/unusual? b 3 50) "a quarter of its busiest hour")
    (is (not (unusual/unusual? b 3 49)))
    (is (not (unusual/unusual? b 10 900)) "a busy hour is never unusual")
    (is (not (unusual/unusual? {:state :learning :days 3} 3 900)) "learning")
    (is (= [{:from (epoch "2026-12-02T03:00:00Z") :to (epoch "2026-12-02T05:00:00Z") :n 210 :quiet [1 6]}]
           (unusual/spans b utc hours))
        "03:00 and 04:00 merge; 02:00 and 05:00 too few; 10:00 and 00:00 usually busy")
    (is (= 2 (count (unusual/spans b utc [[(at "01") 80] [(at "03") 80]]))) "a gap splits them")
    (is (= [] (unusual/spans {:state :learning :days 3} utc hours)) "nothing flagged while learning"))
  (testing "a near-idle device needs a few lookups to be marked"
    (let [b (unusual/baseline 14 {12 (vec (repeat 14 8))})]
      (is (not (unusual/unusual? b 3 19)))
      (is (unusual/unusual? b 3 20)))))

(deftest spans-say-when-and-why
  (let [span {:from (epoch "2026-12-02T03:00:00Z") :to (epoch "2026-12-02T05:00:00Z") :n 1234 :quiet [1 6]}]
    (is (= "unusual 03:00–05:00 · 1,234 lookups · usually quiet 01:00–06:00" (unusual/label utc span false)))
    (is (= "unusual Dec 2 03:00–05:00 · 1,234 lookups · usually quiet 01:00–06:00" (unusual/label utc span true)))
    (is (= (str (:from span) "|" (:to span) "|unusual 03:00–05:00 · 1,234 lookups · usually quiet 01:00–06:00")
           (unusual/encode utc [span] false))))
  (let [late {:from (epoch "2026-12-02T23:00:00Z") :to (epoch "2026-12-03T00:00:00Z") :n 20 :quiet [22 2]}
        over (assoc late :to (epoch "2026-12-03T01:00:00Z"))]
    (is (= "23:00–24:00" (unusual/span-time utc late false)) "ends at midnight")
    (is (= "unusual Dec 2 23:00–24:00 · 20 lookups · usually quiet 22:00–02:00" (unusual/label utc late true)))
    (is (= "23:00–01:00" (unusual/span-time utc over false)))
    (is (= "Dec 2 23:00–Dec 3 01:00" (unusual/span-time utc over true))))
  (is (= "" (unusual/encode utc [] true))))

(deftest usually-quiet-hours-are-listed-and-cut-to-the-window
  (let [b (unusual/baseline 14 laptop)]
    (is (= [[1 6]] (unusual/quiet-hours b)) "03:00's two days are not usual")
    (is (= "usually quiet 01:00–06:00" (unusual/quiet-text b)))
    (is (= [[1 6] [22 24]] (unusual/quiet-hours (unusual/baseline 14 (dissoc laptop 22 23)))))
    (is (= "usually quiet 01:00–06:00, 22:00–24:00" (unusual/quiet-text (unusual/baseline 14 (dissoc laptop 22 23)))))
    (is (= [[22 2]] (unusual/quiet-hours
                      (unusual/baseline 14 (into {} (for [h (range 24) :when (not (#{22 23 0 1} h))]
                                                      [h (vec (repeat 14 9))])))))
        "a span across midnight is listed once")
    (testing "the window's quiet hours, merged and clipped"
      (is (= [{:from (epoch "2026-12-02T01:00:00Z") :to (epoch "2026-12-02T06:00:00Z") :quiet [1 6]}]
             (unusual/quiet-windows b utc dec2 (+ dec2 86400))))
      (is (= [{:from (epoch "2026-12-02T02:30:00Z") :to (epoch "2026-12-02T04:15:00Z") :quiet [1 6]}]
             (unusual/quiet-windows b utc (epoch "2026-12-02T02:30:00Z") (epoch "2026-12-02T04:15:00Z")))
          "a zoom cuts them to its edges")
      (is (= [] (unusual/quiet-windows b utc (epoch "2026-12-02T08:00:00Z") (epoch "2026-12-02T20:00:00Z"))))
      (is (= 2 (count (unusual/quiet-windows b utc dec2 (+ dec2 (* 2 86400))))) "one per day"))
    (testing "local hours: Paris is an hour ahead of UTC in December"
      (is (= [{:from (epoch "2026-12-02T00:00:00Z") :to (epoch "2026-12-02T05:00:00Z") :quiet [1 6]}]
             (unusual/quiet-windows b paris dec2 (+ dec2 86400)))))
    (is (= (str (epoch "2026-12-02T01:00:00Z") "|" (epoch "2026-12-02T06:00:00Z") "|usually quiet 01:00–06:00")
           (unusual/encode-quiet (unusual/quiet-windows b utc dec2 (+ dec2 86400)))))
    (is (= "" (unusual/encode-quiet []))))
  (testing "none while learning, or with no baseline"
    (is (= [] (unusual/quiet-hours {:state :learning :days 3})))
    (is (nil? (unusual/quiet-text nil)))
    (is (= [] (unusual/quiet-windows nil utc dec2 (+ dec2 86400))))
    (is (= [] (unusual/quiet-windows {:state :learning :days 3} utc dec2 (+ dec2 86400))))))

(deftest history-is-the-four-weeks-before-the-window-from-whole-days
  (is (= [(date "2026-11-04") (date "2026-12-02")]
         (unusual/history utc (+ dec2 3600) (epoch "2026-01-01T00:00:00Z") (epoch "2026-01-01T00:00:00Z")))
      "four weeks before the window's day, never the window itself")
  (is (= [(date "2026-11-21") (date "2026-12-02")]
         (unusual/history utc dec2 (epoch "2026-01-01T00:00:00Z") (epoch "2026-11-20T12:00:00Z")))
      "from the first whole day of whiterose's records")
  (is (= [(date "2026-11-20") (date "2026-12-02")]
         (unusual/history utc dec2 (epoch "2026-11-20T00:00:00Z") (epoch "2026-11-01T00:00:00Z")))
      "from the device's first day when it starts at midnight")
  (is (= [(date "2026-12-02") (date "2026-12-02")]
         (unusual/history utc dec2 (epoch "2026-12-02T10:00:00Z") (epoch "2026-11-01T00:00:00Z")))
      "a device first seen in the window has none")
  (is (= [(date "2026-12-02") (date "2026-12-02")] (unusual/history utc dec2 nil 0)))
  (is (= [(date "2026-12-02") (date "2026-12-02")] (unusual/history utc dec2 0 nil)) "nothing fetched")
  (is (= 11 (unusual/days-between (date "2026-11-21") (date "2026-12-02"))))
  (is (= 0 (unusual/days-between (date "2026-12-02") (date "2026-12-02")))))

(deftest hours-of-the-day-are-local-across-daylight-saving
  (testing "autumn: 02:00 happens twice and adds up"
    (let [hours [[(hour-of "2026-10-25T00:00:00Z") 10]       ; 02:00 CEST
                 [(hour-of "2026-10-25T01:00:00Z") 5]        ; 02:00 CET
                 [(hour-of "2026-10-26T01:00:00Z") 7]]]      ; 02:00 CET, the next day
      (is (= {2 [7 15]} (update (unusual/by-hour-of-day paris hours (date "2026-10-25") (date "2026-10-27")) 2 sort)))
      (is (= {2 [15]} (unusual/by-hour-of-day paris hours (date "2026-10-25") (date "2026-10-26")))
          "days outside [from, to) are left out")))
  (testing "spring: 02:00 never happens; the hour after 01:00 is 03:00"
    (is (= {1 [4] 3 [6]}
           (unusual/by-hour-of-day paris [[(hour-of "2026-03-29T00:00:00Z") 4] [(hour-of "2026-03-29T01:00:00Z") 6]]
                                   (date "2026-03-29") (date "2026-03-30")))))
  (testing "a span's hour of the day is local too"
    (let [b (unusual/baseline 14 laptop)]
      (is (= [{:from (epoch "2026-12-02T02:00:00Z") :to (epoch "2026-12-02T03:00:00Z") :n 80 :quiet [1 6]}]
             (unusual/spans b paris [[(hour-of "2026-12-02T02:00:00Z") 80]]))
          "02:00 UTC is 03:00 in Paris, usually quiet")
      (is (= [] (unusual/spans b (ZoneId/of "America/Chicago") [[(hour-of "2026-12-02T02:00:00Z") 80]]))
          "and 20:00 in Chicago, usually busy"))))

(defn- put-hours!
  "Hourly rollup rows for `device`: [[epoch-hour n] ...], all allowed."
  [device hours]
  (doseq [[h n] hours]
    (jdbc/execute! *ds* ["INSERT INTO hour_count (device, hour, allowed) VALUES (?, ?, ?)" device h n])))

(deftest a-view-learns-from-the-four-weeks-before-it
  (let [tv     "aa:bb:cc:00:11:22"
        fresh  "aa:bb:cc:00:11:33"
        day0   (epoch "2026-11-18T00:00:00Z")
        ;; Two weeks of evenings, quiet nights; then 03:00 on Dec 2.
        nights (for [d (range 14) h (range 18 24)] [(+ (quot day0 3600) (* 24 d) h) 300])]
    (put-hours! tv nights)
    (put-hours! tv [[(hour-of "2026-12-02T03:00:00Z") 250] [(hour-of "2026-12-02T20:00:00Z") 400]])
    (put-hours! fresh [[(hour-of "2026-11-30T03:00:00Z") 50] [(hour-of "2026-12-02T03:00:00Z") 250]])
    (let [v      {:from dec2 :to (+ dec2 86400) :base [dec2 (+ dec2 86400)]}
          result (unusual/for-view *ds* utc v [tv fresh] (epoch "2026-11-01T00:00:00Z"))]
      (is (= {:state :learning :days 1} (get-in result [fresh :baseline]))
          "one whole day of its own: its first, partial day is left out")
      (is (= [] (get-in result [fresh :spans])))
      (is (= :ready (get-in result [tv :baseline :state])))
      (is (= 13 (get-in result [tv :baseline :days])) "from its first whole day: it began at 18:00")
      (is (= [{:from (epoch "2026-12-02T03:00:00Z") :to (epoch "2026-12-02T04:00:00Z") :n 250 :quiet [0 18]}]
             (get-in result [tv :spans]))
          "the window's own evening is never learned from, and stays usual")
      (testing "a zoom keeps the baseline, and marks only the hours it overlaps"
        (let [zoom (unusual/for-view *ds* utc (assoc v :from (+ dec2 (* 10 3600)) :to (+ dec2 (* 22 3600)))
                                     [tv] (epoch "2026-11-01T00:00:00Z"))]
          (is (= (get-in result [tv :baseline]) (get-in zoom [tv :baseline])))
          (is (= [] (get-in zoom [tv :spans])))))
      (testing "without records, every device is learning"
        (is (= {:state :learning :days 0} (get-in (unusual/for-view *ds* utc v [tv] nil) [tv :baseline])))))))
