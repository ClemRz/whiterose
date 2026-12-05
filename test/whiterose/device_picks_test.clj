(ns whiterose.device-picks-test
  (:require [clojure.test :refer [deftest is]]
            [whiterose.device-picks :as picks])
  (:import (java.time ZoneId)))

(def zone (ZoneId/of "UTC"))
(def t1050 (+ 1796169600 (* 60 650)))   ; 2026-12-02 10:50 UTC

(deftest the-probe-pick-is-the-first-home-lookup
  (let [edges [{:from "a" :ip "192.168.68.5" :to "b" :first (+ t1050 600.5) :last (+ t1050 900)}
               {:from "a" :ip "192.168.68.6" :to "b" :first (+ t1050 30.0) :last (+ t1050 30)}
               {:from "a" :ip "192.168.68.7" :to nil :first (double t1050) :last t1050}]]
    (is (= {:at t1050 :kind :probe :label "looked up 2 home devices · 10:50"}
           (picks/probe-pick edges zone))
        "two addresses of one device count once; an unknown address counts on its own")
    (is (= "looked up 1 home device · 10:50" (:label (picks/probe-pick (take-last 1 edges) zone))))
    (is (nil? (picks/probe-pick [] zone)))))

(deftest a-peak-is-picked-only-when-it-stands-out
  (is (picks/outlier? {:peak 165 :p90 17 :busy 707}))
  (is (not (picks/outlier? {:peak 177 :p90 38 :busy 1356})) "under five times its 90th percentile")
  (is (not (picks/outlier? {:peak 19 :p90 1 :busy 100})) "too few lookups to matter")
  (is (not (picks/outlier? {:peak 56 :p90 7 :busy 4})) "too few busy minutes to have a usual level")
  (is (not (picks/outlier? nil)) "idle in the window")
  (is (= {:at t1050 :kind :peak :label "peak 1,381/min · 10:50"}
         (picks/peak-pick {:peak 1381 :peak-at t1050 :p90 3 :busy 40} zone nil)))
  (is (nil? (picks/peak-pick {:peak 30 :peak-at t1050 :p90 10 :busy 40} zone 20.0))))

(deftest a-week-or-month-dates-its-picks
  (let [ps (picks/picks {:looked-up [{:ip "192.168.68.7" :to "b" :first (+ t1050 60.0)}]
                         :minutes   {:peak 90 :peak-at t1050 :p90 4 :busy 30}}
                        zone nil true)]
    (is (= ["peak 90/min · Dec 2 10:50" "looked up 1 home device · Dec 2 10:51"] (mapv :label ps))))
  (is (= "looked up 1 home device · 10:51"
         (:label (picks/probe-pick [{:ip "192.168.68.7" :to "b" :first (+ t1050 60.0)}] zone false)))))

(deftest picks-in-time-order-and-encoded
  (let [ps (picks/picks {:looked-up [{:ip "192.168.68.7" :to "b" :first (+ t1050 60.0)}]
                         :minutes   {:peak 90 :peak-at t1050 :p90 4 :busy 30}}
                        zone nil)]
    (is (= [:peak :probe] (mapv :kind ps)))
    (is (= (str t1050 "|peak|peak 90/min · 10:50;" (+ t1050 60) "|probe|looked up 1 home device · 10:51")
           (picks/encode ps))))
  (is (= [] (picks/picks {} zone nil)))
  (is (= "1|peak|a b c" (picks/encode [{:at 1 :kind :peak :label "a;b|c"}])) "separators never leak"))

(deftest a-short-burst-is-picked-when-it-stands-out-on-the-page
  (is (= 60.0 (picks/page-median [{:peak 14} {:peak 60} nil {:peak 381}])) "idle devices do not count")
  (is (= 37.0 (picks/page-median [{:peak 14} {:peak 60}])))
  (is (nil? (picks/page-median [nil])))
  (let [burst {:peak 381 :peak-at t1050 :p90 200 :busy 62}]
    (is (not (picks/outlier? burst)) "too few busy minutes for its own rule")
    (is (= {:at t1050 :kind :peak :label "peak 381/min · 10:50"} (picks/peak-pick burst zone 60.0))
        "the page's largest burst gets ink"))
  (is (nil? (picks/peak-pick {:peak 14 :peak-at t1050 :p90 2 :busy 3} zone 10.0))
      "a quiet device's blip stays unmarked, even above the median")
  (is (nil? (picks/peak-pick {:peak 76 :peak-at t1050 :p90 10 :busy 5} zone 60.0))
      "a burst merely above the page's median peak")
  (is (picks/standout? {:peak 120 :busy 5} 60.0) "twice the median is enough")
  (is (nil? (picks/peak-pick {:peak 381 :peak-at t1050 :p90 300 :busy 400} zone 60.0))
      "a busy device keeps its own rule")
  (is (nil? (picks/peak-pick {:peak 381 :peak-at t1050 :p90 200 :busy 62} zone nil))
      "no page median, no page-level pick"))
