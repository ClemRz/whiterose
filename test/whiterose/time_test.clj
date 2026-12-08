(ns whiterose.time-test
  (:require [clojure.test :refer [deftest is testing]]
            [whiterose.time :as time])
  (:import (java.time Instant LocalDate ZoneId)))

(def utc (ZoneId/of "UTC"))
(def merida (ZoneId/of "America/Merida"))   ; UTC-6, no daylight saving
(def paris (ZoneId/of "Europe/Paris"))

(defn- epoch [s] (.getEpochSecond (Instant/parse s)))

(deftest local-days-use-the-zone
  ;; 1796180000 = Dec 2 02:53 UTC = Dec 1 20:53 in Merida
  (is (= "2026-12-01" (time/local-day merida 1796180000)))
  (is (= "2026-12-02" (time/local-day utc 1796180000)))
  (is (= (LocalDate/parse "2026-12-01") (time/local-date merida 1796180000)))
  (testing "a fraction never moves a time to the next day"
    (is (= "2026-12-02" (time/local-day utc (- (epoch "2026-12-03T00:00:00Z") 0.001))))))

(deftest a-day-starts-at-its-local-midnight
  (is (= (epoch "2026-12-02T06:00:00Z") (time/day-start merida "2026-12-02")))
  (is (= (epoch "2026-12-02T06:00:00Z") (time/day-start merida (LocalDate/parse "2026-12-02"))))
  (testing "a daylight-saving day is 23 hours long"
    (is (= (* 23 3600) (- (time/day-start paris "2026-03-30") (time/day-start paris "2026-03-29"))))))

(deftest times-read-in-the-zone
  (let [at (epoch "2026-12-02T10:50:30Z")]
    (is (= "Dec 2 10:50" (time/fmt-time utc at)))
    (is (= "Dec 2 04:50" (time/fmt-time merida at)))
    (is (nil? (time/fmt-time utc nil)))
    (is (= "Dec 2" (time/fmt-day utc at)))
    (is (= "Dec 1" (time/fmt-day merida (epoch "2026-12-02T02:00:00Z"))))
    (is (= "10:50" (time/clock utc at false)))
    (is (= "Dec 2 10:50" (time/clock utc at true)))))

(deftest spans-say-when
  (let [early {:from (epoch "2026-12-02T03:00:00Z") :to (epoch "2026-12-02T05:00:00Z")}
        late  {:from (epoch "2026-12-02T23:00:00Z") :to (epoch "2026-12-03T00:00:00Z")}
        over  (assoc late :to (epoch "2026-12-03T01:00:00Z"))]
    (is (= "03:00–05:00" (time/span-time utc early false)))
    (is (= "Dec 2 03:00–05:00" (time/span-time utc early true)))
    (is (= "23:00–24:00" (time/span-time utc late false)) "ends at midnight")
    (is (= "Dec 2 23:00–24:00" (time/span-time utc late true)))
    (is (= "23:00–01:00" (time/span-time utc over false)))
    (is (= "Dec 2 23:00–Dec 3 01:00" (time/span-time utc over true)))))

(deftest now-is-epoch-seconds
  (let [before (quot (System/currentTimeMillis) 1000)
        whole  (time/now-whole-seconds)
        exact  (time/now-seconds)]
    (is (int? whole))
    (is (double? exact))
    (is (<= before whole (long exact) (inc whole)))))
